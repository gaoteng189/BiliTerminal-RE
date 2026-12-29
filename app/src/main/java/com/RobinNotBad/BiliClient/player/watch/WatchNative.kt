package com.RobinNotBad.BiliClient.player.watch

import android.view.Surface
import androidx.annotation.Keep
import com.RobinNotBad.BiliClient.player.DashTrackInput
import java.nio.ByteBuffer

/** 两条轨各用一个句柄。除 cancel 之外，所有操作在创建该句柄的工作线程执行。 */
@Keep
internal object WatchNative {
    val available by lazy {
        runCatching {
            System.loadLibrary("ijkffmpeg")
            System.loadLibrary("watchplayer")
            initialize()
        }.getOrDefault(false)
    }

    private external fun initialize(): Boolean
    external fun create(audio: Boolean): Long
    external fun open(ptr: Long, input: DashTrackInput, audio: Boolean, hardware: Boolean): LongArray?
    external fun seek(ptr: Long, positionUs: Long): Boolean
    external fun cancel(ptr: Long)
    external fun close(ptr: Long)

    /** 返回双声道 PCM 帧数，times 为该段音频对应的媒体起止时间，单位微秒。 */
    external fun audio(ptr: Long, speed: Float, pcm: ShortArray, times: LongArray): Int

    external fun config(ptr: Long, picture: Boolean): ByteArray?
    external fun schedule(deltaUs: Long, speed: Float, sinceLastUs: Long): Long
    external fun packet(ptr: Long, input: ByteBuffer, limit: Int, beforeUs: Long,
                        skipNonRef: Boolean, timestamp: LongArray): Int
    external fun decode(ptr: Long, skipNonRef: Boolean): Long
    external fun render(ptr: Long, surface: Surface): Boolean
}
