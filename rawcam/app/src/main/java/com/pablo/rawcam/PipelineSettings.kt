package com.pablo.rawcam

import android.content.Context
import android.content.SharedPreferences

/**
 * Pablo's iPhone Pipeline tuning. Defaults and ranges match the shader he
 * supplied for his web camera app (denoise / shadow lift / highlight roll /
 * vibrance / sharpness / warmth).
 */
data class PipelineSettings(
    var denoise: Float = 0.50f,
    var shadowLift: Float = 0.35f,
    var highlightRoll: Float = 0.40f,
    var vibrance: Float = 0.17f,
    var sharpness: Float = 0.28f,
    var warmth: Float = 0.055f
) {
    fun save(context: Context) {
        prefs(context).edit()
            .putFloat(KEY_DENOISE, denoise)
            .putFloat(KEY_SHADOW, shadowLift)
            .putFloat(KEY_HIGHLIGHT, highlightRoll)
            .putFloat(KEY_VIBRANCE, vibrance)
            .putFloat(KEY_SHARPNESS, sharpness)
            .putFloat(KEY_WARMTH, warmth)
            .apply()
    }

    companion object {
        private const val PREFS = "rawcam_pipeline"
        private const val KEY_DENOISE = "denoise"
        private const val KEY_SHADOW = "shadowLift"
        private const val KEY_HIGHLIGHT = "highlightRoll"
        private const val KEY_VIBRANCE = "vibrance"
        private const val KEY_SHARPNESS = "sharpness"
        private const val KEY_WARMTH = "warmth"

        private fun prefs(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun load(context: Context): PipelineSettings {
            val p = prefs(context)
            val d = PipelineSettings()
            return PipelineSettings(
                denoise = p.getFloat(KEY_DENOISE, d.denoise).coerceIn(0.35f, 0.65f),
                shadowLift = p.getFloat(KEY_SHADOW, d.shadowLift).coerceIn(0.25f, 0.45f),
                highlightRoll = p.getFloat(KEY_HIGHLIGHT, d.highlightRoll).coerceIn(0.30f, 0.50f),
                vibrance = p.getFloat(KEY_VIBRANCE, d.vibrance).coerceIn(0.12f, 0.22f),
                sharpness = p.getFloat(KEY_SHARPNESS, d.sharpness).coerceIn(0.20f, 0.35f),
                warmth = p.getFloat(KEY_WARMTH, d.warmth).coerceIn(0.03f, 0.08f)
            )
        }
    }
}
