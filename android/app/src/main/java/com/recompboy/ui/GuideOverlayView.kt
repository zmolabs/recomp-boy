package com.recompboy.ui

import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.recompboy.R
import com.recompboy.guide.GuideBlock
import com.recompboy.guide.GuideBlockType
import com.recompboy.guide.GuideDocumentReader
import com.recompboy.guide.GuideFormat
import com.recompboy.guide.GuideSearchMatch
import com.recompboy.input.GuideNavAction
import com.recompboy.storage.AttachedGuide
import com.recompboy.storage.CartGuideLibrary
import com.recompboy.storage.GuidePosition
import com.recompboy.storage.GuideReaderPrefs
import com.recompboy.storage.GuideTextScale
import com.recompboy.storage.GuideWrapMode
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Memory-efficient, controller-first in-game guide reader overlay.
 *
 * Uses a virtualized [RecyclerView] backed by [GuideDocumentReader] (disk-backed
 * random-access blocks + bounded 64-block LRU) and [GuideBitmapCache] (RAM-class-aware
 * 4/8 MiB bitmap LRU). Zero WebView usage; tears down caches and recycles bitmaps
 * immediately when closed.
 */
class GuideOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    private val touchReader: Boolean = false
) : FrameLayout(context, attrs) {

    var onPrepareDialog: ((AlertDialog) -> Unit)? = null
    var onRequestDismiss: (() -> Unit)? = null
    var onOpenGuide: ((AttachedGuide) -> Result<GuideDocumentReader>)? = null
    var onSavePosition: ((guideId: String, position: GuidePosition) -> Unit)? = null
    var onPrefsChanged: ((GuideReaderPrefs) -> Unit)? = null
    var onAttachGuideRequested: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "recomp-guide-io").apply { isDaemon = true }
    }
    private val bitmapCache = GuideBitmapCache(context)

    private val openToken = AtomicInteger(0)
    private val searchCancelled = AtomicBoolean(false)

    private var library: CartGuideLibrary = CartGuideLibrary()
    private var activeGuide: AttachedGuide? = null
    private var activeReader: GuideDocumentReader? = null
    private var prefs: GuideReaderPrefs = GuideReaderPrefs()
    private var horizontalPanPx: Int = 0
    private var continuousScrollDir: Int = 0
    private var activeChildDialog: AlertDialog? = null

    // Active Find-in-Guide session
    private var searchQuery: String = ""
    private var searchMatches: List<GuideSearchMatch> = emptyList()
    private var searchMatchIdx: Int = -1

    // Views
    private val headerBar: LinearLayout
    private val btnPrevGuide: TextView
    private val titleText: TextView
    private val btnNextGuide: TextView
    private val badgeText: TextView
    private val progressText: TextView
    private val searchStrip: LinearLayout
    private val searchStatusText: TextView
    private val recyclerView: RecyclerView
    private val layoutManager: LinearLayoutManager
    private val loadingContainer: LinearLayout
    private val loadingLabel: TextView
    private val footerHintText: TextView
    private var panButtons: List<View> = emptyList()

    private val adapter = GuideBlockAdapter()

    private val stickScrollRunnable = object : Runnable {
        override fun run() {
            if (visibility != View.VISIBLE || continuousScrollDir == 0 || activeChildDialog?.isShowing == true) {
                return
            }
            val delta = (continuousScrollDir * (14f * density)).toInt()
            recyclerView.scrollBy(0, delta)
            updateProgressLabel()
            mainHandler.postDelayed(this, 16L)
        }
    }

    init {
        setBackgroundColor(if (touchReader) COLOR_BG or Color.BLACK else COLOR_BG)
        isClickable = true
        isFocusable = true

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // ---- Header Bar ----
        headerBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_HEADER_BG)
            val padH = dp(10)
            val padV = dp(if (touchReader) 4 else 8)
            setPadding(padH, padV, padH, padV)
        }

        btnPrevGuide = headerChip("◀") { switchGuideBy(-1) }
        btnNextGuide = headerChip("▶") { switchGuideBy(1) }

        titleText = TextView(context).apply {
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 14f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), 0, dp(6), 0)
            setOnClickListener {
                if (library.guides.size > 1) openSwitchGuideDialog() else openToolsDialog()
            }
        }

        badgeText = TextView(context).apply {
            setTextColor(COLOR_ACCENT)
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(4).toFloat()
                setColor(COLOR_CHIP_BG)
            }
        }

        progressText = TextView(context).apply {
            setTextColor(COLOR_TEXT_MUTED)
            textSize = 11.5f
            setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
            setPadding(dp(6), 0, dp(6), 0)
        }

        val btnToc = headerChip(context.getString(R.string.guide_btn_toc)) { openTocDialog() }
        val btnFind = headerChip(context.getString(R.string.guide_btn_find)) { openSearchDialog() }
        val btnTools = headerChip(context.getString(R.string.guide_btn_tools)) { openToolsDialog() }
        val btnClose = headerChip(context.getString(R.string.guide_btn_close), accent = true) {
            requestDismiss()
        }

        headerBar.addView(btnPrevGuide)
        headerBar.addView(
            titleText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        headerBar.addView(btnNextGuide)
        headerBar.addView(badgeText)
        headerBar.addView(progressText)
        val tools = listOf(btnToc, btnFind, btnTools, btnClose)
        if (!touchReader) tools.forEach { headerBar.addView(it) }
        root.addView(
            headerBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // ---- Search Matches Strip (hidden unless active) ----
        searchStrip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF23273A.toInt())
            setPadding(dp(10), dp(5), dp(10), dp(5))
            visibility = View.GONE
        }
        searchStatusText = TextView(context).apply {
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        searchStrip.addView(
            searchStatusText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        searchStrip.addView(headerChip("Prev") { stepSearchMatch(-1) })
        searchStrip.addView(headerChip("Next") { stepSearchMatch(1) })
        searchStrip.addView(headerChip("✕") { clearSearch() })
        root.addView(
            searchStrip,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // ---- Content Frame (Virtualized RecyclerView + Loading State) ----
        val contentFrame = FrameLayout(context)
        layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false)
        recyclerView = RecyclerView(context).apply {
            layoutManager = this@GuideOverlayView.layoutManager
            adapter = this@GuideOverlayView.adapter
            setItemViewCacheSize(2)
            recycledViewPool.setMaxRecycledViews(VIEW_TYPE_IMAGE, 2)
            recycledViewPool.setMaxRecycledViews(VIEW_TYPE_PREFORMATTED, 6)
            recycledViewPool.setMaxRecycledViews(VIEW_TYPE_PARAGRAPH, 6)
            recycledViewPool.setMaxRecycledViews(VIEW_TYPE_HEADING, 4)
            isVerticalScrollBarEnabled = true
            setPadding(dp(12), dp(8), dp(12), dp(24))
            clipToPadding = false
            isFocusable = false
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    updateProgressLabel()
                }
            })
        }
        contentFrame.addView(
            recyclerView,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        loadingContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            addView(ProgressBar(context))
        }
        loadingLabel = TextView(context).apply {
            setTextColor(COLOR_TEXT_MUTED)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(10), dp(20), 0)
            text = context.getString(R.string.guide_loading)
        }
        loadingContainer.addView(loadingLabel)
        contentFrame.addView(
            loadingContainer,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        root.addView(
            contentFrame,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // ---- Controller Hint Footer ----
        footerHintText = TextView(context).apply {
            setBackgroundColor(COLOR_HEADER_BG)
            setTextColor(COLOR_TEXT_MUTED)
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        root.addView(
            footerHintText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        if (touchReader) {
            footerHintText.visibility = View.GONE
            titleText.minHeight = dp(48)
            titleText.gravity = Gravity.CENTER_VERTICAL
            btnPrevGuide.contentDescription = "Previous guide"
            btnNextGuide.contentDescription = "Next guide"
            root.addView(LinearLayout(context).apply {
                setBackgroundColor(COLOR_HEADER_BG)
                setPadding(0, dp(4), dp(4), dp(4))
                panButtons = listOf(
                    headerChip("←") { handleHorizontalAction(-1) }.apply { contentDescription = "Pan left" },
                    headerChip("→") { handleHorizontalAction(1) }.apply { contentDescription = "Pan right" }
                )
                for (chip in panButtons + tools) {
                    addView(chip, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(4) })
                }
            })
        }
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        refreshFooterHint()
    }

    /**
     * Opens the guide overlay with [guideLibrary] and [readerPrefs], loading the active
     * (or [explicitGuideId]) guide off-thread and restoring its remembered scroll position.
     */
    fun openWithLibrary(
        guideLibrary: CartGuideLibrary,
        readerPrefs: GuideReaderPrefs,
        explicitGuideId: String? = null
    ) {
        library = guideLibrary
        prefs = readerPrefs
        horizontalPanPx = 0
        clearSearch()

        val target = guideLibrary.findById(explicitGuideId)
            ?: guideLibrary.resolveActiveGuide()
        if (target == null) {
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE
        requestFocus()
        loadGuideAsync(target)
    }

    /** Refreshes the in-memory guide library (e.g. after attaching another guide in-game). */
    fun updateLibrary(guideLibrary: CartGuideLibrary, openGuideId: String? = null) {
        library = guideLibrary
        refreshHeader()
        refreshFooterHint()
        if (openGuideId != null) {
            val target = guideLibrary.findById(openGuideId)
            if (target != null && target.id != activeGuide?.id) {
                persistCurrentPosition()
                loadGuideAsync(target)
            }
        }
    }

    /** Captures and persists current guide position immediately without closing the overlay. */
    fun saveCurrentPositionNow() {
        setContinuousVerticalScroll(0)
        persistCurrentPosition()
    }

    /** Captures current guide position, tears down reader & bitmaps, and hides the overlay. */
    fun closeOverlay() {
        setContinuousVerticalScroll(0)
        dismissActiveChildDialog()
        searchCancelled.set(true)
        openToken.incrementAndGet()
        persistCurrentPosition()
        releaseActiveDocument(recycleBitmaps = true)
        clearSearch()
        visibility = View.GONE
    }

    /** Releases bitmap memory cleanly under Android memory pressure. */
    fun onTrimMemory() {
        if (visibility != View.VISIBLE) {
            bitmapCache.clearAndRecycle()
        } else {
            bitmapCache.trimEvictOnly()
        }
    }

    /** Permanently shuts down background executors when host Activity is destroyed. */
    fun destroy() {
        closeOverlay()
        ioExecutor.shutdownNow()
        bitmapCache.shutdown()
    }

    fun captureCurrentPosition(): GuidePosition {
        val reader = activeReader ?: return activeGuide?.position ?: GuidePosition()
        val count = reader.blockCount
        if (count <= 0) return GuidePosition()
        val firstIdx = layoutManager.findFirstVisibleItemPosition().coerceIn(0, count - 1)
        val firstView = layoutManager.findViewByPosition(firstIdx)
        val offsetPx = firstView?.let { it.top - recyclerView.paddingTop } ?: 0
        val denom = max(1, count - 1)
        val percentTenths = ((firstIdx.toLong() * 1000L) / denom).toInt().coerceIn(0, 1000)
        return GuidePosition(
            blockIndex = firstIdx,
            offsetPx = offsetPx,
            percentTenths = percentTenths,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    fun setContinuousVerticalScroll(direction: Int) {
        val clamped = direction.coerceIn(-1, 1)
        if (clamped == continuousScrollDir) return
        continuousScrollDir = clamped
        mainHandler.removeCallbacks(stickScrollRunnable)
        if (clamped != 0 && visibility == View.VISIBLE) {
            mainHandler.postDelayed(stickScrollRunnable, 120L)
        }
    }

    fun handleNavAction(action: GuideNavAction) {
        if (visibility != View.VISIBLE) return
        if (activeChildDialog?.isShowing == true) return
        when (action) {
            GuideNavAction.SCROLL_UP -> scrollByFraction(-0.18f)
            GuideNavAction.SCROLL_DOWN -> scrollByFraction(0.18f)
            GuideNavAction.PAGE_UP -> scrollByFraction(-0.85f)
            GuideNavAction.PAGE_DOWN -> scrollByFraction(0.85f)
            GuideNavAction.PAN_LEFT -> handleHorizontalAction(-1)
            GuideNavAction.PAN_RIGHT -> handleHorizontalAction(1)
            GuideNavAction.PREV_GUIDE -> {
                if (library.guides.size > 1) switchGuideBy(-1) else jumpRelativeHeading(-1)
            }
            GuideNavAction.NEXT_GUIDE -> {
                if (library.guides.size > 1) switchGuideBy(1) else jumpRelativeHeading(1)
            }
            GuideNavAction.OPEN_TOC -> openTocDialog()
            GuideNavAction.OPEN_TOOLS -> openToolsDialog()
            GuideNavAction.ACTIVATE -> activateVisibleElement()
            GuideNavAction.DISMISS -> requestDismiss()
        }
    }

    private fun requestDismiss() {
        val cb = onRequestDismiss
        if (cb != null) {
            cb.invoke()
        } else {
            closeOverlay()
        }
    }

    private fun loadGuideAsync(guide: AttachedGuide) {
        val token = openToken.incrementAndGet()
        searchCancelled.set(true)
        clearSearch()
        releaseActiveDocument(recycleBitmaps = true)
        activeGuide = guide
        horizontalPanPx = 0
        refreshHeader()
        refreshFooterHint()
        loadingLabel.text = context.getString(R.string.guide_loading_named, guide.title)
        loadingContainer.visibility = View.VISIBLE
        recyclerView.visibility = View.INVISIBLE

        val opener = onOpenGuide
        if (opener == null) {
            loadingContainer.visibility = View.GONE
            return
        }

        ioExecutor.execute {
            val result = opener(guide)
            mainHandler.post {
                if (token != openToken.get() || visibility != View.VISIBLE) {
                    result.getOrNull()?.close()
                    return@post
                }
                loadingContainer.visibility = View.GONE
                result.onSuccess { reader ->
                    activeReader = reader
                    adapter.bindReader(reader)
                    recyclerView.visibility = View.VISIBLE
                    val targetIdx = guide.position.blockIndex.coerceIn(0, max(0, reader.blockCount - 1))
                    layoutManager.scrollToPositionWithOffset(targetIdx, guide.position.offsetPx)
                    recyclerView.post { updateProgressLabel() }
                    refreshHeader()
                    refreshFooterHint()
                }.onFailure { err ->
                    recyclerView.visibility = View.VISIBLE
                    Toast.makeText(
                        context,
                        err.message ?: context.getString(R.string.guide_open_failed),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun persistCurrentPosition() {
        val guide = activeGuide ?: return
        if (activeReader == null) return
        val pos = captureCurrentPosition()
        val updatedGuide = guide.copy(position = pos)
        activeGuide = updatedGuide
        library = library.copy(
            lastGuideId = guide.id,
            guides = library.guides.map { if (it.id == guide.id) updatedGuide else it }
        )
        onSavePosition?.invoke(guide.id, pos)
    }

    private fun releaseActiveDocument(recycleBitmaps: Boolean) {
        adapter.bindReader(null)
        recyclerView.recycledViewPool.clear()
        if (recycleBitmaps) {
            bitmapCache.clearAndRecycle()
        }
        val reader = activeReader
        activeReader = null
        if (reader != null) {
            runCatching { reader.close() }
        }
    }

    private fun switchGuideBy(delta: Int) {
        val guides = library.guides
        if (guides.size < 2) return
        persistCurrentPosition()
        val curIdx = guides.indexOfFirst { it.id == activeGuide?.id }.coerceAtLeast(0)
        val nextIdx = (curIdx + delta + guides.size) % guides.size
        loadGuideAsync(guides[nextIdx])
    }

    private fun scrollByFraction(fraction: Float) {
        val h = recyclerView.height.takeIf { it > 0 } ?: dp(400)
        val dy = (h * fraction).toInt()
        recyclerView.scrollBy(0, dy)
        updateProgressLabel()
    }

    private fun handleHorizontalAction(direction: Int) {
        if (prefs.wrapMode == GuideWrapMode.ASCII_PRESERVE) {
            val step = (recyclerView.width.takeIf { it > 0 } ?: dp(320)) / 4
            val maxPan = dp(640)
            val next = (horizontalPanPx + direction * step).coerceIn(0, maxPan)
            if (next != horizontalPanPx) {
                horizontalPanPx = next
                applyHorizontalPanToVisibleChildren()
            }
        } else {
            jumpRelativeHeading(direction)
        }
    }

    private fun applyHorizontalPanToVisibleChildren() {
        for (i in 0 until recyclerView.childCount) {
            val vh = recyclerView.getChildViewHolder(recyclerView.getChildAt(i))
            if (vh is PreformattedViewHolder) {
                vh.applyPan(horizontalPanPx)
            }
        }
    }

    private fun jumpRelativeHeading(direction: Int) {
        val reader = activeReader ?: return
        val toc = reader.toc
        if (toc.isEmpty()) {
            scrollByFraction(if (direction < 0) -0.85f else 0.85f)
            return
        }
        val cur = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        val target = if (direction > 0) {
            toc.firstOrNull { it.blockIndex > cur } ?: toc.last()
        } else {
            toc.lastOrNull { it.blockIndex < cur } ?: toc.first()
        }
        jumpToBlock(target.blockIndex)
        Toast.makeText(context, target.title, Toast.LENGTH_SHORT).show()
    }

    private fun jumpToBlock(blockIndex: Int) {
        val reader = activeReader ?: return
        val clamped = blockIndex.coerceIn(0, max(0, reader.blockCount - 1))
        layoutManager.scrollToPositionWithOffset(clamped, 0)
        recyclerView.post { updateProgressLabel() }
    }

    private fun activateVisibleElement() {
        val reader = activeReader ?: return
        val first = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        val last = layoutManager.findLastVisibleItemPosition().coerceAtMost(reader.blockCount - 1)
        if (first <= last) {
            for (i in first..last) {
                val block = runCatching { reader.readBlock(i) }.getOrNull() ?: continue
                if (block.type == GuideBlockType.IMAGE && prefs.showImages) {
                    val imgFile = reader.resolveImageFile(block.imageRelativePath)
                    if (imgFile != null) {
                        openImageViewerDialog(imgFile, block.text)
                        return
                    }
                }
            }
            for (i in first..last) {
                val block = runCatching { reader.readBlock(i) }.getOrNull() ?: continue
                val anchor = block.linkAnchor
                if (anchor != null) {
                    val target = reader.resolveAnchor(anchor)
                    if (target != null) {
                        jumpToBlock(target)
                        return
                    }
                }
            }
        }
        openTocDialog()
    }

    private fun openTocDialog() {
        val reader = activeReader ?: return
        val toc = reader.toc
        if (toc.isEmpty()) {
            Toast.makeText(context, R.string.guide_toc_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val curBlock = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        val currentTocIdx = toc.indexOfLast { it.blockIndex <= curBlock }.coerceAtLeast(0)
        val labels = Array(toc.size) { i ->
            val e = toc[i]
            val indent = "  ".repeat((e.level - 1).coerceIn(0, 3))
            val pct = ((e.blockIndex.toLong() * 100L) / max(1, reader.blockCount - 1)).toInt()
            "$indent${e.title}  (${pct}%)"
        }
        showModalDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.guide_toc_title)
                .setSingleChoiceItems(labels, currentTocIdx) { d, which ->
                    d.dismiss()
                    jumpToBlock(toc[which].blockIndex)
                }
                .setNegativeButton(R.string.game_settings_cancel, null)
        )
    }

    private fun openSwitchGuideDialog() {
        val guides = library.guides
        if (guides.isEmpty()) return
        val currentIdx = guides.indexOfFirst { it.id == activeGuide?.id }.coerceAtLeast(0)
        val labels = Array(guides.size) { i ->
            val g = guides[i]
            val pct = if (g.id == activeGuide?.id) captureCurrentPosition().percentRounded else g.position.percentRounded
            "${i + 1}. ${g.title}  [${g.format.badge} • ${pct}%]"
        }
        showModalDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.guide_switch_title)
                .setSingleChoiceItems(labels, currentIdx) { d, which ->
                    d.dismiss()
                    val chosen = guides[which]
                    if (chosen.id != activeGuide?.id) {
                        persistCurrentPosition()
                        loadGuideAsync(chosen)
                    }
                }
                .setNegativeButton(R.string.game_settings_cancel, null)
        )
    }

    private fun openSearchDialog() {
        val reader = activeReader ?: return
        val input = EditText(context).apply {
            hint = context.getString(R.string.guide_find_hint)
            setText(searchQuery)
            setSelection(text.length)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(4))
            addView(input)
        }
        val dialog = showModalDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.guide_find_title)
                .setView(box)
                .setPositiveButton(R.string.guide_btn_find) { _, _ ->
                    runStreamingSearch(reader, input.text.toString())
                }
                .setNegativeButton(R.string.game_settings_cancel, null)
        )
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                dialog.dismiss()
                runStreamingSearch(reader, input.text.toString())
                true
            } else {
                false
            }
        }
    }

    private fun runStreamingSearch(reader: GuideDocumentReader, query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            clearSearch()
            return
        }
        searchCancelled.set(false)
        val token = openToken.get()
        Toast.makeText(context, context.getString(R.string.guide_searching, q), Toast.LENGTH_SHORT).show()
        ioExecutor.execute {
            val matches = runCatching {
                reader.search(q, maxResults = 200, isCancelled = { searchCancelled.get() || token != openToken.get() })
            }.getOrDefault(emptyList())
            mainHandler.post {
                if (token != openToken.get() || visibility != View.VISIBLE) return@post
                if (matches.isEmpty()) {
                    clearSearch()
                    Toast.makeText(context, context.getString(R.string.guide_find_none, q), Toast.LENGTH_SHORT).show()
                    return@post
                }
                searchQuery = q
                searchMatches = matches
                searchMatchIdx = 0
                showSearchResultsDialog(q, matches)
                updateSearchStrip()
                jumpToBlock(matches[0].blockIndex)
            }
        }
    }

    private fun showSearchResultsDialog(query: String, matches: List<GuideSearchMatch>) {
        val reader = activeReader ?: return
        val labels = Array(matches.size) { i ->
            val m = matches[i]
            val pct = ((m.blockIndex.toLong() * 100L) / max(1, reader.blockCount - 1)).toInt()
            "(${pct}%) ${m.snippet}"
        }
        showModalDialog(
            AlertDialog.Builder(context)
                .setTitle(context.getString(R.string.guide_find_results_title, matches.size, query))
                .setItems(labels) { _, which ->
                    searchMatchIdx = which
                    updateSearchStrip()
                    jumpToBlock(matches[which].blockIndex)
                }
                .setNegativeButton(R.string.game_settings_done, null)
        )
    }

    private fun stepSearchMatch(delta: Int) {
        if (searchMatches.isEmpty()) return
        searchMatchIdx = (searchMatchIdx + delta + searchMatches.size) % searchMatches.size
        updateSearchStrip()
        jumpToBlock(searchMatches[searchMatchIdx].blockIndex)
    }

    private fun clearSearch() {
        searchQuery = ""
        searchMatches = emptyList()
        searchMatchIdx = -1
        searchStrip.visibility = View.GONE
    }

    private fun updateSearchStrip() {
        if (searchMatches.isEmpty()) {
            searchStrip.visibility = View.GONE
            return
        }
        searchStrip.visibility = View.VISIBLE
        searchStatusText.text = context.getString(
            R.string.guide_find_strip,
            searchMatchIdx + 1,
            searchMatches.size,
            searchQuery
        )
    }

    private fun openToolsDialog() {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (library.guides.size > 1) {
            items.add(context.getString(R.string.guide_tool_switch, library.guides.size) to { openSwitchGuideDialog() })
        }
        val tocLabel = if (touchReader) R.string.guide_toc_title else R.string.guide_tool_toc
        items.add(context.getString(tocLabel) to { openTocDialog() })
        items.add(context.getString(R.string.guide_tool_find) to { openSearchDialog() })
        items.add(context.getString(R.string.guide_tool_text_size, prefs.textScale.label) to { cycleTextSize() })
        items.add(context.getString(R.string.guide_tool_layout, prefs.wrapMode.label) to { toggleWrapMode() })
        if (activeGuide?.format == GuideFormat.HTML) {
            val imgState = if (prefs.showImages) "On" else "Off"
            items.add(context.getString(R.string.guide_tool_images, imgState) to { toggleShowImages() })
        }
        items.add(context.getString(R.string.guide_tool_jump_top) to { jumpToBlock(0) })
        items.add(context.getString(R.string.guide_tool_jump_bottom) to {
            activeReader?.let { jumpToBlock(it.blockCount - 1) }
        })
        items.add(context.getString(R.string.guide_tool_jump_percent) to { openJumpPercentDialog() })
        onAttachGuideRequested?.let { attach ->
            items.add(context.getString(R.string.guide_tool_attach) to { attach() })
        }
        val closeLabel = if (touchReader) R.string.guide_btn_close else R.string.guide_tool_close
        items.add(context.getString(closeLabel) to { requestDismiss() })

        showModalDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.guide_tools_title)
                .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                    items[which].second.invoke()
                }
                .setNegativeButton(R.string.game_settings_cancel, null)
        )
    }

    private fun cycleTextSize() {
        val scales = GuideTextScale.entries
        val next = scales[(scales.indexOf(prefs.textScale) + 1) % scales.size]
        applyPrefs(prefs.copy(textScale = next))
        Toast.makeText(context, context.getString(R.string.guide_tool_text_size, next.label), Toast.LENGTH_SHORT).show()
    }

    private fun toggleWrapMode() {
        val next = if (prefs.wrapMode == GuideWrapMode.WRAP) {
            GuideWrapMode.ASCII_PRESERVE
        } else {
            GuideWrapMode.WRAP
        }
        horizontalPanPx = 0
        applyPrefs(prefs.copy(wrapMode = next))
        Toast.makeText(context, next.label, Toast.LENGTH_SHORT).show()
    }

    private fun toggleShowImages() {
        val next = !prefs.showImages
        if (!next) {
            bitmapCache.trimEvictOnly()
        }
        applyPrefs(prefs.copy(showImages = next))
        Toast.makeText(
            context,
            context.getString(R.string.guide_tool_images, if (next) "On" else "Off"),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun applyPrefs(next: GuideReaderPrefs) {
        val savedPos = captureCurrentPosition()
        prefs = next
        onPrefsChanged?.invoke(next)
        adapter.notifyDataSetChanged()
        layoutManager.scrollToPositionWithOffset(savedPos.blockIndex, savedPos.offsetPx)
        refreshFooterHint()
    }

    private fun openJumpPercentDialog() {
        val reader = activeReader ?: return
        val percents = arrayOf("0% (Top)", "25%", "50% (Middle)", "75%", "100% (Bottom)")
        val targets = intArrayOf(0, 25, 50, 75, 100)
        showModalDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.guide_tool_jump_percent)
                .setItems(percents) { _, which ->
                    val idx = ((reader.blockCount - 1) * targets[which]) / 100
                    jumpToBlock(idx)
                }
                .setNegativeButton(R.string.game_settings_cancel, null)
        )
    }

    private fun openImageViewerDialog(imageFile: File, caption: String) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(COLOR_BG)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val imageView = ImageView(context).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        var viewerBitmap: Bitmap? = null
        val loading = ProgressBar(context)
        container.addView(loading)
        container.addView(
            imageView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        if (caption.isNotBlank()) {
            container.addView(TextView(context).apply {
                text = caption
                setTextColor(COLOR_TEXT_MUTED)
                textSize = 12.5f
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
            })
        }

        val token = openToken.get()
        val reqW = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels)
        val reqH = (height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels)

        val dialog = showModalDialog(
            AlertDialog.Builder(context)
                .setTitle(caption.ifBlank { context.getString(R.string.guide_image_viewer_title) })
                .setView(ScrollView(context).apply { addView(container) })
                .setPositiveButton(R.string.game_settings_done, null)
        ) {
            imageView.setImageDrawable(null)
            viewerBitmap?.let { if (!it.isRecycled) it.recycle() }
            viewerBitmap = null
        }

        ioExecutor.execute {
            val bmp = bitmapCache.decodeForViewer(imageFile, reqW, reqH)
            mainHandler.post {
                if (token != openToken.get() || !dialog.isShowing) {
                    bmp?.let { if (!it.isRecycled) it.recycle() }
                    return@post
                }
                loading.visibility = View.GONE
                if (bmp != null) {
                    viewerBitmap = bmp
                    imageView.setImageBitmap(bmp)
                } else {
                    Toast.makeText(context, R.string.guide_image_load_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showModalDialog(
        builder: AlertDialog.Builder,
        onDismissExtra: (() -> Unit)? = null
    ): AlertDialog {
        dismissActiveChildDialog()
        lateinit var dialog: AlertDialog
        builder.setOnDismissListener {
            if (activeChildDialog === dialog) {
                activeChildDialog = null
            }
            onDismissExtra?.invoke()
            if (visibility == View.VISIBLE) {
                requestFocus()
            }
        }
        dialog = builder.create()
        dialog.setOnKeyListener(DialogInterface.OnKeyListener { d, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BUTTON_B && event.action == KeyEvent.ACTION_UP) {
                d.cancel()
                return@OnKeyListener true
            }
            false
        })
        activeChildDialog = dialog
        onPrepareDialog?.invoke(dialog)
        dialog.show()
        return dialog
    }

    private fun dismissActiveChildDialog() {
        val d = activeChildDialog
        activeChildDialog = null
        if (d != null && d.isShowing) {
            d.dismiss()
        }
    }

    private fun refreshHeader() {
        val guide = activeGuide
        val multi = library.guides.size > 1
        btnPrevGuide.visibility = if (multi) View.VISIBLE else View.GONE
        btnNextGuide.visibility = if (multi) View.VISIBLE else View.GONE
        if (guide == null) {
            titleText.text = context.getString(R.string.guide_title_default)
            badgeText.text = ""
            progressText.text = ""
            return
        }
        val idx = library.indexOfGuide(guide.id)
        titleText.text = if (multi && idx >= 0) {
            "${idx + 1}/${library.guides.size}  ${guide.title}"
        } else {
            guide.title
        }
        badgeText.text = guide.format.badge
        updateProgressLabel()
    }

    private fun updateProgressLabel() {
        val reader = activeReader
        if (reader == null || reader.blockCount <= 0) {
            progressText.text = ""
            return
        }
        val pos = captureCurrentPosition()
        progressText.text = "${pos.percentRounded}%"
    }

    private fun refreshFooterHint() {
        if (touchReader) {
            val pan = prefs.wrapMode == GuideWrapMode.ASCII_PRESERVE
            panButtons.forEach { it.visibility = if (pan) View.VISIBLE else View.GONE }
            return
        }
        val l2r2 = if (library.guides.size > 1) "L2/R2 Guide" else "L2/R2 Sec"
        val pan = if (prefs.wrapMode == GuideWrapMode.ASCII_PRESERVE) " • ◀▶ Pan" else ""
        footerHintText.text = "▲▼ Scroll • L1/R1 Page • $l2r2$pan • Y TOC • X Menu • B Close"
    }

    private fun headerChip(label: String, accent: Boolean = false, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = if (touchReader) 14f else 11.5f
            if (touchReader) {
                minWidth = dp(48)
                minHeight = dp(48)
                gravity = Gravity.CENTER
            }
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            isClickable = true
            isFocusable = false
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(5).toFloat()
                setColor(if (accent) COLOR_CLOSE_BG else COLOR_CHIP_BG)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(4)
            }
            setOnClickListener { onClick() }
        }

    private fun dp(value: Int): Int = (value * density).toInt()

    // ---- Virtualized RecyclerView Adapter & ViewHolders ----

    private inner class GuideBlockAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var reader: GuideDocumentReader? = null

        fun bindReader(newReader: GuideDocumentReader?) {
            reader = newReader
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = reader?.blockCount ?: 0

        override fun getItemViewType(position: Int): Int {
            val block = reader?.let { runCatching { it.readBlock(position) }.getOrNull() }
                ?: return VIEW_TYPE_PARAGRAPH
            return when (block.type) {
                GuideBlockType.HEADING -> VIEW_TYPE_HEADING
                GuideBlockType.PREFORMATTED -> VIEW_TYPE_PREFORMATTED
                GuideBlockType.TABLE_ROW -> VIEW_TYPE_TABLE_ROW
                GuideBlockType.IMAGE -> VIEW_TYPE_IMAGE
                GuideBlockType.DIVIDER -> VIEW_TYPE_DIVIDER
                GuideBlockType.QUOTE -> VIEW_TYPE_QUOTE
                GuideBlockType.LIST_ITEM, GuideBlockType.PARAGRAPH -> VIEW_TYPE_PARAGRAPH
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return when (viewType) {
                VIEW_TYPE_HEADING -> HeadingViewHolder(parent.context)
                VIEW_TYPE_PREFORMATTED -> PreformattedViewHolder(parent.context)
                VIEW_TYPE_TABLE_ROW -> TableRowViewHolder(parent.context)
                VIEW_TYPE_IMAGE -> ImageBlockViewHolder(parent.context)
                VIEW_TYPE_DIVIDER -> DividerViewHolder(parent.context)
                VIEW_TYPE_QUOTE -> QuoteViewHolder(parent.context)
                else -> ParagraphViewHolder(parent.context)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val currentReader = reader ?: return
            val block = runCatching { currentReader.readBlock(position) }.getOrNull() ?: return
            when (holder) {
                is HeadingViewHolder -> holder.bind(block, prefs)
                is PreformattedViewHolder -> holder.bind(block, prefs, horizontalPanPx)
                is TableRowViewHolder -> holder.bind(block, prefs, position)
                is ImageBlockViewHolder -> holder.bind(currentReader, block, prefs)
                is QuoteViewHolder -> holder.bind(block, prefs)
                is ParagraphViewHolder -> holder.bind(currentReader, block, prefs)
                is DividerViewHolder -> Unit
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is ImageBlockViewHolder) {
                holder.clearImage()
            }
            super.onViewRecycled(holder)
        }
    }

    private inner class HeadingViewHolder(ctx: Context) : RecyclerView.ViewHolder(
        TextView(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT
            )
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(COLOR_ACCENT)
        }
    ) {
        private val tv = itemView as TextView
        fun bind(block: GuideBlock, p: GuideReaderPrefs) {
            val bump = when (block.headingLevel) {
                1 -> 4f
                2 -> 2.5f
                else -> 1f
            }
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, p.textScale.bodySp + bump)
            tv.setPadding(0, dp(12), 0, dp(4))
            tv.text = block.text
        }
    }

    private inner class ParagraphViewHolder(ctx: Context) : RecyclerView.ViewHolder(
        TextView(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT
            )
            setTextColor(COLOR_TEXT_PRIMARY)
            setLineSpacing(dp(2).toFloat(), 1.15f)
        }
    ) {
        private val tv = itemView as TextView
        fun bind(reader: GuideDocumentReader, block: GuideBlock, p: GuideReaderPrefs) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, p.textScale.bodySp)
            val leftPad = if (block.type == GuideBlockType.LIST_ITEM) dp(12) else 0
            tv.setPadding(leftPad, dp(3), 0, dp(5))
            val anchor = block.linkAnchor
            if (anchor != null) {
                tv.text = "${block.text}  ↗"
                tv.setTextColor(COLOR_LINK)
                tv.setOnClickListener {
                    reader.resolveAnchor(anchor)?.let(::jumpToBlock)
                }
            } else {
                tv.text = block.text
                tv.setTextColor(COLOR_TEXT_PRIMARY)
                tv.setOnClickListener(null)
                tv.isClickable = false
            }
        }
    }

    private inner class QuoteViewHolder(ctx: Context) : RecyclerView.ViewHolder(
        TextView(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT
            )
            setTextColor(COLOR_TEXT_QUOTE)
            setBackgroundColor(0xFF1F2333.toInt())
            setLineSpacing(dp(2).toFloat(), 1.15f)
        }
    ) {
        private val tv = itemView as TextView
        fun bind(block: GuideBlock, p: GuideReaderPrefs) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, p.textScale.bodySp - 0.5f)
            tv.setPadding(dp(12), dp(6), dp(8), dp(6))
            tv.text = "│ ${block.text}"
        }
    }

    private inner class PreformattedViewHolder(ctx: Context) : RecyclerView.ViewHolder(
        TextView(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT
            )
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_TEXT_PRIMARY)
            setLineSpacing(dp(1).toFloat(), 1.12f)
        }
    ) {
        private val tv = itemView as TextView
        fun bind(block: GuideBlock, p: GuideReaderPrefs, panPx: Int) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, p.textScale.monoSp)
            tv.setPadding(0, dp(2), 0, dp(2))
            val asciiMode = p.wrapMode == GuideWrapMode.ASCII_PRESERVE
            tv.setHorizontallyScrolling(asciiMode)
            tv.text = block.text
            tv.scrollTo(if (asciiMode) panPx else 0, 0)
        }

        fun applyPan(panPx: Int) {
            if (prefs.wrapMode == GuideWrapMode.ASCII_PRESERVE) {
                tv.scrollTo(panPx, 0)
            } else {
                tv.scrollTo(0, 0)
            }
        }
    }

    private inner class TableRowViewHolder(ctx: Context) : RecyclerView.ViewHolder(
        TextView(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT
            )
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_TEXT_PRIMARY)
        }
    ) {
        private val tv = itemView as TextView
        fun bind(block: GuideBlock, p: GuideReaderPrefs, position: Int) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, p.textScale.monoSp)
            tv.setPadding(dp(6), dp(4), dp(6), dp(4))
            tv.setBackgroundColor(if (position % 2 == 0) 0xFF1E2130.toInt() else 0xFF181A26.toInt())
            tv.text = block.text
        }
    }

    private inner class ImageBlockViewHolder(ctx: Context) : RecyclerView.ViewHolder(
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, dp(8), 0, dp(8))
        }
    ) {
        private val container = itemView as LinearLayout
        private val imageView = ImageView(ctx).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            maxHeight = dp(300)
        }
        private val captionView = TextView(ctx).apply {
            setTextColor(COLOR_TEXT_MUTED)
            textSize = 11.5f
            setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(4), dp(6), 0)
        }
        private var boundKey: String? = null

        init {
            container.addView(
                imageView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            container.addView(captionView)
        }

        fun bind(reader: GuideDocumentReader, block: GuideBlock, p: GuideReaderPrefs) {
            val relPath = block.imageRelativePath
            val file = reader.resolveImageFile(relPath)
            val alt = block.text
            if (!p.showImages || file == null) {
                clearImage()
                imageView.visibility = View.GONE
                captionView.text = if (alt.isNotBlank()) "[Image hidden: $alt]" else "[Image hidden]"
                container.setOnClickListener(null)
                return
            }

            val key = "${file.absolutePath}|${file.length()}"
            boundKey = key
            imageView.visibility = View.VISIBLE
            captionView.text = if (alt.isNotBlank()) "$alt  (Tap / A to zoom)" else "Image  (Tap / A to zoom)"
            container.setOnClickListener { openImageViewerDialog(file, alt) }

            val cached = bitmapCache.getCached(key)
            if (cached != null) {
                imageView.setImageBitmap(cached)
            } else {
                imageView.setImageDrawable(null)
                val reqW = (recyclerView.width - dp(24)).coerceAtLeast(dp(240))
                val reqH = dp(360)
                bitmapCache.loadAsync(key, file, reqW, reqH) { bmp ->
                    if (boundKey == key && bmp != null && !bmp.isRecycled) {
                        imageView.setImageBitmap(bmp)
                    }
                }
            }
        }

        fun clearImage() {
            boundKey = null
            imageView.setImageDrawable(null)
        }
    }

    private inner class DividerViewHolder(ctx: Context) : RecyclerView.ViewHolder(
        View(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
            setBackgroundColor(0xFF393E56.toInt())
        }
    )

    companion object {
        private const val VIEW_TYPE_HEADING = 0
        private const val VIEW_TYPE_PARAGRAPH = 1
        private const val VIEW_TYPE_PREFORMATTED = 2
        private const val VIEW_TYPE_TABLE_ROW = 3
        private const val VIEW_TYPE_IMAGE = 4
        private const val VIEW_TYPE_DIVIDER = 5
        private const val VIEW_TYPE_QUOTE = 6

        private const val COLOR_BG = 0xFA161822.toInt()
        private const val COLOR_HEADER_BG = 0xFF212435.toInt()
        private const val COLOR_CHIP_BG = 0xFF343952.toInt()
        private const val COLOR_CLOSE_BG = 0xFF95204B.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFEAE8DC.toInt()
        private const val COLOR_TEXT_MUTED = 0xFF9AA0B4.toInt()
        private const val COLOR_TEXT_QUOTE = 0xFFC7D0E4.toInt()
        private const val COLOR_ACCENT = 0xFFBDD36B.toInt()
        private const val COLOR_LINK = 0xFF7CC6FE.toInt()
    }
}
