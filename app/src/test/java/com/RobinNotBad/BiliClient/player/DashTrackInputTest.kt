package com.RobinNotBad.BiliClient.player

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer

class DashTrackInputTest {
    @Test fun prefixThenPartialReadsAtAbsoluteOffsets() {
        val bytes = ByteArray(137) { it.toByte() }
        val ranges = mutableListOf<LongRange>()
        val input = DashTrackInput(137, bytes.copyOf(32)) { from, to, out ->
            ranges.add(from..to)
            out.write(bytes, from.toInt(), minOf(10, (to - from + 1).toInt()))
            if (ranges.size == 1) throw IOException("模拟上游中断")
        }
        val result = ByteBuffer.allocateDirect(64)
        assertEquals(4, input.read(28, result))
        assertTrue(ranges.isEmpty())
        assertEquals(10, input.read(32, result))
        assertEquals(10, input.read(42, result))
        assertEquals(listOf(32L..91L, 42L..91L), ranges)
        result.flip()
        val actual = ByteArray(24)
        result.get(actual)
        assertArrayEquals(bytes.copyOfRange(28, 52), actual)
        result.clear()
        assertEquals(1, input.read(136, result))
        assertEquals(136L..136L, ranges.last())
        assertEquals(0, input.read(137, result))
        assertEquals(0, input.read(-1, result))
        assertEquals(8, input.read(24, result))
    }

    @Test fun readPositionsAndEndRemain64Bit() {
        val length = 5_000_000_000L
        val input = DashTrackInput(length, null) { start, end, out ->
            assertEquals(length - 1, start)
            assertEquals(length - 1, end)
            out.write(1)
        }
        assertEquals(1, input.read(length - 1, ByteBuffer.allocateDirect(4096)))
    }
}
