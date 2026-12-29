package com.RobinNotBad.BiliClient.player.watch

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.RobinNotBad.BiliClient.player.DashPlaybackProxy
import com.RobinNotBad.BiliClient.player.DashPreload
import com.RobinNotBad.BiliClient.player.TrackPrefix
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.ByteBuffer

internal fun fixtureProxy(audioAsset: String = "fixture_audio_start.m4a"): DashPlaybackProxy {
    fun prefix(name: String): TrackPrefix {
        val data = InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { it.readBytes() }
        return TrackPrefix(data, data.size.toLong())
    }
    val preload = DashPreload(prefix("fixture_watch_bars_silent.mp4"), prefix(audioAsset))
    return DashPlaybackProxy(listOf("https://fixture.invalid/v"), listOf("https://fixture.invalid/a"),
        4000, null, preload, direct = true)
}

class WatchNativeDeviceTest {
    @Test fun directTracksSeekAndChangeTempo() {
        assumeTrue(DashPlaybackProxy.needsCompat())
        assertTrue(WatchNative.available)
        fixtureProxy().use { proxy ->
            val audio = WatchNative.create(true)
            val video = WatchNative.create(false)
            val software = WatchNative.create(false)
            try {
                val info = checkNotNull(WatchNative.open(audio, proxy.openTrack(true), true, false))
                val track = checkNotNull(WatchNative.open(video, proxy.openTrack(false), false, true))
                assertEquals(160L, track[1])
                assertEquals(22050L, info[3])
                assertNotNull(WatchNative.config(video, false))
                assertNotNull(WatchNative.config(video, true))
                val bytes = ByteBuffer.allocateDirect(1024 * 1024)
                val pts = LongArray(2)
                assertTrue(WatchNative.packet(video, bytes, bytes.capacity(), 0, false, pts) > 0)
                assertEquals(1, bytes.getInt(0))
                assertNotNull(WatchNative.open(software, proxy.openTrack(false), false, false))
                assertTrue(WatchNative.decode(software, false) >= 0L)
                assertTrue(WatchNative.seek(video, 2_000_000L))
                assertTrue(WatchNative.packet(video, bytes, bytes.capacity(), 0, false, pts) > 0)
                val pcm = ShortArray(8192)
                for (rate in listOf(1f, 2f, 1f, 0.5f)) {
                    assertTrue(WatchNative.seek(audio, 1_000_000L))
                    var total = 0
                    while (true) {
                        val count = WatchNative.audio(audio, rate, pcm, pts)
                        assertTrue(count >= 0)
                        if (count == 0) break
                        assertTrue(pts[0] >= 1_000_000L && pts[1] > pts[0])
                        total += count
                        assertTrue(total < 110250)
                    }
                    Log.i("WatchTest", "倍率=$rate 双声道样本=$total 终点=${pts[1]}")
                    assertEquals(44100.0 / rate, total.toDouble(), 2400.0)
                }
            } finally {
                WatchNative.close(video)
                WatchNative.close(audio)
                WatchNative.close(software)
            }
        }
    }
}
