package com.example.ui.screens.call

import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.VideoFilterConfig
import com.example.data.model.VideoFilterPreset
import com.example.ui.theme.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

class VideoFilterManager private constructor(context: Context) {

    private val prefs = context.getSharedPreferences("video_filter_prefs", Context.MODE_PRIVATE)

    private val _filterConfig = MutableStateFlow(loadSavedConfig())
    val filterConfig: StateFlow<VideoFilterConfig> = _filterConfig.asStateFlow()

    private fun loadSavedConfig(): VideoFilterConfig {
        val raw = prefs.getString("saved_filter_config", null)
        return VideoFilterConfig.fromCompactString(raw)
    }

    fun updateConfig(newConfig: VideoFilterConfig) {
        _filterConfig.value = newConfig
        prefs.edit().putString("saved_filter_config", newConfig.toCompactString()).apply()
    }

    fun selectPreset(preset: VideoFilterPreset) {
        val current = _filterConfig.value
        val updated = when (preset) {
            VideoFilterPreset.NONE -> current.copy(
                preset = preset,
                brightness = 0f,
                contrast = 1f,
                warmth = 0f,
                vignette = 0.12f
            )
            VideoFilterPreset.BEAUTY_GLOW -> current.copy(
                preset = preset,
                brightness = 0.10f,
                contrast = 0.94f,
                warmth = 0.14f,
                vignette = 0.22f
            )
            VideoFilterPreset.WARM_CINEMA -> current.copy(
                preset = preset,
                brightness = 0.04f,
                contrast = 1.14f,
                warmth = 0.28f,
                vignette = 0.38f
            )
            VideoFilterPreset.CYBER_NEON -> current.copy(
                preset = preset,
                brightness = 0.06f,
                contrast = 1.22f,
                warmth = -0.18f,
                vignette = 0.34f
            )
            VideoFilterPreset.MONOCHROME -> current.copy(
                preset = preset,
                brightness = 0.02f,
                contrast = 1.28f,
                warmth = 0f,
                vignette = 0.42f
            )
            VideoFilterPreset.COOL_ARCTIC -> current.copy(
                preset = preset,
                brightness = 0.08f,
                contrast = 1.08f,
                warmth = -0.26f,
                vignette = 0.20f
            )
            VideoFilterPreset.PORTRAIT_FOCUS -> current.copy(
                preset = preset,
                brightness = 0.05f,
                contrast = 1.06f,
                warmth = 0.06f,
                vignette = 0.62f
            )
        }
        updateConfig(updated)
    }

    fun resetToDefault() {
        updateConfig(VideoFilterConfig())
    }

    companion object {
        @Volatile
        private var INSTANCE: VideoFilterManager? = null

        fun getInstance(context: Context): VideoFilterManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: VideoFilterManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}

/**
 * Real-time OpenGL ES 2.0 GPU Fragment Shader drawer for WebRTC `SurfaceViewRenderer`.
 * Performs true per-pixel optical color grading (brightness, contrast around 0.5 pivot,
 * kelvin warmth shift, preset LUT split-toning, silver-halide monochrome, and smooth
 * multiplicative lens vignette) directly on the hardware video texture without foggy
 * Canvas overlays.
 */
class LksFilterGlDrawer(
    initialConfig: VideoFilterConfig = VideoFilterConfig()
) : org.webrtc.RendererCommon.GlDrawer {

    private enum class ShaderType { OES, RGB, YUV }

    @Volatile
    private var currentConfig: VideoFilterConfig = initialConfig

    private var currentShaderType: ShaderType? = null
    private var currentProgram: Int = 0
    private var inPosLocation: Int = -1
    private var inTcLocation: Int = -1
    private var texMatrixLocation: Int = -1
    private var brightnessLoc: Int = -1
    private var contrastLoc: Int = -1
    private var warmthLoc: Int = -1
    private var vignetteLoc: Int = -1
    private var presetLoc: Int = -1

    private val vertexCoords: java.nio.FloatBuffer = createFloatBuffer(
        floatArrayOf(
            -1.0f, -1.0f,
            1.0f, -1.0f,
            -1.0f, 1.0f,
            1.0f, 1.0f
        )
    )

    private val texCoords: java.nio.FloatBuffer = createFloatBuffer(
        floatArrayOf(
            0.0f, 0.0f,
            1.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 1.0f
        )
    )

    fun updateFilterConfig(config: VideoFilterConfig) {
        currentConfig = config
    }

    private fun prepareShader(shaderType: ShaderType, texMatrix: FloatArray) {
        if (shaderType != currentShaderType || currentProgram == 0) {
            release()
            val fragSource = buildFragmentShader(shaderType)
            val vertShader = compileShader(android.opengl.GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
            val fragShader = compileShader(android.opengl.GLES20.GL_FRAGMENT_SHADER, fragSource)
            val program = android.opengl.GLES20.glCreateProgram()
            android.opengl.GLES20.glAttachShader(program, vertShader)
            android.opengl.GLES20.glAttachShader(program, fragShader)
            android.opengl.GLES20.glLinkProgram(program)
            android.opengl.GLES20.glDeleteShader(vertShader)
            android.opengl.GLES20.glDeleteShader(fragShader)

            currentProgram = program
            currentShaderType = shaderType
            android.opengl.GLES20.glUseProgram(program)

            when (shaderType) {
                ShaderType.YUV -> {
                    android.opengl.GLES20.glUniform1i(android.opengl.GLES20.glGetUniformLocation(program, "y_tex"), 0)
                    android.opengl.GLES20.glUniform1i(android.opengl.GLES20.glGetUniformLocation(program, "u_tex"), 1)
                    android.opengl.GLES20.glUniform1i(android.opengl.GLES20.glGetUniformLocation(program, "v_tex"), 2)
                }
                else -> {
                    android.opengl.GLES20.glUniform1i(android.opengl.GLES20.glGetUniformLocation(program, "tex"), 0)
                }
            }

            inPosLocation = android.opengl.GLES20.glGetAttribLocation(program, "in_pos")
            inTcLocation = android.opengl.GLES20.glGetAttribLocation(program, "in_tc")
            texMatrixLocation = android.opengl.GLES20.glGetUniformLocation(program, "tex_mat")
            brightnessLoc = android.opengl.GLES20.glGetUniformLocation(program, "u_brightness")
            contrastLoc = android.opengl.GLES20.glGetUniformLocation(program, "u_contrast")
            warmthLoc = android.opengl.GLES20.glGetUniformLocation(program, "u_warmth")
            vignetteLoc = android.opengl.GLES20.glGetUniformLocation(program, "u_vignette")
            presetLoc = android.opengl.GLES20.glGetUniformLocation(program, "u_preset")
        } else {
            android.opengl.GLES20.glUseProgram(currentProgram)
        }

        if (inPosLocation >= 0) {
            android.opengl.GLES20.glEnableVertexAttribArray(inPosLocation)
            android.opengl.GLES20.glVertexAttribPointer(inPosLocation, 2, android.opengl.GLES20.GL_FLOAT, false, 0, vertexCoords)
        }
        if (inTcLocation >= 0) {
            android.opengl.GLES20.glEnableVertexAttribArray(inTcLocation)
            android.opengl.GLES20.glVertexAttribPointer(inTcLocation, 2, android.opengl.GLES20.GL_FLOAT, false, 0, texCoords)
        }
        if (texMatrixLocation >= 0) {
            android.opengl.GLES20.glUniformMatrix4fv(texMatrixLocation, 1, false, texMatrix, 0)
        }

        val cfg = currentConfig
        val presetFloat = when (cfg.preset) {
            VideoFilterPreset.NONE -> 0f
            VideoFilterPreset.BEAUTY_GLOW -> 1f
            VideoFilterPreset.WARM_CINEMA -> 2f
            VideoFilterPreset.CYBER_NEON -> 3f
            VideoFilterPreset.MONOCHROME -> 4f
            VideoFilterPreset.COOL_ARCTIC -> 5f
            VideoFilterPreset.PORTRAIT_FOCUS -> 6f
        }
        if (brightnessLoc >= 0) android.opengl.GLES20.glUniform1f(brightnessLoc, cfg.brightness)
        if (contrastLoc >= 0) android.opengl.GLES20.glUniform1f(contrastLoc, cfg.contrast)
        if (warmthLoc >= 0) android.opengl.GLES20.glUniform1f(warmthLoc, cfg.warmth)
        if (vignetteLoc >= 0) android.opengl.GLES20.glUniform1f(vignetteLoc, cfg.vignette)
        if (presetLoc >= 0) android.opengl.GLES20.glUniform1f(presetLoc, presetFloat)
    }

    override fun drawOes(
        oesTextureId: Int,
        texMatrix: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        viewportX: Int,
        viewportY: Int,
        viewportWidth: Int,
        viewportHeight: Int
    ) {
        prepareShader(ShaderType.OES, texMatrix)
        android.opengl.GLES20.glActiveTexture(android.opengl.GLES20.GL_TEXTURE0)
        android.opengl.GLES20.glBindTexture(android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        android.opengl.GLES20.glViewport(viewportX, viewportY, viewportWidth, viewportHeight)
        android.opengl.GLES20.glDrawArrays(android.opengl.GLES20.GL_TRIANGLE_STRIP, 0, 4)
        android.opengl.GLES20.glBindTexture(android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    override fun drawRgb(
        textureId: Int,
        texMatrix: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        viewportX: Int,
        viewportY: Int,
        viewportWidth: Int,
        viewportHeight: Int
    ) {
        prepareShader(ShaderType.RGB, texMatrix)
        android.opengl.GLES20.glActiveTexture(android.opengl.GLES20.GL_TEXTURE0)
        android.opengl.GLES20.glBindTexture(android.opengl.GLES20.GL_TEXTURE_2D, textureId)
        android.opengl.GLES20.glViewport(viewportX, viewportY, viewportWidth, viewportHeight)
        android.opengl.GLES20.glDrawArrays(android.opengl.GLES20.GL_TRIANGLE_STRIP, 0, 4)
        android.opengl.GLES20.glBindTexture(android.opengl.GLES20.GL_TEXTURE_2D, 0)
    }

    override fun drawYuv(
        yuvTextures: IntArray,
        texMatrix: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        viewportX: Int,
        viewportY: Int,
        viewportWidth: Int,
        viewportHeight: Int
    ) {
        prepareShader(ShaderType.YUV, texMatrix)
        for (i in 0..2) {
            android.opengl.GLES20.glActiveTexture(android.opengl.GLES20.GL_TEXTURE0 + i)
            android.opengl.GLES20.glBindTexture(android.opengl.GLES20.GL_TEXTURE_2D, yuvTextures[i])
        }
        android.opengl.GLES20.glViewport(viewportX, viewportY, viewportWidth, viewportHeight)
        android.opengl.GLES20.glDrawArrays(android.opengl.GLES20.GL_TRIANGLE_STRIP, 0, 4)
        for (i in 0..2) {
            android.opengl.GLES20.glActiveTexture(android.opengl.GLES20.GL_TEXTURE0 + i)
            android.opengl.GLES20.glBindTexture(android.opengl.GLES20.GL_TEXTURE_2D, 0)
        }
    }

    override fun release() {
        if (currentProgram != 0) {
            android.opengl.GLES20.glDeleteProgram(currentProgram)
            currentProgram = 0
        }
        currentShaderType = null
        inPosLocation = -1
        inTcLocation = -1
        texMatrixLocation = -1
        brightnessLoc = -1
        contrastLoc = -1
        warmthLoc = -1
        vignetteLoc = -1
        presetLoc = -1
    }

    companion object {
        private fun createFloatBuffer(coords: FloatArray): java.nio.FloatBuffer {
            val bb = java.nio.ByteBuffer.allocateDirect(coords.size * 4)
            bb.order(java.nio.ByteOrder.nativeOrder())
            val fb = bb.asFloatBuffer()
            fb.put(coords)
            fb.position(0)
            return fb
        }

        private fun compileShader(shaderType: Int, source: String): Int {
            val shader = android.opengl.GLES20.glCreateShader(shaderType)
            if (shader == 0) return 0
            android.opengl.GLES20.glShaderSource(shader, source)
            android.opengl.GLES20.glCompileShader(shader)
            val compileStatus = IntArray(1)
            android.opengl.GLES20.glGetShaderiv(shader, android.opengl.GLES20.GL_COMPILE_STATUS, compileStatus, 0)
            if (compileStatus[0] != android.opengl.GLES20.GL_TRUE) {
                val info = android.opengl.GLES20.glGetShaderInfoLog(shader)
                android.util.Log.e("LksFilterGlDrawer", "Shader compile error: $info")
            }
            return shader
        }

        private const val VERTEX_SHADER = """
            varying vec2 tc;
            attribute vec4 in_pos;
            attribute vec4 in_tc;
            uniform mat4 tex_mat;
            void main() {
              gl_Position = in_pos;
              tc = (tex_mat * in_tc).xy;
            }
        """

        private fun buildFragmentShader(shaderType: ShaderType): String {
            val sb = StringBuilder()
            if (shaderType == ShaderType.OES) {
                sb.append("#extension GL_OES_EGL_image_external : require\n")
            }
            sb.append("precision mediump float;\n")
            sb.append("varying vec2 tc;\n")
            if (shaderType == ShaderType.YUV) {
                sb.append("uniform sampler2D y_tex;\n")
                sb.append("uniform sampler2D u_tex;\n")
                sb.append("uniform sampler2D v_tex;\n")
                sb.append("vec4 sample(vec2 p) {\n")
                sb.append("  float y = texture2D(y_tex, p).r * 1.16438;\n")
                sb.append("  float u = texture2D(u_tex, p).r;\n")
                sb.append("  float v = texture2D(v_tex, p).r;\n")
                sb.append("  return vec4(\n")
                sb.append("    y + 1.59603 * v - 0.874202,\n")
                sb.append("    y - 0.391762 * u - 0.812968 * v + 0.531668,\n")
                sb.append("    y + 2.01723 * u - 1.08563,\n")
                sb.append("    1.0\n")
                sb.append("  );\n")
                sb.append("}\n")
            } else {
                val samplerName = if (shaderType == ShaderType.OES) "samplerExternalOES" else "sampler2D"
                sb.append("uniform ").append(samplerName).append(" tex;\n")
                sb.append("vec4 sample(vec2 p) { return texture2D(tex, p); }\n")
            }
            sb.append(FRAGMENT_SHADER_BODY)
            return sb.toString()
        }

        private const val FRAGMENT_SHADER_BODY = """
            uniform float u_brightness;
            uniform float u_contrast;
            uniform float u_warmth;
            uniform float u_vignette;
            uniform float u_preset;

            void main() {
              vec4 base = sample(tc);
              vec3 rgb = base.rgb;

              // 1. Optical contrast around 0.5 mid-gray pivot + brightness shift
              rgb = (rgb - 0.5) * u_contrast + 0.5 + u_brightness;

              // 2. Kelvin warmth white-balance shift
              rgb.r += u_warmth * 0.18;
              rgb.g += u_warmth * 0.03;
              rgb.b -= u_warmth * 0.18;

              // 3. Per-pixel GPU LUT preset grading (float thresholds for full ESSL 1.00 driver compatibility)
              float luma = dot(rgb, vec3(0.299, 0.587, 0.114));
              if (u_preset > 0.5 && u_preset < 1.5) {
                // BEAUTY_GLOW: Natural skin highlight smoothing & warm rose-peach radiance
                vec3 softCurve = smoothstep(0.0, 1.0, rgb);
                rgb = mix(rgb, softCurve, 0.24);
                rgb.r += 0.025;
                rgb.g += 0.008;
                rgb = mix(vec3(luma), rgb, 1.08);
              } else if (u_preset >= 1.5 && u_preset < 2.5) {
                // WARM_CINEMA: Anamorphic golden-hour highlights & rich cinema teal shadows
                vec3 shadowTeal = vec3(-0.02, 0.04, 0.08) * (1.0 - luma);
                vec3 highGold = vec3(0.07, 0.03, -0.05) * luma;
                rgb = rgb + shadowTeal + highGold;
                rgb = mix(vec3(luma), rgb, 1.14);
              } else if (u_preset >= 2.5 && u_preset < 3.5) {
                // CYBER_NEON: Vibrant dual-tone cyan highlights & magenta shadow refraction
                rgb = mix(vec3(luma), rgb, 1.28);
                vec3 magentaShadow = vec3(0.09, -0.03, 0.11) * (1.0 - luma);
                vec3 cyanHigh = vec3(-0.04, 0.07, 0.09) * luma;
                rgb = rgb + magentaShadow + cyanHigh;
              } else if (u_preset >= 3.5 && u_preset < 4.5) {
                // MONOCHROME: Silver-halide studio noir with crisp S-curve contrast
                float silver = mix(luma, smoothstep(0.03, 0.97, luma), 0.55);
                rgb = vec3(silver, silver * 1.005, silver * 1.015);
              } else if (u_preset >= 4.5 && u_preset < 5.5) {
                // COOL_ARCTIC: Crisp sapphire daylight white balance
                rgb.r *= 0.93;
                rgb.g *= 1.01;
                rgb.b = rgb.b * 1.10 + 0.025;
                rgb = mix(vec3(luma), rgb, 1.10);
              } else if (u_preset >= 5.5) {
                // PORTRAIT_FOCUS: Center subject luminance lift + natural portrait depth
                float dCenter = distance(tc, vec2(0.5, 0.46));
                float subjectLift = (1.0 - smoothstep(0.0, 0.52, dCenter)) * 0.06;
                rgb += subjectLift;
                rgb = mix(vec3(luma), rgb, 1.10);
              }

              // 4. Multiplicative optical lens vignette (darkens outer edges smoothly without fog)
              if (u_vignette > 0.01) {
                float dist = distance(tc, vec2(0.5, 0.5));
                float vig = smoothstep(0.84, 0.24, dist * (0.82 + u_vignette * 0.72));
                rgb *= mix(1.0, vig, clamp(u_vignette * 0.90, 0.0, 0.85));
              }

              gl_FragColor = vec4(clamp(rgb, 0.0, 1.0), base.a);
            }
        """
    }
}

/**
 * Wraps a WebRTC video surface with real-time OpenGL ES GPU shader filter grading,
 * adjustable brightness/contrast/warmth/vignette, Studio Rim Lighting, and Glass HUD overlays.
 */
@Composable
fun FilteredVideoViewport(
    videoTrack: org.webrtc.VideoTrack,
    eglBaseContext: org.webrtc.EglBase.Context,
    filterConfig: VideoFilterConfig,
    modifier: Modifier = Modifier,
    mirror: Boolean = false,
    isOverlay: Boolean = false,
    cornerRadius: Dp = 0.dp,
    participantLabel: String? = null,
    onFirstFrameRendered: (() -> Unit)? = null
) {
    val infiniteTransition = rememberInfiniteTransition(label = "studio_rim_pulse")
    val rimPulse by infiniteTransition.animateFloat(
        initialValue = 0.72f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "rim_pulse"
    )

    Box(
        modifier = if (cornerRadius > 0.dp) {
            modifier.clip(RoundedCornerShape(cornerRadius))
        } else {
            modifier
        }
    ) {
        // 1. Hardware-accelerated WebRTC surface with in-pipeline OpenGL ES 2.0 filter shader
        WebRtcVideoRenderer(
            videoTrack = videoTrack,
            eglBaseContext = eglBaseContext,
            modifier = Modifier.fillMaxSize(),
            mirror = mirror,
            isOverlay = isOverlay,
            filterConfig = filterConfig,
            onFirstFrameRendered = onFirstFrameRendered
        )

        // 2. Crisp Vector Overlays (Studio Rim Light Ring & Glass HUD Optical Reticle Corners)
        if (filterConfig.studioRimLight || filterConfig.hudOverlayEnabled) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val cornerPx = cornerRadius.toPx()

                if (filterConfig.studioRimLight) {
                    val rimStroke = if (isOverlay) 4.dp.toPx() else 8.dp.toPx()
                    val halfStroke = rimStroke * 0.5f
                    drawRoundRect(
                        brush = Brush.linearGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.85f * rimPulse),
                                Color(0xFF7DD3FC).copy(alpha = 0.72f * rimPulse),
                                Color(0xFFFDE68A).copy(alpha = 0.80f * rimPulse),
                                Color.White.copy(alpha = 0.85f * rimPulse)
                            )
                        ),
                        topLeft = Offset(halfStroke, halfStroke),
                        size = androidx.compose.ui.geometry.Size(
                            (w - rimStroke).coerceAtLeast(1f),
                            (h - rimStroke).coerceAtLeast(1f)
                        ),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerPx, cornerPx),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = rimStroke)
                    )
                }

                if (filterConfig.hudOverlayEnabled) {
                    val bracketLen = if (isOverlay) 14.dp.toPx() else 22.dp.toPx()
                    val inset = if (isOverlay) 8.dp.toPx() else 12.dp.toPx()
                    val strokeW = 2.dp.toPx()
                    val hudColor = CyberMint.copy(alpha = 0.82f)

                    // Top-Left
                    drawLine(hudColor, Offset(inset, inset), Offset(inset + bracketLen, inset), strokeW, StrokeCap.Round)
                    drawLine(hudColor, Offset(inset, inset), Offset(inset, inset + bracketLen), strokeW, StrokeCap.Round)
                    // Top-Right
                    drawLine(hudColor, Offset(w - inset, inset), Offset(w - inset - bracketLen, inset), strokeW, StrokeCap.Round)
                    drawLine(hudColor, Offset(w - inset, inset), Offset(w - inset, inset + bracketLen), strokeW, StrokeCap.Round)
                    // Bottom-Left
                    drawLine(hudColor, Offset(inset, h - inset), Offset(inset + bracketLen, h - inset), strokeW, StrokeCap.Round)
                    drawLine(hudColor, Offset(inset, h - inset), Offset(inset, h - inset - bracketLen), strokeW, StrokeCap.Round)
                    // Bottom-Right
                    drawLine(hudColor, Offset(w - inset, h - inset), Offset(w - inset - bracketLen, h - inset), strokeW, StrokeCap.Round)
                    drawLine(hudColor, Offset(w - inset, h - inset), Offset(w - inset, h - inset - bracketLen), strokeW, StrokeCap.Round)
                }
            }
        }

        // Optional HUD Filter Badge at Top-Left when HUD Overlay or non-default filter is active
        if (filterConfig.hudOverlayEnabled || filterConfig.preset != VideoFilterPreset.NONE) {
            Surface(
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.42f),
                border = BorderStroke(0.8.dp, Color.White.copy(alpha = 0.30f)),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = Color(filterConfig.preset.accentHex),
                        modifier = Modifier.size(11.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (!participantLabel.isNullOrBlank()) {
                            "$participantLabel • ${filterConfig.preset.title}"
                        } else {
                            filterConfig.preset.title
                        },
                        fontFamily = SpaceGroteskFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.sp,
                        color = Color.White
                    )
                }
            }
        }
    }
}

/**
 * Interactive iPhone Liquid Glass Video Filter & Studio Lighting Bottom Drawer
 * usable in both 1-to-1 Video Calls and Multi-Party Group Video Calls.
 */
@Composable
fun VideoFilterStudioSheet(
    filterConfig: VideoFilterConfig,
    onSelectPreset: (VideoFilterPreset) -> Unit,
    onUpdateConfig: (VideoFilterConfig) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = Color(0xFF0B1528).copy(alpha = 0.94f),
        border = BorderStroke(
            1.4.dp,
            Brush.linearGradient(
                colors = listOf(
                    Color.White.copy(alpha = 0.65f),
                    Color(0xFF38BDF8).copy(alpha = 0.45f),
                    CyberMint.copy(alpha = 0.40f)
                )
            )
        ),
        shadowElevation = 24.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Top Grab Handle
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .width(42.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.White.copy(alpha = 0.35f))
            )

            // Header Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = CircleShape,
                        color = CyberMint.copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, CyberMint.copy(alpha = 0.5f)),
                        modifier = Modifier.size(36.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Default.AutoAwesome,
                                contentDescription = null,
                                tint = CyberMint,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "Video Filters & Studio Lighting",
                            fontFamily = SpaceGroteskFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                            color = Color.White
                        )
                        Text(
                            text = "Real-time optical grading synced live in 1-to-1 & group calls",
                            fontFamily = SpaceGroteskFontFamily,
                            fontSize = 11.sp,
                            color = Color.White.copy(alpha = 0.72f)
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onReset) {
                        Text(
                            text = "Reset",
                            fontFamily = SpaceGroteskFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            color = SignalAmber
                        )
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Close Filters",
                            tint = Color.White.copy(alpha = 0.85f)
                        )
                    }
                }
            }

            // 1. Preset Filter Carousel
            Text(
                text = "OPTICAL COLOR PRESETS",
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                color = CyberMint
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                VideoFilterPreset.entries.forEach { preset ->
                    val isSelected = filterConfig.preset == preset
                    val accent = Color(preset.accentHex)
                    val borderColor by animateColorAsState(
                        if (isSelected) accent else Color.White.copy(alpha = 0.20f),
                        label = "preset_border"
                    )

                    Surface(
                        onClick = { onSelectPreset(preset) },
                        shape = RoundedCornerShape(18.dp),
                        color = if (isSelected) accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                        border = BorderStroke(if (isSelected) 2.dp else 1.dp, borderColor),
                        modifier = Modifier.width(118.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .background(
                                            Brush.linearGradient(
                                                colors = listOf(
                                                    accent,
                                                    Color.White.copy(alpha = 0.8f)
                                                )
                                            )
                                        )
                                )
                                if (isSelected) {
                                    Icon(
                                        Icons.Default.CheckCircle,
                                        contentDescription = "Active",
                                        tint = accent,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            Text(
                                text = preset.title,
                                fontFamily = SpaceGroteskFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = preset.subtitle,
                                fontFamily = SpaceGroteskFontFamily,
                                fontSize = 10.sp,
                                color = Color.White.copy(alpha = 0.72f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // 2. Fine-Tuning Sliders (Brightness, Contrast, Warmth, Vignette)
            Text(
                text = "LIVE STUDIO ADJUSTMENTS",
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                color = CyberMint
            )

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.White.copy(alpha = 0.07f),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterSliderRow(
                        label = "Brightness",
                        valueText = "${(filterConfig.brightness * 100).toInt()}%",
                        value = filterConfig.brightness,
                        valueRange = -0.35f..0.35f,
                        onValueChange = { onUpdateConfig(filterConfig.copy(brightness = it)) }
                    )
                    FilterSliderRow(
                        label = "Contrast",
                        valueText = "${(filterConfig.contrast * 100).toInt()}%",
                        value = filterConfig.contrast,
                        valueRange = 0.70f..1.45f,
                        onValueChange = { onUpdateConfig(filterConfig.copy(contrast = it)) }
                    )
                    FilterSliderRow(
                        label = "Warmth",
                        valueText = "${(filterConfig.warmth * 100).toInt()}",
                        value = filterConfig.warmth,
                        valueRange = -0.40f..0.40f,
                        onValueChange = { onUpdateConfig(filterConfig.copy(warmth = it)) }
                    )
                    FilterSliderRow(
                        label = "Portrait Vignette",
                        valueText = "${(filterConfig.vignette * 100).toInt()}%",
                        value = filterConfig.vignette,
                        valueRange = 0.0f..0.85f,
                        onValueChange = { onUpdateConfig(filterConfig.copy(vignette = it)) }
                    )
                }
            }

            // 3. Studio Rim Light & Glass HUD Switches
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    onClick = {
                        onUpdateConfig(filterConfig.copy(studioRimLight = !filterConfig.studioRimLight))
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = if (filterConfig.studioRimLight) SignalAmber.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                    border = BorderStroke(
                        1.dp,
                        if (filterConfig.studioRimLight) SignalAmber else Color.White.copy(alpha = 0.20f)
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.LightMode,
                            contentDescription = null,
                            tint = if (filterConfig.studioRimLight) SignalAmber else Color.White.copy(alpha = 0.75f),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Studio Rim Light",
                                fontFamily = SpaceGroteskFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = Color.White
                            )
                            Text(
                                text = if (filterConfig.studioRimLight) "Active Glow" else "Off",
                                fontFamily = SpaceGroteskFontFamily,
                                fontSize = 10.sp,
                                color = Color.White.copy(alpha = 0.7f)
                            )
                        }
                    }
                }

                Surface(
                    onClick = {
                        onUpdateConfig(filterConfig.copy(hudOverlayEnabled = !filterConfig.hudOverlayEnabled))
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = if (filterConfig.hudOverlayEnabled) CyberMint.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                    border = BorderStroke(
                        1.dp,
                        if (filterConfig.hudOverlayEnabled) CyberMint else Color.White.copy(alpha = 0.20f)
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.CenterFocusStrong,
                            contentDescription = null,
                            tint = if (filterConfig.hudOverlayEnabled) CyberMint else Color.White.copy(alpha = 0.75f),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Glass HUD Frame",
                                fontFamily = SpaceGroteskFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = Color.White
                            )
                            Text(
                                text = if (filterConfig.hudOverlayEnabled) "Reticle On" else "Off",
                                fontFamily = SpaceGroteskFontFamily,
                                fontSize = 10.sp,
                                color = Color.White.copy(alpha = 0.7f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterSliderRow(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                fontFamily = SpaceGroteskFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp,
                color = Color.White.copy(alpha = 0.90f)
            )
            Text(
                text = valueText,
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                color = CyberMint
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = CyberMint,
                activeTrackColor = CyberMint,
                inactiveTrackColor = Color.White.copy(alpha = 0.20f)
            ),
            modifier = Modifier.height(26.dp)
        )
    }
}
