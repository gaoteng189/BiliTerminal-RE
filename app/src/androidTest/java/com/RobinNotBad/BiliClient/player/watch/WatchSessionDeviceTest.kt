package com.RobinNotBad.BiliClient.player.watch

import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.RobinNotBad.BiliClient.player.DashPlaybackProxy
import com.RobinNotBad.BiliClient.player.MediaRange
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import tv.danmaku.ijk.media.player.IMediaPlayer
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WatchSessionDeviceTest {
    @Before fun checkAbi() {
        assumeTrue(DashPlaybackProxy.needsCompat())
        assertTrue(WatchNative.available)
    }

    @Test fun directRangesUseTheDiskCacheAndResumeShortReads() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val data = ByteArray(260000) { (it * 37).toByte() }
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val range = checkNotNull(MediaRange.parse(request.header("Range")))
            val first = range.start.toInt()
            val last = minOf(checkNotNull(range.end).toInt(), first + 39999)
            calls.incrementAndGet()
            Response.Builder().protocol(Protocol.HTTP_1_1).request(request).code(206).message("测试")
                .header("Content-Range", "bytes $first-$last/${data.size}")
                .body(ResponseBody.create(null, data.copyOfRange(first, last + 1))).build()
        }.build()
        DashPlaybackProxy(listOf("https://fixture.invalid/v"), emptyList(), 4000, null,
            client = client, cacheDir = context.cacheDir, direct = true).use { proxy ->
            val track = proxy.openTrack(false)
            assertEquals(data.size.toLong(), track.size)
            val buffer = ByteBuffer.allocateDirect(128 * 1024)
            assertEquals(buffer.capacity(), track.read(0, buffer))
            buffer.flip()
            val actual = ByteArray(buffer.remaining())
            buffer.get(actual)
            assertArrayEquals(data.copyOf(actual.size), actual)
            buffer.clear()
            assertEquals(25000, track.read(235000, buffer))
            assertEquals(data.last(), buffer.get(24999))
            assertTrue(calls.get() >= 7)
            assertEquals(data.size.toLong(), proxy.downloadedBytes)
        }
    }

    @Test fun softwareSeekRebindAndShortAudioTail() {
        fixtureProxy().use { proxy ->
            val player = WatchPlayer(proxy, 4000, hardware = false)
            val reader = ImageReader.newInstance(160, 160, PixelFormat.RGBA_8888, 3)
            val images = AtomicInteger()
            val prepared = CountDownLatch(1)
            val drawn = CountDownLatch(1)
            val sought = CountDownLatch(1)
            val completed = CountDownLatch(1)
            val error = AtomicInteger()
            try {
                reader.setOnImageAvailableListener({
                    it.acquireLatestImage()?.use { images.incrementAndGet() }
                }, Handler(Looper.getMainLooper()))
                player.setOnPreparedListener { prepared.countDown() }
                player.setOnInfoListener { _, what, _ ->
                    if (what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) drawn.countDown()
                    true
                }
                player.setOnErrorListener { _, _, extra ->
                    error.set(extra)
                    true
                }
                player.setOnSeekCompleteListener { sought.countDown() }
                player.setOnCompletionListener { completed.countDown() }
                player.setSurface(reader.surface)
                player.setVolume(0f, 0f)
                player.prepareAsync()
                assertTrue(prepared.await(5, TimeUnit.SECONDS))
                player.start()
                assertTrue(drawn.await(5, TimeUnit.SECONDS))
                player.pause()
                player.setSurface(null)
                player.seekTo(2000)
                player.setSurface(reader.surface)
                assertTrue(sought.await(5, TimeUnit.SECONDS))
                assertEquals(2000, player.currentPosition)
                assertFalse(player.isPlaying)
                player.setSpeed(2f)
                val start = SystemClock.elapsedRealtime()
                player.start()
                assertTrue(completed.await(5, TimeUnit.SECONDS))
                val duration = SystemClock.elapsedRealtime() - start
                Log.i("WatchTest", "软解帧数=${images.get()} 片尾耗时=${duration}ms")
                // 片尾视频比音频长约一秒。2 倍速从 2 秒播到 4 秒应耗时约一秒。
                assertTrue(duration in 800L..2500L)
                assertTrue(images.get() >= 3)
                assertFalse(player.isPlaying)
                assertEquals(4000, player.currentPosition)
                assertEquals(0, error.get())
            } finally {
                player.release()
                reader.setOnImageAvailableListener(null, null)
                reader.close()
            }
        }
    }

    @Test fun failedAudioReportsOnceWithoutCompletion() {
        fixtureProxy(audioAsset = "fixture_watch_bars_silent.mp4").use { proxy ->
            val player = WatchPlayer(proxy, 4000, hardware = false)
            val failed = CountDownLatch(1)
            val errors = AtomicInteger()
            val callbacks = AtomicInteger()
            try {
                player.setOnErrorListener { _, _, _ ->
                    errors.incrementAndGet()
                    failed.countDown()
                    true
                }
                player.setOnCompletionListener { callbacks.incrementAndGet() }
                player.setOnPreparedListener { callbacks.incrementAndGet() }
                player.prepareAsync()
                assertTrue(failed.await(5, TimeUnit.SECONDS))
            } finally {
                player.release()
            }
            assertEquals(1, errors.get())
            assertEquals(0, callbacks.get())
        }
    }

    @Test fun scheduleUsesRealTimeForLateFrames() {
        assertEquals(0, WatchNative.schedule(0, 1f, 12000))
        assertEquals(50000, WatchNative.schedule(100000, 2f, 12000))
        assertEquals(-1, WatchNative.schedule(-100000, 2f, 12000))
        assertEquals(0, WatchNative.schedule(-100000, 2f, 90000))
        assertEquals(0, WatchNative.schedule(-50000, 2f, 12000))
    }
}
