package app.linum.core.model

import kotlin.math.roundToInt

/**
 * Opaque handle referencing a document stored inside the Rust `linum-core` engine.
 */
@JvmInline
value class DocumentId(val rawValue: Long)

/**
 * Lightweight summary produced by the Rust core in a single flat JNI call.
 */
data class DocumentSummary(val lineCount: Int, val utf8Bytes: Int, val utf16Units: Int, val blockCount: Int)

/**
 * Source-level reading/editing position preserved across Read <-> Edit switches
 * and pinch-to-zoom typography reflows.
 */
data class ScrollAnchor(val lineIndex: Int, val lineProgressFraction: Float = 0f) {
    init {
        require(lineIndex >= 0) { "lineIndex must be non-negative" }
        require(lineProgressFraction in 0f..1f) { "lineProgressFraction must be in [0, 1]" }
    }
}

/**
 * Clamped typography zoom state controlled by two-finger pinch gestures.
 */
data class ZoomState(val scale: Float = DEFAULT_SCALE) {
    val clampedScale: Float =
        if (scale.isFinite()) scale.coerceIn(MIN_SCALE, MAX_SCALE) else DEFAULT_SCALE

    fun withMultiplier(factor: Float): ZoomState =
        if (factor.isFinite() && factor > 0f) ZoomState(clampedScale * factor) else this

    fun toPercent(): Int = (clampedScale * 100f).roundToInt()

    companion object {
        const val MIN_SCALE: Float = 0.70f
        const val DEFAULT_SCALE: Float = 1.00f
        const val MAX_SCALE: Float = 2.20f
    }
}
