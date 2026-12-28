package com.recompboy.ui

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.recompboy.storage.SafStorage
import java.util.concurrent.Executor

/** Both entry points use the system picker and the same per-ROM replacement policy. */
internal fun mapProfilePrompt(context: Context, pick: (Array<String>) -> Unit) =
    AlertDialog.Builder(context)
        .setTitle("Import map profile")
        .setMessage("Recomp Boy generates stage maps on this device for supported ROMs. " +
            "Importing JSON for this exact revision overrides automatic mapping and replaces any " +
            "previous import in your Data folder. Your explored areas are kept.")
        .setPositiveButton("Choose JSON") { _, _ ->
            pick(arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
        .setNegativeButton("Cancel", null)

internal fun importMapProfile(
    storage: SafStorage, hash: String, uri: Uri, executor: Executor, progress: AlertDialog,
    onComplete: () -> Unit = {}
) {
    val view = progress.window!!.decorView
    executor.execute {
        val result = storage.importMapProfile(hash, uri)
        view.post {
            if (!progress.isShowing) return@post
            progress.dismiss()
            val message = result.fold(
                onSuccess = { "Map profile imported for $it." },
                onFailure = {
                    when (it) {
                        is IllegalArgumentException, is IllegalStateException -> it.message
                        else -> null
                    } ?: "Could not read the profile. Choose a UTF-8 JSON file and try again."
                }
            )
            Toast.makeText(view.context, message, Toast.LENGTH_LONG).show()
            onComplete()
        }
    }
}
