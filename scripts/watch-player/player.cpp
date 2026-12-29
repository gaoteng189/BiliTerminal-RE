#include "track.h"
#include <cstring>
#include <new>

namespace watch {

Track::~Track() {
    av_frame_free(&frame);
    av_packet_free(&packet);
    avcodec_free_context(&codec);
    avformat_close_input(&format);
}

static int interrupted(void *opaque) {
    return static_cast<Track *>(opaque)->cancelled.load();
}

bool Track::open(const char *url, AVMediaType type, bool hardware) {
    if (!packet || !frame || format || strncmp(url, "http://127.0.0.1:", 17)) return false;
    format = avformat_alloc_context();
    AVInputFormat *mov = av_find_input_format("mov");
    if (!format || !mov) return false;
    format->interrupt_callback = {interrupted, this};
    AVDictionary *options = nullptr;
    av_dict_set(&options, "protocol_whitelist", "http,tcp", 0);
    av_dict_set(&options, "rw_timeout", "8000000", 0);
    int result = avformat_open_input(&format, url, mov, &options);
    av_dict_free(&options);
    if (result < 0) return false;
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

int Track::read() {
    while (!cancelled.load()) {
        av_packet_unref(packet);
        int result = av_read_frame(format, packet);
        if (result < 0) return result;
        if (packet->stream_index == stream->index && packet->size > 0) return 0;
    }
    return AVERROR_EXIT;
}

int Track::decode() {
    while (!cancelled.load()) {
        int result = avcodec_receive_frame(codec, frame);
        if (result != AVERROR(EAGAIN)) return result;
        if (draining) return AVERROR_EOF;
        result = read();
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
    return avformat_network_init() >= 0;
}

extern "C" JNIEXPORT jlong JNICALL WATCH_JNI(create)(JNIEnv *, jobject, jboolean audio) {
    Track *track;
    if (audio) track = new(std::nothrow) Audio;
    else track = new(std::nothrow) Video;
    return reinterpret_cast<jlong>(track);
}

extern "C" JNIEXPORT jlongArray JNICALL WATCH_JNI(open)(
        JNIEnv *env, jobject, jlong ptr, jstring source, jboolean audio, jboolean hardware) {
    auto *track = reinterpret_cast<Track *>(ptr);
    const char *url = env->GetStringUTFChars(source, nullptr);
    if (!url) return nullptr;
    bool ok = track->open(url, audio ? AVMEDIA_TYPE_AUDIO : AVMEDIA_TYPE_VIDEO, hardware);
    env->ReleaseStringUTFChars(source, url);
    if (!ok) return nullptr;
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
