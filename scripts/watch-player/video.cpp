#include "track.h"
#include <android/native_window_jni.h>
#include <algorithm>
#include <cstring>
#include <vector>

namespace watch {

Video::~Video() {
    reset();
    sws_freeContext(scaler);
}

void Video::reset() {
    for (auto *packet : ahead) av_packet_free(&packet);
    ahead.clear();
    surfaceWidth = surfaceHeight = 0;
}

static const uint8_t prefix[] = {0, 0, 0, 1};

// MP4 的 avcC 分别提供 SPS、PPS。MediaCodec 的 csd-0 和 csd-1 要带起始码。
static bool config(Video *video, bool picture, std::vector<uint8_t> &result) {
    auto *params = video->stream->codecpar;
    const uint8_t *data = params->extradata;
    int size = params->extradata_size;
    if (!data || size < 7 || size > 1024 * 1024 || data[0] != 1) return false;
    video->nalWidth = (data[4] & 3) + 1;
    int pos = 5;
    for (int kind = 0; kind < 2; ++kind) {
        if (pos >= size) return false;
        int count = data[pos++] & (kind == 0 ? 31 : 255);
        if (!count) return false;
        for (int index = 0; index < count; ++index) {
            if (pos + 2 > size) return false;
            int len = (data[pos] << 8) | data[pos + 1];
            pos += 2;
            if (len < 2 || pos + len > size || (data[pos] & 31) != 7 + kind) return false;
            if (picture == (kind == 1)) {
                result.insert(result.end(), prefix, prefix + 4);
                result.insert(result.end(), data + pos, data + pos + len);
            }
            pos += len;
        }
    }
    return true;
}

enum class Access { keep, nonReference, reference, idr };

// 解析长度前缀，只有同类切片与可选分隔符才能提前丢弃。预检时不复制数据。
static Access inspect(const AVPacket *packet, int nalWidth, uint8_t *dest = nullptr, int capacity = 0,
                      int *written = nullptr) {
    const uint8_t *src = packet->data;
    int left = packet->size;
    int used = 0;
    bool extra = false;
    Access kind = Access::keep;
    while (left > 0) {
        if (left < nalWidth) return Access::keep;
        uint32_t len = 0;
        for (int i = 0; i < nalWidth; ++i) len = (len << 8) | *src++;
        left -= nalWidth;
        if (!len || len > static_cast<uint32_t>(left) || (*src & 0x80)) return Access::keep;
        int type = *src & 31;
        if ((type == 1 || type == 5) && len >= 2) {
            const bool reference = (*src & 0x60) != 0;
            auto slice = reference ? Access::reference : Access::nonReference;
            if (type == 5 && reference) slice = Access::idr;
            if ((type == 5 && !reference) || (kind != Access::keep && kind != slice)) extra = true;
            kind = slice;
        } else if (*src != 9) {
            extra = true;
        }
        if (dest) {
            if (capacity - used < 4 || len > static_cast<uint32_t>(capacity - used - 4)) return Access::keep;
            std::memcpy(dest + used, prefix, 4);
            std::memcpy(dest + used + 4, src, len);
            used += 4 + len;
        }
        src += len;
        left -= len;
    }
    if (written) *written = used;
    return extra ? Access::keep : kind;
}

// 仅在持续落后时检查一小段压缩包。要求沿途没有参数变化、损坏或附加数据，
// 跳转目标同时带关键帧标志和 IDR 切片。预检未通过的包全部留在队列中顺序送解。
int Video::nextPacket(int64_t skipBeforeUs) {
    if (!ahead.empty()) {
        av_packet_unref(packet);
        av_packet_move_ref(packet, ahead.front());
        av_packet_free(&ahead.front());
        ahead.pop_front();
        return 0;
    }
    int result = read(packet);
    if (result < 0 || packet->pts == AV_NOPTS_VALUE || packet->side_data_elems ||
        (packet->flags & (AV_PKT_FLAG_KEY | AV_PKT_FLAG_CORRUPT))) return result;
    const auto start = timestamp(packet->pts);
    if (start < 0 || start + 120000 >= skipBeforeUs) return 0;
    auto first = inspect(packet, nalWidth);
    if (first != Access::reference && first != Access::nonReference) return 0;
    int64_t bytes = 0;
    while (ahead.size() < 45 && bytes < 2 * 1024 * 1024) {
        auto *next = av_packet_alloc();
        if (!next) return AVERROR(ENOMEM);
        result = read(next);
        if (result < 0) {
            av_packet_free(&next);
            return result == AVERROR_EOF ? 0 : result;
        }
        ahead.push_back(next);
        bytes += next->size;
        if (next->pts == AV_NOPTS_VALUE || next->side_data_elems || (next->flags & AV_PKT_FLAG_CORRUPT)) break;
        const auto pts = timestamp(next->pts);
        if (pts > skipBeforeUs + 60000 || pts < start - 200000) break;
        const auto kind = inspect(next, nalWidth);
        if (next->flags & AV_PKT_FLAG_KEY) {
            if (kind == Access::idr && pts > start) {
                av_packet_unref(packet);
                av_packet_move_ref(packet, next);
                for (auto *old : ahead) av_packet_free(&old);
                ahead.clear();
            }
            break;
        }
        if (kind != Access::nonReference && kind != Access::reference) break;
    }
    return 0;
}

int Video::packetForCodec(uint8_t *dest, int capacity, int64_t skipBeforeUs,
                          bool skipNonRef, int64_t &ptsUs) {
    if (nalWidth < 1 || nalWidth > 4) return -1;
    while (!cancelled.load()) {
        int error = nextPacket(skipBeforeUs);
        if (error == AVERROR_EOF) return 0;
        if (error < 0 || packet->pts == AV_NOPTS_VALUE ||
            av_packet_get_side_data(packet, AV_PKT_DATA_NEW_EXTRADATA, nullptr)) return -1;
        ptsUs = timestamp(packet->pts);
        int used = 0;
        auto kind = inspect(packet, nalWidth, dest, capacity, &used);
        if (used == 0) return -1;
        if (kind == Access::nonReference && !packet->side_data_elems &&
            !(packet->flags & (AV_PKT_FLAG_KEY | AV_PKT_FLAG_CORRUPT)) &&
            (skipNonRef || ptsUs < skipBeforeUs)) continue;
        return used;
    }
    return -1;
}

bool Video::render(JNIEnv *env, jobject surface) {
    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!window) return false;
    const int w = frame->width;
    const int h = frame->height;
    // 软解时在缩放阶段直接输出接近表盘的尺寸，避免每帧搬运整个 1080P 的 RGBA。
    const int scale = std::max(1, std::max(w, h) / 480);
    const int width = w / scale;
    const int height = h / scale;
    if (surfaceWidth != width || surfaceHeight != height) {
        if (ANativeWindow_setBuffersGeometry(window, width, height, WINDOW_FORMAT_RGBA_8888)) {
            ANativeWindow_release(window);
            return false;
        }
        surfaceWidth = width;
        surfaceHeight = height;
    }
    scaler = sws_getCachedContext(scaler, w, h, AVPixelFormat(frame->format), width, height,
                                  AV_PIX_FMT_RGBA, SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
    ANativeWindow_Buffer buffer{};
    if (!scaler || ANativeWindow_lock(window, &buffer, nullptr) != 0) {
        ANativeWindow_release(window);
        return false;
    }
    bool ok = buffer.bits && buffer.width == width && buffer.height == height &&
              buffer.stride >= width && buffer.format == WINDOW_FORMAT_RGBA_8888;
    if (ok) {
        uint8_t *pixels[] = {static_cast<uint8_t *>(buffer.bits), nullptr, nullptr, nullptr};
        const int strides[] = {buffer.stride * 4, 0, 0, 0};
        ok = sws_scale(scaler, frame->data, frame->linesize, 0, h, pixels, strides) == height;
    }
    int error = ANativeWindow_unlockAndPost(window);
    ANativeWindow_release(window);
    return ok && !error;
}

} // namespace watch

using namespace watch;

// 媒体时长换算为实际等待时间。正值等待，零立即提交，负值跳帧。
// 迟到时至少每 80ms 提交一次。仅在同一媒体段内比较，不能用系统呈现回调驱动进度。
extern "C" JNIEXPORT jlong JNICALL WATCH_JNI(schedule)(
        JNIEnv *, jobject, jlong deltaUs, jfloat speed, jlong sinceLastUs) {
    if (!(speed >= 0.25f && speed <= 4.0f)) speed = 1.0f;
    double wait = deltaUs / static_cast<double>(speed);
    if (wait > 1000) return static_cast<jlong>(std::min(wait, 5000001.0));
    if (wait < -40000 && sinceLastUs >= 0 && sinceLastUs < 80000) return -1;
    return 0;
}

extern "C" JNIEXPORT jbyteArray JNICALL WATCH_JNI(config)(
        JNIEnv *env, jobject, jlong ptr, jboolean picture) {
    std::vector<uint8_t> bytes;
    if (!config(reinterpret_cast<Video *>(ptr), picture, bytes)) return nullptr;
    jbyteArray array = env->NewByteArray(bytes.size());
    if (array) env->SetByteArrayRegion(array, 0, bytes.size(), reinterpret_cast<jbyte *>(bytes.data()));
    return array;
}

extern "C" JNIEXPORT jint JNICALL WATCH_JNI(packet)(
        JNIEnv *env, jobject, jlong ptr, jobject buffer, jint limit, jlong beforeUs,
        jboolean skipNonRef, jlongArray timestamp) {
    auto *video = reinterpret_cast<Video *>(ptr);
    auto *dest = static_cast<uint8_t *>(env->GetDirectBufferAddress(buffer));
    if (!dest || limit <= 0 || env->GetDirectBufferCapacity(buffer) < limit ||
        env->GetArrayLength(timestamp) < 1) return -1;
    int64_t ptsUs = 0;
    int bytes = video->packetForCodec(dest, limit, beforeUs, skipNonRef, ptsUs);
    jlong pts = ptsUs;
    env->SetLongArrayRegion(timestamp, 0, 1, &pts);
    return bytes;
}

extern "C" JNIEXPORT jlong JNICALL WATCH_JNI(decode)(
        JNIEnv *, jobject, jlong ptr, jboolean skipNonRef) {
    auto *video = reinterpret_cast<Video *>(ptr);
    video->codec->skip_frame = skipNonRef ? AVDISCARD_NONREF : AVDISCARD_DEFAULT;
    int result = video->decode();
    if (result == AVERROR_EOF) return -1;
    if (result < 0 || video->frame->best_effort_timestamp == AV_NOPTS_VALUE) return -2;
    return std::max<int64_t>(0, video->timestamp(video->frame->best_effort_timestamp));
}

extern "C" JNIEXPORT jboolean JNICALL WATCH_JNI(render)(
        JNIEnv *env, jobject, jlong ptr, jobject surface) {
    return reinterpret_cast<Video *>(ptr)->render(env, surface);
}
