package com.RobinNotBad.BiliClient.player

import androidx.annotation.Keep
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

/** FFmpeg AVIO 在轨道线程同步读取。目标缓冲区由 FFmpeg 持有，只在本次回调内有效。 */
@Keep
internal class DashTrackInput(
    val size: Long,
    private val prefix: ByteArray?,
    private val transfer: (Long, Long, OutputStream) -> Unit
) {
    init {
        require(size > 0 && (prefix?.size ?: 0) <= size)
    }

    fun read(position: Long, dest: ByteBuffer): Int {
        if (position < 0 || position >= size || !dest.hasRemaining()) return 0
        val initial = dest.position()
        if (prefix != null && position < prefix.size) {
            val count = minOf(prefix.size - position.toInt(), dest.remaining())
            dest.put(prefix, position.toInt(), count)
            return count
        }
        val count = minOf(dest.remaining().toLong(), size - position)
        val sink = object : OutputStream() {
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                dest.put(bytes, off, len)
            }

            override fun write(value: Int) {
                dest.put(value.toByte())
            }
        }
        try {
            transfer(position, position + count - 1, sink)
        } catch (_: IOException) {
            // 保留中断前已读到的字节，下一次调用从断点重新请求。
        }
        return dest.position() - initial
    }
}
