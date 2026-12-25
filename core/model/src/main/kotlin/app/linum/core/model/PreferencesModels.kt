package app.linum.core.model

/**
 * Application chrome and document canvas theme mode.
 *
 * Notice that the Document Canvas always stays strict pure paper (`#FFFFFF`/`#000000`) in Light
 * mode and strict AMOLED black (`#000000`/`#FFFFFF`) in Dark mode for PDF fidelity.
 */
enum class ThemePreference(val wireId: Int) {
    SYSTEM(0),
    LIGHT(1),
    DARK(2)
    ;

    companion object {
        fun fromWireId(id: Int): ThemePreference = entries.firstOrNull { it.wireId == id } ?: SYSTEM
    }
}

/**
 * Proportional or monospace font family used for Reading mode prose and headings.
 * Inline code and fenced code blocks always remain monospace.
 */
enum class ReaderTypeface(val wireId: Int) {
    SANS(0),
    SERIF(1),
    MONOSPACE(2)
    ;

    companion object {
        fun fromWireId(id: Int): ReaderTypeface = entries.firstOrNull { it.wireId == id } ?: SANS
    }
}

/**
 * Font family used inside the viewport Markdown editor.
 */
enum class EditorTypeface(val wireId: Int) {
    SANS(0),
    MONOSPACE(1)
    ;

    companion object {
        fun fromWireId(id: Int): EditorTypeface = entries.firstOrNull { it.wireId == id } ?: SANS
    }
}

/**
 * Maximum centered editorial line width shared across Reading and Editing surfaces on wide screens.
 */
enum class ColumnWidthPreference(val wireId: Int, val maxMeasureDp: Float) {
    COMPACT(0, 560f),
    STANDARD(1, 680f),
    WIDE(2, 860f),
    FULL(3, 10_000f)
    ;

    companion object {
        fun fromWireId(id: Int): ColumnWidthPreference = entries.firstOrNull { it.wireId == id } ?: STANDARD
    }
}

/**
 * Complete persisted user preferences snapshot for Linum MD.
 */
data class AppPreferences(
    val theme: ThemePreference = ThemePreference.SYSTEM,
    val zoom: ZoomState = ZoomState(),
    val readerTypeface: ReaderTypeface = ReaderTypeface.SANS,
    val editorTypeface: EditorTypeface = EditorTypeface.SANS,
    val columnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD
) {
    fun canonicalized(): AppPreferences = copy(zoom = ZoomState(zoom.clampedScale))
}
