package com.pablo.rawcam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Runs Pablo's iPhone Pipeline shader (the exact GLSL he supplied for his web
 * camera app, ported 1:1) over a captured JPEG on the GPU:
 * edge-preserving 3x3 bilateral denoise -> local-luma estimate ->
 * Smart HDR-style local tone mapping -> skin-aware vibrance + warm-neutral
 * color -> clamped micro-contrast sharpening.
 *
 * This is the clean iPhone-style processing that replaces Samsung's AI grade.
 * The DNG keeps the untouched sensor data; this produces the ready-to-post JPEG.
 */
object PipelineProcessor {

    private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
out vec2 vUv;
void main() {
    vUv = vec2(aPosition.x * 0.5 + 0.5, 0.5 - aPosition.y * 0.5);
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
"""

    private const val FRAGMENT_SHADER = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uCameraTex;
uniform vec2 uTexelSize;
uniform float uDenoiseStrength;
uniform float uShadowLift;
uniform float uHighlightRoll;
uniform float uVibrance;
uniform float uSharpness;
uniform float uWarmth;
uniform float uExposure;

float getLuma(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}
vec3 srgbToLinear(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.2));
}
vec3 linearToSrgb(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(1.0 / 2.2));
}

void sampleBilateralAndLocal(vec2 uv, out vec3 denoised, out vec3 localBlur, out vec3 laplacian) {
    vec3 center = srgbToLinear(texture(uCameraTex, uv).rgb);
    float centerLuma = getLuma(center);
    vec3 denoiseAccum = vec3(0.0);
    float weightSum = 0.0;
    vec3 blurAccum = vec3(0.0);
    float blurWeightSum = 0.0;
    float rangeSigma = mix(0.005, 0.045, uDenoiseStrength);
    float invTwoSigmaSq = 1.0 / (2.0 * rangeSigma * rangeSigma);
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            vec2 offset = vec2(float(x), float(y)) * uTexelSize;
            vec3 sampleCol = srgbToLinear(texture(uCameraTex, uv + offset).rgb);
            float sampleLuma = getLuma(sampleCol);
            float distSq = float(x * x + y * y);
            float spatialW = exp(-distSq * 0.5);
            float diff = sampleLuma - centerLuma;
            float rangeW = exp(-(diff * diff) * invTwoSigmaSq);
            float w = spatialW * rangeW;
            denoiseAccum += sampleCol * w;
            weightSum += w;
            blurAccum += sampleCol * spatialW;
            blurWeightSum += spatialW;
        }
    }
    denoised = denoiseAccum / max(weightSum, 0.0001);
    localBlur = blurAccum / max(blurWeightSum, 0.0001);
    laplacian = denoised - localBlur;
}

vec3 applyLocalToneMapping(vec3 color, vec3 localBlur) {
    float luma = max(getLuma(color), 0.0001);
    float localLuma = max(getLuma(localBlur), 0.0001);
    float shadowMask = pow(1.0 - clamp(localLuma, 0.0, 1.0), 2.2);
    float shadowGain = 1.0 + (uShadowLift * shadowMask * 1.35);
    float mappedLuma = luma * shadowGain;
    float whitePoint = mix(2.2, 1.35, uHighlightRoll);
    mappedLuma = (mappedLuma * (1.0 + mappedLuma / (whitePoint * whitePoint))) / (1.0 + mappedLuma);
    return color * (mappedLuma / luma);
}

vec3 applyAppleColorScience(vec3 color) {
    color.r *= (1.0 + uWarmth * 0.65);
    color.g *= (1.0 + uWarmth * 0.15);
    color.b *= (1.0 - uWarmth * 0.55);
    float luma = getLuma(color);
    float maxC = max(color.r, max(color.g, color.b));
    float minC = min(color.r, min(color.g, color.b));
    float sat = (maxC - minC) / max(maxC, 0.0001);
    float skinMask = smoothstep(0.0, 0.25, color.r - color.g) * smoothstep(0.0, 0.25, color.g - color.b);
    float vibranceAmount = uVibrance * (1.0 - sat) * (1.0 - skinMask * 0.65);
    color = mix(vec3(luma), color, 1.0 + vibranceAmount);
    color = clamp(color, 0.0, 1.0);
    color = mix(color, color * color * (3.0 - 2.0 * color), 0.12);
    return color;
}

void main() {
    vec3 denoised;
    vec3 localBlur;
    vec3 highFreqDetail;
    sampleBilateralAndLocal(vUv, denoised, localBlur, highFreqDetail);
    vec3 exposed = denoised * uExposure;
    vec3 exposedLocalBlur = localBlur * uExposure;
    vec3 toneMapped = applyLocalToneMapping(exposed, exposedLocalBlur);
    vec3 graded = applyAppleColorScience(toneMapped);
    vec3 detailBoost = clamp(highFreqDetail * uExposure * uSharpness, vec3(-0.06), vec3(0.06));
    vec3 finalLinear = clamp(graded + detailBoost, 0.0, 1.0);
    fragColor = vec4(linearToSrgb(finalLinear), 1.0);
}
"""

    /**
     * Returns a new bitmap with the pipeline applied, or the source bitmap
     * unchanged if the GPU path is unavailable for any reason (never lose a shot).
     */
    fun process(source: Bitmap, settings: PipelineSettings): Bitmap {
        return try {
            processOnGpu(source, settings) ?: source
        } catch (_: Exception) {
            source
        } catch (_: OutOfMemoryError) {
            source
        }
    }

    private fun processOnGpu(source: Bitmap, s: PipelineSettings): Bitmap? {
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) return null

        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return null
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null

        var context: EGLContext? = null
        var surface: EGLSurface? = null
        try {
            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] == 0
            ) return null
            val config = configs[0] ?: return null

            val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0
            )
            if (context == EGL14.EGL_NO_CONTEXT) return null

            // Tiny pbuffer; the real render target is an FBO at photo resolution.
            val surfaceAttribs = intArrayOf(
                EGL14.EGL_WIDTH, 16,
                EGL14.EGL_HEIGHT, 16,
                EGL14.EGL_NONE
            )
            surface = EGL14.eglCreatePbufferSurface(display, config, surfaceAttribs, 0)
            if (surface == EGL14.EGL_NO_SURFACE) return null
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return null

            return render(source, s, width, height)
        } finally {
            try {
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
            } catch (_: Exception) {
            }
            if (surface != null && surface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, surface)
            }
            if (context != null && context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context)
            }
            EGL14.eglTerminate(display)
        }
    }

    /**
     * Grades at full photo resolution, tiling when the frame is too big for
     * one texture / one readback. A 50MP frame is ~200MB as ARGB and can
     * exceed GL_MAX_TEXTURE_SIZE on some GPUs; tiles cap texture, FBO and
     * readback memory at ~12MP each while the output stays full-res.
     * Tiles carry a 2px overlap so the shader's 3x3 neighborhood is exact
     * at seams; only the non-overlap center is composited.
     */
    private fun render(source: Bitmap, s: PipelineSettings, width: Int, height: Int): Bitmap? {
        val program = buildProgram() ?: return null
        try {
            val maxTex = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            val texLimit = if (maxTex[0] > 0) maxTex[0] else 4096

            // Tile size: within texture limits, ~12MP max per tile.
            var tileW = minOf(width, texLimit, 8192)
            var tileH = minOf(height, texLimit)
            val maxTilePixels = 12_000_000L
            while (tileW.toLong() * tileH > maxTilePixels && tileH > 256) {
                tileH /= 2
            }
            while (tileW.toLong() * tileH > maxTilePixels && tileW > 256) {
                tileW /= 2
            }

            val out = try {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                return null
            }
            val canvas = Canvas(out)
            val overlap = 2
            var y = 0
            while (y < height) {
                val h = minOf(tileH, height - y)
                var x = 0
                while (x < width) {
                    val w = minOf(tileW, width - x)
                    val srcLeft = maxOf(0, x - overlap)
                    val srcTop = maxOf(0, y - overlap)
                    val srcRight = minOf(width, x + w + overlap)
                    val srcBottom = minOf(height, y + h + overlap)
                    val tile = renderTile(
                        source, program, s,
                        srcLeft, srcTop, srcRight - srcLeft, srcBottom - srcTop
                    ) ?: run {
                        out.recycle()
                        return null
                    }
                    // Composite only this tile's non-overlap center.
                    val srcRect = Rect(
                        x - srcLeft, y - srcTop,
                        x - srcLeft + w, y - srcTop + h
                    )
                    val dstRect = Rect(x, y, x + w, y + h)
                    canvas.drawBitmap(tile, srcRect, dstRect, null)
                    tile.recycle()
                    x += w
                }
                y += h
            }
            return out
        } finally {
            GLES30.glDeleteProgram(program)
        }
    }

    /** Renders one (possibly overlapped) region of [source] through the shader. */
    private fun renderTile(
        source: Bitmap,
        program: Int,
        s: PipelineSettings,
        left: Int,
        top: Int,
        width: Int,
        height: Int
    ): Bitmap? {
        val region = try {
            Bitmap.createBitmap(source, left, top, width, height)
        } catch (_: OutOfMemoryError) {
            return null
        }

        val textures = IntArray(2)
        GLES30.glGenTextures(2, textures, 0)
        val inputTex = textures[0]
        val outputTex = textures[1]
        val framebuffers = IntArray(1)
        GLES30.glGenFramebuffers(1, framebuffers, 0)
        val fbo = framebuffers[0]

        try {
            // Input texture from the tile bitmap.
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTex)
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE
            )
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, region, 0)
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return null

            // Output texture + FBO at tile resolution.
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outputTex)
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR
            )
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, width, height, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return null
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, outputTex, 0
            )
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) !=
                GLES30.GL_FRAMEBUFFER_COMPLETE
            ) return null

            GLES30.glViewport(0, 0, width, height)
            GLES30.glUseProgram(program)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCameraTex"), 0)
            // Texel size in tile-texture UV space = one real pixel step.
            GLES30.glUniform2f(
                GLES30.glGetUniformLocation(program, "uTexelSize"),
                1f / width, 1f / height
            )
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(program, "uDenoiseStrength"), s.denoise
            )
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(program, "uShadowLift"), s.shadowLift
            )
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(program, "uHighlightRoll"), s.highlightRoll
            )
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(program, "uVibrance"), s.vibrance
            )
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(program, "uSharpness"), s.sharpness
            )
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(program, "uWarmth"), s.warmth
            )
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(program, "uExposure"), 1.0f
            )

            val quad = floatArrayOf(
                -1f, -1f,
                1f, -1f,
                -1f, 1f,
                1f, 1f
            )
            val vertexBuffer: FloatBuffer = ByteBuffer
                .allocateDirect(quad.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .put(quad)
            vertexBuffer.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, vertexBuffer)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(0)
            GLES30.glFinish()

            // Read back, flipping GL's bottom-first rows in place (one
            // buffer, not two — matters at 50MP).
            val pixels = ByteBuffer.allocateDirect(width * height * 4)
                .order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(
                0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels
            )
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return null
            val rowBytes = width * 4
            val topRow = ByteArray(rowBytes)
            val bottomRow = ByteArray(rowBytes)
            for (row in 0 until height / 2) {
                val topOffset = row * rowBytes
                val bottomOffset = (height - 1 - row) * rowBytes
                pixels.position(topOffset)
                pixels.get(topRow)
                pixels.position(bottomOffset)
                pixels.get(bottomRow)
                pixels.position(topOffset)
                pixels.put(bottomRow)
                pixels.position(bottomOffset)
                pixels.put(topRow)
            }
            pixels.position(0)

            val out = try {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                return null
            }
            out.copyPixelsFromBuffer(pixels)
            return out
        } finally {
            // createBitmap may return the source itself for a full-frame
            // tile; never recycle the caller's bitmap.
            if (region !== source) region.recycle()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, framebuffers, 0)
            GLES30.glDeleteTextures(2, textures, 0)
        }
    }

    private fun buildProgram(): Int? {
        val vertex = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER) ?: return null
        val fragment = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (fragment == null) {
            GLES30.glDeleteShader(vertex)
            return null
        }
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vertex)
        GLES30.glAttachShader(program, fragment)
        GLES30.glLinkProgram(program)
        GLES30.glDeleteShader(vertex)
        GLES30.glDeleteShader(fragment)
        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            GLES30.glDeleteProgram(program)
            return null
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int? {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES30.glDeleteShader(shader)
            return null
        }
        return shader
    }
}
