package com.RobinNotBad.BiliClient.player.watch

/**
 * 每个 AVC 访问单元入队时保存原始 PTS。输出时间只能从已投递的集合中取。
 * 部分手表返回固定值或错误单位，直接按最早待显示的 PTS 恢复 B 帧呈现顺序。
 */
internal class QueuedTimestamps {
    private val pending = LongArray(64)
    private var size = 0

    fun add(pts: Long) {
        check(size < pending.size) { "硬解器持续接收视频却未输出" }
        var index = size++
        while (index > 0 && pending[index - 1] > pts) {
            pending[index] = pending[index - 1]
            index--
        }
        pending[index] = pts
    }

    fun take(reported: Long): Long {
        check(size > 0) { "硬解器返回了未送入的画面" }
        // 容许硬解器丢掉少量前序帧。大幅超前、回退或无法匹配时按队列恢复。
        var index = 0
        if (reported > pending[0] && reported - pending[0] <= 100_000) {
            val found = pending.binarySearch(reported, 0, size)
            if (found >= 0) index = found
        }
        val pts = pending[index]
        size -= index + 1
        pending.copyInto(pending, 0, index + 1, index + 1 + size)
        return pts.coerceAtLeast(0L)
    }
}
