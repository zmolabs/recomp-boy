package com.recompboy.ui

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Parcelable
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.os.BundleCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import com.recompboy.storage.*
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

class RomBrowserController(
    private val activity: AppCompatActivity,
    private val preferences: FolderPreferences,
    private val folders: FoldersController,
    private val browse: () -> Unit,
    private val preview: (Uri, String) -> Unit
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val cache = RomFolderCache()
    private val resolver = activity.contentResolver
    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private var signal: CancellationSignal? = null
    private var dialog: Dialog? = null
    private var selected = emptyList<RomRoot>()
    private var index: RomFolderIndex? = null
    private var system: Folder? = null
    private var pendingListState: Bundle? = null
    private val adapter = Games()
    private lateinit var list: ListView
    private lateinit var query: EditText
    private lateinit var count: TextView
    private lateinit var empty: TextView
    private lateinit var reconnect: Button
    private val ink = Color.rgb(49, 49, 67)
    private val berry = Color.rgb(149, 32, 75)

    private fun roots(): List<RomRoot> {
        val grants = resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
        return listOf(Folder.GB, Folder.GBC).mapNotNull { slot ->
            val raw = preferences.selected(slot) ?: return@mapNotNull null
            val uri = Uri.parse(raw)
            RomRoot(slot, raw, uri.authority.orEmpty(), DocumentsContract.getTreeDocumentId(uri), uri in grants)
        }
    }

    private fun cancelScan() {
        cache.cancel()
        signal?.cancel()
        signal = null
    }

    fun sourcesChanged() {
        cancelScan()
        cache.begin(emptyList())
        if (dialog != null) refresh(true)
    }

    fun onResume() {
        if (dialog != null && roots() != selected) refresh(true)
    }

    private fun refresh(force: Boolean) {
        cancelScan()
        selected = roots()
        val snapshot = selected
        if (!force) cache.get(snapshot)?.let { render(it); return }
        val ticket = cache.begin(snapshot)
        val cancel = CancellationSignal()
        signal = cancel
        render(null)
        worker.execute {
            val result = try {
                RomFolderIndex.scan(snapshot, { cancel.isCanceled }) { root, id ->
                    resolver.documentChildren(Uri.parse(root.tree), id, cancel)
                }
            } catch (_: CancellationException) {
                return@execute
            }
            activity.runOnUiThread {
                if (dialog == null || cancel.isCanceled || !cache.publish(ticket, result)) return@runOnUiThread
                signal = null
                render(result)
            }
        }
    }

    private fun render(result: RomFolderIndex?) {
        index = result
        val failed = result?.unavailable?.firstOrNull()
        reconnect.visibility = if (failed == null) View.GONE else View.VISIBLE
        if (failed != null) {
            reconnect.text = "$failed folder unavailable • Reconnect"
            reconnect.setOnClickListener { folders.reconnect(failed) }
        }
        filter()
        // The scan first renders an empty list. Restore scroll/selection only once rows arrive.
        if (result == null) return
        val savedList = pendingListState
        pendingListState = null
        if (adapter.count > 0) {
            if (savedList?.getBoolean("focused") == true || !query.hasFocus()) list.requestFocus()
            savedList?.let { BundleCompat.getParcelable(it, "position", Parcelable::class.java) }
                ?.let { list.onRestoreInstanceState(it) }
        }
    }

    private fun filter() {
        val rows = index?.search(query.text.toString(), system).orEmpty()
        count.text = when {
            index == null -> "Scanning…"
            rows.size == 1 -> "1 game"
            else -> "${rows.size} games"
        }
        empty.text = when {
            index == null -> "Reading folder names…"
            selected.isEmpty() -> "Choose your GB and GBC folders below, or browse files for a single game."
            query.text.isNotEmpty() -> "No matches. Clear the search or try fewer words."
            else -> "No games here. Check your folders for .gb, .gbc or .zip files and rescan."
        }
        adapter.rows = rows
        adapter.notifyDataSetChanged()
        list.setSelection(0)
    }

    private fun action(label: String, click: () -> Unit) = Button(activity).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { click() }
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(query.windowToken, 0)
    }

    fun saveState(): Bundle? {
        if (dialog?.isShowing != true) return null
        return Bundle().apply {
            putString("query", query.text.toString())
            putString("system", system?.name)
            putInt("cursor", query.selectionStart)
            putBoolean("editing", query.hasFocus())
            val insets = ViewCompat.getRootWindowInsets(query)
            putBoolean("keyboard", insets?.isVisible(WindowInsetsCompat.Type.ime()) == true)
            putBundle("list", pendingListState ?: Bundle().apply {
                putBoolean("focused", list.hasFocus())
                putParcelable("position", list.onSaveInstanceState())
            })
        }
    }

    fun show(state: Bundle? = null) {
        if (dialog != null) return
        val panel = Dialog(activity)
        dialog = panel
        panel.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setBackgroundColor(Color.rgb(248, 247, 242))
        }
        fun bar() = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            box.addView(this, -1, dp(48))
        }
        fun LinearLayout.flex(view: View) = addView(view, LinearLayout.LayoutParams(0, -1, 1f))
        val heading = bar()
        heading.flex(TextView(activity).apply {
            text = "Compile ROM"
            textSize = 21f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
        })
        count = TextView(activity).apply { setTextColor(berry); textSize = 15f }
        heading.addView(count)
        val search = bar()
        query = EditText(activity).apply {
            hint = "Search games"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            if (state != null) {
                setText(state.getString("query"))
                setSelection(state.getInt("cursor").coerceIn(0, length()))
            }
            setOnEditorActionListener { _, _, _ -> hideKeyboard(); list.requestFocus(); true }
        }
        search.flex(query)
        search.addView(action("Clear") { query.text.clear(); hideKeyboard(); list.requestFocus() }.apply {
            contentDescription = "Clear search"
        }, dp(66), -1)
        val tabs = bar()
        val filters = listOf(null, Folder.GB, Folder.GBC)
        fun select(value: Folder?) {
            pendingListState = null
            system = value
            filters.forEachIndexed { i, item ->
                tabs.getChildAt(i).apply {
                    isSelected = item == value
                    backgroundTintList = ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                        intArrayOf(Color.rgb(40, 87, 117), if (isSelected) berry else Color.rgb(77, 78, 105))
                    )
                }
            }
            filter()
        }
        for (value in filters) {
            tabs.flex(action(value?.name ?: "All") { select(value) }.apply { setTextColor(Color.WHITE) })
        }
        reconnect = action("Reconnect") {}
        box.addView(reconnect, -1, dp(48))
        empty = TextView(activity).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setTextColor(ink)
        }
        list = ListView(activity).apply {
            adapter = this@RomBrowserController.adapter
            selector = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), ColorDrawable(Color.rgb(235, 210, 220)))
                addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(Color.rgb(235, 210, 220)))
            }
            emptyView = empty
            setOnItemClickListener { _, _, position, _ ->
                val row = this@RomBrowserController.adapter.rows[position]
                hideKeyboard()
                val uri = DocumentsContract.buildDocumentUriUsingTree(Uri.parse(row.root.tree), row.document.id)
                preview(uri, row.document.name)
            }
        }
        box.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        box.addView(empty, LinearLayout.LayoutParams(-1, 0, 1f))
        val footer = bar()
        footer.flex(action("Folders") { folders.show() })
        footer.flex(action("Rescan") { refresh(true) })
        footer.flex(action("Browse files") { dismiss(); browse() })
        // On square handhelds the keyboard can take more than half the display.
        box.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val compact = bottom - top < minOf(dp(320), activity.resources.displayMetrics.heightPixels * 2 / 3)
            val visibility = if (compact) View.GONE else View.VISIBLE
            heading.visibility = visibility
            tabs.visibility = visibility
            footer.visibility = visibility
        }
        query.doAfterTextChanged {
            pendingListState = null
            filter()
        }
        panel.setContentView(box)
        panel.setOnKeyListener { _, key, event ->
            if (key != KeyEvent.KEYCODE_BACK && key != KeyEvent.KEYCODE_BUTTON_B) false else {
                if (event.action == KeyEvent.ACTION_UP) {
                    if (query.text.isNotEmpty()) {
                        query.text.clear()
                        list.requestFocus()
                    } else panel.dismiss()
                }
                true
            }
        }
        panel.setOnDismissListener {
            if (dialog === panel) {
                dialog = null
                cancelScan()
                index = null
                pendingListState = null
                adapter.rows = emptyList()
            }
        }
        val editing = state?.getBoolean("editing") == true
        panel.window?.setSoftInputMode(
            if (editing && state?.getBoolean("keyboard") == true) WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            else WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        )
        select(filters.firstOrNull { it?.name == state?.getString("system") })
        pendingListState = state?.getBundle("list")
        panel.show()
        panel.window?.setLayout(activity.panelWidth(dp(650), .96f), -1)
        if (editing) query.requestFocus() else footer.getChildAt(0).requestFocus()
        refresh(false)
    }

    fun dismiss() = dialog?.dismiss()

    fun destroy() {
        cancelScan()
        dialog?.dismiss()
        worker.shutdownNow()
    }

    private inner class Games : BaseAdapter() {
        var rows = emptyList<RomRow>()
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? LinearLayout ?: LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(9), dp(10), dp(9))
                addView(TextView(activity).apply {
                    setTextColor(ink)
                    textSize = 16f
                    setTypeface(null, Typeface.BOLD)
                })
                addView(TextView(activity).apply { setTextColor(berry); textSize = 13f })
            }
            val game = getItem(position)
            (row.getChildAt(0) as TextView).text = game.title
            (row.getChildAt(1) as TextView).text = buildString {
                append(game.system.name)
                if (game.format == "ZIP") append(" • ZIP")
                append("   •   ").append(game.path)
            }
            return row
        }
    }
}
