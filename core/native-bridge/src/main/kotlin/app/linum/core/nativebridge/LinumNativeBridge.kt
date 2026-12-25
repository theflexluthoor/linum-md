package app.linum.core.nativebridge

import app.linum.core.model.DocumentId
import app.linum.core.model.DocumentStatus
import app.linum.core.model.DocumentSummary
import app.linum.core.model.EditOutcome
import app.linum.core.model.HighlightSpan
import app.linum.core.model.RenderBlock
import app.linum.core.model.SearchMatch
import app.linum.core.model.SearchOptions

/**
 * Thin JNI gateway to `liblinum_jni.so`.
 *
 * All heavy parsing, Rope storage, Undo/Redo, search, and syntax highlighting happen on
 * the Rust side; data crosses the JNI boundary as compact primitive arrays or incremental deltas.
 */
object LinumNativeBridge {
    private const val LIBRARY_NAME: String = "linum_jni"
    private const val SUMMARY_FIELD_COUNT: Int = 4

    @Volatile
    private var loaded: Boolean = false

    private fun ensureLoaded() {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    System.loadLibrary(LIBRARY_NAME)
                    loaded = true
                }
            }
        }
    }

    fun engineVersion(): String {
        ensureLoaded()
        return nativeEngineVersion()
    }

    fun summarizeDocument(markdown: String): DocumentSummary {
        ensureLoaded()
        val raw = nativeSummarizeDocument(markdown)
        require(raw.size >= SUMMARY_FIELD_COUNT) {
            "Unexpected native summary payload length: ${raw.size}"
        }
        return DocumentSummary(
            lineCount = raw[0],
            utf8Bytes = raw[1],
            utf16Units = raw[2],
            blockCount = raw[3]
        )
    }

    fun highlightLine(line: String): List<HighlightSpan> {
        ensureLoaded()
        return FlatSpanDecoder.decode(nativeHighlightLine(line))
    }

    fun parseMarkdownBlocks(markdown: String): List<RenderBlock> {
        ensureLoaded()
        return BinaryRenderBlockDecoder.decode(nativeParseMarkdownBlocks(markdown))
    }

    fun openSession(markdown: String): NativeDocumentSession {
        ensureLoaded()
        val rawId = nativeOpenDocument(markdown)
        require(rawId > 0L) { "Native engine returned invalid document handle: $rawId" }
        return NativeDocumentSession(DocumentId(rawId))
    }

    internal fun closeDocument(docId: DocumentId): Boolean {
        ensureLoaded()
        return nativeCloseDocument(docId.rawValue)
    }

    internal fun documentStatus(docId: DocumentId): DocumentStatus {
        ensureLoaded()
        return FlatPayloadDecoders.decodeDocumentStatus(nativeDocumentStatus(docId.rawValue))
    }

    internal fun readLines(docId: DocumentId, startLine: Int, count: Int): List<String> {
        ensureLoaded()
        return nativeReadLines(docId.rawValue, startLine, count).asList()
    }

    internal fun readFullText(docId: DocumentId): String {
        ensureLoaded()
        return nativeReadFullText(docId.rawValue)
    }

    internal fun applyEditUtf16(
        docId: DocumentId,
        startUtf16: Int,
        endUtf16: Int,
        replacement: String,
        allowCoalesce: Boolean
    ): EditOutcome {
        ensureLoaded()
        val raw = nativeApplyEditUtf16(
            docId.rawValue,
            startUtf16,
            endUtf16,
            replacement,
            allowCoalesce
        )
        return FlatPayloadDecoders.decodeEditOutcome(raw)
    }

    internal fun breakUndoCoalescing(docId: DocumentId) {
        ensureLoaded()
        nativeBreakUndoCoalescing(docId.rawValue)
    }

    internal fun undo(docId: DocumentId): EditOutcome? {
        ensureLoaded()
        return FlatPayloadDecoders.decodeUndoRedoOutcome(nativeUndo(docId.rawValue))
    }

    internal fun redo(docId: DocumentId): EditOutcome? {
        ensureLoaded()
        return FlatPayloadDecoders.decodeUndoRedoOutcome(nativeRedo(docId.rawValue))
    }

    internal fun search(docId: DocumentId, query: String, options: SearchOptions): List<SearchMatch> {
        ensureLoaded()
        val raw = nativeSearch(
            docId.rawValue,
            query,
            options.caseSensitive,
            options.wholeWord,
            options.maxMatches
        )
        return FlatPayloadDecoders.decodeSearchMatches(raw)
    }

    internal fun highlightDocumentLineRaw(docId: DocumentId, lineIndex: Int): IntArray {
        ensureLoaded()
        return nativeHighlightDocumentLine(docId.rawValue, lineIndex)
    }

    internal fun highlightViewportRaw(docId: DocumentId, startLine: Int, count: Int): IntArray {
        ensureLoaded()
        return nativeHighlightViewport(docId.rawValue, startLine, count)
    }

    internal fun parseDocumentBlocksRaw(docId: DocumentId): ByteArray {
        ensureLoaded()
        return nativeParseDocumentBlocks(docId.rawValue)
    }

    internal fun parseDocumentBlocks(docId: DocumentId): List<RenderBlock> =
        BinaryRenderBlockDecoder.decode(parseDocumentBlocksRaw(docId))

    @JvmStatic
    private external fun nativeEngineVersion(): String

    @JvmStatic
    private external fun nativeSummarizeDocument(markdown: String): IntArray

    @JvmStatic
    private external fun nativeHighlightLine(line: String): IntArray

    @JvmStatic
    private external fun nativeOpenDocument(markdown: String): Long

    @JvmStatic
    private external fun nativeCloseDocument(docId: Long): Boolean

    @JvmStatic
    private external fun nativeDocumentStatus(docId: Long): LongArray

    @JvmStatic
    private external fun nativeReadLines(docId: Long, startLine: Int, count: Int): Array<String>

    @JvmStatic
    private external fun nativeReadFullText(docId: Long): String

    @JvmStatic
    private external fun nativeApplyEditUtf16(
        docId: Long,
        startUtf16: Int,
        endUtf16: Int,
        replacement: String,
        allowCoalesce: Boolean
    ): LongArray

    @JvmStatic
    private external fun nativeBreakUndoCoalescing(docId: Long)

    @JvmStatic
    private external fun nativeUndo(docId: Long): LongArray

    @JvmStatic
    private external fun nativeRedo(docId: Long): LongArray

    @JvmStatic
    private external fun nativeSearch(
        docId: Long,
        query: String,
        caseSensitive: Boolean,
        wholeWord: Boolean,
        maxMatches: Int
    ): IntArray

    @JvmStatic
    private external fun nativeHighlightDocumentLine(docId: Long, lineIndex: Int): IntArray

    @JvmStatic
    private external fun nativeHighlightViewport(docId: Long, startLine: Int, count: Int): IntArray

    @JvmStatic
    private external fun nativeParseDocumentBlocks(docId: Long): ByteArray

    @JvmStatic
    private external fun nativeParseMarkdownBlocks(markdown: String): ByteArray
}
