package app.linum.feature.settings

import app.linum.core.model.ZoomState

/**
 * Minimalist preferences contract aligned with Linum MD's calm design.
 */
enum class ThemePreference {
    SYSTEM,
    LIGHT_SAGE_LINEN,
    DARK_DEEP_PINE
}

data class SettingsUiState(
    val theme: ThemePreference = ThemePreference.SYSTEM,
    val defaultZoom: ZoomState = ZoomState()
)
