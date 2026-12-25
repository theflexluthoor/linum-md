package app.linum.android

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.linum.android.databinding.ActivityMainBinding
import app.linum.core.designsystem.LinumTokens
import app.linum.core.model.DocumentMode
import app.linum.core.model.FolderItem
import app.linum.core.model.LoadedDocument
import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument
import app.linum.core.model.RecoverySnapshot
import app.linum.core.model.RenderBlock
import app.linum.core.model.ScrollAnchor
import app.linum.core.model.ZoomState
import app.linum.core.nativebridge.LinumNativeBridge
import app.linum.core.nativebridge.NativeDocumentSession
import app.linum.core.storage.ReaderPreferencesStore
import app.linum.core.storage.RecoveryJournal
import app.linum.core.storage.SafDocumentStorage
import app.linum.feature.reader.ReaderCallbacks
import app.linum.feature.reader.ReaderHostView
import app.linum.feature.workspace.FolderBreadcrumb
import app.linum.feature.workspace.WorkspaceCallbacks
import app.linum.feature.workspace.WorkspaceController
import app.linum.feature.workspace.WorkspaceHostView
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
    private lateinit var backCallback: OnBackPressedCallback

    private var activeDocument: ActiveDocumentState? = null
    private var currentMode: DocumentMode = DocumentMode.READ
    private var currentZoom: ZoomState = ZoomState()
    private var zoomLoaded: Boolean = false
    private var userAdjustedZoomInSession: Boolean = false
    private var suppressEditorChanges: Boolean = false
    private var zoomLoadJob: Job? = null
    private var recoveryDebounceJob: Job? = null
    private var statusUpdateJob: Job? = null
    private var readerRenderJob: Job? = null
    private var openDocumentJob: Job? = null
    private var saveJob: Job? = null
    private var activeDialog: AlertDialog? = null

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
        var isDirty: Boolean,
        var editRevision: Long = 0L,
        var lastAnchor: ScrollAnchor = ScrollAnchor(lineIndex = 0)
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
        pendingCreateRecoveryKey = savedInstanceState?.getString(KEY_PENDING_CREATE_KEY)
        pendingSaveAsAfterAction = savedInstanceState?.getBoolean(KEY_PENDING_SAVE_AS_AFTER, false) ?: false

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWorkspaceView()
        setupReaderView()
        readerView.setZoom(currentZoom, showBadge = false)
        setupDocumentChrome()
        applyEdgeToEdgeInsets()
        setupBackNavigation()
        observeWorkspaceState()

        if (!zoomLoaded) {
            zoomLoadJob = lifecycleScope.launch {
                val persistedZoom = readerPrefs.loadZoom()
                zoomLoaded = true
                if (!userAdjustedZoomInSession && !readerView.isPinchActive && persistedZoom != currentZoom) {
                    currentZoom = persistedZoom
                    readerView.setZoom(persistedZoom, showBadge = false)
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

    override fun onStop() {
        flushActiveAnchorAsync()
        flushDirtyDocumentToRecoveryAsync()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DOCUMENT_MODE, currentMode.name)
        outState.putFloat(KEY_READER_ZOOM_SCALE, currentZoom.clampedScale)
        outState.putBoolean(KEY_READER_ZOOM_LOADED, zoomLoaded)
        pendingCreateRecoveryKey?.let { outState.putString(KEY_PENDING_CREATE_KEY, it) }
        outState.putBoolean(KEY_PENDING_SAVE_AS_AFTER, pendingSaveAsAfterAction)

        activeDocument?.let { doc ->
            if (currentMode == DocumentMode.READ) {
                readerView.captureScrollAnchor()?.let { doc.lastAnchor = it }
            }
            doc.uriString?.let { outState.putString(KEY_ACTIVE_DOC_URI, it) }
            outState.putString(KEY_ACTIVE_DOC_NAME, doc.displayName)
            outState.putString(KEY_ACTIVE_DOC_RECOVERY_KEY, doc.recoveryKey)
            outState.putBoolean(KEY_ACTIVE_DOC_DIRTY, doc.isDirty)
            outState.putBoolean(KEY_ACTIVE_DOC_READ_ONLY, doc.isReadOnly)
            outState.putInt(KEY_ACTIVE_DOC_ANCHOR_LINE, doc.lastAnchor.lineIndex)
            outState.putFloat(KEY_ACTIVE_DOC_ANCHOR_FRAC, doc.lastAnchor.lineProgressFraction)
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
        zoomLoadJob?.cancel()
        recoveryDebounceJob?.cancel()
        statusUpdateJob?.cancel()
        readerRenderJob?.cancel()
        openDocumentJob?.cancel()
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
                                val title = suggestedName.substringBeforeLast('.')
                                launchCreateDocumentWithDurableDraft(
                                    suggestedName = suggestedName,
                                    content = "# $title\n\n",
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
                    userAdjustedZoomInSession = true
                    zoomLoaded = true
                    currentZoom = zoom
                    val persistScope = (application as? LinumApplication)?.appIoScope ?: lifecycleScope
                    readerPrefs.enqueueZoomSave(zoom, persistScope)
                }
            }
        )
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

        // Incremental UTF-16 TextWatcher keeps Rust Rope edits O(log n) instead of full-buffer replacement.
        binding.editDocumentInput.addTextChangedListener(
            object : TextWatcher {
                private var pendingStart: Int = 0
                private var pendingBefore: Int = 0
                private var pendingCount: Int = 0

                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    if (suppressEditorChanges) return
                    pendingStart = start
                    pendingBefore = count
                    pendingCount = after
                }

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

                override fun afterTextChanged(editable: Editable?) {
                    if (suppressEditorChanges || editable == null) return
                    val doc = activeDocument ?: return
                    val inserted = editable.subSequence(pendingStart, pendingStart + pendingCount).toString()
                    val fullText = editable.toString()
                    if (fullText == doc.content) return

                    doc.content = fullText
                    doc.isDirty = true
                    doc.editRevision += 1L
                    applyIncrementalEditToSession(doc, pendingStart, pendingBefore, inserted, fullText)
                    updateDocumentHeader()
                    scheduleEngineStatusRefresh(doc)
                    scheduleRecoveryJournalSave(doc)
                }
            }
        )
    }

    private fun setupBackNavigation() {
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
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
        val title = normalizedName.substringBeforeLast('.')
        val initialContent = "# $title\n\n"
        openDocumentJob?.cancel()
        openDocumentJob = lifecycleScope.launch {
            val result = workspaceController.createMarkdownInActiveFolder(normalizedName, initialContent)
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
        recoveryDebounceJob?.cancel()
        statusUpdateJob?.cancel()
        readerRenderJob?.cancel()
        readerView.submitBlocks(emptyList())
        val previousSession = activeDocument?.session
        activeDocument = nextDoc
        currentMode = mode
        closeSessionAsync(previousSession)

        suppressEditorChanges = true
        binding.editDocumentInput.setText(nextDoc.content)
        suppressEditorChanges = false

        renderScreenVisibility()
        updateDocumentHeader()
        updateDocumentModeUi(animate = false, captureReaderAnchor = false)
        if (mode == DocumentMode.EDIT) {
            scheduleEngineStatusRefresh(nextDoc, immediate = true)
        }
    }

    private fun renderScreenVisibility() {
        val hasDoc = activeDocument != null
        binding.workspaceContainer.isVisible = !hasDoc
        binding.documentContainer.isVisible = hasDoc
        binding.backToWorkspaceButton.isVisible = hasDoc
        binding.saveButton.isVisible = hasDoc
        binding.modeToggleButton.isVisible = hasDoc
        if (!hasDoc) {
            binding.titleText.setText(R.string.app_name)
        }
        updateBackCallbackEnabled()
    }

    private fun updateDocumentHeader() {
        val doc = activeDocument ?: return
        binding.titleText.text = if (doc.isDirty) {
            getString(R.string.doc_title_unsaved, doc.displayName)
        } else {
            doc.displayName
        }
        binding.saveButton.alpha = if (doc.isDirty || doc.uriString == null) 1.0f else 0.55f
    }

    private fun updateDocumentModeUi(animate: Boolean, captureReaderAnchor: Boolean = true) {
        val doc = activeDocument ?: return
        val isRead = currentMode == DocumentMode.READ
        binding.modeToggleButton.setText(if (isRead) R.string.mode_read else R.string.mode_edit)
        binding.modeToggleButton.contentDescription = getString(
            if (isRead) R.string.doc_switch_to_edit_cd else R.string.doc_switch_to_read_cd
        )

        if (isRead) {
            statusUpdateJob?.cancel()
            hideKeyboard()
            renderDocumentIntoReader(doc)
        } else {
            readerRenderJob?.cancel()
            if (captureReaderAnchor) {
                readerView.captureScrollAnchor()?.let { doc.lastAnchor = it }
            }
        }
        val showView = if (isRead) binding.readerContainer else binding.editDocumentInput
        val hideView = if (isRead) binding.editDocumentInput else binding.readerContainer

        showView.animate().cancel()
        hideView.animate().cancel()
        hideView.isVisible = false
        showView.isVisible = true
        if (animate) {
            showView.alpha = 0f
            showView.animate()
                .alpha(1f)
                .setDuration(LinumTokens.MODE_SWITCH_DURATION_MS)
                .start()
        } else {
            showView.alpha = 1f
        }
    }

    private data class ReaderParseResult(
        val blocks: List<RenderBlock>,
        val footer: String,
        val usedFallback: Boolean = false,
        val sessionClosed: Boolean = false
    )

    private fun renderDocumentIntoReader(doc: ActiveDocumentState) {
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
            if (result.sessionClosed ||
                activeDocument !== doc ||
                currentMode != DocumentMode.READ ||
                doc.editRevision != revision
            ) {
                return@launch
            }
            readerView.submitBlocks(result.blocks, restoreAnchor = anchor)
            if (result.footer.isNotEmpty()) {
                binding.engineStatusText.text = result.footer
            }
            if (result.usedFallback) {
                showSnackbar(getString(R.string.doc_render_fallback_warning))
            }
        }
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
            lines = session.status().lineCount
            blocks = session.parseRenderBlocks()
        } else {
            blocks = LinumNativeBridge.parseMarkdownBlocks(contentSnapshot)
            lines = LinumNativeBridge.summarizeDocument(contentSnapshot).lineCount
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
            val lineCount = contentSnapshot.count { it == '\n' } + 1
            val base = getString(R.string.engine_status_fallback, lineCount)
            val footer = if (isReadOnly) base + getString(R.string.engine_status_readonly_suffix) else base
            buildPlainTextFallback(contentSnapshot, footer, usedFallback = true)
        }
    } catch (_: IllegalArgumentException) {
        val lineCount = contentSnapshot.count { it == '\n' } + 1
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
        fullFallbackText: String
    ) {
        val session = doc.session ?: return
        val incrementalOk = runCatching {
            session.editUtf16(startUtf16, startUtf16 + beforeLenUtf16, inserted, allowCoalesce = true)
        }.isSuccess
        if (!incrementalOk) {
            runCatching {
                val len = session.status().utf16Units
                session.editUtf16(0, len, fullFallbackText, allowCoalesce = false)
            }
        }
    }

    private fun scheduleEngineStatusRefresh(doc: ActiveDocumentState, immediate: Boolean = false) {
        statusUpdateJob?.cancel()
        val session = doc.session
        val contentSnapshot = doc.content
        val readOnly = doc.isReadOnly
        statusUpdateJob = lifecycleScope.launch {
            if (!immediate) delay(STATUS_DEBOUNCE_MS)
            val statusText = withContext(Dispatchers.Default) {
                computeEngineStatusString(session, contentSnapshot, readOnly)
            }
            if (activeDocument === doc && currentMode == DocumentMode.EDIT && statusText.isNotEmpty()) {
                binding.engineStatusText.text = statusText
            }
        }
    }

    private fun computeEngineStatusString(
        session: NativeDocumentSession?,
        contentSnapshot: String,
        isReadOnly: Boolean
    ): String {
        val baseStatus = try {
            val version = LinumNativeBridge.engineVersion()
            if (session != null) {
                val lines = session.status().lineCount
                val blocks = session.parseRenderBlocks().size
                getString(R.string.engine_status_template, version, lines, blocks)
            } else {
                val summary = LinumNativeBridge.summarizeDocument(contentSnapshot)
                getString(R.string.engine_status_template, version, summary.lineCount, summary.blockCount)
            }
        } catch (_: UnsatisfiedLinkError) {
            getString(R.string.engine_load_error)
        } catch (err: IllegalStateException) {
            if (session != null && err.message?.contains("already closed") == true) {
                return ""
            }
            val lineCount = contentSnapshot.count { it == '\n' } + 1
            getString(R.string.engine_status_fallback, lineCount)
        } catch (_: IllegalArgumentException) {
            val lineCount = contentSnapshot.count { it == '\n' } + 1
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
        val snapshot = RecoverySnapshot(
            key = doc.recoveryKey,
            targetUriString = doc.uriString,
            displayName = doc.displayName,
            content = doc.content,
            updatedAtEpochMillis = System.currentTimeMillis()
        )
        recoveryDebounceJob = lifecycleScope.launch {
            delay(RECOVERY_DEBOUNCE_MS)
            storage.saveRecoverySnapshot(snapshot)
        }
    }

    private fun flushDirtyDocumentToRecoveryAsync() {
        val doc = activeDocument ?: return
        if (!doc.isDirty) return
        recoveryDebounceJob?.cancel()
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
                        doc.isDirty = false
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
        if (currentMode == DocumentMode.READ) {
            readerView.captureScrollAnchor()?.let { doc.lastAnchor = it }
        }
        val anchor = doc.lastAnchor
        (application as? LinumApplication)?.appIoScope?.launch {
            storage.updateRecentAnchor(uriString, anchor)
        }
    }

    private fun closeActiveDocumentToWorkspace() {
        flushActiveAnchorAsync()
        hideKeyboard()
        recoveryDebounceJob?.cancel()
        statusUpdateJob?.cancel()
        readerRenderJob?.cancel()
        readerView.submitBlocks(emptyList())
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

        private val OPEN_DOCUMENT_MIME_TYPES: Array<String> = arrayOf(
            "text/markdown",
            "text/x-markdown",
            "text/plain",
            "*/*"
        )
    }
}
