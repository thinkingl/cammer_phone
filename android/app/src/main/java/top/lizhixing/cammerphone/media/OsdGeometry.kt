package top.lizhixing.cammerphone.media

import top.lizhixing.cammerphone.config.FillMode

data class OsdRect(val x: Float, val y: Float, val width: Float, val height: Float)

/**
 * OSD 相对位置计算：
 * - 编码输出：直接叠在 1280x720 等输出画幅左上角；
 * - 裁切模式预览：输出画幅是蓝框区域；
 * - 适应/拉伸模式预览：预览卡片本身就是输出画幅。
 */
object OsdGeometry {
    /** OSD 位图 1280x160。 */
    const val TEXTURE_ASPECT = 160f / 1280f

    fun previewOutputRect(
        contentAspect: Float,
        targetAspect: Float,
        previewW: Float,
        previewH: Float,
        mode: FillMode,
    ): OsdRect {
        if (previewW <= 0f || previewH <= 0f || contentAspect <= 0f || targetAspect <= 0f) {
            return OsdRect(0f, 0f, previewW, previewH)
        }
        return if (mode == FillMode.CROP) {
            val guide = VideoGeometry.guideBox(contentAspect, targetAspect, previewW, previewH)
            OsdRect(guide.x, guide.y, guide.width, guide.height)
        } else {
            OsdRect(0f, 0f, previewW, previewH)
        }
    }

    fun osdRect(output: OsdRect): OsdRect =
        OsdRect(output.x, output.y, output.width, output.width * TEXTURE_ASPECT)
}
