package top.lizhixing.cammerphone.media

import java.util.concurrent.atomic.AtomicLong

/**
 * 把相机单调时间换算成推流时间轴。
 *
 * 基准只取一次；运行中重建编码器（切换分辨率）时继续使用同一个基准，
 * 这样视频 PTS 不会回跳，也能和从 0 开始的音频时间轴保持同步。
 */
class PtsClock {
    private val baseUs = AtomicLong(-1L)

    fun toMediaUs(rawUs: Long): Long {
        if (baseUs.get() < 0) baseUs.compareAndSet(-1L, rawUs)
        return (rawUs - baseUs.get()).coerceAtLeast(0L)
    }
}
