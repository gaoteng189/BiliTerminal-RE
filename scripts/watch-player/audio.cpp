#include "track.h"
#include <SoundTouch.h>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <new>

namespace watch {

constexpr int maxFrames = 4096;

struct Audio::Tempo {
    soundtouch::SoundTouch processor;
    int16_t samples[maxFrames * 2];
    explicit Tempo(int sampleRate) {
        processor.setChannels(2);
        processor.setSampleRate(sampleRate);
        processor.setSetting(SETTING_USE_QUICKSEEK, 1);
    }
};

Audio::~Audio() {
    delete tempo;
    swr_free(&resampler);
}

void Audio::reset() {
    delete tempo;
    tempo = nullptr;
    swr_free(&resampler);
    sourceEnd = AV_NOPTS_VALUE;
    outputFrames = 0;
    outputStart = outputEnd = target;
    rate = 1.0f;
    flushed = false;
}

// 时间轴按已产出的样本累计。SoundTouch 会缓存多块 PCM，最近解出的 AAC 帧可能远在播放头前面。
int Audio::pull(int16_t *pcm, int capacity, float requestedRate, int64_t &startUs) {
    const int sampleRate = stream->codecpar->sample_rate;
    int count = 0;
    while (!cancelled.load()) {
        if (!tempo) tempo = new(std::nothrow) Tempo(sampleRate);
        if (!tempo) return -1;
        auto &processor = tempo->processor;
        if (rate != 1.0f) {
            // 先输出旧倍率的尾部。清空后才能进入旁路，下一次变速不能混入旧音频。
            if (rate != requestedRate && !flushed) {
                processor.flush();
                flushed = true;
            }
            count = static_cast<int>(processor.receiveSamples(pcm, capacity));
            if (count > 0) break;
            if (flushed) {
                // 项目锁定的版本 clear() 只重置 samplesExpectedOut，保留旧的
                // samplesOutput 会让下一段 flush() 错算剩余帧数。
                delete tempo;
                tempo = nullptr;
                flushed = false;
                if (draining) return 0;
                rate = 1.0f;
                outputFrames = 0;
                outputStart = outputEnd;
                continue;
            }
        }
        if (rate != requestedRate) {
            outputFrames = 0;
            outputStart = outputEnd;
            rate = requestedRate;
            if (rate != 1.0f) processor.setTempo(rate);
        }
        int result = decode();
        if (result == AVERROR_EOF) {
            if (rate == 1.0f) return 0;
            processor.flush();
            flushed = true;
            continue;
        }
        if (result < 0 || frame->sample_rate != sampleRate || frame->nb_samples > capacity ||
            frame->channels < 1 || frame->channels > 8) return -1;
        if (!resampler) {
            int64_t layout = frame->channel_layout;
            if (!layout) layout = av_get_default_channel_layout(frame->channels);
            resampler = swr_alloc_set_opts(nullptr, AV_CH_LAYOUT_STEREO, AV_SAMPLE_FMT_S16,
                                           sampleRate, layout, AVSampleFormat(frame->format),
                                           sampleRate, 0, nullptr);
            if (!resampler || swr_init(resampler) < 0) return -1;
        }
        auto *data = reinterpret_cast<uint8_t *>(tempo->samples);
        count = swr_convert(resampler, &data, capacity,
                            const_cast<const uint8_t **>(frame->extended_data), frame->nb_samples);
        if (count < 0) return -1;
        int64_t pts = timestamp(frame->best_effort_timestamp);
        if (pts == AV_NOPTS_VALUE) pts = sourceEnd == AV_NOPTS_VALUE ? target : sourceEnd;
        const int64_t end = pts + av_rescale(count, 1000000, sampleRate);
        if (end <= target) continue;
        const int trim = pts < target ? std::min<int64_t>(count, av_rescale(target - pts, sampleRate, 1000000)) : 0;
        count -= trim;
        if (count == 0) continue;
        if (sourceEnd == AV_NOPTS_VALUE) {
            outputStart = outputEnd = std::max(pts, target);
        } else if (std::abs(pts - sourceEnd) > 250000) {
            // 媒体时间戳跨段时不能继续外推，交给原播放器从当前位置恢复。
            return -1;
        }
        sourceEnd = end;
        const int16_t *begin = tempo->samples + trim * 2;
        if (rate == 1.0f) {
            std::memcpy(pcm, begin, count * 2 * sizeof(int16_t));
            break;
        }
        processor.putSamples(begin, count);
    }
    if (cancelled.load()) return -1;
    startUs = outputEnd;
    outputFrames += count;
    outputEnd = outputStart + std::llround(outputFrames * (1000000.0 * rate / sampleRate));
    return count;
}

} // namespace watch

using namespace watch;

extern "C" JNIEXPORT jint JNICALL WATCH_JNI(audio)(
        JNIEnv *env, jobject, jlong ptr, jfloat speed, jshortArray pcm, jlongArray times) {
    if (!(speed >= 0.25f && speed <= 4.0f) ||
        env->GetArrayLength(pcm) < maxFrames * 2 || env->GetArrayLength(times) < 2) return -1;
    auto *audio = reinterpret_cast<Audio *>(ptr);
    int16_t samples[maxFrames * 2];
    int64_t startUs;
    int frames = audio->pull(samples, maxFrames, speed, startUs);
    if (frames > 0) {
        jlong bounds[] = {startUs, audio->outputEnd};
        env->SetShortArrayRegion(pcm, 0, frames * 2, samples);
        env->SetLongArrayRegion(times, 0, 2, bounds);
    }
    return frames;
}
