package app.linum.android

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.linum.android.databinding.ActivityMainBinding
import app.linum.core.designsystem.LinumTokens
import app.linum.core.model.DocumentMode
import app.linum.core.model.EditOutcome
import app.linum.core.model.FolderItem
import app.linum.core.model.LoadedDocument
import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument
import app.linum.core.model.RecoverySnapshot
import app.linum.core.model.RenderBlock
import app.linum.core.model.ScrollAnchor
import app.linum.core.model.SearchMatch
import app.linum.core.model.SearchOptions
import app.linum.core.model.ZoomState
import app.linum.core.nativebridge.LinumNativeBridge
import app.linum.core.nativebridge.NativeDocumentSession
import app.linum.core.storage.ReaderPreferencesStore
import app.linum.core.storage.RecoveryJournal
import app.linum.core.storage.SafDocumentStorage
import app.linum.feature.editor.EditorCallbacks
import app.linum.feature.editor.EditorFormatBarCallbacks
import app.linum.feature.editor.EditorFormatBarView
import app.linum.feature.editor.EditorHostView
import app.linum.feature.editor.MarkdownFormatAction
import app.linum.feature.reader.MarkdownTaskToggle
import app.linum.feature.reader.ReaderCallbacks
import app.linum.feature.reader.ReaderHostView
import app.linum.feature.reader.ReaderSearchBarCallbacks
import app.linum.feature.reader.ReaderSearchBarView
import app.linum.feature.reader.ReaderSearchHighlight
import app.linum.feature.reader.ReaderSearchNavigator
import app.linum.feature.reader.ReaderTocSheet
import app.linum.feature.workspace.FolderBreadcrumb
import app.linum.feature.workspace.WorkspaceCallbacks
import app.linum.feature.workspace.WorkspaceController
import app.linum.feature.workspace.WorkspaceHostView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Root shell activity hosting the Linum MD workspace (folder browser, folder history,
 * recent documents, crash recovery) and the Reading / Editing document surface.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var storage: SafDocumentStorage
    private lateinit var readerPrefs: ReaderPreferencesStore
    private lateinit var workspaceController: WorkspaceController
    private lateinit var workspaceView: WorkspaceHostView
    private lateinit var readerView: ReaderHostView
    private lateinit var editorView: EditorHostView
    private lateinit var editorFormatBar: EditorFormatBarView
    private lateinit var surfaceCrossFade: SurfaceCrossFadeController
    private lateinit var readerSearchBar: ReaderSearchBarView
    private lateinit var backCallback: OnBackPressedCallback

    private var activeDocument: ActiveDocumentState? = null
    private var currentMode: DocumentMode = DocumentMode.READ
    private var currentZoom: ZoomState = ZoomState()
    private var zoomLoaded: Boolean = false
    private var userAdjustedZoomInSession: Boolean = false
    private var isImeVisible: Boolean = false
    private var zoomLoadJob: Job? = null
    private var recoveryDebounceJob: Job? = null
    private var statusUpdateJob: Job? = null
    private var readerRenderJob: Job? = null
    private var searchJob: Job? = null
    private var openDocumentJob: Job? = null
    private var saveJob: Job? = null
    private var activeDialog: AlertDialog? = null
    private var activeTocSheet: BottomSheetDialog? = null

    private var searchMatches: List<SearchMatch> = emptyList()
    private var activeSearchMatchIndex: Int = -1
    private var activeSearchQuery: String = ""
    private var activeSearchCaseSensitive: Boolean = false
    private var pendingRestoreSearchOpen: Boolean = false
    private var pendingRestoreSearchQuery: String = ""
    private var pendingRestoreSearchCaseSensitive: Boolean = false
    private var pendingRestoreSearchActiveIndex: Int = -1
    private var pendingRestoreEditorSelStart: Int = -1
    private var pendingRestoreEditorSelEnd: Int = -1

    // Persisted in savedInstanceState so process death during system CreateDocument never writes 0 bytes.
    private var pendingCreateRecoveryKey: String? = null
    private var pendingSaveAsAfterAction: Boolean = false

    private data class ActiveDocumentState(
        val uriString: String?,
        val displayName: String,
        val isReadOnly: Boolean,
        val recoveryKey: String,
        val session: NativeDocumentSession?,
        var content: String,
        var cleanContentSnapshot: String?,
        var isDirty: Boolean,
        var editRevision: Long = 0L,
        var lastRenderedReaderRevision: Long = -1L,
        var lastRenderedReaderFooter: String = "",
        var lastAnchor: ScrollAnchor = ScrollAnchor(lineIndex = 0),
        var editorBound: Boolean = false,
        var canUndo: Boolean = false,
        var canRedo: Boolean = false
    )

    private val openFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            storage.takePersistablePermission(uri, requestWrite = true)
            openDocumentByUri(
                uri = uri,
                parentFolderName = null,
                initialMode = DocumentMode.READ,
                recordInRecents = true
            )
        }
    }

    private val openFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            storage.takePersistablePermission(uri, requestWrite = true)
            lifecycleScope.launch {
                val displayName = storage.resolveTreeDisplayNameAsync(uri)
                workspaceController.openFolder(uri.toString(), displayName, pinByDefault = false)
            }
        }
    }

    private val createDocumentLauncher =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument(SafDocumentStorage.MARKDOWN_MIME_TYPE)
        ) { uri ->
            val pendingKey = pendingCreateRecoveryKey
            val returnToWorkspaceAfterSave = pendingSaveAsAfterAction
            pendingCreateRecoveryKey = null
            pendingSaveAsAfterAction = false

            if (uri == null) {
                if (pendingKey != null && pendingKey != activeDocument?.recoveryKey) {
                    lifecycleScope.launch { storage.clearRecoverySnapshot(pendingKey) }
                }
                return@registerForActivityResult
            }

            storage.takePersistablePermission(uri, requestWrite = true)
            val uriString = uri.toString()
            lifecycleScope.launch {
                val displayName = storage.resolveDocumentDisplayNameAsync(uri)
                val recoveredPending = pendingKey?.let { storage.findRecoverySnapshot(it) }
                val textToWrite = recoveredPending?.content ?: activeDocument?.content ?: run {
                    showSnackbar(getString(R.string.doc_save_failed, getString(R.string.doc_error_io)))
                    return@launch
                }

                val writeResult = storage.writeAtomicUtf8(uriString, textToWrite)
                writeResult.fold(
                    onSuccess = {
                        if (pendingKey != null) storage.clearRecoverySnapshot(pendingKey)
                        val oldKey = activeDocument?.recoveryKey
                        if (oldKey != null && oldKey != pendingKey) {
                            storage.clearRecoverySnapshot(oldKey)
                        }
                        storage.recordRecentDocument(uriString, displayName)
                        workspaceController.refresh()
                        showSnackbar(getString(R.string.doc_saved_toast, displayName))
                        if (returnToWorkspaceAfterSave) {
                            closeActiveDocumentToWorkspace()
                        } else {
                            openLoadedDocument(
                                loaded = LoadedDocument(uriString, displayName, textToWrite, isReadOnly = false),
                                initialMode = DocumentMode.EDIT,
                                dirty = false
                            )
                        }
                    },
                    onFailure = { err ->
                        showSnackbar(getString(R.string.doc_save_failed, localizeError(err)))
                    }
                )
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        storage = SafDocumentStorage(applicationContext)
        readerPrefs = (application as? LinumApplication)?.readerPreferencesStore
            ?: ReaderPreferencesStore(applicationContext)
        workspaceController = WorkspaceController(storage)

        currentMode = savedInstanceState
            ?.getString(KEY_DOCUMENT_MODE)
            ?.let { name -> DocumentMode.entries.firstOrNull { it.name == name } }
            ?: DocumentMode.READ
        currentZoom = savedInstanceState
            ?.getFloat(KEY_READER_ZOOM_SCALE, ZoomState.DEFAULT_SCALE)
            ?.let(::ZoomState)
            ?: ZoomState()
        zoomLoaded = savedInstanceState?.getBoolean(KEY_READER_ZOOM_LOADED, false) ?: false
        pendingRestoreSearchOpen = savedInstanceState?.getBoolean(KEY_SEARCH_OPEN, false) ?: false
        pendingRestoreSearchQuery = savedInstanceState?.getString(KEY_SEARCH_QUERY).orEmpty()
        pendingRestoreSearchCaseSensitive = savedInstanceState?.getBoolean(KEY_SEARCH_CASE_SENSITIVE, false) ?: false
        pendingRestoreSearchActiveIndex = savedInstanceState?.getInt(KEY_SEARCH_ACTIVE_INDEX, -1) ?: -1
        pendingRestoreEditorSelStart = savedInstanceState?.getInt(KEY_EDITOR_SEL_START, -1) ?: -1
        pendingRestoreEditorSelEnd = savedInstanceState?.getInt(KEY_EDITOR_SEL_END, -1) ?: -1
        pendingCreateRecoveryKey = savedInstanceState?.getString(KEY_PENDING_CREATE_KEY)
        pendingSaveAsAfterAction = savedInstanceState?.getBoolean(KEY_PENDING_SAVE_AS_AFTER, false) ?: false

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWorkspaceView()
        setupReaderView()
        setupEditorView()
        surfaceCrossFade = SurfaceCrossFadeController(
            readerSurface = binding.readerContainer,
            editorSurface = binding.editorContainer
        )
        readerView.setZoom(currentZoom, showBadge = false)
        editorView.setZoom(currentZoom, showBadge = false)
        setupDocumentChrome()
        applyEdgeToEdgeInsets()
        setupBackNavigation()
        observeWorkspaceState()

        if (!zoomLoaded) {
            zoomLoadJob = lifecycleScope.launch {
                val persistedZoom = readerPrefs.loadZoom()
                zoomLoaded = true
                if (!userAdjustedZoomInSession &&
                    !readerView.isPinchActive &&
                    !editorView.isPinchActive &&
                    persistedZoom != currentZoom
                ) {
                    currentZoom = persistedZoom
                    readerView.setZoom(persistedZoom, showBadge = false)
                    editorView.setZoom(persistedZoom, showBadge = false)
                }
            }
        }

        val restoredFolderUri = savedInstanceState?.getString(KEY_ACTIVE_FOLDER_URI)
        val restoredFolderName = savedInstanceState?.getString(KEY_ACTIVE_FOLDER_NAME)
        val restoredCrumbIds = savedInstanceState?.getStringArrayList(KEY_ACTIVE_FOLDER_CRUMB_IDS)
        val restoredCrumbNames = savedInstanceState?.getStringArrayList(KEY_ACTIVE_FOLDER_CRUMB_NAMES)

        lifecycleScope.launch {
            workspaceController.refresh()
            if (restoredFolderUri != null && restoredFolderName != null) {
                val crumbs = buildRestoredBreadcrumbs(restoredCrumbIds, restoredCrumbNames)
                workspaceController.restoreActiveFolder(restoredFolderUri, restoredFolderName, crumbs)
            }
        }

        if (savedInstanceState == null) {
            val incomingUri = extractViewUri(intent)
            if (incomingUri != null) {
                val persisted = storage.takePersistablePermission(incomingUri, requestWrite = true)
                openDocumentByUri(
                    uri = incomingUri,
                    parentFolderName = null,
                    initialMode = DocumentMode.READ,
                    recordInRecents = persisted
                )
            } else {
                renderScreenVisibility()
            }
        } else {
            restoreDocumentFromSavedState(savedInstanceState)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val incomingUri = extractViewUri(intent) ?: return
        flushDirtyDocumentToRecoveryAsync()
        val persisted = storage.takePersistablePermission(incomingUri, requestWrite = true)
        openDocumentByUri(
            uri = incomingUri,
            parentFolderName = null,
            initialMode = DocumentMode.READ,
            recordInRecents = persisted
        )
    }

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent?): Boolean {
        val doc = activeDocument
        if (doc != null &&
            currentMode == DocumentMode.EDIT &&
            !doc.isReadOnly &&
            doc.editorBound &&
            event != null
        ) {
            when (keyCode) {
                KeyEvent.KEYCODE_Z -> {
                    if (event.hasModifiers(KeyEvent.META_CTRL_ON)) {
                        performEditorUndo()
                        return true
                    }
                    if (event.hasModifiers(KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)) {
                        performEditorRedo()
                        return true
                    }
                }

                KeyEvent.KEYCODE_Y -> {
                    if (event.hasModifiers(KeyEvent.META_CTRL_ON)) {
                        performEditorRedo()
                        return true
                    }
                }

                KeyEvent.KEYCODE_B -> {
                    if (event.hasModifiers(KeyEvent.META_CTRL_ON)) {
                        editorView.applyQuickFormat(MarkdownFormatAction.BOLD)
                        return true
                    }
                }

                KeyEvent.KEYCODE_I -> {
                    if (event.hasModifiers(KeyEvent.META_CTRL_ON)) {
                        editorView.applyQuickFormat(MarkdownFormatAction.ITALIC)
                        return true
                    }
                }

                KeyEvent.KEYCODE_K -> {
                    if (event.hasModifiers(KeyEvent.META_CTRL_ON)) {
                        editorView.applyQuickFormat(MarkdownFormatAction.LINK)
                        return true
                    }
                }
            }
        }
        return super.onKeyShortcut(keyCode, event)
    }

    override fun onStop() {
        activeDocument?.session?.let { runCatching { it.breakUndoCoalescing() } }
        flushActiveAnchorAsync()
        flushDirtyDocumentToRecoveryAsync()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DOCUMENT_MODE, currentMode.name)
        outState.putFloat(KEY_READER_ZOOM_SCALE, currentZoom.clampedScale)
        outState.putBoolean(KEY_READER_ZOOM_LOADED, zoomLoaded)
        outState.putBoolean(KEY_SEARCH_OPEN, readerSearchBar.isOpen)
        outState.putString(KEY_SEARCH_QUERY, readerSearchBar.currentQuery)
        outState.putBoolean(KEY_SEARCH_CASE_SENSITIVE, readerSearchBar.isCaseSensitive)
        outState.putInt(KEY_SEARCH_ACTIVE_INDEX, activeSearchMatchIndex)
        pendingCreateRecoveryKey?.let { outState.putString(KEY_PENDING_CREATE_KEY, it) }
        outState.putBoolean(KEY_PENDING_SAVE_AS_AFTER, pendingSaveAsAfterAction)

        activeDocument?.let { doc ->
            captureCurrentDocumentAnchor()?.let { doc.lastAnchor = it }
            doc.uriString?.let { outState.putString(KEY_ACTIVE_DOC_URI, it) }
            outState.putString(KEY_ACTIVE_DOC_NAME, doc.displayName)
            outState.putString(KEY_ACTIVE_DOC_RECOVERY_KEY, doc.recoveryKey)
            outState.putBoolean(KEY_ACTIVE_DOC_DIRTY, doc.isDirty)
            outState.putBoolean(KEY_ACTIVE_DOC_READ_ONLY, doc.isReadOnly)
            outState.putInt(KEY_ACTIVE_DOC_ANCHOR_LINE, doc.lastAnchor.lineIndex)
            outState.putFloat(KEY_ACTIVE_DOC_ANCHOR_FRAC, doc.lastAnchor.lineProgressFraction)
            if (currentMode == DocumentMode.EDIT && doc.editorBound) {
                outState.putInt(KEY_EDITOR_SEL_START, editorView.selectionStartUtf16)
                outState.putInt(KEY_EDITOR_SEL_END, editorView.selectionEndUtf16)
            }
        }
        workspaceController.state.value.activeFolder?.let { active ->
            outState.putString(KEY_ACTIVE_FOLDER_URI, active.folder.treeUriString)
            outState.putString(KEY_ACTIVE_FOLDER_NAME, active.folder.displayName)
            val ids = ArrayList(active.breadcrumbs.map { it.documentId.orEmpty() })
            val names = ArrayList(active.breadcrumbs.map { it.displayName })
            outState.putStringArrayList(KEY_ACTIVE_FOLDER_CRUMB_IDS, ids)
            outState.putStringArrayList(KEY_ACTIVE_FOLDER_CRUMB_NAMES, names)
        }
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        activeTocSheet?.dismiss()
        activeTocSheet = null
        zoomLoadJob?.cancel()
        recoveryDebounceJob?.cancel()
        statusUpdateJob?.cancel()
        readerRenderJob?.cancel()
        searchJob?.cancel()
        openDocumentJob?.cancel()
        surfaceCrossFade.cancel()
        editorView.dispose()
        val closingSession = activeDocument?.session
        activeDocument = null
        closeSessionAsync(closingSession)
        super.onDestroy()
    }

    private fun setupWorkspaceView() {
        workspaceView = WorkspaceHostView(
            container = binding.workspaceContainer,
            callbacks = object : WorkspaceCallbacks {
                override fun onNewDocumentRequested(activeFolderName: String?) {
                    showTrackedDialog(
                        WorkspaceHostView.showNewMarkdownDialog(
                            context = this@MainActivity,
                            activeFolderName = activeFolderName,
                            onCreateInActiveFolder = { normalizedName ->
                                createNewMarkdownInActiveFolder(normalizedName)
                            },
                            onChooseSystemLocation = { suggestedName ->
                                launchCreateDocumentWithDurableDraft(
                                    suggestedName = suggestedName,
                                    content = "",
                                    existingRecoveryKey = null,
                                    returnToWorkspaceAfter = false
                                )
                            }
                        )
                    )
                }

                override fun onOpenFileRequested() {
                    openFileLauncher.launch(OPEN_DOCUMENT_MIME_TYPES)
                }

                override fun onOpenFolderRequested() {
                    openFolderLauncher.launch(null)
                }

                override fun onFolderHistorySelected(folder: PinnedFolder) {
                    lifecycleScope.launch {
                        workspaceController.openFolder(folder.treeUriString, folder.displayName)
                    }
                }

                override fun onToggleFolderPin(folder: PinnedFolder) {
                    lifecycleScope.launch { workspaceController.toggleFolderPin(folder) }
                }

                override fun onRemoveFolder(folder: PinnedFolder) {
                    lifecycleScope.launch { workspaceController.removeFolder(folder.treeUriString) }
                }

                override fun onFolderEntryClicked(item: FolderItem) {
                    if (item.isDirectory) {
                        lifecycleScope.launch { workspaceController.openSubfolder(item) }
                    } else {
                        val folderName = workspaceController.state.value.activeFolder?.currentFolderName
                        openDocumentByUri(
                            uri = Uri.parse(item.uriString),
                            parentFolderName = folderName,
                            initialMode = DocumentMode.READ,
                            recordInRecents = true
                        )
                    }
                }

                override fun onNavigateUpInFolder() {
                    lifecycleScope.launch { workspaceController.navigateUpInFolder() }
                }

                override fun onCloseActiveFolder() {
                    workspaceController.closeActiveFolder()
                }

                override fun onRecentDocumentSelected(document: RecentDocument) {
                    openDocumentByUri(
                        uri = Uri.parse(document.uriString),
                        parentFolderName = document.parentFolderName,
                        initialMode = DocumentMode.READ,
                        recordInRecents = true,
                        initialAnchor = document.lastAnchor
                    )
                }

                override fun onRemoveRecentDocument(document: RecentDocument) {
                    lifecycleScope.launch { workspaceController.removeRecentDocument(document.uriString) }
                }

                override fun onRestoreRecovery(snapshot: RecoverySnapshot) {
                    openRecoveredSnapshot(snapshot)
                }

                override fun onDiscardRecovery(snapshot: RecoverySnapshot) {
                    lifecycleScope.launch { workspaceController.discardRecoverySnapshot(snapshot.key) }
                }
            }
        )
    }

    private fun setupReaderView() {
        readerView = ReaderHostView(
            container = binding.readerContainer,
            callbacks = object : ReaderCallbacks {
                override fun onExternalWebLinkClicked(url: String) = launchSafeViewIntent(url)

                override fun onEmailLinkClicked(mailtoUrl: String) = launchSafeViewIntent(mailtoUrl)

                override fun onLinkBlocked(rawTarget: String) {
                    showSnackbar(getString(R.string.doc_link_blocked))
                }

                override fun onZoomChanged(zoom: ZoomState) {
                    onSurfaceZoomChanged(zoom, fromReader = true)
                }

                override fun onTaskToggled(blockIndex: Int, item: RenderBlock.ListItem, newChecked: Boolean) {
                    handleReaderTaskToggled(blockIndex, item, newChecked)
                }

                override fun onCodeBlockCopied(code: String) {
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
                        showSnackbar(getString(R.string.doc_code_copied))
                    }
                }

                override fun onCodeBlockCopyFailed() {
                    showSnackbar(getString(R.string.doc_code_copy_failed))
                }
            }
        )

        readerSearchBar = ReaderSearchBarView(
            container = binding.readerSearchBarContainer,
            callbacks = object : ReaderSearchBarCallbacks {
                override fun onSearchQueryChanged(query: String, caseSensitive: Boolean) {
                    runInDocumentSearch(query, caseSensitive, immediate = false, scrollToMatch = true)
                }

                override fun onSearchSubmitted() {
                    if (searchJob?.isActive == true && activeSearchQuery.isNotEmpty()) {
                        runInDocumentSearch(
                            activeSearchQuery,
                            activeSearchCaseSensitive,
                            immediate = true,
                            scrollToMatch = true
                        )
                    } else {
                        stepSearchMatch(forward = true)
                    }
                }

                override fun onPreviousMatchRequested() = stepSearchMatch(forward = false)

                override fun onNextMatchRequested() = stepSearchMatch(forward = true)

                override fun onSearchClosed() = clearSearchState(closeBar = false)
            }
        )
    }

    private fun setupEditorView() {
        editorView = EditorHostView(
            container = binding.editorContainer,
            coroutineScope = lifecycleScope,
            callbacks = object : EditorCallbacks {
                override fun onDocumentEdited(
                    startUtf16: Int,
                    beforeLenUtf16: Int,
                    inserted: String,
                    allowCoalesce: Boolean
                ) {
                    val doc = activeDocument ?: return
                    if (doc.isReadOnly) return
                    doc.isDirty = true
                    doc.editRevision += 1L
                    applyIncrementalEditToSession(
                        doc = doc,
                        startUtf16 = startUtf16,
                        beforeLenUtf16 = beforeLenUtf16,
                        inserted = inserted,
                        fullFallbackTextProvider = { editorView.currentText() },
                        allowCoalesce = allowCoalesce
                    )
                    updateDocumentHeader()
                    scheduleRecoveryJournalSave(doc)
                    if (currentMode == DocumentMode.READ) {
                        // A late IME composing commit landed during EDIT -> READ transition; keep
                        // Reading mode strictly in sync instead of stranding the UI or dropping edits.
                        syncActiveDocumentContentFromEditor(doc)
                        renderDocumentIntoReader(
                            doc = doc,
                            animateRevealOnReady = !binding.readerContainer.isVisible
                        )
                    } else {
                        scheduleEngineStatusRefresh(doc)
                    }
                }

                override fun onUndoRequested() = performEditorUndo()

                override fun onRedoRequested() = performEditorRedo()

                override fun onZoomChanged(zoom: ZoomState) {
                    onSurfaceZoomChanged(zoom, fromReader = false)
                }
            }
        )

        editorFormatBar = EditorFormatBarView(
            container = binding.editorFormatBarContainer,
            callbacks = object : EditorFormatBarCallbacks {
                override fun onFormatAction(action: MarkdownFormatAction) {
                    val doc = activeDocument ?: return
                    if (currentMode != DocumentMode.EDIT || doc.isReadOnly || !doc.editorBound) return
                    editorView.applyQuickFormat(action)
                }

                override fun onUndoRequested() = performEditorUndo()

                override fun onRedoRequested() = performEditorRedo()
            }
        )
    }

    private fun performEditorUndo() = applySessionHistoryStep(isUndo = true)

    private fun performEditorRedo() = applySessionHistoryStep(isUndo = false)

    private fun applySessionHistoryStep(isUndo: Boolean) {
        val doc = activeDocument ?: return
        if (currentMode != DocumentMode.EDIT || doc.isReadOnly || !doc.editorBound) return
        val session = doc.session ?: return

        editorView.commitComposingText()
        val outcome = runCatching {
            if (isUndo) session.undo() else session.redo()
        }.getOrNull()

        if (outcome == null) {
            refreshHistoryStateFromSession(doc)
            return
        }
        val updatedText = runCatching { session.readFullText() }.getOrNull() ?: run {
            refreshHistoryStateFromSession(doc)
            return
        }

        val returnedToClean = doc.cleanContentSnapshot != null && updatedText == doc.cleanContentSnapshot
        doc.content = updatedText
        doc.isDirty = !returnedToClean
        doc.editRevision += 1L
        doc.canUndo = outcome.canUndo
        doc.canRedo = outcome.canRedo
        editorView.replaceFullTextFromSession(updatedText, outcome.cursorUtf16)
        editorFormatBar.updateHistoryState(doc.canUndo, doc.canRedo)
        updateDocumentHeader()
        scheduleEngineStatusRefresh(doc)
        if (returnedToClean) {
            recoveryDebounceJob?.cancel()
            lifecycleScope.launch { storage.clearRecoverySnapshot(doc.recoveryKey) }
        } else {
            scheduleRecoveryJournalSave(doc)
        }
    }

    private fun refreshHistoryStateFromSession(doc: ActiveDocumentState) {
        val status = doc.session?.let { runCatching { it.status() }.getOrNull() }
        doc.canUndo = status?.canUndo ?: false
        doc.canRedo = status?.canRedo ?: false
        editorFormatBar.updateHistoryState(doc.canUndo, doc.canRedo)
    }

    private fun updateBottomBarsVisibility() {
        val doc = activeDocument
        val hasDoc = doc != null
        val showFormatBar = hasDoc && currentMode == DocumentMode.EDIT && !doc.isReadOnly
        editorFormatBar.setVisible(showFormatBar)
        val showStatusFooter = hasDoc && !(showFormatBar && isImeVisible)
        binding.engineStatusDivider.isVisible = showStatusFooter
        binding.engineStatusText.isVisible = showStatusFooter
    }

    private fun syncActiveDocumentContentFromEditor(doc: ActiveDocumentState) {
        if (doc.editorBound) {
            doc.content = editorView.currentText()
        }
    }

    private fun ensureEditorBound(doc: ActiveDocumentState, restoreAnchor: ScrollAnchor?) {
        if (doc.editorBound) return
        val selStart = pendingRestoreEditorSelStart
        val selEnd = pendingRestoreEditorSelEnd
        pendingRestoreEditorSelStart = -1
        pendingRestoreEditorSelEnd = -1
        editorView.bindDocument(
            text = doc.content,
            session = doc.session,
            isReadOnly = doc.isReadOnly,
            restoreAnchor = restoreAnchor,
            restoreSelectionStart = selStart,
            restoreSelectionEnd = selEnd
        )
        doc.editorBound = true
    }

    private fun onSurfaceZoomChanged(zoom: ZoomState, fromReader: Boolean) {
        userAdjustedZoomInSession = true
        zoomLoaded = true
        currentZoom = zoom
        if (fromReader) {
            editorView.setZoom(zoom, showBadge = false)
        } else {
            readerView.setZoom(zoom, showBadge = false)
        }
        val persistScope = (application as? LinumApplication)?.appIoScope ?: lifecycleScope
        readerPrefs.enqueueZoomSave(zoom, persistScope)
    }

    private fun captureCurrentDocumentAnchor(): ScrollAnchor? {
        val doc = activeDocument ?: return null
        return when {
            currentMode == DocumentMode.READ &&
                ModeSwitchPlanner.canCaptureReaderAnchor(
                    readerSurfaceVisible = binding.readerContainer.isVisible,
                    editRevision = doc.editRevision,
                    lastRenderedReaderRevision = doc.lastRenderedReaderRevision,
                    isReaderParseInFlight = readerRenderJob?.isActive == true
                ) -> readerView.captureScrollAnchor()

            currentMode == DocumentMode.EDIT &&
                binding.editorContainer.isVisible &&
                doc.editorBound -> editorView.captureScrollAnchor()

            else -> null
        }
    }

    private fun handleReaderTaskToggled(blockIndex: Int, item: RenderBlock.ListItem, newChecked: Boolean) {
        val doc = activeDocument ?: return
        if (doc.isReadOnly) {
            showSnackbar(getString(R.string.doc_task_readonly))
            return
        }
        val previousLength = doc.content.length
        val previousRevision = doc.editRevision
        val edit = MarkdownTaskToggle.computeToggle(doc.content, item.startLine, newChecked) ?: return

        doc.content = edit.updatedContent
        doc.isDirty = true
        doc.editRevision += 1L
        applyIncrementalEditToSession(
            doc = doc,
            startUtf16 = edit.startUtf16,
            beforeLenUtf16 = edit.endUtf16 - edit.startUtf16,
            inserted = edit.replacement,
            fullFallbackTextProvider = { edit.updatedContent },
            allowCoalesce = false
        )

        if (doc.editorBound) {
            editorView.applyExternalEdit(
                startUtf16 = edit.startUtf16,
                endUtf16 = edit.endUtf16,
                replacement = edit.replacement,
                expectedPreviousLength = previousLength,
                fallbackFullText = edit.updatedContent
            )
        }

        readerView.updateBlockAt(blockIndex, item.copy(checked = newChecked))
        if (doc.lastRenderedReaderRevision == previousRevision) {
            doc.lastRenderedReaderRevision = doc.editRevision
        }
        updateDocumentHeader()
        scheduleRecoveryJournalSave(doc)

        if (readerSearchBar.isOpen && activeSearchQuery.isNotEmpty()) {
            val prevOffset = searchMatches.getOrNull(activeSearchMatchIndex)?.startUtf16
            runInDocumentSearch(
                query = activeSearchQuery,
                caseSensitive = activeSearchCaseSensitive,
                immediate = true,
                scrollToMatch = false,
                preserveOffsetUtf16 = prevOffset
            )
        }
    }

    private fun showTableOfContentsSheet() {
        val doc = activeDocument ?: return
        readerSearchBar.clearInputFocus()
        hideKeyboard()
        lifecycleScope.launch {
            readerRenderJob?.join()
            if (activeDocument !== doc || currentMode != DocumentMode.READ || isFinishing || isDestroyed) {
                return@launch
            }
            val currentLine = readerView.captureScrollAnchor()?.lineIndex ?: doc.lastAnchor.lineIndex
            val toc = readerView.extractToc()
            activeTocSheet?.dismiss()
            val sheet = ReaderTocSheet.show(
                context = this@MainActivity,
                toc = toc,
                currentLineIndex = currentLine
            ) { entry ->
                readerView.scrollToBlockIndex(entry.blockIndex, preferUpperThird = false)
            }
            sheet.setOnDismissListener {
                if (activeTocSheet === sheet) {
                    activeTocSheet = null
                }
            }
            activeTocSheet = sheet
        }
    }

    private fun runInDocumentSearch(
        query: String,
        caseSensitive: Boolean,
        immediate: Boolean,
        scrollToMatch: Boolean = true,
        preserveMatchIndex: Int? = null,
        preserveOffsetUtf16: Int? = null
    ) {
        searchJob?.cancel()
        activeSearchQuery = query
        activeSearchCaseSensitive = caseSensitive

        if (query.isEmpty()) {
            searchMatches = emptyList()
            activeSearchMatchIndex = -1
            readerSearchBar.updateMatchCounter(-1, 0)
            readerView.setSearchHighlight(ReaderSearchHighlight.EMPTY)
            return
        }

        val doc = activeDocument ?: return
        val session = doc.session
        val contentSnapshot = doc.content
        val revision = doc.editRevision
        val currentLine = readerView.captureScrollAnchor()?.lineIndex ?: doc.lastAnchor.lineIndex

        searchJob = lifecycleScope.launch {
            if (!immediate) delay(SEARCH_DEBOUNCE_MS)
            val matches = withContext(Dispatchers.Default) {
                executeDocumentSearch(session, contentSnapshot, query, caseSensitive)
            }
            if (activeDocument !== doc ||
                currentMode != DocumentMode.READ ||
                doc.editRevision != revision ||
                activeSearchQuery != query ||
                activeSearchCaseSensitive != caseSensitive ||
                !readerSearchBar.isOpen
            ) {
                return@launch
            }
            searchMatches = matches
            activeSearchMatchIndex = when {
                matches.isEmpty() -> -1
                preserveMatchIndex != null && preserveMatchIndex in matches.indices -> preserveMatchIndex
                preserveOffsetUtf16 != null -> ReaderSearchNavigator.findClosestMatchIndex(matches, preserveOffsetUtf16)
                else -> ReaderSearchNavigator.findInitialMatchIndex(matches, currentLine)
            }
            applyActiveSearchMatch(scrollToMatch = scrollToMatch)
        }
    }

    private fun executeDocumentSearch(
        session: NativeDocumentSession?,
        contentSnapshot: String,
        query: String,
        caseSensitive: Boolean
    ): List<SearchMatch> {
        val options = SearchOptions(caseSensitive = caseSensitive)
        if (session != null) {
            try {
                return session.search(query, options)
            } catch (_: UnsatisfiedLinkError) {
                // Fall back to pure-Kotlin literal search below.
            } catch (err: IllegalStateException) {
                if (err.message?.contains("already closed") == true) {
                    return emptyList()
                }
            }
        }
        return ReaderSearchNavigator.fallbackLiteralSearch(contentSnapshot, query, caseSensitive)
    }

    private fun stepSearchMatch(forward: Boolean) {
        if (searchJob?.isActive == true && activeSearchQuery.isNotEmpty()) {
            runInDocumentSearch(
                query = activeSearchQuery,
                caseSensitive = activeSearchCaseSensitive,
                immediate = true,
                scrollToMatch = true
            )
            return
        }
        if (searchMatches.isEmpty()) return
        activeSearchMatchIndex = if (forward) {
            ReaderSearchNavigator.stepNext(activeSearchMatchIndex, searchMatches.size)
        } else {
            ReaderSearchNavigator.stepPrevious(activeSearchMatchIndex, searchMatches.size)
        }
        applyActiveSearchMatch(scrollToMatch = true)
    }

    private fun applyActiveSearchMatch(scrollToMatch: Boolean) {
        readerSearchBar.updateMatchCounter(activeSearchMatchIndex, searchMatches.size)
        if (activeSearchMatchIndex in searchMatches.indices) {
            val match = searchMatches[activeSearchMatchIndex]
            val blockIdx = readerView.findBlockIndexForLine(match.lineIndex)
            val block = readerView.blockAt(blockIdx)
            val occInBlock = if (block != null) {
                ReaderSearchNavigator.countActiveOccurrenceInBlock(
                    matches = searchMatches,
                    activeMatchIndex = activeSearchMatchIndex,
                    blockStartLine = block.startLine,
                    blockEndLine = block.endLine
                )
            } else {
                -1
            }
            readerView.setSearchHighlight(
                ReaderSearchHighlight(
                    query = activeSearchQuery,
                    caseSensitive = activeSearchCaseSensitive,
                    activeBlockIndex = blockIdx,
                    activeOccurrenceInBlock = occInBlock
                )
            )
            if (scrollToMatch && blockIdx >= 0) {
                readerView.scrollToLineInUpperThird(match.lineIndex)
            }
        } else {
            readerView.setSearchHighlight(
                ReaderSearchHighlight(
                    query = activeSearchQuery,
                    caseSensitive = activeSearchCaseSensitive,
                    activeBlockIndex = -1,
                    activeOccurrenceInBlock = -1
                )
            )
        }
    }

    private fun clearSearchState(closeBar: Boolean) {
        searchJob?.cancel()
        searchMatches = emptyList()
        activeSearchMatchIndex = -1
        activeSearchQuery = ""
        readerView.setSearchHighlight(ReaderSearchHighlight.EMPTY)
        if (closeBar) {
            clearPendingSearchRestore()
            readerSearchBar.close(notifyCallback = false)
        }
    }

    private fun launchSafeViewIntent(url: String) {
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            startActivity(viewIntent)
        } catch (_: ActivityNotFoundException) {
            showSnackbar(getString(R.string.doc_link_no_app))
        } catch (_: SecurityException) {
            showSnackbar(getString(R.string.doc_link_blocked))
        } catch (_: IllegalArgumentException) {
            showSnackbar(getString(R.string.doc_link_blocked))
        }
    }

    private fun setupDocumentChrome() {
        binding.backToWorkspaceButton.setOnClickListener { handleBackFromDocument() }

        binding.searchButton.setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (readerSearchBar.isOpen) {
                clearSearchState(closeBar = true)
            } else {
                readerSearchBar.open()
            }
        }

        binding.tocButton.setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            showTableOfContentsSheet()
        }

        binding.saveButton.setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            saveActiveDocument(forceSaveAs = false, returnToWorkspaceAfter = false)
        }
        binding.saveButton.setOnLongClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            saveActiveDocument(forceSaveAs = true, returnToWorkspaceAfter = false)
            true
        }

        binding.modeToggleButton.setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            currentMode = if (currentMode == DocumentMode.READ) {
                DocumentMode.EDIT
            } else {
                DocumentMode.READ
            }
            updateDocumentModeUi(animate = true)
        }
    }

    private fun setupBackNavigation() {
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (activeDocument != null && readerSearchBar.isOpen) {
                    clearSearchState(closeBar = true)
                    return
                }
                if (activeDocument != null) {
                    handleBackFromDocument()
                    return
                }
                val activeFolder = workspaceController.state.value.activeFolder
                if (activeFolder != null && activeFolder.canNavigateUp) {
                    lifecycleScope.launch { workspaceController.navigateUpInFolder() }
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
    }

    private fun updateBackCallbackEnabled() {
        val canNavigateUpFolder = workspaceController.state.value.activeFolder?.canNavigateUp == true
        backCallback.isEnabled = (activeDocument != null || canNavigateUpFolder)
    }

    private fun observeWorkspaceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                workspaceController.state.collect { state ->
                    workspaceView.render(state)
                    updateBackCallbackEnabled()
                }
            }
        }
    }

    private fun applyEdgeToEdgeInsets() {
        val topBarInitialLeft = binding.topBar.paddingLeft
        val topBarInitialTop = binding.topBar.paddingTop
        val topBarInitialRight = binding.topBar.paddingRight

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val safeInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(safeInsets.bottom, imeInsets.bottom)
            isImeVisible = insets.isVisible(WindowInsetsCompat.Type.ime()) || imeInsets.bottom > 0

            binding.topBar.updatePadding(
                left = topBarInitialLeft + safeInsets.left,
                top = topBarInitialTop + safeInsets.top,
                right = topBarInitialRight + safeInsets.right
            )
            workspaceView.applyInsets(safeInsets.left, safeInsets.right, bottomInset)
            binding.documentContainer.updatePadding(
                left = safeInsets.left,
                right = safeInsets.right,
                bottom = bottomInset
            )
            updateBottomBarsVisibility()
            insets
        }
    }

    private fun buildRestoredBreadcrumbs(ids: List<String>?, names: List<String>?): List<FolderBreadcrumb> {
        if (ids == null || names == null || ids.size != names.size) return emptyList()
        return ids.indices.map { i ->
            FolderBreadcrumb(documentId = ids[i].ifEmpty { null }, displayName = names[i])
        }
    }

    private fun restoreDocumentFromSavedState(savedInstanceState: Bundle) {
        val restoredUri = savedInstanceState.getString(KEY_ACTIVE_DOC_URI)
        val restoredRecoveryKey = savedInstanceState.getString(KEY_ACTIVE_DOC_RECOVERY_KEY)
        val restoredDirty = savedInstanceState.getBoolean(KEY_ACTIVE_DOC_DIRTY, false)
        val anchorLine = savedInstanceState.getInt(KEY_ACTIVE_DOC_ANCHOR_LINE, 0).coerceAtLeast(0)
        val anchorFrac = savedInstanceState.getFloat(KEY_ACTIVE_DOC_ANCHOR_FRAC, 0f).coerceIn(0f, 1f)
        val restoredAnchor = ScrollAnchor(anchorLine, anchorFrac)

        when {
            restoredDirty && restoredRecoveryKey != null -> {
                lifecycleScope.launch {
                    val snap = storage.findRecoverySnapshot(restoredRecoveryKey)
                    if (snap != null) {
                        openRecoveredSnapshot(snap, initialMode = currentMode, initialAnchor = restoredAnchor)
                    } else if (restoredUri != null) {
                        openDocumentByUri(
                            uri = Uri.parse(restoredUri),
                            parentFolderName = null,
                            initialMode = currentMode,
                            recordInRecents = false,
                            initialAnchor = restoredAnchor
                        )
                    } else {
                        renderScreenVisibility()
                    }
                }
            }

            restoredUri != null -> openDocumentByUri(
                uri = Uri.parse(restoredUri),
                parentFolderName = null,
                initialMode = currentMode,
                recordInRecents = false,
                initialAnchor = restoredAnchor
            )

            else -> renderScreenVisibility()
        }
    }

    private fun extractViewUri(sourceIntent: Intent?): Uri? =
        if (sourceIntent?.action == Intent.ACTION_VIEW) sourceIntent.data else null

    private fun launchCreateDocumentWithDurableDraft(
        suggestedName: String,
        content: String,
        existingRecoveryKey: String?,
        returnToWorkspaceAfter: Boolean
    ) {
        val key = existingRecoveryKey ?: "create_${UUID.randomUUID().toString().replace("-", "")}"
        val snapshot = RecoverySnapshot(
            key = key,
            targetUriString = activeDocument?.uriString,
            displayName = suggestedName,
            content = content,
            updatedAtEpochMillis = System.currentTimeMillis()
        )
        pendingCreateRecoveryKey = key
        pendingSaveAsAfterAction = returnToWorkspaceAfter
        lifecycleScope.launch {
            storage.saveRecoverySnapshot(snapshot)
            createDocumentLauncher.launch(suggestedName)
        }
    }

    private fun createNewMarkdownInActiveFolder(normalizedName: String) {
        openDocumentJob?.cancel()
        openDocumentJob = lifecycleScope.launch {
            val result = workspaceController.createMarkdownInActiveFolder(normalizedName, initialContent = "")
            result.fold(
                onSuccess = { loaded ->
                    openLoadedDocument(loaded, initialMode = DocumentMode.EDIT, dirty = false)
                },
                onFailure = { err ->
                    showSnackbar(getString(R.string.doc_create_failed, localizeError(err)))
                }
            )
        }
    }

    private fun openDocumentByUri(
        uri: Uri,
        parentFolderName: String?,
        initialMode: DocumentMode,
        recordInRecents: Boolean,
        initialAnchor: ScrollAnchor = ScrollAnchor(lineIndex = 0)
    ) {
        val uriString = uri.toString()
        openDocumentJob?.cancel()
        openDocumentJob = lifecycleScope.launch {
            val existingDraft = storage.findRecoverySnapshot(RecoveryJournal.keyForUri(uriString))
            val result = storage.readDocument(uriString)
            result.fold(
                onSuccess = { loaded ->
                    if (recordInRecents) {
                        storage.recordRecentDocument(
                            uriString = loaded.uriString,
                            displayName = loaded.displayName,
                            parentFolderName = parentFolderName
                        )
                        workspaceController.refresh()
                    }
                    if (existingDraft != null && existingDraft.content != loaded.content) {
                        promptRestoreOrOpenDisk(existingDraft, loaded, initialMode, initialAnchor)
                    } else {
                        if (existingDraft != null) {
                            storage.clearRecoverySnapshot(existingDraft.key)
                            workspaceController.refresh()
                        }
                        val safeLoaded = if (loaded.hadLossyUtf8) {
                            showSnackbar(getString(R.string.doc_lossy_utf8_warning))
                            loaded.copy(isReadOnly = true)
                        } else {
                            loaded
                        }
                        openLoadedDocument(
                            loaded = safeLoaded,
                            initialMode = initialMode,
                            dirty = false,
                            initialAnchor = initialAnchor
                        )
                    }
                },
                onFailure = { err ->
                    showSnackbar(getString(R.string.doc_open_failed, localizeError(err)))
                }
            )
        }
    }

    private fun promptRestoreOrOpenDisk(
        draft: RecoverySnapshot,
        diskLoaded: LoadedDocument,
        initialMode: DocumentMode,
        initialAnchor: ScrollAnchor
    ) {
        showTrackedDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.doc_recovery_prompt_title)
                .setMessage(getString(R.string.doc_recovery_prompt_message, diskLoaded.displayName))
                .setPositiveButton(R.string.doc_recovery_prompt_restore) { _, _ ->
                    openRecoveredSnapshot(draft, initialMode = DocumentMode.EDIT, initialAnchor = initialAnchor)
                }
                .setNegativeButton(R.string.doc_recovery_prompt_disk) { _, _ ->
                    lifecycleScope.launch {
                        storage.clearRecoverySnapshot(draft.key)
                        workspaceController.refresh()
                        openLoadedDocument(
                            loaded = diskLoaded,
                            initialMode = initialMode,
                            dirty = false,
                            initialAnchor = initialAnchor
                        )
                    }
                }
                .show()
        )
    }

    private fun openRecoveredSnapshot(
        snapshot: RecoverySnapshot,
        initialMode: DocumentMode = DocumentMode.EDIT,
        initialAnchor: ScrollAnchor = ScrollAnchor(lineIndex = 0)
    ) {
        openDocumentJob?.cancel()
        openDocumentJob = lifecycleScope.launch {
            val readOnly = snapshot.targetUriString?.let { !storage.isWritableDocument(it) } ?: false
            val session = openNativeSessionAsync(snapshot.content)
            replaceActiveDocument(
                ActiveDocumentState(
                    uriString = snapshot.targetUriString,
                    displayName = snapshot.displayName,
                    isReadOnly = readOnly,
                    recoveryKey = snapshot.key,
                    session = session,
                    content = snapshot.content,
                    cleanContentSnapshot = null,
                    isDirty = true,
                    lastAnchor = initialAnchor
                ),
                mode = initialMode
            )
        }
    }

    private suspend fun openLoadedDocument(
        loaded: LoadedDocument,
        initialMode: DocumentMode,
        dirty: Boolean,
        initialAnchor: ScrollAnchor = ScrollAnchor(lineIndex = 0)
    ) {
        val session = openNativeSessionAsync(loaded.content)
        val key = RecoveryJournal.keyForUri(loaded.uriString)
        replaceActiveDocument(
            ActiveDocumentState(
                uriString = loaded.uriString,
                displayName = loaded.displayName,
                isReadOnly = loaded.isReadOnly,
                recoveryKey = key,
                session = session,
                content = loaded.content,
                cleanContentSnapshot = if (dirty) null else loaded.content,
                isDirty = dirty,
                lastAnchor = initialAnchor
            ),
            mode = initialMode
        )
    }

    private suspend fun openNativeSessionAsync(content: String): NativeDocumentSession? =
        withContext(Dispatchers.Default) {
            runCatching { LinumNativeBridge.openSession(content) }.getOrNull()
        }

    private fun replaceActiveDocument(nextDoc: ActiveDocumentState, mode: DocumentMode) {
        if (activeDocument != null) {
            flushActiveAnchorAsync()
        }
        activeTocSheet?.dismiss()
        activeTocSheet = null
        clearSearchState(closeBar = true)
        recoveryDebounceJob?.cancel()
        statusUpdateJob?.cancel()
        readerRenderJob?.cancel()
        surfaceCrossFade.cancel()
        readerView.submitBlocks(emptyList())
        editorView.clearDocument()
        val previousSession = activeDocument?.session
        activeDocument = nextDoc
        currentMode = mode
        closeSessionAsync(previousSession)

        renderScreenVisibility()
        updateDocumentHeader()
        updateDocumentModeUi(animate = false, captureOutgoingAnchor = false)
        if (mode == DocumentMode.READ) {
            pendingRestoreEditorSelStart = -1
            pendingRestoreEditorSelEnd = -1
        }
    }

    private fun renderScreenVisibility() {
        val doc = activeDocument
        val hasDoc = doc != null
        val showReadTools = hasDoc && currentMode == DocumentMode.READ
        binding.workspaceContainer.isVisible = !hasDoc
        binding.documentContainer.isVisible = hasDoc
        binding.backToWorkspaceButton.isVisible = hasDoc
        binding.searchButton.isVisible = showReadTools
        binding.tocButton.isVisible = showReadTools
        binding.saveButton.isVisible =
            hasDoc && (currentMode == DocumentMode.EDIT || doc.isDirty || doc.uriString == null)
        binding.modeToggleButton.isVisible = hasDoc
        if (!hasDoc) {
            binding.titleText.setText(R.string.app_name)
        }
        // Align "Linum MD" with the 20 dp page margin (4 dp topBar padding + 16 dp marginStart)
        // when the back arrow is hidden; keep a compact 4 dp gap after the back arrow in documents.
        val targetStartMarginPx = if (hasDoc) {
            (TITLE_MARGIN_WITH_BACK_DP * resources.displayMetrics.density + 0.5f).toInt()
        } else {
            (TITLE_MARGIN_WORKSPACE_DP * resources.displayMetrics.density + 0.5f).toInt()
        }
        binding.titleText.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            if (marginStart != targetStartMarginPx) {
                marginStart = targetStartMarginPx
            }
        }
        updateBottomBarsVisibility()
        updateBackCallbackEnabled()
    }

    private fun updateDocumentHeader() {
        val doc = activeDocument ?: return
        binding.titleText.text = if (doc.isDirty) {
            getString(R.string.doc_title_unsaved, doc.displayName)
        } else {
            doc.displayName
        }
        val showSave = currentMode == DocumentMode.EDIT || doc.isDirty || doc.uriString == null
        binding.saveButton.isVisible = showSave
        binding.saveButton.alpha = if (doc.isDirty || doc.uriString == null) 1.0f else 0.55f
    }

    private fun updateDocumentModeUi(animate: Boolean, captureOutgoingAnchor: Boolean = true) {
        val doc = activeDocument ?: return
        val isRead = currentMode == DocumentMode.READ
        binding.searchButton.isVisible = isRead
        binding.tocButton.isVisible = isRead
        binding.saveButton.isVisible = !isRead || doc.isDirty || doc.uriString == null
        binding.modeToggleButton.setText(if (isRead) R.string.mode_read else R.string.mode_edit)
        // Preserve visible button label in accessible name (WCAG 2.5.3) while customizing action hint.
        binding.modeToggleButton.contentDescription = null
        ViewCompat.replaceAccessibilityAction(
            binding.modeToggleButton,
            AccessibilityActionCompat.ACTION_CLICK,
            getString(if (isRead) R.string.doc_switch_to_edit_cd else R.string.doc_switch_to_read_cd),
            null
        )
        updateBottomBarsVisibility()

        if (isRead) {
            statusUpdateJob?.cancel()
            // Block descendant focus BEFORE clearing EditText focus so ViewRootImpl cannot bounce
            // focus back onto EditText while readerContainer is still hidden.
            binding.editorContainer.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            editorView.prepareForModeExit()
            hideKeyboard()
            doc.session?.let { runCatching { it.breakUndoCoalescing() } }
            if (captureOutgoingAnchor && binding.editorContainer.isVisible && doc.editorBound) {
                doc.lastAnchor = ModeSwitchPlanner.resolveAnchorForSwitch(
                    capturedAnchor = editorView.captureScrollAnchor(),
                    fallbackAnchor = doc.lastAnchor
                )
            }
            syncActiveDocumentContentFromEditor(doc)

            val readPaneTitle = if (captureOutgoingAnchor) getString(R.string.mode_read) else null
            when (
                ModeSwitchPlanner.planSwitchToRead(
                    editRevision = doc.editRevision,
                    lastRenderedReaderRevision = doc.lastRenderedReaderRevision,
                    zoomLoaded = zoomLoaded,
                    hasPendingSearchRestore = pendingRestoreSearchOpen
                )
            ) {
                ReaderSwitchAction.REUSE_CACHED_BLOCKS -> {
                    readerRenderJob?.cancel()
                    surfaceCrossFade.crossFade(
                        showView = binding.readerContainer,
                        hideView = binding.editorContainer,
                        animate = animate,
                        paneTitle = readPaneTitle
                    ) {
                        readerView.scrollToAnchor(doc.lastAnchor)
                    }
                    if (doc.lastRenderedReaderFooter.isNotEmpty()) {
                        binding.engineStatusText.text = doc.lastRenderedReaderFooter
                    }
                }

                ReaderSwitchAction.PARSE_ASYNC_THEN_REVEAL -> {
                    val deferRevealUntilParsed = animate && binding.editorContainer.isVisible
                    if (deferRevealUntilParsed) {
                        // Hide any still-fading stale reader surface while off-main parse runs.
                        surfaceCrossFade.holdVisibleWhilePendingReveal(
                            visibleView = binding.editorContainer,
                            hiddenView = binding.readerContainer
                        )
                    } else {
                        readerView.clearPendingAnchorRestore()
                        surfaceCrossFade.revealImmediate(
                            showView = binding.readerContainer,
                            hideView = binding.editorContainer,
                            paneTitle = readPaneTitle
                        )
                    }
                    renderDocumentIntoReader(
                        doc = doc,
                        animateRevealOnReady = deferRevealUntilParsed,
                        announcePaneOnReveal = captureOutgoingAnchor
                    )
                }
            }
        } else {
            readerView.prepareForModeExit()
            if (captureOutgoingAnchor &&
                ModeSwitchPlanner.canCaptureReaderAnchor(
                    readerSurfaceVisible = binding.readerContainer.isVisible,
                    editRevision = doc.editRevision,
                    lastRenderedReaderRevision = doc.lastRenderedReaderRevision,
                    isReaderParseInFlight = readerRenderJob?.isActive == true
                )
            ) {
                doc.lastAnchor = ModeSwitchPlanner.resolveAnchorForSwitch(
                    capturedAnchor = readerView.captureScrollAnchor(),
                    fallbackAnchor = doc.lastAnchor
                )
            }
            activeTocSheet?.dismiss()
            activeTocSheet = null
            clearSearchState(closeBar = true)
            readerRenderJob?.cancel()

            val editPaneTitle = if (captureOutgoingAnchor) getString(R.string.mode_edit) else null
            surfaceCrossFade.crossFade(
                showView = binding.editorContainer,
                hideView = binding.readerContainer,
                animate = animate,
                paneTitle = editPaneTitle
            ) {
                when (ModeSwitchPlanner.planSwitchToEdit(doc.editorBound)) {
                    EditorSwitchAction.BIND_AND_REVEAL -> {
                        ensureEditorBound(doc, restoreAnchor = doc.lastAnchor)
                    }

                    EditorSwitchAction.SCROLL_EXISTING_AND_REVEAL -> {
                        editorView.scrollToAnchor(doc.lastAnchor, alignCursorIfNeeded = captureOutgoingAnchor)
                        editorView.requestViewportHighlightNow()
                    }
                }
            }
            editorFormatBar.updateHistoryState(doc.canUndo, doc.canRedo)
            scheduleEngineStatusRefresh(doc, immediate = true)
        }
    }

    private data class ReaderParseResult(
        val blocks: List<RenderBlock>,
        val footer: String,
        val usedFallback: Boolean = false,
        val sessionClosed: Boolean = false
    )

    private fun renderDocumentIntoReader(
        doc: ActiveDocumentState,
        animateRevealOnReady: Boolean = false,
        announcePaneOnReveal: Boolean = false
    ) {
        readerRenderJob?.cancel()
        val session = doc.session
        val contentSnapshot = doc.content
        val anchor = doc.lastAnchor
        val readOnly = doc.isReadOnly
        val revision = doc.editRevision
        readerRenderJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                parseBlocksAndFooter(session, contentSnapshot, readOnly)
            }
            // Wait for the 12-byte zoom preference read to avoid a 100% -> persisted zoom flash on cold launch.
            zoomLoadJob?.join()
            if (result.sessionClosed || activeDocument !== doc || currentMode != DocumentMode.READ) {
                return@launch
            }
            if (doc.editRevision != revision) {
                // Retry immediately if a late edit bumped revision while off-main parsing ran.
                syncActiveDocumentContentFromEditor(doc)
                renderDocumentIntoReader(
                    doc = doc,
                    animateRevealOnReady = animateRevealOnReady,
                    announcePaneOnReveal = announcePaneOnReveal
                )
                return@launch
            }
            val paneTitle = if (announcePaneOnReveal) getString(R.string.mode_read) else null
            readerView.clearPendingAnchorRestore()
            if (animateRevealOnReady) {
                surfaceCrossFade.crossFade(
                    showView = binding.readerContainer,
                    hideView = binding.editorContainer,
                    animate = true,
                    paneTitle = paneTitle
                ) {
                    readerView.submitBlocks(result.blocks, restoreAnchor = anchor, isReadOnly = readOnly)
                }
            } else if (!binding.readerContainer.isVisible) {
                surfaceCrossFade.revealImmediate(
                    showView = binding.readerContainer,
                    hideView = binding.editorContainer,
                    paneTitle = paneTitle
                ) {
                    readerView.submitBlocks(result.blocks, restoreAnchor = anchor, isReadOnly = readOnly)
                }
            } else {
                readerView.submitBlocks(result.blocks, restoreAnchor = anchor, isReadOnly = readOnly)
            }
            doc.lastRenderedReaderRevision = revision
            doc.lastRenderedReaderFooter = result.footer
            if (result.footer.isNotEmpty()) {
                binding.engineStatusText.text = result.footer
            }
            if (result.usedFallback) {
                showSnackbar(getString(R.string.doc_render_fallback_warning))
            }
            if (pendingRestoreSearchOpen) {
                val query = pendingRestoreSearchQuery
                val cs = pendingRestoreSearchCaseSensitive
                val savedIdx = pendingRestoreSearchActiveIndex
                clearPendingSearchRestore()
                readerSearchBar.open(
                    initialQuery = query,
                    initialCaseSensitive = cs,
                    requestKeyboard = query.isEmpty(),
                    notifyInitialQuery = false
                )
                if (query.isNotEmpty()) {
                    runInDocumentSearch(
                        query = query,
                        caseSensitive = cs,
                        immediate = true,
                        scrollToMatch = false,
                        preserveMatchIndex = savedIdx.takeIf { it >= 0 }
                    )
                }
            } else if (readerSearchBar.isOpen && activeSearchQuery.isNotEmpty()) {
                // Re-apply search highlights & block resolution if user opened search while blocks were parsing.
                runInDocumentSearch(
                    query = activeSearchQuery,
                    caseSensitive = activeSearchCaseSensitive,
                    immediate = true,
                    scrollToMatch = false
                )
            }
        }
    }

    private fun clearPendingSearchRestore() {
        pendingRestoreSearchOpen = false
        pendingRestoreSearchQuery = ""
        pendingRestoreSearchCaseSensitive = false
        pendingRestoreSearchActiveIndex = -1
    }

    private fun parseBlocksAndFooter(
        session: NativeDocumentSession?,
        contentSnapshot: String,
        isReadOnly: Boolean
    ): ReaderParseResult = try {
        val version = LinumNativeBridge.engineVersion()
        val blocks: List<RenderBlock>
        val lines: Int
        if (session != null) {
            val status = session.status()
            lines = DocumentStatusMetrics.displayLineCount(
                rawRopeLineCount = status.lineCount,
                charCount = status.charCount,
                endsWithNewline = contentSnapshot.endsWith('\n')
            )
            blocks = session.parseRenderBlocks()
        } else {
            blocks = LinumNativeBridge.parseMarkdownBlocks(contentSnapshot)
            lines = DocumentStatusMetrics.displayLineCountFromText(contentSnapshot)
        }
        val base = getString(R.string.engine_status_template, version, lines, blocks.size)
        val footer = if (isReadOnly) base + getString(R.string.engine_status_readonly_suffix) else base
        ReaderParseResult(blocks = blocks, footer = footer)
    } catch (_: UnsatisfiedLinkError) {
        buildPlainTextFallback(
            contentSnapshot = contentSnapshot,
            footer = getString(R.string.engine_load_error),
            usedFallback = false
        )
    } catch (err: IllegalStateException) {
        if (session != null && err.message?.contains("already closed") == true) {
            ReaderParseResult(blocks = emptyList(), footer = "", sessionClosed = true)
        } else {
            val lineCount = DocumentStatusMetrics.displayLineCountFromText(contentSnapshot)
            val base = getString(R.string.engine_status_fallback, lineCount)
            val footer = if (isReadOnly) base + getString(R.string.engine_status_readonly_suffix) else base
            buildPlainTextFallback(contentSnapshot, footer, usedFallback = true)
        }
    } catch (_: IllegalArgumentException) {
        val lineCount = DocumentStatusMetrics.displayLineCountFromText(contentSnapshot)
        val base = getString(R.string.engine_status_fallback, lineCount)
        val footer = if (isReadOnly) base + getString(R.string.engine_status_readonly_suffix) else base
        buildPlainTextFallback(contentSnapshot, footer, usedFallback = true)
    }

    private fun buildPlainTextFallback(
        contentSnapshot: String,
        footer: String,
        usedFallback: Boolean
    ): ReaderParseResult {
        val endLine = contentSnapshot.count { it == '\n' }
        val blocks = if (contentSnapshot.isEmpty()) {
            emptyList()
        } else {
            listOf(
                RenderBlock.Paragraph(
                    startLine = 0,
                    endLine = endLine,
                    text = contentSnapshot
                )
            )
        }
        return ReaderParseResult(blocks = blocks, footer = footer, usedFallback = usedFallback)
    }

    private fun applyIncrementalEditToSession(
        doc: ActiveDocumentState,
        startUtf16: Int,
        beforeLenUtf16: Int,
        inserted: String,
        fullFallbackTextProvider: () -> String,
        allowCoalesce: Boolean = true
    ): EditOutcome? {
        val session = doc.session ?: return null
        val incrementalOutcome = runCatching {
            session.editUtf16(startUtf16, startUtf16 + beforeLenUtf16, inserted, allowCoalesce = allowCoalesce)
        }.getOrNull()
        val outcome = incrementalOutcome ?: run {
            val fullFallbackText = fullFallbackTextProvider()
            doc.content = fullFallbackText
            runCatching {
                val len = session.status().utf16Units
                session.editUtf16(0, len, fullFallbackText, allowCoalesce = false)
            }.getOrNull()
        }
        if (outcome != null) {
            doc.canUndo = outcome.canUndo
            doc.canRedo = outcome.canRedo
            editorFormatBar.updateHistoryState(doc.canUndo, doc.canRedo)
        }
        return outcome
    }

    private fun scheduleEngineStatusRefresh(doc: ActiveDocumentState, immediate: Boolean = false) {
        statusUpdateJob?.cancel()
        val session = doc.session
        val readOnly = doc.isReadOnly
        statusUpdateJob = lifecycleScope.launch {
            if (!immediate) delay(STATUS_DEBOUNCE_MS)
            if (activeDocument !== doc || currentMode != DocumentMode.EDIT) return@launch
            val endsWithNewline = if (doc.editorBound) editorView.endsWithNewline() else doc.content.endsWith('\n')
            val fallbackSnapshot = if (session == null) {
                syncActiveDocumentContentFromEditor(doc)
                doc.content
            } else {
                ""
            }
            val statusText = withContext(Dispatchers.Default) {
                computeEditorEngineStatusString(session, endsWithNewline, fallbackSnapshot, readOnly)
            }
            if (activeDocument === doc && currentMode == DocumentMode.EDIT && statusText.isNotEmpty()) {
                binding.engineStatusText.text = statusText
            }
        }
    }

    private fun computeEditorEngineStatusString(
        session: NativeDocumentSession?,
        endsWithNewline: Boolean,
        fallbackSnapshot: String,
        isReadOnly: Boolean
    ): String {
        val baseStatus = try {
            val version = LinumNativeBridge.engineVersion()
            if (session != null) {
                // Strictly O(1) Rope metadata lookup – never re-parse full Markdown on every keystroke.
                val status = session.status()
                val displayLines = DocumentStatusMetrics.displayLineCount(
                    rawRopeLineCount = status.lineCount,
                    charCount = status.charCount,
                    endsWithNewline = endsWithNewline
                )
                getString(R.string.engine_status_editor_template, version, displayLines, status.charCount)
            } else {
                val lines = DocumentStatusMetrics.displayLineCountFromText(fallbackSnapshot)
                getString(R.string.engine_status_editor_template, version, lines, fallbackSnapshot.length)
            }
        } catch (_: UnsatisfiedLinkError) {
            getString(R.string.engine_load_error)
        } catch (err: IllegalStateException) {
            if (session != null && err.message?.contains("already closed") == true) {
                return ""
            }
            val lineCount = DocumentStatusMetrics.displayLineCountFromText(fallbackSnapshot)
            getString(R.string.engine_status_fallback, lineCount)
        } catch (_: IllegalArgumentException) {
            val lineCount = DocumentStatusMetrics.displayLineCountFromText(fallbackSnapshot)
            getString(R.string.engine_status_fallback, lineCount)
        }
        return if (isReadOnly) {
            baseStatus + getString(R.string.engine_status_readonly_suffix)
        } else {
            baseStatus
        }
    }

    private fun scheduleRecoveryJournalSave(doc: ActiveDocumentState) {
        recoveryDebounceJob?.cancel()
        recoveryDebounceJob = lifecycleScope.launch {
            delay(RECOVERY_DEBOUNCE_MS)
            if (activeDocument !== doc || !doc.isDirty) return@launch
            syncActiveDocumentContentFromEditor(doc)
            val snapshot = RecoverySnapshot(
                key = doc.recoveryKey,
                targetUriString = doc.uriString,
                displayName = doc.displayName,
                content = doc.content,
                updatedAtEpochMillis = System.currentTimeMillis()
            )
            storage.saveRecoverySnapshot(snapshot)
        }
    }

    private fun flushDirtyDocumentToRecoveryAsync() {
        val doc = activeDocument ?: return
        if (!doc.isDirty) return
        recoveryDebounceJob?.cancel()
        syncActiveDocumentContentFromEditor(doc)
        val snapshot = RecoverySnapshot(
            key = doc.recoveryKey,
            targetUriString = doc.uriString,
            displayName = doc.displayName,
            content = doc.content,
            updatedAtEpochMillis = System.currentTimeMillis()
        )
        (application as? LinumApplication)?.appIoScope?.launch {
            storage.saveRecoverySnapshot(snapshot)
        }
    }

    private fun saveActiveDocument(forceSaveAs: Boolean, returnToWorkspaceAfter: Boolean) {
        val doc = activeDocument ?: return
        syncActiveDocumentContentFromEditor(doc)
        val targetUri = doc.uriString
        if (forceSaveAs || targetUri == null || doc.isReadOnly) {
            launchCreateDocumentWithDurableDraft(
                suggestedName = doc.displayName,
                content = doc.content,
                existingRecoveryKey = doc.recoveryKey,
                returnToWorkspaceAfter = returnToWorkspaceAfter
            )
            return
        }
        if (saveJob?.isActive == true) return

        val savedRevision = doc.editRevision
        val contentSnapshot = doc.content
        recoveryDebounceJob?.cancel()

        saveJob = lifecycleScope.launch {
            val result = storage.writeAtomicUtf8(targetUri, contentSnapshot)
            result.fold(
                onSuccess = {
                    val stillSameVersion = activeDocument === doc && doc.editRevision == savedRevision
                    if (stillSameVersion) {
                        storage.clearRecoverySnapshot(doc.recoveryKey)
                        doc.cleanContentSnapshot = contentSnapshot
                        doc.isDirty = false
                        doc.session?.let { runCatching { it.breakUndoCoalescing() } }
                        updateDocumentHeader()
                        showSnackbar(getString(R.string.doc_saved_toast, doc.displayName))
                        workspaceController.refresh()
                        if (returnToWorkspaceAfter) {
                            closeActiveDocumentToWorkspace()
                        }
                    } else if (activeDocument === doc) {
                        // User continued typing while SAF write was in flight – keep dirty & re-journal.
                        scheduleRecoveryJournalSave(doc)
                        showSnackbar(getString(R.string.doc_saved_toast, doc.displayName))
                    }
                },
                onFailure = { err ->
                    showSnackbar(getString(R.string.doc_save_failed, localizeError(err)))
                }
            )
        }
    }

    private fun handleBackFromDocument() {
        val doc = activeDocument ?: return
        if (!doc.isDirty) {
            closeActiveDocumentToWorkspace()
            return
        }
        readerSearchBar.clearInputFocus()
        hideKeyboard()
        showTrackedDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.doc_unsaved_title)
                .setMessage(getString(R.string.doc_unsaved_message, doc.displayName))
                .setPositiveButton(R.string.doc_unsaved_save) { _, _ ->
                    saveActiveDocument(forceSaveAs = false, returnToWorkspaceAfter = true)
                }
                .setNegativeButton(R.string.doc_unsaved_discard) { _, _ ->
                    recoveryDebounceJob?.cancel()
                    lifecycleScope.launch {
                        storage.clearRecoverySnapshot(doc.recoveryKey)
                        closeActiveDocumentToWorkspace()
                    }
                }
                .setNeutralButton(R.string.doc_unsaved_cancel, null)
                .show()
        )
    }

    private fun flushActiveAnchorAsync() {
        val doc = activeDocument ?: return
        val uriString = doc.uriString ?: return
        captureCurrentDocumentAnchor()?.let { doc.lastAnchor = it }
        val anchor = doc.lastAnchor
        (application as? LinumApplication)?.appIoScope?.launch {
            storage.updateRecentAnchor(uriString, anchor)
        }
    }

    private fun closeActiveDocumentToWorkspace() {
        flushActiveAnchorAsync()
        hideKeyboard()
        activeTocSheet?.dismiss()
        activeTocSheet = null
        clearPendingSearchRestore()
        pendingRestoreEditorSelStart = -1
        pendingRestoreEditorSelEnd = -1
        clearSearchState(closeBar = true)
        recoveryDebounceJob?.cancel()
        statusUpdateJob?.cancel()
        readerRenderJob?.cancel()
        surfaceCrossFade.cancel()
        readerView.submitBlocks(emptyList())
        editorView.clearDocument()
        val closingSession = activeDocument?.session
        activeDocument = null
        closeSessionAsync(closingSession)
        renderScreenVisibility()
        lifecycleScope.launch { workspaceController.refresh() }
    }

    private fun closeSessionAsync(session: NativeDocumentSession?) {
        if (session == null) return
        val scope = (application as? LinumApplication)?.appIoScope
        if (scope != null) {
            scope.launch(Dispatchers.Default) { session.close() }
        } else {
            session.close()
        }
    }

    private fun hideKeyboard() {
        WindowInsetsControllerCompat(window, binding.root).hide(WindowInsetsCompat.Type.ime())
    }

    private fun showTrackedDialog(dialog: AlertDialog) {
        activeDialog?.dismiss()
        activeDialog = dialog
    }

    private fun localizeError(err: Throwable): String = when (err) {
        is SecurityException -> getString(R.string.doc_error_permission)
        is FileNotFoundException -> getString(R.string.doc_error_not_found)
        else -> getString(R.string.doc_error_io)
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(binding.rootContainer, message, Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        private const val KEY_DOCUMENT_MODE: String = "linum.document_mode"
        private const val KEY_READER_ZOOM_SCALE: String = "linum.reader_zoom_scale"
        private const val KEY_READER_ZOOM_LOADED: String = "linum.reader_zoom_loaded"
        private const val KEY_SEARCH_OPEN: String = "linum.search_open"
        private const val KEY_SEARCH_QUERY: String = "linum.search_query"
        private const val KEY_SEARCH_CASE_SENSITIVE: String = "linum.search_case_sensitive"
        private const val KEY_SEARCH_ACTIVE_INDEX: String = "linum.search_active_index"
        private const val KEY_EDITOR_SEL_START: String = "linum.editor_sel_start"
        private const val KEY_EDITOR_SEL_END: String = "linum.editor_sel_end"
        private const val KEY_ACTIVE_DOC_URI: String = "linum.active_doc_uri"
        private const val KEY_ACTIVE_DOC_NAME: String = "linum.active_doc_name"
        private const val KEY_ACTIVE_DOC_RECOVERY_KEY: String = "linum.active_doc_recovery_key"
        private const val KEY_ACTIVE_DOC_DIRTY: String = "linum.active_doc_dirty"
        private const val KEY_ACTIVE_DOC_READ_ONLY: String = "linum.active_doc_read_only"
        private const val KEY_ACTIVE_DOC_ANCHOR_LINE: String = "linum.active_doc_anchor_line"
        private const val KEY_ACTIVE_DOC_ANCHOR_FRAC: String = "linum.active_doc_anchor_frac"
        private const val KEY_PENDING_CREATE_KEY: String = "linum.pending_create_key"
        private const val KEY_PENDING_SAVE_AS_AFTER: String = "linum.pending_save_as_after"
        private const val KEY_ACTIVE_FOLDER_URI: String = "linum.active_folder_uri"
        private const val KEY_ACTIVE_FOLDER_NAME: String = "linum.active_folder_name"
        private const val KEY_ACTIVE_FOLDER_CRUMB_IDS: String = "linum.active_folder_crumb_ids"
        private const val KEY_ACTIVE_FOLDER_CRUMB_NAMES: String = "linum.active_folder_crumb_names"

        private const val RECOVERY_DEBOUNCE_MS: Long = 600L
        private const val STATUS_DEBOUNCE_MS: Long = 200L
        private const val SEARCH_DEBOUNCE_MS: Long = 120L
        private const val TITLE_MARGIN_WORKSPACE_DP: Float = 16f
        private const val TITLE_MARGIN_WITH_BACK_DP: Float = 4f

        private val OPEN_DOCUMENT_MIME_TYPES: Array<String> = arrayOf(
            "text/markdown",
            "text/x-markdown",
            "text/plain",
            "*/*"
        )
    }
}
