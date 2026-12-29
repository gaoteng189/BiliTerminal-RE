#pragma once

#include <jni.h>
#include <atomic>
#include <cstdint>
#include <deque>

extern "C" {
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libswresample/swresample.h>
#include <libswscale/swscale.h>
}

#define WATCH_JNI(name) Java_com_RobinNotBad_BiliClient_player_watch_WatchNative_##name

namespace watch {

constexpr AVRational micros{1, 1000000};

// 读、定位、解码、销毁都在所属轨道线程执行，其他线程只能请求取消阻塞的读取。
struct Track {
    std::atomic<bool> cancelled{false};
    AVFormatContext *format = nullptr;
    AVIOContext *io = nullptr;
    JNIEnv *env = nullptr;
    jobject input = nullptr;
    jmethodID readAt = nullptr;
    int64_t size = 0;
    int64_t offset = 0;
    AVStream *stream = nullptr;
    AVCodecContext *codec = nullptr;
    AVPacket *packet = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    bool draining = false;
    int64_t target = 0;

    virtual ~Track();
    bool open(JNIEnv *owner, jobject source, AVMediaType type, bool hardware);
    bool seek(int64_t timeUs);
    int read(AVPacket *dest);
    int decode();
    int64_t timestamp(int64_t pts) const;
    virtual void reset() = 0;
};

struct Audio final : Track {
    SwrContext *resampler = nullptr;
    struct Tempo;
    Tempo *tempo = nullptr;
    int64_t sourceEnd = AV_NOPTS_VALUE;
    int64_t outputStart = 0;
    int64_t outputFrames = 0;
    int64_t outputEnd = 0;
    float rate = 1.0f;
    bool flushed = false;

    ~Audio() override;
    void reset() override;
    int pull(int16_t *pcm, int capacity, float requestedRate, int64_t &startUs);
};

struct Video final : Track {
    SwsContext *scaler = nullptr;
    std::deque<AVPacket *> ahead;
    int nalWidth = 0;
    int surfaceWidth = 0;
    int surfaceHeight = 0;

    ~Video() override;
    void reset() override;
    int nextPacket(int64_t skipBeforeUs);
    int packetForCodec(uint8_t *dest, int capacity, int64_t skipBeforeUs,
                       bool skipNonRef, int64_t &ptsUs);
    bool render(JNIEnv *env, jobject surface);
};

} // namespace watch
