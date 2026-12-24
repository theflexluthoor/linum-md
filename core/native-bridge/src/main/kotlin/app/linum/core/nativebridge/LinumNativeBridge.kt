package app.linum.core.nativebridge

import app.linum.core.model.DocumentSummary

/**
 * Thin JNI gateway to `liblinum_jni.so`.
 *
 * All heavy parsing, Rope storage, and syntax highlighting happen on Rust side;
 * data crosses the JNI boundary as compact primitive arrays or incremental deltas.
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

    @JvmStatic
    private external fun nativeEngineVersion(): String

    @JvmStatic
    private external fun nativeSummarizeDocument(markdown: String): IntArray

    @JvmStatic
    private external fun nativeHighlightLine(line: String): IntArray
}
