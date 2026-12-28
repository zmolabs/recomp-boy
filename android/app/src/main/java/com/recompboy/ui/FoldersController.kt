package com.recompboy.ui

import android.net.Uri
import android.graphics.Typeface
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.recompboy.R
import com.recompboy.storage.CopyNaming
import com.recompboy.storage.CopyResult
import com.recompboy.storage.Folder
import com.recompboy.storage.SafStorage
import com.recompboy.storage.SaveSyncState
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

class FoldersController(
    private val activity: AppCompatActivity,
    private val storage: SafStorage,
    private val sourcesChanged: () -> Unit,
    private val refreshLibrary: () -> Unit
) {
    private val visible = listOf(Folder.DATA, Folder.GB, Folder.GBC, Folder.COPIES)
    private val syncExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "recomp-folders-sync").apply { isDaemon = true }
    }
    private var dialog: AlertDialog? = null
    private var conflictController: SaveConflictDialogController? = null
    private var wizardPickerCallback: ((Boolean) -> Unit)? = null

    /** Optional hook supplied by MainActivity so Data folder picks trigger internal migration. */
    var onRunMigration: ((showNoOpToast: Boolean, onComplete: () -> Unit) -> Unit)? = null

    /** Optional hook supplied by MainActivity so users can reopen the Folder Setup Wizard. */
    var onOpenSetupWizard: (() -> Unit)? = null

    // Stable per-row registrations survive activity recreation while the picker is open.
    private val pickers = Folder.entries.associateWith { folder ->
        activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            var succeeded = false
            if (uri != null) {
                try {
                    storage.selectFolder(folder, uri)
                    if (folder == Folder.DATA) refreshLibrary()
                    if (folder == Folder.GB || folder == Folder.GBC) sourcesChanged()
                    succeeded = true
                    Toast.makeText(activity, "${label(folder)} configured", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    android.util.Log.w("RecompSAF", "Failed to configure $folder", e)
                    val reason = if (folder == Folder.COPIES)
                        "Choose a writable shared folder outside app storage and separate from active saves."
                    else "Could not configure ${label(folder)}. Try another folder."
                    Toast.makeText(activity, reason, Toast.LENGTH_LONG).show()
                }
            }
            val callback = wizardPickerCallback
            if (callback != null) {
                wizardPickerCallback = null
                callback(succeeded)
            } else if (folder == Folder.DATA && succeeded && onRunMigration != null) {
                onRunMigration?.invoke(false) { show() }
            } else if (folder == Folder.COPIES) {
                showCopies()
            } else {
                show()
            }
        }
    }

    fun launchPickerForWizard(folder: Folder, onResult: (Boolean) -> Unit) {
        wizardPickerCallback = onResult
        pickers.getValue(folder).launch(current(folder))
    }

    fun notifySourcesChangedIfRom(folder: Folder) {
        if (folder == Folder.GB || folder == Folder.GBC) {
            sourcesChanged()
        }
    }

    private fun label(folder: Folder) = when (folder) {
        Folder.DATA -> "Data folder"
        Folder.GB -> "GB ROMs"
        Folder.GBC -> "GBC ROMs"
        Folder.COPIES -> "Save copies"
    }

    private fun current(folder: Folder) = storage.folders.selected(folder)?.let(Uri::parse)

    private fun folderName(uri: Uri): String {
        val id = uri.lastPathSegment ?: return uri.authority.orEmpty()
        if (uri.authority != "com.android.externalstorage.documents") return id
        val volume = if (id.substringBefore(':') == "primary") "Internal" else "SD / USB"
        return "$volume • ${id.substringAfter(':')}"
    }

    fun show() {
        dismiss()
        val inventory = storage.inspectInternalFallbackData()
        val menu = PanelMenu(activity)
        for (folder in visible) {
            val name = current(folder)?.let(::folderName)
                ?: if (folder == Folder.COPIES) "Off" else "Not configured"
            menu.action(R.drawable.ic_folder, label(folder), summary = name) {
                dismiss()
                change(folder)
            }
        }
        if (!inventory.isEmpty && onRunMigration != null) {
            menu.action(R.drawable.ic_load, "Migrate internal data", summary = "${inventory.totalFiles} file(s)") {
                dismiss()
                onRunMigration?.invoke(true) { show() }
            }
        }
        if (onOpenSetupWizard != null) {
            menu.action(R.drawable.ic_settings, "Folder setup wizard") {
                dismiss()
                onOpenSetupWizard?.invoke()
            }
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("Folders")
            .setView(menu)
            .setNegativeButton("Done", null)
            .show()
    }

    fun reconnect(folder: Folder) {
        pickers.getValue(folder).launch(current(folder))
    }

    private fun change(folder: Folder) {
        if (folder == Folder.COPIES) return showCopies()
        val uri = current(folder)
        val picker = pickers.getValue(folder)
        if (folder == Folder.DATA || uri == null) {
            picker.launch(uri)
            return
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle(label(folder))
            .setMessage(folderName(uri))
            .setPositiveButton("Change") { _, _ -> picker.launch(uri) }
            .setNeutralButton("Disconnect") { _, _ ->
                storage.folders.disconnect(folder)
                sourcesChanged()
                show()
            }
            .setNegativeButton("Cancel") { _, _ -> show() }
            .show()
    }

    private fun namingShortLabel(naming: CopyNaming) = when (naming) {
        CopyNaming.ROM_FILENAME -> "ROM filename"
        CopyNaming.CART_ID -> "Cartridge ID"
    }

    private fun namingSummaryLine(naming: CopyNaming) = when (naming) {
        CopyNaming.ROM_FILENAME -> "ROM filename (RetroArch / standard)"
        CopyNaming.CART_ID -> "Cartridge ID (Recomp Boy only)"
    }

    private fun formatSummaryLine(ext: String) = when (ext) {
        "sav" -> ".sav (Standalone / handhelds)"
        else -> ".srm (RetroArch default)"
    }

    private fun showCopies() {
        dismiss()
        val uri = current(Folder.COPIES)
        val connected = uri != null
        val pendingCount = storage.pendingCopies.size
        val retryLabel = if (pendingCount > 0) "Review & retry ($pendingCount)" else "Retry"
        val actions = mutableListOf(
            if (connected) "Change folder" else "Choose folder",
            "File naming • ${namingShortLabel(storage.copyNaming)}",
            "Format • .${storage.copyExtension}"
        )
        if (connected) actions.addAll(listOf("Copy existing saves", retryLabel, "Disconnect"))
        val inset = (20 * activity.resources.displayMetrics.density).toInt()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(inset, inset / 2, inset, inset / 2)
        }
        content.addView(TextView(activity).apply {
            text = "${uri?.let(::folderName) ?: "Off"}\n\n" +
                "Copies battery saves to a folder you can sync with Syncthing. " +
                "Match your other emulator or device’s file naming and extension so saves sync seamlessly.\n\n" +
                "• Naming: ${namingSummaryLine(storage.copyNaming)}\n" +
                "• Format: ${formatSummaryLine(storage.copyExtension)}" +
                if (connected) "\n\n${storage.copyStatus}" else ""
            setPadding(0, 0, 0, inset / 2)
        })
        actions.forEachIndexed { index, action ->
            content.addView(Button(activity).apply {
                text = action
                isAllCaps = false
                setOnClickListener {
                    dismiss()
                    when (index) {
                        0 -> pickers.getValue(Folder.COPIES).launch(uri)
                        1 -> chooseNaming()
                        2 -> chooseFormat()
                        3 -> waitForCopy(storage.copySaves(retry = false))
                        4 -> retryCopies()
                        5 -> {
                            storage.folders.disconnect(Folder.COPIES)
                            show()
                        }
                    }
                }
            })
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("Save copies")
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton("Done") { _, _ -> show() }
            .show()
    }

    private fun retryCopies() {
        val pending = storage.pendingCopies
        if (pending.isEmpty()) return waitForCopy(storage.copySaves(retry = true))
        if (pending.size == 1) {
            return inspectOrRetryCart(pending.single())
        }
        val target = storage.copyTarget
        val items = listOf("Retry all") + pending.map { id ->
            val entry = storage.getCartById(id, resolveRom = false)
            val title = entry?.title ?: id
            val fileName = target?.file(id, entry?.originalRomName.orEmpty()) ?: "$id.${storage.copyExtension}"
            "$title ($fileName)"
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("Review save copies")
            .setItems(items.toTypedArray()) { _, index ->
                if (index == 0) {
                    waitForCopy(storage.copySaves(retry = true))
                } else {
                    inspectOrRetryCart(pending[index - 1])
                }
            }
            .setNegativeButton("Cancel") { _, _ -> showCopies() }
            .show()
    }

    private fun inspectOrRetryCart(cartId: String) {
        val progress = AlertDialog.Builder(activity)
            .setMessage("Checking battery saves…")
            .setNegativeButton("Hide", null)
            .show()
        dialog = progress
        syncExecutor.execute {
            val state = storage.inspectSaveSync(cartId)
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing || !progress.isShowing) return@runOnUiThread
                progress.dismiss()
                if (dialog === progress) dialog = null
                when (state) {
                    is SaveSyncState.Conflict -> openConflictResolver(state.details)
                    else -> waitForCopy(storage.enqueueSaveCopy(cartId))
                }
            }
        }
    }

    private fun openConflictResolver(details: com.recompboy.storage.SaveConflictDetails) {
        conflictController?.dismiss()
        val controller = SaveConflictDialogController(
            activity = activity,
            storage = storage,
            mode = ConflictDialogMode.REVIEW,
            onResolved = {
                conflictController = null
                showCopies()
            },
            onCancelled = {
                conflictController = null
                showCopies()
            }
        )
        conflictController = controller
        controller.show(details)
    }

    private fun chooseNaming() {
        val density = activity.resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val ext = storage.copyExtension
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val group = RadioGroup(activity)
        val romBtn = RadioButton(activity).apply {
            id = android.view.View.generateViewId()
            text = "ROM filename (Recommended)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            isChecked = storage.copyNaming == CopyNaming.ROM_FILENAME
        }
        val romDesc = TextView(activity).apply {
            text = "Uses your original ROM’s filename (e.g. \"Example Game (USA).$ext\"). " +
                "Matches RetroArch, SameBoy, Gambatte, and other Recomp Boy devices. " +
                "Custom shelf titles do not affect the filename; legacy bundles without a ROM filename fall back to Cartridge ID."
            textSize = 12.5f
            setPadding((32 * density).toInt(), 0, 0, (12 * density).toInt())
        }
        val idBtn = RadioButton(activity).apply {
            id = android.view.View.generateViewId()
            text = "Cartridge ID (Recomp Boy only)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            isChecked = storage.copyNaming == CopyNaming.CART_ID
        }
        val idDesc = TextView(activity).apply {
            text = "Uses Recomp Boy’s internal ID and ROM hash (e.g. \"example_game-1234abcd.$ext\"). " +
                "Only matches other Recomp Boy installs; prevents collisions if two different ROM revisions share a filename."
            textSize = 12.5f
            setPadding((32 * density).toInt(), 0, 0, (10 * density).toInt())
        }
        group.addView(romBtn)
        group.addView(romDesc)
        group.addView(idBtn)
        group.addView(idDesc)
        container.addView(group)
        container.addView(TextView(activity).apply {
            text = "Changing naming only affects future copies. Existing files in your folder are left untouched."
            textSize = 12f
        })
        dialog = AlertDialog.Builder(activity)
            .setTitle("Save copy file naming")
            .setView(ScrollView(activity).apply { addView(container) })
            .setPositiveButton("Apply") { _, _ ->
                storage.copyNaming = if (group.checkedRadioButtonId == idBtn.id) {
                    CopyNaming.CART_ID
                } else {
                    CopyNaming.ROM_FILENAME
                }
                showCopies()
            }
            .setNegativeButton("Cancel") { _, _ -> showCopies() }
            .show()
    }

    private fun chooseFormat() {
        val density = activity.resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val group = RadioGroup(activity)
        val srmBtn = RadioButton(activity).apply {
            id = android.view.View.generateViewId()
            text = ".srm (RetroArch default)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            isChecked = storage.copyExtension == "srm"
        }
        val srmDesc = TextView(activity).apply {
            text = "Standard battery save extension used by most RetroArch cores (Gambatte, SameBoy, mGBA)."
            textSize = 12.5f
            setPadding((32 * density).toInt(), 0, 0, (12 * density).toInt())
        }
        val savBtn = RadioButton(activity).apply {
            id = android.view.View.generateViewId()
            text = ".sav (Standalone & handhelds)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            isChecked = storage.copyExtension == "sav"
        }
        val savDesc = TextView(activity).apply {
            text = "Used by standalone emulators, Analogue Pocket, OnionOS/Miyoo, and custom RetroArch setups."
            textSize = 12.5f
            setPadding((32 * density).toInt(), 0, 0, (10 * density).toInt())
        }
        group.addView(srmBtn)
        group.addView(srmDesc)
        group.addView(savBtn)
        group.addView(savDesc)
        container.addView(group)
        container.addView(TextView(activity).apply {
            text = "Changing format only affects future copies. Existing files in your folder are left untouched."
            textSize = 12f
        })
        dialog = AlertDialog.Builder(activity)
            .setTitle("Format for future copies")
            .setView(ScrollView(activity).apply { addView(container) })
            .setPositiveButton("Apply") { _, _ ->
                storage.copyExtension = if (group.checkedRadioButtonId == savBtn.id) "sav" else "srm"
                showCopies()
            }
            .setNegativeButton("Cancel") { _, _ -> showCopies() }
            .show()
    }

    private fun waitForCopy(job: CompletableFuture<CopyResult>?) {
        if (job == null) return showCopies()
        val progress = AlertDialog.Builder(activity)
            .setMessage("Checking battery saves…")
            .setNegativeButton("Hide", null)
            .show()
        dialog = progress
        job.thenAccept { result ->
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing || !progress.isShowing) return@runOnUiThread
                progress.dismiss()
                if (dialog === progress) dialog = null
                val conflict = result.conflict
                if (conflict == null) {
                    Toast.makeText(activity, result.message, Toast.LENGTH_LONG).show()
                    showCopies()
                } else {
                    inspectOrRetryCart(conflict.id)
                }
            }
        }
    }

    fun dismiss() {
        conflictController?.dismiss()
        conflictController = null
        dialog?.dismiss()
        dialog = null
    }

    fun destroy() {
        dismiss()
        syncExecutor.shutdownNow()
    }
}
