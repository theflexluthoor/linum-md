package app.linum.feature.workspace

import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import app.linum.core.model.FolderItem
import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument
import app.linum.core.model.RecoverySnapshot
import app.linum.feature.workspace.databinding.ItemActiveFolderHeaderBinding
import app.linum.feature.workspace.databinding.ItemFolderEntryBinding
import app.linum.feature.workspace.databinding.ItemFolderHistoryBinding
import app.linum.feature.workspace.databinding.ItemRecentDocumentBinding
import app.linum.feature.workspace.databinding.ItemWorkspaceActionsBinding
import app.linum.feature.workspace.databinding.ItemWorkspaceEmptyBinding
import app.linum.feature.workspace.databinding.ItemWorkspaceRecoveryBinding
import app.linum.feature.workspace.databinding.ItemWorkspaceSectionBinding

internal sealed interface WorkspaceRow {
    val stableId: String

    data class Actions(val activeFolderName: String?) : WorkspaceRow {
        override val stableId: String = "actions"
    }

    data class Recovery(val snapshot: RecoverySnapshot, val totalCount: Int) : WorkspaceRow {
        override val stableId: String = "recovery:${snapshot.key}"
    }

    data class ActiveFolderHeader(
        val folderName: String,
        val breadcrumbPath: String,
        val canNavigateUp: Boolean,
        val isLoading: Boolean,
        val errorKind: FolderErrorKind?,
        val isEmpty: Boolean
    ) : WorkspaceRow {
        override val stableId: String = "active_folder_header"
    }

    data class FolderEntry(val item: FolderItem) : WorkspaceRow {
        override val stableId: String = "entry:${item.uriString}"
    }

    data class SectionHeader(@param:StringRes val titleRes: Int) : WorkspaceRow {
        override val stableId: String = "section:$titleRes"
    }

    data class EmptyHint(@param:StringRes val messageRes: Int) : WorkspaceRow {
        override val stableId: String = "empty:$messageRes"
    }

    data class FolderHistory(val folder: PinnedFolder) : WorkspaceRow {
        override val stableId: String = "folder:${folder.treeUriString}"
    }

    data class RecentDoc(val document: RecentDocument) : WorkspaceRow {
        override val stableId: String = "recent:${document.uriString}"
    }
}

/**
 * Single virtualized [ListAdapter] rendering the entire Workspace screen with full ViewHolder
 * recycling even when browsing folders containing thousands of Markdown files.
 */
internal class WorkspaceListAdapter(private val callbacks: WorkspaceCallbacks) :
    ListAdapter<WorkspaceRow, RecyclerView.ViewHolder>(DIFF) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is WorkspaceRow.Actions -> TYPE_ACTIONS
        is WorkspaceRow.Recovery -> TYPE_RECOVERY
        is WorkspaceRow.ActiveFolderHeader -> TYPE_ACTIVE_FOLDER_HEADER
        is WorkspaceRow.FolderEntry -> TYPE_FOLDER_ENTRY
        is WorkspaceRow.SectionHeader -> TYPE_SECTION
        is WorkspaceRow.EmptyHint -> TYPE_EMPTY
        is WorkspaceRow.FolderHistory -> TYPE_FOLDER_HISTORY
        is WorkspaceRow.RecentDoc -> TYPE_RECENT_DOC
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_ACTIONS -> ActionsHolder(
                ItemWorkspaceActionsBinding.inflate(inflater, parent, false),
                callbacks
            )

            TYPE_RECOVERY -> RecoveryHolder(
                ItemWorkspaceRecoveryBinding.inflate(inflater, parent, false),
                callbacks
            )

            TYPE_ACTIVE_FOLDER_HEADER -> ActiveFolderHeaderHolder(
                ItemActiveFolderHeaderBinding.inflate(inflater, parent, false),
                callbacks
            )

            TYPE_FOLDER_ENTRY -> FolderEntryHolder(
                ItemFolderEntryBinding.inflate(inflater, parent, false),
                callbacks
            )

            TYPE_SECTION -> SectionHolder(ItemWorkspaceSectionBinding.inflate(inflater, parent, false))

            TYPE_EMPTY -> EmptyHolder(ItemWorkspaceEmptyBinding.inflate(inflater, parent, false))

            TYPE_FOLDER_HISTORY -> FolderHistoryHolder(
                ItemFolderHistoryBinding.inflate(inflater, parent, false),
                callbacks
            )

            TYPE_RECENT_DOC -> RecentDocHolder(
                ItemRecentDocumentBinding.inflate(inflater, parent, false),
                callbacks
            )

            else -> error("Unknown workspace viewType: $viewType")
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is WorkspaceRow.Actions -> (holder as ActionsHolder).bind(row)
            is WorkspaceRow.Recovery -> (holder as RecoveryHolder).bind(row)
            is WorkspaceRow.ActiveFolderHeader -> (holder as ActiveFolderHeaderHolder).bind(row)
            is WorkspaceRow.FolderEntry -> (holder as FolderEntryHolder).bind(row.item)
            is WorkspaceRow.SectionHeader -> (holder as SectionHolder).bind(row.titleRes)
            is WorkspaceRow.EmptyHint -> (holder as EmptyHolder).bind(row.messageRes)
            is WorkspaceRow.FolderHistory -> (holder as FolderHistoryHolder).bind(row.folder)
            is WorkspaceRow.RecentDoc -> (holder as RecentDocHolder).bind(row.document)
        }
    }

    private class ActionsHolder(
        private val binding: ItemWorkspaceActionsBinding,
        private val callbacks: WorkspaceCallbacks
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: WorkspaceRow.Actions) {
            binding.newDocumentButton.setOnClickListener {
                callbacks.onNewDocumentRequested(row.activeFolderName)
            }
            binding.openFileButton.setOnClickListener { callbacks.onOpenFileRequested() }
            binding.openFolderButton.setOnClickListener { callbacks.onOpenFolderRequested() }
        }
    }

    private class RecoveryHolder(
        private val binding: ItemWorkspaceRecoveryBinding,
        private val callbacks: WorkspaceCallbacks
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: WorkspaceRow.Recovery) {
            val ctx = binding.root.context
            binding.recoveryTitleText.text = if (row.totalCount > 1) {
                ctx.getString(R.string.workspace_recovery_title_many, row.totalCount)
            } else {
                ctx.getString(R.string.workspace_recovery_title)
            }
            binding.recoverySubtitleText.text = ctx.getString(
                R.string.workspace_recovery_subtitle,
                row.snapshot.displayName
            )
            binding.recoveryRestoreButton.setOnClickListener { callbacks.onRestoreRecovery(row.snapshot) }
            binding.recoveryDiscardButton.setOnClickListener { callbacks.onDiscardRecovery(row.snapshot) }
        }
    }

    private class ActiveFolderHeaderHolder(
        private val binding: ItemActiveFolderHeaderBinding,
        private val callbacks: WorkspaceCallbacks
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: WorkspaceRow.ActiveFolderHeader) {
            val ctx = binding.root.context
            binding.activeFolderNameText.text = row.folderName
            binding.activeFolderPathText.text = row.breadcrumbPath
            binding.folderUpButton.isVisible = row.canNavigateUp
            binding.folderUpButton.setOnClickListener { callbacks.onNavigateUpInFolder() }
            binding.newInFolderButton.setOnClickListener {
                callbacks.onNewDocumentRequested(row.folderName)
            }
            binding.closeActiveFolderButton.setOnClickListener { callbacks.onCloseActiveFolder() }

            val statusText = when {
                row.isLoading -> ctx.getString(R.string.workspace_active_folder_loading)

                row.errorKind == FolderErrorKind.PERMISSION_EXPIRED ->
                    ctx.getString(R.string.workspace_folder_error_permission)

                row.errorKind == FolderErrorKind.IO_FAILURE ->
                    ctx.getString(R.string.workspace_folder_error_io)

                row.isEmpty -> ctx.getString(R.string.workspace_active_folder_empty)

                else -> null
            }
            binding.activeFolderStatusText.isVisible = statusText != null
            if (statusText != null) {
                binding.activeFolderStatusText.text = statusText
            }
        }
    }

    private class FolderEntryHolder(
        private val binding: ItemFolderEntryBinding,
        private val callbacks: WorkspaceCallbacks
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: FolderItem) {
            val ctx = binding.root.context
            binding.entryIcon.setImageResource(
                if (item.isDirectory) R.drawable.ic_linum_folder else R.drawable.ic_linum_file
            )
            binding.entryNameText.text = item.displayName
            binding.entryMetaText.text = if (item.isDirectory) {
                ctx.getString(R.string.workspace_entry_subfolder)
            } else {
                Formatter.formatShortFileSize(ctx, item.sizeBytes)
            }
            binding.root.setOnClickListener { callbacks.onFolderEntryClicked(item) }
        }
    }

    private class SectionHolder(private val binding: ItemWorkspaceSectionBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(@StringRes titleRes: Int) {
            binding.sectionTitleText.setText(titleRes)
        }
    }

    private class EmptyHolder(private val binding: ItemWorkspaceEmptyBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(@StringRes messageRes: Int) {
            binding.emptyHintText.setText(messageRes)
        }
    }

    private class FolderHistoryHolder(
        private val binding: ItemFolderHistoryBinding,
        private val callbacks: WorkspaceCallbacks
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: PinnedFolder) {
            val ctx = binding.root.context
            binding.folderNameText.text = item.displayName
            binding.folderMetaText.text = ctx.getString(
                if (item.isPinned) {
                    R.string.workspace_folder_status_pinned
                } else {
                    R.string.workspace_folder_status_recent
                }
            )
            binding.pinFolderButton.setImageResource(
                if (item.isPinned) R.drawable.ic_linum_pin else R.drawable.ic_linum_pin_outline
            )
            binding.pinFolderButton.contentDescription = ctx.getString(
                if (item.isPinned) R.string.workspace_folder_unpin_cd else R.string.workspace_folder_pin_cd
            )
            binding.root.setOnClickListener { callbacks.onFolderHistorySelected(item) }
            binding.pinFolderButton.setOnClickListener { callbacks.onToggleFolderPin(item) }
            binding.removeFolderButton.setOnClickListener { callbacks.onRemoveFolder(item) }
        }
    }

    private class RecentDocHolder(
        private val binding: ItemRecentDocumentBinding,
        private val callbacks: WorkspaceCallbacks
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: RecentDocument) {
            val ctx = binding.root.context
            binding.recentTitleText.text = item.displayName
            binding.recentMetaText.text = item.parentFolderName
                ?: ctx.getString(R.string.workspace_recent_local_file)
            binding.root.setOnClickListener { callbacks.onRecentDocumentSelected(item) }
            binding.removeRecentButton.setOnClickListener { callbacks.onRemoveRecentDocument(item) }
        }
    }

    companion object {
        private const val TYPE_ACTIONS = 1
        private const val TYPE_RECOVERY = 2
        private const val TYPE_ACTIVE_FOLDER_HEADER = 3
        private const val TYPE_FOLDER_ENTRY = 4
        private const val TYPE_SECTION = 5
        private const val TYPE_EMPTY = 6
        private const val TYPE_FOLDER_HISTORY = 7
        private const val TYPE_RECENT_DOC = 8

        private val DIFF = object : DiffUtil.ItemCallback<WorkspaceRow>() {
            override fun areItemsTheSame(oldItem: WorkspaceRow, newItem: WorkspaceRow): Boolean =
                oldItem.stableId == newItem.stableId

            override fun areContentsTheSame(oldItem: WorkspaceRow, newItem: WorkspaceRow): Boolean = oldItem == newItem
        }
    }
}
