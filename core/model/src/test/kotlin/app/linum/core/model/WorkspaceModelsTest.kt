package app.linum.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceModelsTest {

    @Test
    fun normalizesAndValidatesMarkdownFileNamesAcrossEdgeCases() {
        assertEquals("Meeting notes.md", MarkdownFileNames.normalizeOrNull("  Meeting notes  "))
        assertEquals("Заметки 🌿.md", MarkdownFileNames.normalizeOrNull("Заметки 🌿"))
        assertEquals("README.markdown", MarkdownFileNames.normalizeOrNull("README.markdown"))
        assertEquals("subpath.md", MarkdownFileNames.normalizeOrNull("../sub/path"))
        assertEquals("safe.md", MarkdownFileNames.normalizeOrNull("sa:fe*?\"<>|"))
        assertEquals("note.md", MarkdownFileNames.normalizeOrNull("note..."))
        assertEquals("note.md", MarkdownFileNames.normalizeOrNull("note. "))

        assertNull(MarkdownFileNames.normalizeOrNull("   "))
        assertNull(MarkdownFileNames.normalizeOrNull("..."))
        assertNull(MarkdownFileNames.normalizeOrNull("///"))
        assertNull(MarkdownFileNames.normalizeOrNull(".md"))
        assertNull(MarkdownFileNames.normalizeOrNull(".markdown"))

        // Long `.markdown` filename stays <= 120 chars while preserving `.markdown` extension.
        val longMarkdown = "a".repeat(130) + ".markdown"
        val normalizedLong = MarkdownFileNames.normalizeOrNull(longMarkdown)!!
        assertTrue(normalizedLong.length <= 120)
        assertTrue(normalizedLong.endsWith(".markdown"))

        // Emoji surrogate pair at truncation boundary is never split into a lone high surrogate.
        val emojiBoundary = "a".repeat(116) + "🌿" + "tail"
        val normalizedEmoji = MarkdownFileNames.normalizeOrNull(emojiBoundary)!!
        assertTrue(normalizedEmoji.length <= 120)
        assertFalse(normalizedEmoji.any { it.isHighSurrogate() || it.isLowSurrogate() })

        assertTrue(MarkdownFileNames.isMarkdownFileName("doc.md"))
        assertTrue(MarkdownFileNames.isMarkdownFileName("DOC.MARKDOWN"))
        assertFalse(MarkdownFileNames.isMarkdownFileName(".md"))
        assertFalse(MarkdownFileNames.isMarkdownFileName("photo.png"))
    }

    @Test
    fun enforcesDomainInvariantsOnWorkspaceModels() {
        val valid = RecoverySnapshot(
            key = "doc_a1b2c3",
            targetUriString = "content://example/doc",
            displayName = "note.md",
            content = "# Note",
            updatedAtEpochMillis = 123L
        )
        assertEquals("doc_a1b2c3", valid.key)

        assertThrows(IllegalArgumentException::class.java) {
            RecoverySnapshot("../escape", null, "note.md", "", 1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RecoverySnapshot("ok_key", "   ", "note.md", "", 1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RecentDocument("  ", "a.md", 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PinnedFolder("content://t", "  ", 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FolderItem("content://f", "id", "a.md", false, sizeBytes = 0L, lastModifiedEpochMillis = -1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LoadedDocument(" ", "a.md", "")
        }
    }
}
