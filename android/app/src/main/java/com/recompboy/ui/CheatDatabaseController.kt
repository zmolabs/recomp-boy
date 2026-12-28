package com.recompboy.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.recompboy.R
import com.recompboy.storage.SafStorage
import java.util.concurrent.Executor

/** Pickers grant access for the import only. Refreshing a snapshot never edits the source. */
internal class CheatDatabaseController(
    private val activity: AppCompatActivity,
    private val storage: SafStorage,
    private val worker: Executor
) {
    private val database = storage.cheatDatabase
    private var progress: AlertDialog? = null
    private val folder = activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) importSelection(it, true)
    }
    private val zip = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) importSelection(it, false)
    }

    private fun summary(accepted: Int, skipped: Int): String {
        val files = activity.resources.getQuantityString(R.plurals.cheat_database_compatible, accepted, accepted)
        return "$files • $skipped skipped"
    }

    fun show() {
        val menu = PanelMenu(activity)
        val dialog = AlertDialog.Builder(activity).setTitle("Cheat database")
            .setView(menu).setNegativeButton("Close", null).create()
        val status = TextView(activity).apply {
            setText(R.string.cheat_database_checking)
            textSize = 15f
        }
        menu.header(status)
        menu.section("Import a local copy")
        menu.action(R.drawable.ic_folder, "Use existing folder",
            summary = "Choose your RetroArch cheats folder or a Game Boy system folder. Import again to refresh.") {
            dialog.dismiss()
            folder.launch(null)
        }
        menu.action(R.drawable.ic_bundle, "Import ZIP",
            summary = "Read compatible Game Boy and Game Boy Color files from a cheat collection.") {
            dialog.dismiss()
            zip.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
        }
        menu.section("Resources")
        menu.action(R.drawable.ic_load, "Get cheats",
            summary = "Open Libretro in your browser, download cheats.zip, then choose Import ZIP.") {
            browse("https://buildbot.libretro.com/assets/frontend/")
        }
        menu.action(R.drawable.ic_info, "About cheat collections") {
            AlertDialog.Builder(activity).setTitle("Cheat collections")
                .setMessage("Recomp Boy includes no cheat collection. Only import files you have permission to use. " +
                    "Imported files are indexed on this device. Assigned codes start off.\n\n" +
                    "The optional Libretro Database is maintained by libretro-database contributors " +
                    "under CC BY-SA 4.0. Recomp Boy is independent of Libretro and RetroArch.")
                .setNeutralButton("Source") { _, _ -> browse("https://github.com/libretro/libretro-database/tree/master/cht") }
                .setPositiveButton("License") { _, _ -> browse("https://creativecommons.org/licenses/by-sa/4.0/") }
                .setNegativeButton("Close", null).show()
        }
        dialog.show()
        worker.execute {
            val result = runCatching { database.readIndex() }
            val installed = database.installed
            activity.runOnUiThread {
                if (!dialog.isShowing || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                status.text = result.fold(
                    onSuccess = {
                        if (it.accepted == 0) "No database yet. You can still import individual .cht files in game settings."
                        else "${it.source} • ${summary(it.accepted, it.skipped)}"
                    },
                    onFailure = { "Could not read your database. Import it again or remove it." }
                )
                if (installed) {
                    menu.action(R.drawable.ic_exit, "Remove database") {
                        AlertDialog.Builder(activity).setTitle("Remove local database?")
                            .setMessage("Your original files and cheats already assigned to games will be kept.")
                            .setPositiveButton("Remove") { _, _ ->
                                dialog.dismiss()
                                runDatabaseAction("Removing database…") {
                                    database.clear()
                                    "Local database removed."
                                }
                            }
                            .setNegativeButton("Cancel", null).show()
                    }
                }
            }
        }
    }

    private fun browse(url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            AlertDialog.Builder(activity).setView(TextView(activity).apply {
                text = url
                setTextIsSelectable(true)
            }).setPositiveButton("Close", null).show()
        }
    }

    private fun importSelection(uri: Uri, isFolder: Boolean) {
        fun start() = runDatabaseAction("Indexing Game Boy cheats…") {
            val result = storage.importCheatDatabase(uri, isFolder) { count ->
                activity.runOnUiThread {
                    progress?.setMessage(activity.resources.getQuantityString(R.plurals.cheat_database_scanned, count, count))
                }
            }
            "${summary(result.accepted, result.skipped)}\n\n" +
                "New games can match automatically. For existing games, open Cheats → Find cheats in game settings."
        }
        if (!database.installed) return start()
        AlertDialog.Builder(activity).setTitle("Replace local database?")
            .setMessage("This replaces the searchable collection. Original files and cheats assigned to games stay unchanged.")
            .setPositiveButton("Replace") { _, _ -> start() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun runDatabaseAction(message: String, action: () -> String) {
        progress = AlertDialog.Builder(activity).setMessage(message).setCancelable(false).show()
        worker.execute {
            val result = runCatching(action)
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                progress?.dismiss()
                progress = null
                val body = result.getOrElse {
                    val reason = if (it is IllegalArgumentException) it.message else null
                    reason ?: "Could not read or update the database. Check the selected folder or ZIP and available storage."
                }
                AlertDialog.Builder(activity).setTitle(if (result.isSuccess) "Cheat database" else "Database unchanged")
                    .setMessage(body).setPositiveButton("Done", null).show()
            }
        }
    }

    fun destroy() {
        progress?.dismiss()
        progress = null
    }
}
