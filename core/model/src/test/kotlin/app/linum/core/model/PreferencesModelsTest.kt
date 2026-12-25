package app.linum.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class PreferencesModelsTest {

    @Test
    fun wireIdsRoundTripAndFallbackSafelyForUnknownIds() {
        for (entry in ThemePreference.entries) {
            assertEquals(entry, ThemePreference.fromWireId(entry.wireId))
        }
        assertEquals(ThemePreference.SYSTEM, ThemePreference.fromWireId(-1))
        assertEquals(ThemePreference.SYSTEM, ThemePreference.fromWireId(99))

        for (entry in ReaderTypeface.entries) {
            assertEquals(entry, ReaderTypeface.fromWireId(entry.wireId))
        }
        assertEquals(ReaderTypeface.SANS, ReaderTypeface.fromWireId(42))

        for (entry in EditorTypeface.entries) {
            assertEquals(entry, EditorTypeface.fromWireId(entry.wireId))
        }
        assertEquals(EditorTypeface.SANS, EditorTypeface.fromWireId(-7))

        for (entry in ColumnWidthPreference.entries) {
            assertEquals(entry, ColumnWidthPreference.fromWireId(entry.wireId))
        }
        assertEquals(ColumnWidthPreference.STANDARD, ColumnWidthPreference.fromWireId(999))
    }

    @Test
    fun appPreferencesCanonicalizesZoomBounds() {
        val raw = AppPreferences(
            theme = ThemePreference.DARK,
            zoom = ZoomState(9.0f),
            readerTypeface = ReaderTypeface.SERIF,
            editorTypeface = EditorTypeface.MONOSPACE,
            columnWidth = ColumnWidthPreference.WIDE
        ).canonicalized()
        assertEquals(ZoomState(ZoomState.MAX_SCALE), raw.zoom)
        assertEquals(ThemePreference.DARK, raw.theme)
        assertEquals(ReaderTypeface.SERIF, raw.readerTypeface)
        assertEquals(EditorTypeface.MONOSPACE, raw.editorTypeface)
        assertEquals(ColumnWidthPreference.WIDE, raw.columnWidth)
    }
}
