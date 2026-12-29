package com.RobinNotBad.BiliClient.player.watch

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmTimelineTest {
    @Test fun onlyTheVideoTailCanAdvanceWithoutAudio() {
        val clock = PcmTimeline()
        clock.reset(3_000_000, 44100, 4410)
        clock.running(true, 0)
        assertEquals(3_000_000, clock.positionUs(100_000))
        clock.videoTail(2f, 100_000)
        assertEquals(3_400_000, clock.positionUs(300_000))
        clock.videoTail(0f, 300_000)
        assertEquals(3_400_000, clock.positionUs(500_000))
        clock.videoTail(1f, 500_000)
        assertEquals(3_900_000, clock.positionUs(1_000_000))
        clock.reset(2_000_000, 44100, 4410)
        assertEquals(2_000_000, clock.positionUs(1_100_000))
    }

    @Test fun rateChangesFollowTheQueuedSamples() {
        val clock = PcmTimeline()
        clock.reset(0, 48000, 4800)
        clock.accept(2400, 0, 50000, 0)
        clock.accept(2400, 50000, 150000, 0)
        clock.running(true, 0)
        assertEquals(25000, clock.positionUs(25000))
        assertEquals(100000, clock.positionUs(75000))
        assertEquals(150000, clock.positionUs(180000))
        assertEquals(0, clock.pendingUs(200000))
    }

    @Test fun stallOrJumpCannotInventMediaTime() {
        val clock = PcmTimeline()
        clock.reset(0, 48000, 4800)
        clock.running(true, 500000)
        repeat(8) {
            clock.accept(1200, it * 25000L, (it + 1) * 25000L, 500000)
        }
        assertEquals(100000, clock.positionUs(500000))
        assertEquals(100000, clock.positionUs(200000))
        assertEquals(100000, clock.positionUs(5000000))
        assertEquals(110000, clock.positionUs(5010000))
    }

    @Test fun pauseAndSeekDiscardElapsedTimeAndOldPcm() {
        val clock = PcmTimeline()
        clock.reset(0, 44100, 4410)
        clock.accept(4410, 0, 100000, 0)
        clock.running(true, 0)
        clock.running(false, 50000)
        assertEquals(50000, clock.positionUs(500000))
        clock.reset(765000, 44100, 4410)
        clock.running(true, 600000)
        assertEquals(765000, clock.positionUs(700000))
        clock.accept(4410, 765000, 865000, 700000)
        repeat(1000) { clock.positionUs(700000L + it * 100) }
        assertEquals(865000, clock.positionUs(800000))
    }
}
