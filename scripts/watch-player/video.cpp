#include "track.h"
#include <android/native_window_jni.h>
#include <algorithm>
#include <cstring>
#include <vector>

namespace watch {

Video::~Video() {
    sws_freeContext(scaler);
}

void Video::reset() {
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

// 只有整个访问单元都由非参考切片与可选分隔符组成时，才可在解码前跳过。
int Video::packetForCodec(uint8_t *dest, int capacity, int64_t skipBeforeUs,
                          bool skipNonRef, int64_t &ptsUs) {
    if (nalWidth < 1 || nalWidth > 4) return -1;
    while (!cancelled.load()) {
        int error = read();
        if (error == AVERROR_EOF) return 0;
        if (error < 0 || packet->pts == AV_NOPTS_VALUE || packet->side_data_elems) return -1;
        ptsUs = timestamp(packet->pts);
        const uint8_t *src = packet->data;
        int left = packet->size;
        int used = 0;
        bool nonRef = true;
        bool slice = false;
        while (left > 0) {
            if (left < nalWidth || capacity - used < 4) return -1;
            uint32_t len = 0;
            for (int i = 0; i < nalWidth; ++i) len = (len << 8) | *src++;
            left -= nalWidth;
            if (!len || len > static_cast<uint32_t>(left) ||
                len > static_cast<uint32_t>(capacity - used - 4) || (*src & 0x80)) return -1;
            if (*src == 1 && len >= 2) slice = true;
            else if (*src != 9) nonRef = false;
            std::memcpy(dest + used, prefix, 4);
            std::memcpy(dest + used + 4, src, len);
            src += len;
            left -= len;
            used += 4 + len;
        }
        if (nonRef && slice && (skipNonRef || ptsUs < skipBeforeUs)) continue;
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
