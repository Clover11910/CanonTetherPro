package com.canon.tetherpro

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.*
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.min

class GpuPhotoRenderer : GLSurfaceView.Renderer {

    private var program = 0
    private var photoTexId = 0
    private var lutTexId = 0

    private var viewWidth = 1
    private var viewHeight = 1
    private var imgWidth = 1
    private var imgHeight = 1

    private val lock = Any()
    private var pendingBitmap: Bitmap? = null
    private var currentPreset = PhotoPreset(name = "Gốc")
    private var loadedLutPath: String? = null
    private var currentLutSize = 0f

    private val vertexData = floatArrayOf(
        // X, Y, U, V
        -1f,  1f, 0f, 0f,
        -1f, -1f, 0f, 1f,
         1f,  1f, 1f, 0f,
         1f, -1f, 1f, 1f
    )
    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(vertexData.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(vertexData); position(0) }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aTexCoord;
            uniform vec2 uScale;
            uniform float uFlipY;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPos.x * uScale.x, aPos.y * uScale.y * uFlipY, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        private const val FRAGMENT_SHADER = """
            precision highp float;
            varying vec2 vTexCoord;

            uniform sampler2D uPhotoTex;
            uniform sampler2D uLutTex;
            uniform vec2 uTexelSize;

            uniform float uExposure;
            uniform float uContrast;
            uniform float uHighlights;
            uniform float uShadows;
            uniform float uClarity;
            uniform float uSaturation;
            uniform float uTemp;
            uniform float uTint;
            uniform float uLutSize;

            float getLuma(vec3 c) {
                return dot(c, vec3(0.2126, 0.7152, 0.0722));
            }

            vec3 applyLut3D(vec3 c, float size) {
                float slice = c.b * (size - 1.0);
                float slice0 = floor(slice);
                float slice1 = min(slice0 + 1.0, size - 1.0);
                float frac = slice - slice0;

                float invW = 1.0 / (size * size);
                float invH = 1.0 / size;
                float rCoord = c.r * (size - 1.0) + 0.5;
                float gCoord = c.g * (size - 1.0) + 0.5;

                vec2 uv0 = vec2((slice0 * size + rCoord) * invW, gCoord * invH);
                vec2 uv1 = vec2((slice1 * size + rCoord) * invW, gCoord * invH);
                return mix(texture2D(uLutTex, uv0).rgb, texture2D(uLutTex, uv1).rgb, frac);
            }

            void main() {
                vec3 color = texture2D(uPhotoTex, vTexCoord).rgb;

                // 1. Clarity (tăng giảm độ khối cục bộ ở dải midtone)
                if (abs(uClarity) > 0.001) {
                    vec2 step = uTexelSize * 2.5;
                    vec3 blur = (
                        texture2D(uPhotoTex, vTexCoord + vec2(step.x, 0.0)).rgb +
                        texture2D(uPhotoTex, vTexCoord - vec2(step.x, 0.0)).rgb +
                        texture2D(uPhotoTex, vTexCoord + vec2(0.0, step.y)).rgb +
                        texture2D(uPhotoTex, vTexCoord - vec2(0.0, step.y)).rgb
                    ) * 0.25;
                    float luma = getLuma(color);
                    float midMask = 1.0 - abs(2.0 * luma - 1.0);
                    color = clamp(color + (color - blur) * uClarity * 1.4 * midMask, 0.0, 1.0);
                }

                // 2. Exposure (2^EV)
                color *= pow(2.0, uExposure);

                // 3. Temperature & Tint
                color.r *= (1.0 + uTemp);
                color.g *= (1.0 - uTint);
                color.b *= (1.0 - uTemp);
                color = clamp(color, 0.0, 1.0);

                // 4. Highlights & Shadows
                float lum = getLuma(color);
                float shadowMask = pow(1.0 - lum, 2.0);
                float highlightMask = pow(lum, 2.0);
                color += shadowMask * uShadows * 0.55;
                color += highlightMask * uHighlights * 0.55;
                color = clamp(color, 0.0, 1.0);

                // 5. Contrast
                color = clamp((color - 0.5) * uContrast + 0.5, 0.0, 1.0);

                // 6. Saturation
                float gray = getLuma(color);
                color = clamp(mix(vec3(gray), color, uSaturation), 0.0, 1.0);

                // 7. 3D LUT .CUBE (Photoshop)
                if (uLutSize > 1.5) {
                    color = applyLut3D(color, uLutSize);
                }

                gl_FragColor = vec4(color, 1.0);
            }
        """

        fun decodeScaledBitmap(rawBytes: ByteArray, maxEdge: Int): Bitmap? {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
            var sampleSize = 1
            while (opts.outWidth / sampleSize > maxEdge || opts.outHeight / sampleSize > maxEdge) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            return BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
        }
    }

    fun setPreviewBitmap(bitmap: Bitmap) {
        synchronized(lock) {
            pendingBitmap = bitmap
        }
    }

    fun updatePreset(preset: PhotoPreset) {
        synchronized(lock) {
            currentPreset = preset
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.07f, 0.07f, 0.07f, 1f)
        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        photoTexId = createTexture()
        lutTexId = createTexture()
        loadedLutPath = null
        currentLutSize = 0f
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val presetSnapshot: PhotoPreset
        val bmpToUpload: Bitmap?
        synchronized(lock) {
            presetSnapshot = currentPreset
            bmpToUpload = pendingBitmap
            pendingBitmap = null
        }

        if (bmpToUpload != null) {
            imgWidth = bmpToUpload.width
            imgHeight = bmpToUpload.height
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, photoTexId)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmpToUpload, 0)
        }

        if (imgWidth <= 1 || imgHeight <= 1) return

        // Tải LUT .cube lên GPU khi người dùng đổi file LUT
        if (presetSnapshot.cubeLutPath != loadedLutPath) {
            loadedLutPath = presetSnapshot.cubeLutPath
            currentLutSize = uploadCubeLutTexture(lutTexId, loadedLutPath)
        }

        // Giữ đúng tỷ lệ khung hình ảnh (không kéo méo)
        val imgRatio = imgWidth.toFloat() / imgHeight.toFloat()
        val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
        val scaleX = if (imgRatio > viewRatio) 1f else imgRatio / viewRatio
        val scaleY = if (imgRatio > viewRatio) viewRatio / imgRatio else 1f

        drawQuad(
            program = program,
            photoTex = photoTexId,
            lutTex = lutTexId,
            lutSize = currentLutSize,
            texW = imgWidth,
            texH = imgHeight,
            scaleX = scaleX,
            scaleY = scaleY,
            flipY = 1f,
            preset = presetSnapshot
        )
    }

    /**
     * Xuất ảnh gốc độ phân giải cao bằng GPU Offscreen (EGL14 Pbuffer) và lưu vào Thư viện
     */
    fun exportFullResToGallery(context: Context, rawBytes: ByteArray, preset: PhotoPreset): Boolean {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false

        var eglContext = EGL14.EGL_NO_CONTEXT
        var eglSurface = EGL14.EGL_NO_SURFACE

        try {
            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val numConfig = IntArray(1)
            EGL14.eglChooseConfig(display, attribList, 0, configs, 0, 1, numConfig, 0)
            val config = configs[0] ?: return false

            eglContext = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )

            // Tạo Pbuffer tạm 1x1 để hỏi GPU kích thước texture tối đa hỗ trợ
            val probeSurface = EGL14.eglCreatePbufferSurface(
                display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
            )
            EGL14.eglMakeCurrent(display, probeSurface, probeSurface, eglContext)
            val maxTex = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            EGL14.eglDestroySurface(display, probeSurface)

            val maxLimit = min(maxTex[0].coerceAtLeast(2048), 4096)
            val srcBitmap = decodeScaledBitmap(rawBytes, maxLimit) ?: return false
            val w = srcBitmap.width
            val h = srcBitmap.height

            eglSurface = EGL14.eglCreatePbufferSurface(
                display, config, intArrayOf(EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE), 0
            )
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext)
            GLES20.glViewport(0, 0, w, h)

            val prog = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            val pTex = createTexture()
            val lTex = createTexture()

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pTex)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, srcBitmap, 0)
            srcBitmap.recycle()

            val lutSz = uploadCubeLutTexture(lTex, preset.cubeLutPath)
            drawQuad(prog, pTex, lTex, lutSz, w, h, 1f, 1f, -1f, preset)
            GLES20.glFinish()

            val pixelBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuf)
            pixelBuf.rewind()

            val outBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            outBitmap.copyPixelsFromBuffer(pixelBuf)

            GLES20.glDeleteTextures(2, intArrayOf(pTex, lTex), 0)
            GLES20.glDeleteProgram(prog)

            val saved = saveBitmapToGallery(context, outBitmap)
            outBitmap.recycle()
            return saved
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
            EGL14.eglTerminate(display)
        }
    }

    private fun saveBitmapToGallery(context: Context, bitmap: Bitmap): Boolean {
        val filename = "Canon600D_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/CanonTether")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false
        context.contentResolver.openOutputStream(uri)?.use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
        }
        return true
    }

    private fun drawQuad(
        program: Int, photoTex: Int, lutTex: Int, lutSize: Float,
        texW: Int, texH: Int, scaleX: Float, scaleY: Float, flipY: Float, preset: PhotoPreset
    ) {
        GLES20.glUseProgram(program)

        val aPos = GLES20.glGetAttribLocation(program, "aPos")
        val aTex = GLES20.glGetAttribLocation(program, "aTexCoord")

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

        vertexBuffer.position(2)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, photoTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uPhotoTex"), 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uLutTex"), 1)

        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uScale"), scaleX, scaleY)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uFlipY"), flipY)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uTexelSize"), 1f / texW, 1f / texH)

        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uExposure"), preset.exposure)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uContrast"), preset.contrast)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uHighlights"), preset.highlights)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uShadows"), preset.shadows)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uClarity"), preset.clarity)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uSaturation"), preset.saturation)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uTemp"), preset.temperature)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uTint"), preset.tint)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uLutSize"), lutSize)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
    }

    /**
     * Đóng gói bảng màu 3D .CUBE thành 2D Texture (width = N*N, height = N) để GPU nội suy tức thì
     */
    private fun uploadCubeLutTexture(texId: Int, path: String?): Float {
        if (path.isNullOrEmpty()) return 0f
        val file = File(path)
        if (!file.exists()) return 0f

        var size = 0
        val values = ArrayList<Float>()
        file.forEachLine { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("TITLE") || line.startsWith("DOMAIN")) {
                return@forEachLine
            }
            if (line.startsWith("LUT_3D_SIZE")) {
                size = line.split(Regex("\\s+"))[1].toInt()
            } else {
                val p = line.split(Regex("\\s+"))
                if (p.size >= 3) {
                    values.add(p[0].toFloat())
                    values.add(p[1].toFloat())
                    values.add(p[2].toFloat())
                }
            }
        }
        if (size <= 1 || values.size != size * size * size * 3) return 0f

        val texW = size * size
        val texH = size
        val bytes = ByteArray(texW * texH * 4)

        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val srcIdx = (r + g * size + b * size * size) * 3
                    val x = b * size + r
                    val dstIdx = (g * texW + x) * 4
                    bytes[dstIdx] = (values[srcIdx] * 255f).toInt().coerceIn(0, 255).toByte()
                    bytes[dstIdx + 1] = (values[srcIdx + 1] * 255f).toInt().coerceIn(0, 255).toByte()
                    bytes[dstIdx + 2] = (values[srcIdx + 2] * 255f).toInt().coerceIn(0, 255).toByte()
                    bytes[dstIdx + 3] = 0xFF.toByte()
                }
            }
        }

        val buf = ByteBuffer.allocateDirect(bytes.size).apply { put(bytes); position(0) }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, texW, texH, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf
        )
        return size.toFloat()
    }

    private fun createTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun createProgram(vSrc: String, fSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fSrc)
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        return GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src)
            GLES20.glCompileShader(it)
        }
    }
}