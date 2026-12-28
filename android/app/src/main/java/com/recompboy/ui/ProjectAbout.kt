package com.recompboy.ui

import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.IOException
import java.util.concurrent.Executor

internal fun AppCompatActivity.showProjectAbout(worker: Executor) {
    AlertDialog.Builder(this)
        .setTitle("Recomp Boy by zmolabs")
        .setMessage("Built on gb-recompiled by arcanite24.\n\n" +
            "An independent project with no affiliation with Nintendo, Libretro or RetroArch.")
        .setPositiveButton("Open-source licenses") { _, _ ->
            val names = assets.list("licenses").orEmpty().sortedBy {
                when (it) {
                    "LICENSE" -> "0"
                    "THIRD_PARTY_NOTICES.md" -> "1"
                    "BRANDING.md" -> "2"
                    else -> it.lowercase()
                }
            }
            val labels = names.map {
                when (it) {
                    "LICENSE" -> "Recomp Boy (MIT)"
                    "THIRD_PARTY_NOTICES.md" -> "Third-party notices and source links"
                    "BRANDING.md" -> "Artwork and branding"
                    else -> it.removeSuffix(".txt")
                }
            }.toTypedArray()
            AlertDialog.Builder(this).setTitle("Open-source licenses")
                .setItems(labels) { _, index ->
                    worker.execute {
                        val body = try {
                            assets.open("licenses/${names[index]}").bufferedReader().use { it.readText() }
                        } catch (_: IOException) {
                            "Could not open this notice."
                        }
                        runOnUiThread {
                            if (isDestroyed || isFinishing) return@runOnUiThread
                            val margin = (20 * resources.displayMetrics.density).toInt()
                            val document = TextView(this).apply {
                                text = body
                                setTextIsSelectable(true)
                                setPadding(margin, margin, margin, margin)
                            }
                            AlertDialog.Builder(this).setTitle(labels[index])
                                .setView(ScrollView(this).apply { addView(document) })
                                .setPositiveButton("Done", null).show()
                        }
                    }
                }
                .setNegativeButton("Close", null).show()
        }
        .setNegativeButton("Close", null).show()
}
