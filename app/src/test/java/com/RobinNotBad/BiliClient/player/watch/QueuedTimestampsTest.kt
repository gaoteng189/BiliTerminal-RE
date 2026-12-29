package com.RobinNotBad.BiliClient.player.watch

import org.junit.Assert.assertEquals
import org.junit.Test

class QueuedTimestampsTest {
    @Test fun zeroClockAndWrongUnitsUsePresentationOrder() {
        val queue = QueuedTimestamps()
        listOf(0L, 50000L, 16667L, 33333L, 66666L).forEach(queue::add)
        assertEquals(0, queue.take(0))
        assertEquals(16667, queue.take(0))
        assertEquals(33333, queue.take(33333000))
        assertEquals(50000, queue.take(-100))
        assertEquals(66666, queue.take(66666))
    }

    @Test fun droppedPictureIsRetiredOnce() {
        val queue = QueuedTimestamps()
        listOf(80000L, 90000L, 100000L).forEach(queue::add)
        assertEquals(90000, queue.take(90000))
        assertEquals(100000, queue.take(90000))
    }
}
