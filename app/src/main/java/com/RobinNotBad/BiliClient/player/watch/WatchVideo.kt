package com.RobinNotBad.BiliClient.player.watch

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer

/** 单线程持有编解码器。只使用 API 19 已有的缓冲区接口，送显由播放器按 PTS 决定。 */
@Suppress("DEPRECATION")
internal class WatchVideo(
    private val ptr: Long,
    private val surface: Surface,
    private val width: Int,
    private val height: Int
) : Closeable {
    private var decoder: MediaCodec? = null
    private lateinit var buffers: Array<ByteBuffer>
    private val info = MediaCodec.BufferInfo()
    private val time = LongArray(1)
    private val timestamps = QueuedTimestamps()
    private var inputDone = false
    private var outputDone = false
    private var held = -1
    var bufferedUntilUs = 0L
        private set
    var name = "FFmpeg AVC"
        private set

    fun configure() {
        val format = MediaFormat.createVideoFormat("video/avc", width, height)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(checkNotNull(WatchNative.config(ptr, false))))
        format.setByteBuffer("csd-1", ByteBuffer.wrap(checkNotNull(WatchNative.config(ptr, true))))
        val codec = MediaCodec.createDecoderByType("video/avc")
        decoder = codec
        codec.configure(format, surface, null, 0)
        codec.start()
        buffers = codec.inputBuffers
        name = runCatching { codec.name }.getOrDefault("MediaCodec")
    }

    /** 返回媒体时间戳。硬解器先接收压缩帧，下一轮再提取重排后的画面。 */
    fun next(beforeUs: Long, skipNonRef: Boolean): Long {
        if (outputDone) return END
        val codec = decoder ?: return WatchNative.decode(ptr, skipNonRef).also {
            check(it >= END) { "软解失败" }
            bufferedUntilUs = it
        }
        if (!inputDone) {
            val index = codec.dequeueInputBuffer(0)
            if (index >= 0) {
                val buffer = buffers[index]
                buffer.clear()
                val size = WatchNative.packet(ptr, buffer, buffer.remaining(), beforeUs, skipNonRef, time)
                check(size >= 0) { "读取视频包失败" }
                inputDone = size == 0
                val flags = if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                codec.queueInputBuffer(index, 0, size, time[0], flags)
                if (!inputDone) {
                    timestamps.add(time[0])
                    bufferedUntilUs = maxOf(bufferedUntilUs, time[0])
                }
            }
        }
        val index = codec.dequeueOutputBuffer(info, 1500)
        if (index < 0) return PENDING
        outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 || outputDone && info.size == 0) {
            codec.releaseOutputBuffer(index, false)
            return if (outputDone) END else PENDING
        }
        held = index
        return timestamps.take(info.presentationTimeUs)
    }

    fun submit(show: Boolean) {
        val codec = decoder
        if (codec != null) {
            codec.releaseOutputBuffer(held, show)
            held = -1
        } else if (show) {
            check(WatchNative.render(ptr, surface)) { "软解送显失败" }
        }
    }

    override fun close() {
        val codec = decoder ?: return
        decoder = null
        if (held >= 0) runCatching { codec.releaseOutputBuffer(held, false) }
        runCatching { codec.stop() }
        codec.release()
    }

    companion object {
        const val END = -1L
        const val PENDING = -2L
    }
}
