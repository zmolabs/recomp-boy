package com.recompboy.ui

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.KeyEvent
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.recompboy.R
import com.recompboy.storage.Folder
import com.recompboy.storage.InternalDataInventory
import com.recompboy.storage.InternalMigrationConflict
import com.recompboy.storage.InternalMigrationReport
import com.recompboy.storage.MigrationCategory
import com.recompboy.storage.MigrationConflictChoice
import com.recompboy.storage.SafStorage
import com.recompboy.storage.SaveTarget
import com.recompboy.storage.SaveTransferCodec
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Manages the mandatory first-run Folder Setup Wizard, revoked Data folder Reconnect gate,
 * and automatic internal-to-SAF migration with per-file conflict resolution.
 */
class FolderSetupWizardController(
    private val activity: AppCompatActivity,
    private val storage: SafStorage,
    private val folders: FoldersController,
    private val onSetupReady: () -> Unit,
    private val onExitApp: () -> Unit,
    private val onMigrationDismissed: () -> Unit = {}
) {
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "recomp-folder-migration").apply { isDaemon = true }
    }
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val colorBg = Color.rgb(248, 247, 242)
    private val colorCard = Color.WHITE
    private val colorCardBorder = Color.rgb(212, 210, 200)
    private val colorInk = Color.rgb(49, 49, 67)
    private val colorMuted = Color.rgb(98, 100, 118)
    private val colorBerry = Color.rgb(149, 32, 75)
    private val colorFocus = Color.rgb(40, 87, 117)
    private val colorReady = Color.rgb(31, 111, 74)

    private var wizardDialog: Dialog? = null
    private var migrationDialog: AlertDialog? = null
    private var wizardMandatory = false
    private var pickerInFlight = false

    val isShowing: Boolean
        get() = pickerInFlight || wizardDialog?.isShowing == true || migrationDialog?.isShowing == true

    fun isDataFolderReady(): Boolean =
        storage.getSafRootUri() != null && storage.resolveSaveTarget() is SaveTarget.Saf

    fun showFirstRunWizard(mandatory: Boolean = true) {
        if (wizardDialog?.isShowing == true) {
            wizardMandatory = mandatory
            renderWizard(wizardDialog!!)
            return
        }
        dismissMigrationDialog()
        wizardMandatory = mandatory

        val panel = Dialog(activity)
        wizardDialog = panel
        panel.requestWindowFeature(Window.FEATURE_NO_TITLE)
        panel.setCancelable(false)
        panel.setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_BACK && keyCode != KeyEvent.KEYCODE_BUTTON_B) {
                return@setOnKeyListener false
            }
            if (event.action == KeyEvent.ACTION_UP) {
                if (wizardMandatory && !isDataFolderReady()) {
                    onExitApp()
                } else {
                    panel.dismiss()
                    onSetupReady()
                }
            }
            true
        }
        panel.setOnDismissListener {
            if (wizardDialog === panel) {
                wizardDialog = null
            }
        }

        renderWizard(panel)
        panel.show()
        val width = activity.panelWidth(dp(640))
        panel.window?.setLayout(width, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    fun showReconnectDataGate(reason: String) {
        if (wizardDialog?.isShowing == true) return
        dismissMigrationDialog()
        wizardMandatory = true

        val panel = Dialog(activity)
        wizardDialog = panel
        panel.requestWindowFeature(Window.FEATURE_NO_TITLE)
        panel.setCancelable(false)
        panel.setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_BACK && keyCode != KeyEvent.KEYCODE_BUTTON_B) {
                return@setOnKeyListener false
            }
            if (event.action == KeyEvent.ACTION_UP) {
                if (!isDataFolderReady()) onExitApp() else {
                    panel.dismiss()
                    onSetupReady()
                }
            }
            true
        }
        panel.setOnDismissListener {
            if (wizardDialog === panel) {
                wizardDialog = null
            }
        }

        renderReconnect(panel, reason)
        panel.show()
        val width = activity.panelWidth(dp(600))
        panel.window?.setLayout(width, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    fun showPendingMigrationPrompt(inventory: InternalDataInventory) {
        if (isShowing || inventory.isEmpty) return
        val summary = formatInventorySummary(inventory)
        val dlg = AlertDialog.Builder(activity)
            .setTitle(R.string.migration_prompt_title)
            .setMessage(activity.getString(R.string.migration_prompt_message, summary))
            .setPositiveButton(R.string.migration_action_migrate) { _, _ ->
                migrationDialog = null
                runMigrationIfNeeded(showNoOpToast = false) { onSetupReady() }
            }
            .setNegativeButton(R.string.migration_action_later) { _, _ ->
                migrationDialog = null
                onMigrationDismissed()
            }
            .setOnCancelListener {
                migrationDialog = null
                onMigrationDismissed()
            }
            .show()
        migrationDialog = dlg
    }

    /**
     * Runs internal-to-SAF migration off the UI thread if any files exist under
     * `fallback_saves`, `fallback_states`, or `fallback_cheats`, stepping through
     * any byte conflicts before invoking [onComplete].
     */
    fun runMigrationIfNeeded(showNoOpToast: Boolean = false, onComplete: () -> Unit = {}) {
        val inventory = storage.inspectInternalFallbackData()
        if (inventory.isEmpty) {
            if (showNoOpToast) {
                Toast.makeText(activity, R.string.migration_nothing_to_migrate, Toast.LENGTH_SHORT).show()
            }
            onComplete()
            return
        }
        if (!isDataFolderReady()) {
            Toast.makeText(activity, R.string.migration_requires_data_folder, Toast.LENGTH_LONG).show()
            onComplete()
            return
        }

        dismissMigrationDialog()
        val progress = AlertDialog.Builder(activity)
            .setTitle(R.string.migration_progress_title)
            .setMessage(activity.getString(R.string.migration_progress_message, formatInventorySummary(inventory)))
            .setCancelable(false)
            .show()
        migrationDialog = progress

        worker.execute {
            val result = storage.migrateInternalDataToSaf()
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (migrationDialog === progress) {
                    progress.dismiss()
                    migrationDialog = null
                }
                result.onFailure { err ->
                    Toast.makeText(
                        activity,
                        err.message ?: activity.getString(R.string.migration_failed_generic),
                        Toast.LENGTH_LONG
                    ).show()
                    onComplete()
                }.onSuccess { report ->
                    if (report.conflicts.isNotEmpty()) {
                        stepThroughConflicts(report, index = 0, resolvedCount = 0, skippedCount = 0, onComplete = onComplete)
                    } else {
                        showMigrationFinishToast(report, resolvedConflicts = 0, skippedConflicts = 0)
                        onComplete()
                    }
                }
            }
        }
    }

    private fun stepThroughConflicts(
        report: InternalMigrationReport,
        index: Int,
        resolvedCount: Int,
        skippedCount: Int,
        onComplete: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (index >= report.conflicts.size) {
            showMigrationFinishToast(report, resolvedCount, skippedCount)
            onComplete()
            return
        }
        val conflict = report.conflicts[index]
        val catLabel = when (conflict.category) {
            MigrationCategory.SAVE -> "Battery save"
            MigrationCategory.STATE -> "Save state"
            MigrationCategory.CHEAT -> "Cheats"
        }
        val displayTitle = storage.getCartById(conflict.cartIdHint, resolveRom = false)?.title
            ?: conflict.cartIdHint
        val fileLabel = if (conflict.subDir.isNotEmpty()) "${conflict.subDir}/${conflict.fileName}" else conflict.fileName

        val message = buildString {
            append("$catLabel conflict (${index + 1} of ${report.conflicts.size})\n")
            append("$displayTitle • $fileLabel\n\n")
            append("App Storage (Internal):\n")
            append("  ${formatTimestamp(conflict.internalLastModifiedMs)} • ${SaveTransferCodec.formatByteSize(conflict.internalSizeBytes)}\n")
            append("  SHA-256: ${conflict.internalSha256.take(8)}\n\n")
            append("Data Folder (SAF):\n")
            append("  ${formatTimestamp(conflict.safLastModifiedMs)} • ${SaveTransferCodec.formatByteSize(conflict.safSizeBytes)}\n")
            append("  SHA-256: ${conflict.safSha256.take(8)}\n\n")
            append("Choose which copy to keep in your Data folder.")
        }

        fun applyChoice(choice: MigrationConflictChoice) {
            migrationDialog = null
            if (choice == MigrationConflictChoice.SKIP) {
                stepThroughConflicts(report, index + 1, resolvedCount, skippedCount + 1, onComplete)
                return
            }
            val busyDlg = AlertDialog.Builder(activity)
                .setMessage("Applying choice for ${conflict.fileName}…")
                .setCancelable(false)
                .show()
            migrationDialog = busyDlg
            worker.execute {
                val res = storage.resolveInternalMigrationConflict(conflict, choice)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (migrationDialog === busyDlg) {
                        busyDlg.dismiss()
                        migrationDialog = null
                    }
                    res.onFailure { err ->
                        Toast.makeText(activity, err.message ?: "Could not resolve conflict.", Toast.LENGTH_LONG).show()
                        stepThroughConflicts(report, index + 1, resolvedCount, skippedCount + 1, onComplete)
                    }.onSuccess {
                        stepThroughConflicts(report, index + 1, resolvedCount + 1, skippedCount, onComplete)
                    }
                }
            }
        }

        val dlg = AlertDialog.Builder(activity)
            .setTitle(R.string.migration_conflict_title)
            .setMessage(message)
            .setPositiveButton(R.string.migration_choice_keep_saf) { _, _ ->
                applyChoice(MigrationConflictChoice.KEEP_SAF)
            }
            .setNeutralButton(R.string.migration_choice_use_internal) { _, _ ->
                applyChoice(MigrationConflictChoice.USE_INTERNAL)
            }
            .setNegativeButton(R.string.migration_choice_skip) { _, _ ->
                applyChoice(MigrationConflictChoice.SKIP)
            }
            .setCancelable(false)
            .show()
        migrationDialog = dlg
    }

    private fun showMigrationFinishToast(
        report: InternalMigrationReport,
        resolvedConflicts: Int,
        skippedConflicts: Int
    ) {
        val moved = report.migratedCount + resolvedConflicts
        val parts = mutableListOf<String>()
        if (moved > 0) parts.add("migrated $moved file(s)")
        if (report.alreadyUpToDateCount > 0) parts.add("${report.alreadyUpToDateCount} already up to date")
        if (skippedConflicts > 0) parts.add("$skippedConflicts skipped")
        if (report.failures.isNotEmpty()) parts.add("${report.failures.size} failed")
        val text = if (parts.isEmpty()) {
            activity.getString(R.string.migration_complete_default)
        } else {
            "Data migration: ${parts.joinToString(", ")}."
        }
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
    }

    private fun renderWizard(panel: Dialog) {
        val dataReady = isDataFolderReady()
        val inventory = storage.inspectInternalFallbackData()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorBg)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.setup_wizard_title)
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorInk)
        })

        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.setup_wizard_subtitle)
            textSize = 13.5f
            setTextColor(colorMuted)
            setPadding(0, dp(4), 0, dp(10))
        })

        // Section 1: Mandatory Data folder card
        val dataCard = makeCard()
        val dataHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dataHeader.addView(TextView(activity).apply {
            text = activity.getString(R.string.setup_wizard_data_heading)
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorInk)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        dataHeader.addView(makeChip(
            text = if (dataReady) "Ready" else "Required",
            bgColor = if (dataReady) colorReady else colorBerry
        ))
        dataCard.addView(dataHeader)

        dataCard.addView(TextView(activity).apply {
            text = activity.getString(R.string.setup_wizard_data_desc)
            textSize = 12.5f
            setTextColor(colorMuted)
            setPadding(0, dp(4), 0, dp(4))
        })

        val dataUri = storage.folders.selected(Folder.DATA)?.let(Uri::parse)
        dataCard.addView(TextView(activity).apply {
            text = if (dataReady && dataUri != null) {
                "Selected: ${formatFolderName(dataUri)}"
            } else {
                "Not selected yet"
            }
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(if (dataReady) colorReady else colorBerry)
            setPadding(0, 0, 0, dp(6))
        })

        if (!inventory.isEmpty) {
            dataCard.addView(TextView(activity).apply {
                text = activity.getString(R.string.setup_wizard_migration_notice, formatInventorySummary(inventory))
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorFocus)
                setPadding(0, 0, 0, dp(6))
            })
        }

        val chooseDataBtn = makeButton(
            label = if (dataReady) "Change Data folder" else "Choose Data folder",
            accent = !dataReady,
            enabled = true
        ) {
            launchPickerFromWizard(Folder.DATA) { succeeded ->
                if (succeeded) {
                    runMigrationIfNeeded(showNoOpToast = false) {
                        if (wizardDialog === panel && panel.isShowing) {
                            renderWizard(panel)
                        }
                    }
                } else if (wizardDialog === panel && panel.isShowing) {
                    renderWizard(panel)
                }
            }
        }
        dataCard.addView(chooseDataBtn)
        root.addView(dataCard)

        // Section 2: Optional folders card
        val optCard = makeCard()
        optCard.addView(TextView(activity).apply {
            text = activity.getString(R.string.setup_wizard_optional_heading)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorInk)
        })
        optCard.addView(TextView(activity).apply {
            text = activity.getString(R.string.setup_wizard_optional_desc)
            textSize = 12.5f
            setTextColor(colorMuted)
            setPadding(0, dp(2), 0, dp(8))
        })

        val optionalFolders = listOf(
            Folder.GB to "GB ROMs",
            Folder.GBC to "GBC ROMs",
            Folder.COPIES to "Save copies (Syncthing)"
        )
        for ((folder, title) in optionalFolders) {
            val selectedUri = storage.folders.selected(folder)?.let(Uri::parse)
            val status = selectedUri?.let(::formatFolderName) ?: "Optional • Not set"
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(6))
            }
            val labelBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            labelBox.addView(TextView(activity).apply {
                text = title
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorInk)
            })
            labelBox.addView(TextView(activity).apply {
                text = status
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(colorMuted)
            })
            row.addView(labelBox)

            row.addView(makeButton(
                label = if (selectedUri == null) "Choose" else "Change",
                accent = false,
                enabled = true
            ) {
                launchPickerFromWizard(folder) {
                    if (wizardDialog === panel && panel.isShowing) {
                        renderWizard(panel)
                    }
                }
            })

            if (selectedUri != null) {
                row.addView(makeButton(
                    label = "Clear",
                    accent = false,
                    enabled = true
                ) {
                    storage.folders.disconnect(folder)
                    folders.notifySourcesChangedIfRom(folder)
                    renderWizard(panel)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                })
            }
            optCard.addView(row)
        }
        root.addView(optCard)

        // Footer: Exit (if mandatory & not ready) + Continue
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(4), 0, 0)
        }
        if (wizardMandatory && !dataReady) {
            footer.addView(makeButton("Exit", accent = false, enabled = true) {
                onExitApp()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            })
        }
        val continueBtn = makeButton(
            label = activity.getString(R.string.setup_wizard_continue),
            accent = dataReady,
            enabled = dataReady
        ) {
            panel.dismiss()
            onSetupReady()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        footer.addView(continueBtn)
        root.addView(footer)

        panel.setContentView(ScrollView(activity).apply { addView(root) })
        if (dataReady) continueBtn.requestFocus() else chooseDataBtn.requestFocus()
    }

    private fun renderReconnect(panel: Dialog, reason: String) {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorBg)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.reconnect_data_title)
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorInk)
        })
        root.addView(TextView(activity).apply {
            text = reason
            textSize = 13.5f
            setTextColor(colorMuted)
            setPadding(0, dp(6), 0, dp(12))
        })

        val reconnectBtn = makeButton(
            label = activity.getString(R.string.reconnect_data_action),
            accent = true,
            enabled = true
        ) {
            launchPickerFromWizard(Folder.DATA) { succeeded ->
                if (succeeded && isDataFolderReady()) {
                    runMigrationIfNeeded(showNoOpToast = false) {
                        if (wizardDialog === panel) {
                            panel.dismiss()
                        }
                        onSetupReady()
                    }
                } else if (wizardDialog === panel && panel.isShowing) {
                    renderReconnect(panel, reason)
                }
            }
        }
        root.addView(reconnectBtn)

        root.addView(makeButton("Exit", accent = false, enabled = true) {
            onExitApp()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })

        panel.setContentView(ScrollView(activity).apply { addView(root) })
        reconnectBtn.requestFocus()
    }

    private fun launchPickerFromWizard(folder: Folder, onResult: (Boolean) -> Unit) {
        pickerInFlight = true
        folders.launchPickerForWizard(folder) { succeeded ->
            pickerInFlight = false
            onResult(succeeded)
        }
    }

    private fun makeCard(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(colorCard)
            setStroke(dp(1), colorCardBorder)
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(10)
        }
    }

    private fun makeChip(text: String, bgColor: Int): TextView = TextView(activity).apply {
        this.text = text
        textSize = 11.5f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(6).toFloat()
            setColor(bgColor)
        }
        setPadding(dp(8), dp(2), dp(8), dp(2))
    }

    private fun makeButton(label: String, accent: Boolean, enabled: Boolean, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            isEnabled = enabled
            setTextColor(if (enabled) Color.WHITE else Color.rgb(190, 190, 200))
            val baseColor = when {
                !enabled -> Color.rgb(120, 122, 134)
                accent -> colorBerry
                else -> Color.rgb(66, 68, 92)
            }
            backgroundTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                intArrayOf(colorFocus, colorFocus, baseColor)
            )
            setOnClickListener { onClick() }
        }

    private fun formatFolderName(uri: Uri): String {
        val id = uri.lastPathSegment ?: return uri.authority.orEmpty()
        if (uri.authority != "com.android.externalstorage.documents") return id
        val volume = if (id.substringBefore(':') == "primary") "Internal" else "SD / USB"
        return "$volume • ${id.substringAfter(':')}"
    }

    private fun formatInventorySummary(inv: InternalDataInventory): String {
        val parts = mutableListOf<String>()
        if (inv.saveFiles > 0) parts.add("${inv.saveFiles} save file(s)")
        if (inv.stateFiles > 0) parts.add("${inv.stateFiles} state file(s)")
        if (inv.cheatFiles > 0) parts.add("${inv.cheatFiles} cheat file(s)")
        return parts.joinToString(", ").ifEmpty { "0 files" }
    }

    private fun formatTimestamp(ms: Long?): String {
        if (ms == null || ms <= 0L) return "Unknown time"
        return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))
    }

    private fun dismissMigrationDialog() {
        migrationDialog?.dismiss()
        migrationDialog = null
    }

    fun dismiss() {
        pickerInFlight = false
        dismissMigrationDialog()
        wizardDialog?.dismiss()
        wizardDialog = null
    }

    fun destroy() {
        dismiss()
        worker.shutdownNow()
    }
}
