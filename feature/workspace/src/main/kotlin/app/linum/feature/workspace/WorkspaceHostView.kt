package app.linum.feature.workspace

import android.content.Context
import android.content.DialogInterface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import app.linum.core.model.FolderItem
import app.linum.core.model.MarkdownFileNames
import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument
import app.linum.core.model.RecoverySnapshot
import app.linum.feature.workspace.databinding.DialogNewMarkdownBinding
import app.linum.feature.workspace.databinding.ViewWorkspaceBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * User interaction callbacks emitted by [WorkspaceHostView].
 */
interface WorkspaceCallbacks {
    fun onNewDocumentRequested(activeFolderName: String?)
    fun onOpenFileRequested()
    fun onOpenFolderRequested()
    fun onFolderHistorySelected(folder: PinnedFolder)
    fun onToggleFolderPin(folder: PinnedFolder)
    fun onRemoveFolder(folder: PinnedFolder)
    fun onFolderEntryClicked(item: FolderItem)
    fun onNavigateUpInFolder()
    fun onCloseActiveFolder()
    fun onRecentDocumentSelected(document: RecentDocument)
    fun onRemoveRecentDocument(document: RecentDocument)
    fun onRestoreRecovery(snapshot: RecoverySnapshot)
    fun onDiscardRecovery(snapshot: RecoverySnapshot)
}

/**
 * Self-contained ViewBinding host for the virtualized Linum MD Workspace screen.
 */
class WorkspaceHostView(container: ViewGroup, callbacks: WorkspaceCallbacks) {
    private val binding: ViewWorkspaceBinding = ViewWorkspaceBinding.inflate(
        LayoutInflater.from(container.context),
        container,
        true
    )

    private val initialPaddingLeft: Int = binding.workspaceRecycler.paddingLeft
    private val initialPaddingTop: Int = binding.workspaceRecycler.paddingTop
    private val initialPaddingRight: Int = binding.workspaceRecycler.paddingRight
    private val initialPaddingBottom: Int = binding.workspaceRecycler.paddingBottom

    private val adapter = WorkspaceListAdapter(callbacks)

    val root: View
        get() = binding.root

    init {
        binding.workspaceRecycler.layoutManager = LinearLayoutManager(container.context)
        binding.workspaceRecycler.adapter = adapter
    }

    fun applyInsets(leftPx: Int, rightPx: Int, bottomPx: Int) {
        binding.workspaceRecycler.setPadding(
            initialPaddingLeft + leftPx,
            initialPaddingTop,
            initialPaddingRight + rightPx,
            initialPaddingBottom + bottomPx
        )
    }

    fun render(state: WorkspaceUiState) {
        val rows = ArrayList<WorkspaceRow>(16 + state.pinnedFolders.size + state.recentDocuments.size)
        rows.add(WorkspaceRow.Actions(state.activeFolder?.currentFolderName))

        val latestSnap = state.recoverySnapshots.firstOrNull()
        if (latestSnap != null) {
            rows.add(WorkspaceRow.Recovery(latestSnap, state.recoverySnapshots.size))
        }

        val active = state.activeFolder
        if (active != null) {
            rows.add(
                WorkspaceRow.ActiveFolderHeader(
                    folderName = active.currentFolderName,
                    breadcrumbPath = active.breadcrumbPath,
                    canNavigateUp = active.canNavigateUp,
                    isLoading = active.isLoading,
                    errorKind = active.errorKind,
                    isEmpty = !active.isLoading && active.errorKind == null && active.items.isEmpty()
                )
            )
            if (!active.isLoading && active.errorKind == null) {
                for (entry in active.items) {
                    rows.add(WorkspaceRow.FolderEntry(entry))
                }
            }
        }

        rows.add(WorkspaceRow.SectionHeader(R.string.workspace_section_folders))
        if (state.pinnedFolders.isEmpty()) {
            rows.add(WorkspaceRow.EmptyHint(R.string.workspace_folders_empty))
        } else {
            for (folder in state.pinnedFolders) {
                rows.add(WorkspaceRow.FolderHistory(folder))
            }
        }

        rows.add(WorkspaceRow.SectionHeader(R.string.workspace_section_recent))
        if (state.recentDocuments.isEmpty()) {
            rows.add(WorkspaceRow.EmptyHint(R.string.workspace_recent_empty))
        } else {
            for (doc in state.recentDocuments) {
                rows.add(WorkspaceRow.RecentDoc(doc))
            }
        }

        adapter.submitList(rows)
    }

    companion object {
        /**
         * Displays a calm, friendly Material dialog to name a new `.md` document with instant
         * filename normalization preview and keyboard Done support. Returns the shown [AlertDialog]
         * so callers can dismiss it cleanly on lifecycle teardown.
         */
        fun showNewMarkdownDialog(
            context: Context,
            activeFolderName: String?,
            onCreateInActiveFolder: (normalizedName: String) -> Unit,
            onChooseSystemLocation: (suggestedName: String) -> Unit
        ): AlertDialog {
            val dialogBinding = DialogNewMarkdownBinding.inflate(LayoutInflater.from(context))
            dialogBinding.newDocLocationText.text = if (activeFolderName != null) {
                context.getString(R.string.workspace_dialog_new_in_folder, activeFolderName)
            } else {
                context.getString(R.string.workspace_dialog_new_pick_location)
            }
            dialogBinding.newDocPreviewText.isVisible = false

            dialogBinding.newDocNameInput.doAfterTextChanged { editable ->
                val normalized = MarkdownFileNames.normalizeOrNull(editable?.toString().orEmpty())
                dialogBinding.newDocNameLayout.error = null
                dialogBinding.newDocPreviewText.isVisible = normalized != null
                if (normalized != null) {
                    dialogBinding.newDocPreviewText.text = context.getString(
                        R.string.workspace_dialog_new_preview,
                        normalized
                    )
                }
            }

            val builder = MaterialAlertDialogBuilder(context)
                .setTitle(R.string.workspace_dialog_new_title)
                .setView(dialogBinding.root)
                .setNegativeButton(R.string.workspace_dialog_cancel, null)

            if (activeFolderName != null) {
                builder.setPositiveButton(R.string.workspace_dialog_create_here, null)
                builder.setNeutralButton(R.string.workspace_dialog_choose_location, null)
            } else {
                builder.setPositiveButton(R.string.workspace_dialog_choose_location, null)
            }

            val dialog = builder.create()
            fun submitPrimary() {
                val raw = dialogBinding.newDocNameInput.text?.toString().orEmpty()
                val normalized = MarkdownFileNames.normalizeOrNull(raw)
                if (normalized == null) {
                    dialogBinding.newDocNameLayout.error =
                        context.getString(R.string.workspace_dialog_new_invalid)
                    return
                }
                dialog.dismiss()
                if (activeFolderName != null) {
                    onCreateInActiveFolder(normalized)
                } else {
                    onChooseSystemLocation(normalized)
                }
            }

            dialogBinding.newDocNameInput.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submitPrimary()
                    true
                } else {
                    false
                }
            }

            dialog.setOnShowListener {
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { submitPrimary() }
                if (activeFolderName != null) {
                    dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
                        val raw = dialogBinding.newDocNameInput.text?.toString().orEmpty()
                        val defaultName = context.getString(R.string.workspace_dialog_default_name)
                        val suggested = MarkdownFileNames.normalizeOrNull(raw) ?: defaultName
                        dialog.dismiss()
                        onChooseSystemLocation(suggested)
                    }
                }
            }
            dialog.show()
            return dialog
        }
    }
}
