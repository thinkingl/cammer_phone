package top.lizhixing.cammerphone.recording

/**
 * 把内部录像片段合并为对外可见的逻辑录像。
 *
 * 内部为了崩溃恢复/循环覆盖按时间或大小切成多个 .rec 片段，但对 GB28181 等外部系统
 * 应隐藏这种分片：只有时间不连续（相邻片段间隔超过容差）或编码参数变化时才拆成多条。
 * 合并后的条目沿用首片段 ID 作为 Name/FilePath，StartTime/EndTime 覆盖整个区间，
 * FileSize 为所有内部片段大小之和。
 */
object RecordingMerge {
    /** 容纳关键帧切换、写入调度和墙上时间抖动；超过该间隔视为时间不连续。 */
    const val MAX_MERGE_GAP_MS = 1500L

    fun merge(segments: List<RecordingSegment>): List<RecordingSegment> {
        val valid = segments
            .filter { it.endWallMs > it.startWallMs }
            .sortedBy { it.startWallMs }
        if (valid.isEmpty()) return emptyList()

        val result = ArrayList<RecordingSegment>()
        var current = valid.first()
        var mergedEnd = current.endWallMs
        var mergedSize = current.sizeBytes

        for (next in valid.drop(1)) {
            if (canMergeAt(current, mergedEnd, next)) {
                mergedEnd = maxOf(mergedEnd, next.endWallMs)
                mergedSize += next.sizeBytes
            } else {
                result.add(logical(current, mergedEnd, mergedSize))
                current = next
                mergedEnd = next.endWallMs
                mergedSize = next.sizeBytes
            }
        }
        result.add(logical(current, mergedEnd, mergedSize))
        return result
    }

    fun canMerge(previous: RecordingSegment, next: RecordingSegment): Boolean =
        canMergeAt(previous, previous.endWallMs, next)

    private fun canMergeAt(
        previous: RecordingSegment,
        mergedEndWallMs: Long,
        next: RecordingSegment,
    ): Boolean {
        if (next.startWallMs > mergedEndWallMs + MAX_MERGE_GAP_MS) return false
        return sameEncoding(previous, next)
    }

    private fun sameEncoding(a: RecordingSegment, b: RecordingSegment): Boolean {
        if (a.width != b.width || a.height != b.height || a.fps != b.fps) return false
        if (a.hasAudio != b.hasAudio) return false
        if (a.hasAudio) {
            if (a.audioSampleRate != b.audioSampleRate || a.audioChannels != b.audioChannels) {
                return false
            }
            if (!sameBytes(a.audioAsc, b.audioAsc)) return false
        }
        if (!sameBytes(a.sps, b.sps) || !sameBytes(a.pps, b.pps)) return false
        return true
    }

    private fun sameBytes(a: ByteArray?, b: ByteArray?): Boolean = when {
        a == null && b == null -> true
        a == null || b == null -> false
        else -> a.contentEquals(b)
    }

    private fun logical(
        first: RecordingSegment,
        endWallMs: Long,
        sizeBytes: Long,
    ): RecordingSegment = first.copy(
        endWallMs = endWallMs,
        sizeBytes = sizeBytes,
        keyframes = emptyList(),
        deleted = false,
    )
}
