package app.linum.feature.settings

import app.linum.core.model.AppPreferences
import app.linum.core.model.ZoomState
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Load/availability state of the native Rust engine version displayed in Privacy & About.
 */
enum class NativeEngineVersionStatus {
    LOADING,
    AVAILABLE,
    UNAVAILABLE
}

/**
 * Immutable UI state rendered by [SettingsHostView].
 */
data class SettingsUiState(
    val preferences: AppPreferences = AppPreferences(),
    val preferencesLoaded: Boolean = true,
    val appVersionName: String = "",
    val rustEngineVersion: String = "",
    val rustEngineStatus: NativeEngineVersionStatus = NativeEngineVersionStatus.LOADING
)

/**
 * Pure, JVM-testable discrete 5% zoom stepper backing the Settings screen's `-` / `+` / `100%`
 * controls within `[ZoomState.MIN_SCALE, ZoomState.MAX_SCALE]`.
 */
object SettingsZoomStepper {
    const val STEP_PERCENT: Int = 5
    private val MIN_PERCENT: Int = ZoomState(ZoomState.MIN_SCALE).toPercent()
    private val MAX_PERCENT: Int = ZoomState(ZoomState.MAX_SCALE).toPercent()
    private val DEFAULT_PERCENT: Int = ZoomState(ZoomState.DEFAULT_SCALE).toPercent()

    fun stepUp(current: ZoomState): ZoomState {
        val currentPct = current.toPercent()
        val nextMultiple = ((floor(currentPct.toDouble() / STEP_PERCENT.toDouble()).toInt()) + 1) * STEP_PERCENT
        val targetPct = nextMultiple.coerceIn(MIN_PERCENT, MAX_PERCENT)
        return ZoomState(targetPct / 100f)
    }

    fun stepDown(current: ZoomState): ZoomState {
        val currentPct = current.toPercent()
        val prevMultiple = ((ceil(currentPct.toDouble() / STEP_PERCENT.toDouble()).toInt()) - 1) * STEP_PERCENT
        val targetPct = prevMultiple.coerceIn(MIN_PERCENT, MAX_PERCENT)
        return ZoomState(targetPct / 100f)
    }

    fun canStepUp(current: ZoomState): Boolean = current.toPercent() < MAX_PERCENT

    fun canStepDown(current: ZoomState): Boolean = current.toPercent() > MIN_PERCENT

    fun isDefault(current: ZoomState): Boolean = current.toPercent() == DEFAULT_PERCENT
}
