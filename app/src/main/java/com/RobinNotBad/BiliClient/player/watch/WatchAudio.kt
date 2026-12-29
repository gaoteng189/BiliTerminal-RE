package com.RobinNotBad.BiliClient.player.watch

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.io.Closeable

/** 仅使用 PCM 写入和播放控制。系统音频时间戳、倍速接口与声明的硬解能力均不参与调度。 */
@Suppress("DEPRECATION")
internal class WatchAudio(private val rate: Int) : Closeable {
    private val format = AudioFormat.ENCODING_PCM_16BIT
    private val channels = AudioFormat.CHANNEL_OUT_STEREO
    private val bufferBytes = maxOf(AudioTrack.getMinBufferSize(rate, channels, format), rate * 4 / 16)
        .coerceAtMost(rate)
    private val sink = AudioTrack(AudioManager.STREAM_MUSIC, rate, channels, format,
        bufferBytes, AudioTrack.MODE_STREAM)
    private val pcm = ShortArray(8192)
    private val times = LongArray(2)
    private var frames = 0
    private var sent = 0
    private var active = false
    private var gain = -1f
    private lateinit var clock: PcmTimeline

    fun reset(positionUs: Long, timeline: PcmTimeline) {
        check(sink.state == AudioTrack.STATE_INITIALIZED)
        pause()
        sink.flush()
        frames = 0
        sent = 0
        clock = timeline
        clock.reset(positionUs, rate, bufferBytes / 4)
    }

    fun volume(value: Float) {
        if (gain != value) {
            check(sink.setStereoVolume(value, value) == AudioTrack.SUCCESS)
            gain = value
        }
    }

    fun pause() {
        if (!active) return
        clock.running(false, nowUs())
        sink.pause()
        active = false
    }

    fun resume() {
        if (active) return
        sink.play()
        clock.running(true, nowUs())
        active = true
    }

    /** 每次最多交十毫秒，给暂停、切速与中止留出响应机会。 */
    fun write(ptr: Long, speed: Float, activeSegment: () -> Boolean): Boolean {
        // 某些音频驱动没有写入背压。即使每次都立即返回，也只提前填满一个输出缓冲。
        val limit = bufferBytes * 250_000L / rate
        val wait = clock.pendingUs(nowUs()) - limit + 10_000
        if (wait > 1000) Thread.sleep(minOf(wait / 1000, 10L))
        if (sent == frames) {
            frames = WatchNative.audio(ptr, speed, pcm, times)
            check(frames >= 0) { "音轨解码失败" }
            if (frames == 0) return false
            sent = 0
        }
        if (!activeSegment()) return true
        val count = minOf(frames - sent, rate / 100)
        val written = sink.write(pcm, sent * 2, count * 2)
        check(written in 1..(count * 2) && written % 2 == 0) { "音频输出失败 $written" }
        val next = sent + written / 2
        val span = times[1] - times[0]
        clock.accept(written / 2, times[0] + span * sent / frames,
            times[0] + span * next / frames, nowUs())
        sent = next
        return true
    }

    override fun close() {
        try {
            pause()
            sink.flush()
        } finally {
            sink.release()
        }
    }
}

internal fun nowUs(): Long = System.nanoTime() / 1000L
