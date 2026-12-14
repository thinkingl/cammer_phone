package top.lizhixing.cammerphone.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * 右上角详细性能面板：分辨率/帧率/码率/CPU/主频/温度/电量/运行时长/目标。
 *
 * 和左上角设备名/时间 OSD 分开：性能面板每秒重绘一次并上传纹理，
 * 不跟随时间 OSD 每帧重绘。
 */
class PerfOsdRenderer {
    companion object {
        const val BITMAP_WIDTH = 900
        const val BITMAP_HEIGHT = 460
        val TEXTURE_ASPECT: Float get() = BITMAP_HEIGHT.toFloat() / BITMAP_WIDTH
        private const val TEXT_SIZE = 42f
        private const val LINE_GAP = 78f
        private const val TEXT_LEFT = 38f
        private const val TEXT_TOP = 96f
        private val WARN = Color.rgb(255, 178, 76)
        private val ACCENT = Color.rgb(82, 166, 255)
    }

    private val bitmap = Bitmap.createBitmap(BITMAP_WIDTH, BITMAP_HEIGHT, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TEXT_SIZE
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        setShadowLayer(2f, 1f, 1f, Color.BLACK)
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(168, 0, 0, 0)
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ACCENT
    }

    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    private var program = 0
    private var aPosition = 0
    private var aTexCoord = 0
    private var uTexture = 0
    private var textureId = 0
    private var textureUploaded = false

    init {
        update(PerfMetrics())
    }

    /** 每秒调用：重绘 5 行指标并上传纹理。 */
    fun update(metrics: PerfMetrics) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        canvas.drawRoundRect(RectF(6f, 6f, BITMAP_WIDTH - 6f, BITMAP_HEIGHT - 6f), 18f, 18f, bgPaint)
        canvas.drawRoundRect(RectF(22f, 18f, BITMAP_WIDTH - 22f, 24f), 3f, 3f, accentPaint)

        PerfText.lines(metrics).forEachIndexed { index, line ->
            textPaint.color =
                if (PerfText.isWarning(metrics, index)) WARN else Color.WHITE
            canvas.drawText(line, TEXT_LEFT, TEXT_TOP + index * LINE_GAP, textPaint)
        }
        textPaint.color = Color.WHITE
        if (textureId == 0) ensureTexture() else upload()
    }

    fun draw(surfaceWidth: Int, surfaceHeight: Int, x: Float, y: Float, width: Float, height: Float) {
        if (surfaceWidth <= 0 || surfaceHeight <= 0 || width <= 0f || height <= 0f) return
        ensureProgram()
        ensureTexture()
        if (textureId == 0 || !textureUploaded) return

        val left = 2f * x / surfaceWidth - 1f
        val right = 2f * (x + width) / surfaceWidth - 1f
        val top = 1f - 2f * y / surfaceHeight
        val bottom = 1f - 2f * (y + height) / surfaceHeight

        vertexBuffer.clear()
        // x, y, u, v；位图第 0 行在纹理 v=1
        vertexBuffer.put(left).put(bottom).put(0f).put(1f)
        vertexBuffer.put(right).put(bottom).put(1f).put(1f)
        vertexBuffer.put(left).put(top).put(0f).put(0f)
        vertexBuffer.put(right).put(top).put(1f).put(0f)
        vertexBuffer.position(0)

        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
        vertexBuffer.position(2)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun ensureProgram() {
        if (program != 0) return
        val vs = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """.trimIndent()
        val fs = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """.trimIndent()
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, v)
        GLES20.glAttachShader(program, f)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexture = GLES20.glGetUniformLocation(program, "uTexture")
    }

    private fun ensureTexture() {
        if (textureId != 0) return
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        textureUploaded = true
    }

    private fun upload() {
        if (textureId == 0) {
            ensureTexture()
            return
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        textureUploaded = true
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("perf OSD shader compile failed: $log")
        }
        return shader
    }

    fun release() {
        if (textureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        bitmap.recycle()
    }
}
