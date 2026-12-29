package com.RobinNotBad.BiliClient.player.watch

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import com.RobinNotBad.BiliClient.player.DashPlaybackProxy
import com.RobinNotBad.BiliClient.player.PlayerSpeedPolicy
import tv.danmaku.ijk.media.player.AbstractMediaPlayer
import tv.danmaku.ijk.media.player.IMediaPlayer
import tv.danmaku.ijk.media.player.IjkMediaMeta
import tv.danmaku.ijk.media.player.MediaInfo
import tv.danmaku.ijk.media.player.PlaybackPlayer
import tv.danmaku.ijk.media.player.misc.IjkTrackInfo
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 一次点播只接收代理的同一对轨道。每次定位换一段时间轴，旧线程的迟到结果随旧段作废。 */
@Suppress("OVERRIDE_DEPRECATION")
internal class WatchPlayer(
    private val proxy: DashPlaybackProxy,
    durationMs: Long,
    private val hardware: Boolean
) : AbstractMediaPlayer(), PlaybackPlayer {
    companion object {
        const val CODEC_FAILURE = -7103
    }

    private class Display(val surface: Surface)
    private class Segment(val startUs: Long, val seeking: Boolean) {
        val clock = PcmTimeline()
        @Volatile var audioReady = false
        @Volatile var videoReady = false
        @Volatile var audioDone = false
        @Volatile var videoDone = false
        @Volatile var completed = false
        var seekReported = false
        fun positionUs() = if (audioReady) clock.positionUs(nowUs()) else startUs
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private val finished = CountDownLatch(2)
    private val tracks = mutableSetOf<Long>()
    private var preparing = false
    private var opened = 0
    @Volatile private var stopped = false
    @Volatile private var playing = false
    @Volatile private var segment = Segment(0, false)
    @Volatile private var display: Display? = null
    @Volatile private var speed = 1f
    @Volatile private var gain = 1f
    @Volatile private var length = durationMs
    @Volatile private var width = 0
    @Volatile private var height = 0
    @Volatile private var codecName = ""
    @Volatile private var decodeFps = 0f
    @Volatile private var outputFps = 0f
    @Volatile private var bufferedUs = 0L
    @Volatile private var diffUs = 0L
    @Volatile private var delayUs = 0L
    @Volatile private var looping = false
    @Volatile private var videoProgressUs = 0L
    @Volatile private var audioProgressUs = 0L
    private var buffering = false
    private var sampledBytes = 0L
    private var sampledAtUs = nowUs()
    private var downloadRate = 0L

    // 独立于编解码线程检查无进展。厂商实现可能卡在 configure、write 或出队内部。
    private val monitor = object : Runnable {
        override fun run() {
            if (stopped) return
            val current = segment
            val now = nowUs()
            val active = playing && display != null
            val videoStall = if (active && !current.videoDone) now - videoProgressUs else 0
            val audioStall = if (active && current.videoReady && !current.audioDone) now - audioProgressUs else 0
            val stalledUs = maxOf(videoStall, audioStall)
            if (stalledUs > 10_000_000) {
                fail(IllegalStateException("播放停止推进"), audioStall > videoStall)
                return
            }
            if (buffering != (stalledUs > 700_000)) {
                buffering = !buffering
                notifyOnInfo(if (buffering) IMediaPlayer.MEDIA_INFO_BUFFERING_START
                    else IMediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
            }
            if (!stopped) main.postDelayed(this, 250)
        }
    }

    private fun restartMonitor() {
        val now = nowUs()
        audioProgressUs = now
        videoProgressUs = now
    }

    override fun prepareAsync() {
        check(!preparing && !stopped)
        preparing = true
        for (audio in listOf(true, false)) {
            val worker = Thread({
                try {
                    readTrack(audio)
                } catch (error: Throwable) {
                    fail(error, audio)
                } finally {
                    finished.countDown()
                }
            }, if (audio) "watch-audio" else "watch-video")
            worker.start()
        }
    }

    private fun readTrack(audio: Boolean) {
        val ptr = WatchNative.create(audio)
        check(ptr != 0L)
        try {
            synchronized(lock) {
                if (stopped) return
                tracks.add(ptr)
            }
            val input = proxy.openTrack(audio)
            val metadata = checkNotNull(WatchNative.open(ptr, input, audio, !audio && hardware))
            if (stopped) return
            if (audio) {
                WatchAudio(metadata[3].toInt()).use { sink ->
                    ready()
                    audioLoop(ptr, sink)
                }
            } else {
                width = metadata[1].toInt()
                height = metadata[2].toInt()
                if (length <= 0 && metadata[0] > 0) length = metadata[0] / 1000
                check(length > 0)
                ready()
                videoLoop(ptr)
            }
        } finally {
            synchronized(lock) { tracks.remove(ptr) }
            WatchNative.close(ptr)
        }
    }

    private fun ready() {
        synchronized(lock) {
            if (++opened == 2) main.post {
                if (!stopped) {
                    main.post(monitor)
                    notifyOnPrepared()
                }
            }
        }
    }

    private fun fail(error: Throwable, audio: Boolean) {
        synchronized(lock) {
            if (stopped) return
            stop()
        }
        Log.w("WatchPlayer", "双轨播放失败 audio=$audio ${error.javaClass.simpleName} ${error.stackTrace.firstOrNull()}")
        val code = when {
            audio -> -7101
            hardware && width > 0 -> CODEC_FAILURE
            else -> -7102
        }
        main.post { notifyOnError(IMediaPlayer.MEDIA_ERROR_UNKNOWN, code) }
    }

    private fun audioLoop(ptr: Long, sink: WatchAudio) {
        var previous: Segment? = null
        while (!stopped) {
            val current = segment
            if (current !== previous) {
                sink.reset(current.startUs, current.clock)
                if (current.seeking) check(WatchNative.seek(ptr, current.startUs))
                current.audioReady = true
                previous = current
            }
            if (!playing || !current.videoReady || current.audioDone || display == null) {
                sink.pause()
                synchronized(lock) {
                    while (valid(current) && (!playing || !current.videoReady || current.audioDone || display == null)) {
                        lock.wait()
                    }
                }
                continue
            }
            sink.volume(gain)
            sink.resume()
            if (!sink.write(ptr, speed) { valid(current) && playing && current.videoReady && display != null }) {
                while (valid(current) && playing && current.clock.pendingUs(nowUs()) > 0) Thread.sleep(2)
                if (playing && valid(current)) completeTrack(current, audio = true)
            }
            audioProgressUs = nowUs()
        }
    }

    private fun videoLoop(ptr: Long) {
        var first = true
        while (!stopped) {
            val current = segment
            val target = synchronized(lock) {
                while (valid(current) && (display == null || current.videoDone || !playing && !current.seeking)) {
                    lock.wait()
                }
                display
            }
            if (!valid(current) || target == null) continue
            val start = current.positionUs()
            if (!first || current.seeking) check(WatchNative.seek(ptr, start))
            first = false
            try {
                WatchVideo(ptr, target.surface, width, height).use { output ->
                    if (hardware) output.configure()
                    codecName = output.name
                    showFrames(current, target, output, start)
                }
            } catch (error: Exception) {
                if (valid(current) && target === display) throw error
            }
        }
    }

    private fun showFrames(current: Segment, target: Display, output: WatchVideo, startUs: Long) {
        var first = true
        var lastOutput = nowUs()
        var sampled = lastOutput
        var decoded = 0
        var rendered = 0
        var lastDecode = lastOutput
        while (valid(current) && display === target) {
            if (!first && !playing) {
                synchronized(lock) {
                    while (valid(current) && display === target && !playing) lock.wait()
                }
                lastDecode = nowUs()
                sampled = lastDecode
                decoded = 0
                rendered = 0
                continue
            }
            val position = current.positionUs()
            val pts = output.next(maxOf(startUs, position - 20_000L), speed >= 1.9f)
            if (pts == WatchVideo.END) {
                check(!first) { "视频轨无有效画面" }
                completeTrack(current, audio = false)
                return
            }
            if (pts == WatchVideo.PENDING) {
                check(nowUs() - lastDecode < 3_000_000) { "解码器无输出" }
                continue
            }
            lastDecode = nowUs()
            decoded++
            bufferedUs = output.bufferedUntilUs
            if (first && pts + 16_667 < startUs && pts < length * 1000 - 100_000) {
                output.submit(false)
                continue
            }
            var decision = 0L
            if (!first) {
                while (valid(current) && display === target) {
                    decision = WatchNative.schedule(pts - current.positionUs(), speed, nowUs() - lastOutput)
                    if (playing && decision <= 0) break
                    if (playing && decision > 5_000_000) error("视频时间戳跳变")
                    synchronized(lock) {
                        if (valid(current) && display === target) {
                            if (!playing) lock.wait() else lock.wait((decision / 1000).coerceIn(1L, 16L))
                        }
                    }
                }
            }
            if (!valid(current) || display !== target) return
            val now = nowUs()
            val diff = pts - current.positionUs()
            val show = decision >= 0
            output.submit(show)
            videoProgressUs = now
            if (show) {
                diffUs = diff
                delayUs = now - lastDecode
                lastOutput = now
                rendered++
            }
            if (first) {
                first = false
                synchronized(lock) {
                    if (!valid(current) || display !== target) return
                    current.videoReady = true
                    signal()
                }
                main.post {
                    if (valid(current) && display === target) {
                        val seek = current.seeking && !current.seekReported
                        if (seek) {
                            current.seekReported = true
                            notifyOnSeekComplete()
                        }
                        notifyOnInfo(if (seek) IMediaPlayer.MEDIA_INFO_VIDEO_SEEK_RENDERING_START
                            else IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START, 0)
                    }
                }
            }
            if (now - sampled >= 500_000) {
                val seconds = (now - sampled) / 1_000_000f
                decodeFps = decoded / seconds
                outputFps = rendered / seconds
                sampled = now
                decoded = 0
                rendered = 0
            }
        }
    }

    private fun completeTrack(current: Segment, audio: Boolean) {
        synchronized(lock) {
            if (!valid(current)) return
            if (audio) current.audioDone = true else current.videoDone = true
            if (!current.audioDone || !current.videoDone || current.completed) {
                signal()
                return
            }
            current.completed = true
            playing = false
            signal()
        }
        main.post {
            if (!valid(current)) return@post
            if (looping) start() else notifyOnCompletion()
        }
    }

    private fun valid(current: Segment) = !stopped && current === segment
    // 调用方持有 lock。音频短于视频时，尾段也要跟随暂停、切速和显示面交接。
    private fun signal() {
        val current = segment
        if (current.audioDone) {
            val active = playing && current.videoReady && display != null && !current.videoDone
            current.clock.videoTail(if (active) speed else 0f, nowUs())
        }
        lock.notifyAll()
    }

    override fun start() = synchronized(lock) {
        if (stopped) return
        if (segment.completed) seekTo(0)
        restartMonitor()
        playing = true
        signal()
    }

    override fun pause() = synchronized(lock) {
        playing = false
        signal()
    }

    override fun seekTo(msec: Long) = synchronized(lock) {
        if (stopped) return
        restartMonitor()
        bufferedUs = 0
        diffUs = 0
        delayUs = 0
        segment = Segment(msec.coerceIn(0, (length - 1).coerceAtLeast(0)) * 1000, true)
        signal()
    }

    override fun stop() {
        synchronized(lock) {
            stopped = true
            main.removeCallbacks(monitor)
            playing = false
            tracks.forEach { WatchNative.cancel(it) }
            signal()
        }
    }

    override fun release() {
        stop()
        resetListeners()
        display = null
        if (preparing && Looper.myLooper() !== Looper.getMainLooper()) finished.await(2, TimeUnit.SECONDS)
    }

    override fun setSurface(value: Surface?) = synchronized(lock) {
        if (stopped || value === display?.surface) return
        restartMonitor()
        if (!segment.videoDone) segment.videoReady = false
        display = value?.let(::Display)
        signal()
    }

    override fun setDisplay(holder: SurfaceHolder?) = setSurface(holder?.surface)
    override fun getCurrentPosition(): Long {
        val current = segment
        return if (current.completed) length else (current.positionUs() / 1000).coerceAtMost(length)
    }
    override fun getDuration() = length
    override fun isPlaying() = playing
    override fun setSpeed(value: Float) = synchronized(lock) {
        if (!value.isFinite()) return
        speed = value.coerceIn(PlayerSpeedPolicy.MIN_SPEED, PlayerSpeedPolicy.MAX_SPEED)
        signal()
    }
    override fun getSpeed(fallback: Float) = speed
    override fun setVolume(left: Float, right: Float) { gain = ((left + right) / 2).coerceIn(0f, 1f) }
    override fun setLooping(value: Boolean) { looping = value }
    override fun isLooping() = looping
    override fun getVideoWidth() = width
    override fun getVideoHeight() = height
    override fun getVideoSarNum() = 1
    override fun getVideoSarDen() = 1
    override fun getVideoDecoder() = if (hardware) 2 else 1
    override fun getVideoOutputFramesPerSecond() = outputFps
    override fun getVideoDecodeFramesPerSecond() = decodeFps
    override fun getVideoCachedDuration() = ((bufferedUs - segment.positionUs()) / 1000).coerceAtLeast(0)
    override fun getAudioCachedDuration() = segment.clock.pendingUs(nowUs()) / 1000
    override fun getAvDelay() = delayUs / 1_000_000f
    override fun getAvDiff() = diffUs / 1_000_000f
    @Synchronized
    override fun getTcpSpeed(): Long {
        val now = nowUs()
        val elapsed = now - sampledAtUs
        if (elapsed >= 250_000L) {
            val bytes = proxy.downloadedBytes
            downloadRate = (bytes - sampledBytes) * 1_000_000L / elapsed
            sampledBytes = bytes
            sampledAtUs = now
        }
        return downloadRate
    }
    override fun getAudioSessionId() = 0
    override fun getMediaInfo() = MediaInfo().apply {
        mMediaPlayerName = "FFmpeg"
        mVideoDecoder = if (hardware) "MediaCodec" else "FFmpeg"
        mVideoDecoderImpl = codecName
        mAudioDecoder = "FFmpeg"
        mAudioDecoderImpl = "AAC"
    }
    override fun getTrackInfo() = arrayOf(
        IjkTrackInfo(IjkMediaMeta.IjkStreamMeta(0)).apply { trackType = 1 },
        IjkTrackInfo(IjkMediaMeta.IjkStreamMeta(1)).apply { trackType = 2 }
    )

    // 数据源随点播会话创建。亮屏、音频焦点及后台策略由 PlayerActivity 统一管理。
    override fun getDataSource() = "dash:avc"
    override fun setDataSource(path: String) = error("双轨地址由点播代理提供")
    override fun setDataSource(fd: FileDescriptor) = error("仅支持双轨点播")
    override fun setDataSource(context: Context, uri: Uri) = error("仅支持双轨点播")
    override fun setDataSource(context: Context, uri: Uri, headers: MutableMap<String, String>) = error("仅支持双轨点播")
    override fun reset() = stop()
    override fun setScreenOnWhilePlaying(screenOn: Boolean) = Unit
    override fun setAudioStreamType(streamType: Int) = Unit
    override fun setKeepInBackground(keepInBackground: Boolean) = Unit
    override fun setWakeMode(context: Context, mode: Int) = Unit
    override fun setLogEnabled(enable: Boolean) = Unit
    override fun isPlayable() = !stopped
}
