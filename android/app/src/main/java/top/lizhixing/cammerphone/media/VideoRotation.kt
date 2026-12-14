package top.lizhixing.cammerphone.media

/**
 * 摄像头内容旋转计算。
 *
 * camera2 的 sensorOrientation 是相对设备自然方向的，需要和“当前 display
 * rotation”配合。App 可能是竖屏锁定/平板支架安装，物理方向不一定随屏幕
 * 旋转变化（例如把平板从横屏竖起来），所以自动基准必须用 display rotation，
 * 同时监听 display 变化；手工校准偏移叠加在这个基准上。
 */
object VideoRotation {
    fun rear(sensorOrientation: Int, displayRotation: Int, offset: Int = 0): Int =
        ((sensorOrientation - displayRotation + 360) % 360 + offset) % 360

    fun front(
        sensorOrientation: Int,
        displayRotation: Int,
        mirror: Boolean,
        offset: Int = 0,
    ): Int {
        val raw = if (mirror) {
            (sensorOrientation + displayRotation) % 360
        } else {
            (sensorOrientation - displayRotation + 360) % 360
        }
        return (raw + offset) % 360
    }

    fun isPortrait(rotationDeg: Int): Boolean = rotationDeg % 180 == 90
}
