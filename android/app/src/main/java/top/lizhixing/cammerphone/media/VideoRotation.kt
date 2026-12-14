package top.lizhixing.cammerphone.media

/**
 * 摄像头内容旋转计算。
 *
 * camera2 的 sensorOrientation 是相对设备自然方向的，必须和“当前 display
 * rotation”配合使用；不能用 OrientationEventListener 的物理角度直接代入，
 * 否则横屏平板（display 已转 90，但物理方向可能仍报 0）会多转 90°/180°。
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
