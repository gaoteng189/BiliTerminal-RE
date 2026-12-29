package com.RobinNotBad.BiliClient.player.watch

import java.util.ArrayDeque

/**
 * 以音频输出端接受的样本为界，在每块 PCM 对应的媒体区间内插值。
 * AudioTrack 写满会阻塞，实际已消费的样本至少为累计写入量减队列容量。
 * 不依赖系统报告的播放头、音频时间戳或刷新率，暂停、断粮时停止外推。
 */
internal class PcmTimeline {
    private class Block(val frames: Int, val fromUs: Long, val toUs: Long) {
        var consumed = 0
    }

    private val pending = ArrayDeque<Block>()
    private var lastUs = 0L
    private var position = 0L
    private var remainder = 0L
    private var queued = 0
    private var sampleRate = 1
    private var capacity = 1
    private var running = false

    @Synchronized
    fun reset(positionUs: Long, rate: Int, capacityFrames: Int) {
        require(rate > 0 && capacityFrames > 0)
        pending.clear()
        position = positionUs
        queued = 0
        remainder = 0
        sampleRate = rate
        capacity = capacityFrames
        running = false
    }

    @Synchronized
    fun running(active: Boolean, nowUs: Long) {
        advance(nowUs)
        running = active
    }

    @Synchronized
    fun accept(frames: Int, fromUs: Long, toUs: Long, nowUs: Long) {
        require(frames > 0 && fromUs <= toUs)
        advance(nowUs)
        pending.addLast(Block(frames, fromUs, toUs))
        queued += frames
        if (queued > capacity) consume(queued - capacity)
    }

    @Synchronized
    fun positionUs(nowUs: Long): Long {
        advance(nowUs)
        return position
    }

    @Synchronized
    fun pendingUs(nowUs: Long): Long {
        advance(nowUs)
        return queued * 1_000_000L / sampleRate
    }

    private fun advance(nowUs: Long) {
        val delta = nowUs - lastUs
        lastUs = nowUs
        // 时钟倒退或跳过一大段时，仅凭后续的写入背压重新定位。
        if (!running || queued == 0 || delta !in 1L..1_000_000L) return
        val numerator = delta * sampleRate + remainder
        remainder = numerator % 1_000_000
        consume(minOf(queued, (numerator / 1_000_000).toInt()))
    }

    private fun consume(frames: Int) {
        var remaining = frames
        while (remaining > 0) {
            val block = pending.first
            val count = minOf(remaining, block.frames - block.consumed)
            remaining -= count
            queued -= count
            block.consumed += count
            val elapsed = (block.toUs - block.fromUs) * block.consumed / block.frames
            position = maxOf(position, block.fromUs + elapsed)
            if (block.consumed == block.frames) pending.removeFirst()
        }
    }
}
