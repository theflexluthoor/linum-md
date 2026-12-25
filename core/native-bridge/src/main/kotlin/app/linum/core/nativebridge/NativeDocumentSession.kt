package app.linum.core.nativebridge

import app.linum.core.model.DocumentId
import app.linum.core.model.DocumentSession
import app.linum.core.model.DocumentStatus
import app.linum.core.model.EditOutcome
import app.linum.core.model.HighlightSpan
import app.linum.core.model.RenderBlock
import app.linum.core.model.SearchMatch
import app.linum.core.model.SearchOptions
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Thread-safe, lifecycle-guarded wrapper around a native Rust `DocumentId` handle.
 *
 * Operations acquire a shared read lock while [close] acquires an exclusive write lock,
 * eliminating TOCTOU races between in-flight background queries and session teardown.
 * Calling [close] is idempotent; subsequent calls fail fast with [IllegalStateException].
 */
class NativeDocumentSession internal constructor(override val id: DocumentId) : DocumentSession {

    private val lifecycleLock = ReentrantReadWriteLock()
    private var closed: Boolean = false

    private inline fun <T> withOpenHandle(block: () -> T): T = lifecycleLock.read {
        check(!closed) { "Document session ${id.rawValue} is already closed" }
        block()
    }

    override fun status(): DocumentStatus = withOpenHandle {
        LinumNativeBridge.documentStatus(id)
    }

    override fun readLines(startLine: Int, count: Int): List<String> = withOpenHandle {
        LinumNativeBridge.readLines(id, startLine, count)
    }

    override fun readFullText(): String = withOpenHandle {
        LinumNativeBridge.readFullText(id)
    }

    override fun editUtf16(startUtf16: Int, endUtf16: Int, replacement: String, allowCoalesce: Boolean): EditOutcome =
        withOpenHandle {
            LinumNativeBridge.applyEditUtf16(
                docId = id,
                startUtf16 = startUtf16,
                endUtf16 = endUtf16,
                replacement = replacement,
                allowCoalesce = allowCoalesce
            )
        }

    override fun breakUndoCoalescing() = withOpenHandle {
        LinumNativeBridge.breakUndoCoalescing(id)
    }

    override fun undo(): EditOutcome? = withOpenHandle {
        LinumNativeBridge.undo(id)
    }

    override fun redo(): EditOutcome? = withOpenHandle {
        LinumNativeBridge.redo(id)
    }

    override fun search(query: String, options: SearchOptions): List<SearchMatch> = withOpenHandle {
        LinumNativeBridge.search(id, query, options)
    }

    override fun parseRenderBlocks(): List<RenderBlock> {
        // Release lifecycleLock.read immediately after JNI snapshot so JVM decoding
        // never blocks concurrent session close().
        val raw = withOpenHandle { LinumNativeBridge.parseDocumentBlocksRaw(id) }
        return BinaryRenderBlockDecoder.decode(raw)
    }

    override fun highlightLine(lineIndex: Int): List<HighlightSpan> {
        val raw = withOpenHandle { LinumNativeBridge.highlightDocumentLineRaw(id, lineIndex) }
        return FlatSpanDecoder.decode(raw)
    }

    override fun highlightViewport(startLine: Int, count: Int): List<List<HighlightSpan>> {
        val raw = withOpenHandle { LinumNativeBridge.highlightViewportRaw(id, startLine, count) }
        return FlatSpanDecoder.decodeViewport(raw)
    }

    override fun close() {
        lifecycleLock.write {
            if (!closed) {
                closed = true
                LinumNativeBridge.closeDocument(id)
            }
        }
    }
}
