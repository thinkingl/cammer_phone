package top.lizhixing.cammerphone.media

import top.lizhixing.cammerphone.config.FillMode
import kotlin.math.roundToInt

/**
 * GL viewport 矩形。x/y 以左下角为原点，与 `glViewport` 一致。
 */
data class Viewport(val x: Int, val y: Int, val width: Int, val height: Int) {
    val aspect: Float get() = if (height > 0) width.toFloat() / height else 0f
    val right: Int get() = x + width
    val top: Int get() = y + height
}

/**
 * UI 里的浮点矩形（左上角原点），用于预览蓝框。
 */
data class BoxF(val x: Float, val y: Float, val width: Float, val height: Float) {
    val aspect: Float get() = if (height > 0f) width / height else 0f
}

/**
 * 摄像头画面几何：旋转到正立之后，只通过 viewport 做裁切/适应/拉伸。
 *
 * 核心约束：
 * - 纹理坐标永远是完整的 0..1，旋转矩阵不包含任何缩放；
 * - viewport 的宽高比严格等于内容宽高比，因此两个轴的缩放因子相同；
 * - CROP 把 viewport 放大到覆盖目标，超出的部分由 framebuffer 裁掉；
 * - FIT 把 viewport 缩小到完整可见，剩余区域由黑底填充；
 * - STRETCH 直接把 viewport 设为整个目标。
 */
object VideoGeometry {

    /** 推流/编码目标尺寸 [dstW]x[dstH] 下的 viewport。 */
    fun viewport(contentAspect: Float, dstW: Int, dstH: Int, mode: FillMode): Viewport {
        if (dstW <= 0 || dstH <= 0 || contentAspect <= 0f) {
            return Viewport(0, 0, dstW.coerceAtLeast(0), dstH.coerceAtLeast(0))
        }
        val target = dstW.toFloat() / dstH
        return when (mode) {
            FillMode.STRETCH -> Viewport(0, 0, dstW, dstH)
            FillMode.CROP -> cover(contentAspect, dstW, dstH, target)
            FillMode.FIT -> contain(contentAspect, dstW, dstH, target)
        }
    }

    /**
     * 预览蓝框：在「完整内容框」里标出目标比例的居中裁切区域。
     * boxW/boxH 是完整内容的显示尺寸，其比例应为 [contentAspect]。
     */
    fun guideBox(contentAspect: Float, targetAspect: Float, boxW: Float, boxH: Float): BoxF {
        if (contentAspect <= 0f || targetAspect <= 0f || boxW <= 0f || boxH <= 0f) {
            return BoxF(0f, 0f, boxW, boxH)
        }
        return if (contentAspect < targetAspect) {
            // 内容更窄：保持满宽，上下裁
            val h = boxW / targetAspect
            BoxF(0f, (boxH - h) / 2f, boxW, h)
        } else {
            // 内容更宽：保持满高，左右裁
            val w = boxH * targetAspect
            BoxF((boxW - w) / 2f, 0f, w, boxH)
        }
    }

    /**
     * 完整内容里最终会被推流保留的比例 (widthFraction, heightFraction)。
     * 与 CROP viewport 的可见区域严格一致。
     */
    fun visibleFraction(contentAspect: Float, targetAspect: Float): Pair<Float, Float> {
        if (contentAspect <= 0f || targetAspect <= 0f) return 1f to 1f
        return if (contentAspect > targetAspect) {
            (targetAspect / contentAspect).coerceAtMost(1f) to 1f
        } else {
            1f to (contentAspect / targetAspect).coerceAtMost(1f)
        }
    }

    private fun cover(contentAspect: Float, dstW: Int, dstH: Int, target: Float): Viewport {
        return if (contentAspect < target) {
            // 内容更窄：以宽为准，高度溢出
            val h = (dstW / contentAspect).roundToInt()
            Viewport(0, (dstH - h) / 2, dstW, h)
        } else {
            // 内容更宽：以高为准，宽度溢出
            val w = (dstH * contentAspect).roundToInt()
            Viewport((dstW - w) / 2, 0, w, dstH)
        }
    }

    private fun contain(contentAspect: Float, dstW: Int, dstH: Int, target: Float): Viewport {
        return if (contentAspect > target) {
            // 内容更宽：以宽为准，上下留黑边
            val h = (dstW / contentAspect).roundToInt()
            Viewport(0, (dstH - h) / 2, dstW, h)
        } else {
            // 内容更窄：以高为准，左右留黑边
            val w = (dstH * contentAspect).roundToInt()
            Viewport((dstW - w) / 2, 0, w, dstH)
        }
    }
}
