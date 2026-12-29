#include "track.h"
#include <algorithm>
#include <mutex>
#include <new>

namespace watch {

Track::~Track() {
    av_frame_free(&frame);
    av_packet_free(&packet);
    avcodec_free_context(&codec);
    avformat_close_input(&format);
    if (io) {
        av_freep(&io->buffer);
        avio_context_free(&io);
    }
    if (input) env->DeleteGlobalRef(input);
}

static int interrupted(void *opaque) {
    return static_cast<Track *>(opaque)->cancelled.load();
}

// MOV 解封装同步执行，JNI 回调始终回到当前轨道的所有者线程，取消只置原子标记。
static int readBytes(void *opaque, uint8_t *dest, int capacity) {
    auto *track = static_cast<Track *>(opaque);
    if (track->cancelled.load()) return AVERROR_EXIT;
    if (track->offset >= track->size) return AVERROR_EOF;
    const int count = std::min<int64_t>(capacity, track->size - track->offset);
    auto *env = track->env;
    jobject buffer = env->NewDirectByteBuffer(dest, count);
    if (!buffer) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return AVERROR(ENOMEM);
    }
    int n = env->CallIntMethod(track->input, track->readAt, static_cast<jlong>(track->offset), buffer);
    env->DeleteLocalRef(buffer);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return AVERROR(EIO);
    }
    if (track->cancelled.load()) return AVERROR_EXIT;
    if (n <= 0 || n > count) return AVERROR(EIO);
    track->offset += n;
    return n;
}

static int64_t seekBytes(void *opaque, int64_t offset, int whence) {
    auto *track = static_cast<Track *>(opaque);
    if (track->cancelled.load()) return AVERROR_EXIT;
    int64_t base;
    switch (whence & ~AVSEEK_FORCE) {
        case AVSEEK_SIZE: return track->size;
        case SEEK_SET: base = 0; break;
        case SEEK_CUR: base = track->offset; break;
        case SEEK_END: base = track->size; break;
        default: return AVERROR(EINVAL);
    }
    if (offset < -base || offset > track->size - base) return AVERROR(EINVAL);
    track->offset = base + offset;
    return track->offset;
}

bool Track::open(JNIEnv *owner, jobject source, AVMediaType type, bool hardware) {
    if (!packet || !frame || input || !source) return false;
    env = owner;
    input = env->NewGlobalRef(source);
    if (!input) return false;
    jclass reader = env->GetObjectClass(source);
    if (!reader) return false;
    jmethodID getSize = env->GetMethodID(reader, "getSize", "()J");
    if (!getSize) return false;
    readAt = env->GetMethodID(reader, "read", "(JLjava/nio/ByteBuffer;)I");
    env->DeleteLocalRef(reader);
    if (!readAt) return false;
    size = env->CallLongMethod(source, getSize);
    if (env->ExceptionCheck() || size <= 0) return false;
    format = avformat_alloc_context();
    AVInputFormat *mov = av_find_input_format("mov");
    if (!format || !mov) return false;
    format->interrupt_callback = {interrupted, this};
    constexpr int chunk = 128 * 1024;
    auto *buffer = static_cast<uint8_t *>(av_malloc(chunk));
    if (!buffer) return false;
    io = avio_alloc_context(buffer, chunk, 0, this, readBytes, nullptr, seekBytes);
    if (!io) {
        av_free(buffer);
        return false;
    }
    format->pb = io;
    format->flags |= AVFMT_FLAG_CUSTOM_IO;
    if (avformat_open_input(&format, "", mov, nullptr) < 0) return false;
    // 分片 MP4 的 moov 已提供解码参数，跳过全流探测，避免预先软解视频。
    for (unsigned i = 0; i < format->nb_streams; ++i) {
        if (format->streams[i]->codecpar->codec_type == type) {
            stream = format->streams[i];
            break;
        }
    }
    if (!stream || stream->time_base.num <= 0 || stream->time_base.den <= 0) return false;
    auto *params = stream->codecpar;
    if (type == AVMEDIA_TYPE_VIDEO) {
        if (params->codec_id != AV_CODEC_ID_H264 || params->width <= 0 || params->width > 4096 ||
            params->height <= 0 || params->height > 4096) return false;
        if (hardware) return true;
    } else if (params->codec_id != AV_CODEC_ID_AAC || params->sample_rate < 8000 ||
               params->sample_rate > 96000) return false;
    AVCodec *decoder = avcodec_find_decoder(params->codec_id);
    if (!decoder) return false;
    codec = avcodec_alloc_context3(decoder);
    if (!codec || avcodec_parameters_to_context(codec, params) < 0) return false;
    codec->pkt_timebase = stream->time_base;
    codec->thread_count = type == AVMEDIA_TYPE_VIDEO ? 2 : 1;
    // FFmpeg 3.4 在没有全局锁管理器时可能拒绝并发 avcodec_open2。
    // 只串行打开解码器，读分片、解码和送显仍由两条轨道独立推进。
    static std::mutex opening;
    std::lock_guard<std::mutex> guard(opening);
    return avcodec_open2(codec, decoder, nullptr) >= 0;
}

int64_t Track::timestamp(int64_t pts) const {
    return pts == AV_NOPTS_VALUE ? AV_NOPTS_VALUE : av_rescale_q(pts, stream->time_base, micros);
}

bool Track::seek(int64_t timeUs) {
    auto position = av_rescale_q(timeUs, micros, stream->time_base);
    if (av_seek_frame(format, stream->index, position, AVSEEK_FLAG_BACKWARD) < 0) return false;
    if (codec) avcodec_flush_buffers(codec);
    av_packet_unref(packet);
    av_frame_unref(frame);
    draining = false;
    target = timeUs;
    reset();
    return true;
}

int Track::read(AVPacket *dest) {
    while (!cancelled.load()) {
        av_packet_unref(dest);
        int result = av_read_frame(format, dest);
        if (result < 0) return result;
        if (dest->stream_index == stream->index && dest->size > 0) return 0;
    }
    return AVERROR_EXIT;
}

int Track::decode() {
    while (!cancelled.load()) {
        int result = avcodec_receive_frame(codec, frame);
        if (result != AVERROR(EAGAIN)) return result;
        if (draining) return AVERROR_EOF;
        result = read(packet);
        if (result == AVERROR_EOF) draining = true;
        else if (result < 0) return result;
        result = avcodec_send_packet(codec, draining ? nullptr : packet);
        av_packet_unref(packet);
        if (result < 0) return result;
    }
    return AVERROR_EXIT;
}

} // namespace watch

using namespace watch;

extern "C" JNIEXPORT jboolean JNICALL WATCH_JNI(initialize)(JNIEnv *, jobject) {
    if (avformat_version() != LIBAVFORMAT_VERSION_INT ||
        avcodec_version() != LIBAVCODEC_VERSION_INT) return false;
    av_register_all();
    return true;
}

extern "C" JNIEXPORT jlong JNICALL WATCH_JNI(create)(JNIEnv *, jobject, jboolean audio) {
    Track *track;
    if (audio) track = new(std::nothrow) Audio;
    else track = new(std::nothrow) Video;
    return reinterpret_cast<jlong>(track);
}

extern "C" JNIEXPORT jlongArray JNICALL WATCH_JNI(open)(
        JNIEnv *env, jobject, jlong ptr, jobject source, jboolean audio, jboolean hardware) {
    auto *track = reinterpret_cast<Track *>(ptr);
    if (!track->open(env, source, audio ? AVMEDIA_TYPE_AUDIO : AVMEDIA_TYPE_VIDEO, hardware)) return nullptr;
    AVCodecParameters *params = track->stream->codecpar;
    int64_t duration = track->timestamp(track->stream->duration);
    if (duration <= 0) duration = track->format->duration;
    jlong info[] = {duration, params->width, params->height, params->sample_rate};
    auto array = env->NewLongArray(4);
    if (array) env->SetLongArrayRegion(array, 0, 4, info);
    return array;
}

extern "C" JNIEXPORT jboolean JNICALL WATCH_JNI(seek)(JNIEnv *, jobject, jlong ptr, jlong timeUs) {
    return reinterpret_cast<Track *>(ptr)->seek(timeUs);
}

extern "C" JNIEXPORT void JNICALL WATCH_JNI(cancel)(JNIEnv *, jobject, jlong ptr) {
    reinterpret_cast<Track *>(ptr)->cancelled.store(true);
}

extern "C" JNIEXPORT void JNICALL WATCH_JNI(close)(JNIEnv *, jobject, jlong ptr) {
    delete reinterpret_cast<Track *>(ptr);
}
