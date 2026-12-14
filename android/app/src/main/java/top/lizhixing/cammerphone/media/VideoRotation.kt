package top.lizhixing.cammerphone.media

/**
 * 摄像头内容旋转计算。
 *
 * camera2 的 sensorOrientation 是相对设备自然方向的。不同设备的后摄安装方向
 * 可能相反：手机用 sensor - device，平板用 sensor + display。设备和方向源
 * 由 CameraProfiles 选择；手工校准偏移再叠加。
 */
object VideoRotation {
    fun rear(
        sensorOrientation: Int,
        rotation: Int,
        sign: Int = -1,
        offset: Int = 0,
    ): Int = ((sensorOrientation + sign * rotation + 360) % 360 + offset) % 360

    fun front(
        sensorOrientation: Int,
        rotation: Int,
        mirror: Boolean,
        offset: Int = 0,
    ): Int {
        val raw = if (mirror) {
            (sensorOrientation + rotation) % 360
        } else {
            (sensorOrientation - rotation + 360) % 360
        }
        return (raw + offset) % 360
    }

    fun isPortrait(rotationDeg: Int): Boolean = rotationDeg % 180 == 90
}
