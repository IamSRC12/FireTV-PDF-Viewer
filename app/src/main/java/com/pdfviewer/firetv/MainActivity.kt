package com.pdfviewer.firetv

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fullscreen PDF viewer for Fire TV (Leanback-friendly, no AndroidX deps).
 * D-pad: arrows = page turn / pan when zoomed or Fit Width, OK = menu,
 * Back = close/exit, FF/RW = ±10 pages, Play/Pause = fullscreen.
 *
 * Tuned for Fire TV Stick Lite (slow A53 CPU / 2 GB RAM):
 *  - ONE screen-sized render per page (no preview + sharp duplicate renders);
 *  - the page being read is pre-rendered in idle gaps, so the next turn is a
 *    single bitmap blit, and the previous page stays on screen while a cold
 *    page renders (no black flash);
 *  - opening a PDF copies it into app-private storage on a background thread,
 *    so the last document + exact page always restore on the next launch.
 */
class MainActivity : Activity() {

    companion object {
        private const val PREFS = "pdfviewer"
        private const val KEY_LAST_HASH = "last_hash"
        private const val KEY_LAST_FILE = "last_file"
        private const val KEY_LAST_NAME = "last_name"
        private const val KEY_LAST_PAGE = "last_page"
        private const val LEGACY_LAST_URI = "last_uri"
        private const val HEX = "0123456789abcdef"
        private const val REQ_OPEN = 42
        private const val AXIS_X = 0
        private const val AXIS_Y = 1
        private val ZOOM_LEVELS = floatArrayOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 3.5f, 4f, 5f, 6f)
        private const val FIT_PAGE = 0
        private const val FIT_WIDTH = 1
        private const val SAFE_MARGIN = 0.99f
        private const val ZOOM_REFINE_DELAY_MS = 110L
        private const val IDLE_PREFETCH_DELAY_MS = 80L
        private const val PAN_ANIM_MS = 110L
    }

    private val engine = PdfEngine()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var pageView: PageView
    private lateinit var hud: TextView
    private lateinit var nameView: TextView
    private lateinit var loadingView: TextView
    private lateinit var menuPanel: LinearLayout
    private lateinit var menuTitle: TextView
    private lateinit var btnFitPage: Button
    private lateinit var btnFitWidth: Button
    private lateinit var btnOpen: Button

    // ---- target geometry (page we are navigating to / showing) ----
    private var currentPage = 1
    private var fitMode = FIT_PAGE
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var viewScale = 1f // screen px per PDF point for target page/zoom
    private var curPageSize: Pair<Float, Float>? = null // target page size (proxy while loading)
    private var pendingPage: Int? = null // page rendering in background, not yet shown

    // ---- shown snapshot (what onDraw paints; frozen while next page renders) ----
    private var shownBitmap: Bitmap? = null
    private var shownSize: Pair<Float, Float>? = null
    private var shownScale = 1f
    private var shownPanX = 0f
    private var shownPanY = 0f

    private var lastDir = 1
    private var fullscreenOn = true
    private var docHash: String? = null
    private var zoomRunnable: Runnable? = null
    private var idleRunnable: Runnable? = null
    private var panAnimator: ValueAnimator? = null

    @Volatile
    private var openSeq = 0

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()
    private fun vw(): Float = if (pageView.width > 0) pageView.width.toFloat() else resources.displayMetrics.widthPixels.toFloat()
    private fun vh(): Float = if (pageView.height > 0) pageView.height.toFloat() else resources.displayMetrics.heightPixels.toFloat()
    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)
    private fun pageKey(hash: String) = "page_$hash"
    private fun libDir(): File = File(filesDir, "library").apply { mkdirs() }

    // ---------------- lifecycle ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()

        val data = if (intent.action == Intent.ACTION_VIEW) intent.data else null
        if (data != null) {
            openUri(data)
        } else if (!restoreLastSession()) {
            showNoDocument("No PDF or image open\nPress OK for the menu, then “Open PDF / Image”")
            openMenu()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_VIEW && intent.data != null) openUri(intent.data!!)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && fullscreenOn) hideSystemUi()
    }

    override fun onPause() {
        super.onPause()
        saveCurrentPage(commit = true)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        engine.close()
        super.onDestroy()
    }

    // ---------------- UI construction ----------------

    private fun pillBg(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(999f).toFloat()
        setColor(Color.argb(210, 14, 14, 17))
    }

    private fun hudText(text: String, sizeSp: Float): TextView = TextView(this).apply {
        textSize = sizeSp
        setTextColor(Color.WHITE)
        setPadding(dp(18f), dp(8f), dp(18f), dp(8f))
        background = pillBg()
        visibility = View.GONE
        this.text = text
    }

    private fun buildUi() {
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        pageView = PageView()
        root.addView(pageView, FrameLayout.LayoutParams(-1, -1))

        loadingView = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.rgb(180, 180, 185))
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(loadingView, FrameLayout.LayoutParams(-1, -1))

        nameView = hudText("", 15f).apply {
            maxWidth = (resources.displayMetrics.widthPixels * 0.6).toInt()
            ellipsize = android.text.TextUtils.TruncateAt.END
            setSingleLine(true)
        }
        val nameLp = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START)
        nameLp.setMargins(dp(20f), dp(16f), 0, 0)
        root.addView(nameView, nameLp)

        hud = hudText("", 16f)
        val hudLp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        hudLp.setMargins(0, 0, 0, dp(22f))
        root.addView(hud, hudLp)

        menuPanel = buildMenu()
        val menuLp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            width = min(resources.displayMetrics.widthPixels - dp(48f), dp(880f))
        }
        menuLp.setMargins(0, 0, 0, dp(28f))
        root.addView(menuPanel, menuLp)

        setContentView(root)
        hideSystemUi()
        pageView.requestFocus()
    }

    private fun menuButton(text: String, block: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 17f
        b.setTextColor(Color.WHITE)
        b.minimumHeight = dp(52f)
        b.setPadding(dp(20f), dp(10f), dp(20f), dp(10f))
        b.background = buttonBg(false)
        b.setOnFocusChangeListener { v, focused -> v.background = buttonBg(focused) }
        b.setOnClickListener { block() }
        return b
    }

    private fun buttonBg(focused: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(10f).toFloat()
        if (focused) {
            setColor(Color.rgb(35, 64, 95))
            setStroke(dp(3f), Color.rgb(77, 163, 255))
        } else {
            setColor(Color.rgb(29, 29, 34))
            setStroke(dp(2f), Color.rgb(51, 51, 58))
        }
    }

    private fun rowOf(vararg buttons: Button): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.setMargins(0, 0, 0, dp(10f))
        row.layoutParams = lp
        for (b in buttons) {
            val blp = LinearLayout.LayoutParams(-2, -2)
            blp.setMargins(0, 0, dp(10f), 0)
            b.layoutParams = blp
            row.addView(b)
        }
        return row
    }

    private fun buildMenu(): LinearLayout {
        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(dp(20f), dp(16f), dp(20f), dp(14f))
        panel.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14f).toFloat()
            setColor(Color.argb(245, 14, 14, 17))
            setStroke(dp(1f), Color.rgb(42, 42, 48))
        }
        panel.visibility = View.GONE

        menuTitle = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.rgb(170, 170, 175))
            setPadding(0, 0, 0, dp(12f))
        }
        panel.addView(menuTitle)

        btnOpen = menuButton("📂 Open PDF / Image…") { openPicker() }
        val btnFs = menuButton("⛶ Fullscreen") { toggleFullscreen() }
        btnOpen.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        panel.addView(rowOf(btnOpen, btnFs))

        btnFitPage = menuButton("Fit Page") { setFit(FIT_PAGE) }
        btnFitWidth = menuButton("Fit Width") { setFit(FIT_WIDTH) }
        val btnZoomOut = menuButton("− Zoom") { zoomOutStep() }
        val btnZoomIn = menuButton("+ Zoom") { zoomInStep() }
        panel.addView(rowOf(btnFitPage, btnFitWidth, btnZoomOut, btnZoomIn))

        val btnBack10 = menuButton("◀◀ 10") { showPage(currentPage - 10, -1) }
        val btnFwd10 = menuButton("10 ▶▶") { showPage(currentPage + 10, 1) }
        val btnFirst = menuButton("⏮ First") { showPage(1, -1) }
        val btnLast = menuButton("⏭ Last") { showPage(engine.pageCount, 1) }
        val btnClose = menuButton("✕ Close") { closeMenu() }
        panel.addView(rowOf(btnBack10, btnFwd10, btnFirst, btnLast, btnClose))

        val hint = TextView(this).apply {
            text = "OK = menu · ◀ ▶ ▲ ▼ = pages / pan when zoomed · FF/RW = ±10 pages · CH ± = page · Back = exit"
            textSize = 12.5f
            setTextColor(Color.rgb(120, 120, 125))
        }
        panel.addView(hint)
        return panel
    }

    // ---------------- rendering / navigation ----------------

    private inner class PageView : View(this@MainActivity) {
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val whitePaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val dst = RectF()

        init {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bmp = shownBitmap ?: return
            val size = shownSize ?: return
            val dw = size.first * shownScale
            val dh = size.second * shownScale
            if (dw <= 0f || dh <= 0f) return
            dst.set(shownPanX, shownPanY, shownPanX + dw, shownPanY + dh)
            if (!engine.isImageMode) {
                canvas.drawRect(dst, whitePaint)
            }
            canvas.drawBitmap(bmp, null, dst, bitmapPaint)
        }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, h, ow, oh)
            if (ow > 0 && (w != ow || h != oh) && engine.pageCount > 0) {
                zoom = 1f
                handler.post { if (engine.pageCount > 0) showPage(currentPage, 1) }
            }
        }
    }

    private fun baseScale(pw: Float, ph: Float): Float =
        if (fitMode == FIT_WIDTH) vw() / pw
        else min(vw() * SAFE_MARGIN / pw, vh() * SAFE_MARGIN / ph)

    private fun targetViewScale(pw: Float, ph: Float): Float = baseScale(pw, ph) * zoom
    private fun targetViewScale(size: Pair<Float, Float>): Float = targetViewScale(size.first, size.second)

    private fun clampPan() {
        val size = curPageSize ?: return
        val dw = size.first * viewScale
        val dh = size.second * viewScale
        panX = if (dw <= vw()) (vw() - dw) / 2f else panX.coerceIn(vw() - dw, 0f)
        panY = if (dh <= vh()) (vh() - dh) / 2f else panY.coerceIn(vh() - dh, 0f)
    }

    private fun scrollFractions(): Pair<Float, Float> {
        val size = curPageSize ?: return 0.5f to 0.5f
        val dw = size.first * viewScale
        val dh = size.second * viewScale
        val fx = if (dw > vw()) (-panX / (dw - vw())).coerceIn(0f, 1f) else 0.5f
        val fy = if (dh > vh()) (-panY / (dh - vh())).coerceIn(0f, 1f) else 0.5f
        return fx to fy
    }

    private fun showLoading(text: String) {
        loadingView.text = text
        loadingView.visibility = View.VISIBLE
    }

    private fun hideLoading() {
        loadingView.visibility = View.GONE
    }

    private fun cancelIdle() {
        idleRunnable?.let { handler.removeCallbacks(it) }
        idleRunnable = null
    }

    private fun cancelZoom() {
        zoomRunnable?.let { handler.removeCallbacks(it) }
        zoomRunnable = null
    }

    private fun cancelPan() {
        panAnimator?.cancel()
        panAnimator = null
    }

    private fun showPage(nIn: Int, dir: Int, axis: Int = AXIS_Y, keepFrac: Boolean = false) {
        if (engine.pageCount == 0) return
        val n = nIn.coerceIn(1, engine.pageCount)
        // Scroll fractions of the page currently on screen (shown snapshot == target when idle).
        val oldFrac = if (shownBitmap != null && pendingPage == null && curPageSize != null) scrollFractions() else null
        cancelIdle()
        cancelZoom()
        cancelPan()
        val gen = engine.bumpGeneration()
        currentPage = n
        lastDir = if (dir >= 0) 1 else -1
        saveCurrentPage(commit = false)

        var fx = 0.5f
        var fy = if (dir > 0) 0f else 1f
        if (oldFrac != null) {
            if (keepFrac) {
                fx = oldFrac.first
                fy = oldFrac.second
            } else if (zoom > 1.01f) {
                fx = if (axis == AXIS_X) (if (dir > 0) 0f else 1f) else oldFrac.first
                fy = if (axis == AXIS_Y) (if (dir > 0) 0f else 1f) else oldFrac.second
            }
        }

        val realSize = engine.cachedPageSize(n)
        // Unknown size (page never rendered/prefetched): borrow the current page's
        // size as a proxy for the scale. Uniform-size books (the norm) hit exactly;
        // mixed-size books just get a slightly softer/sharper bitmap - the draw
        // rect always uses the real size, so geometry is never wrong.
        val proxySize = realSize ?: curPageSize ?: (612f to 792f)
        val target = targetViewScale(proxySize)

        val cached = engine.getCached(n, target)
        if (cached != null && realSize != null) {
            pendingPage = null
            curPageSize = realSize
            swapIn(cached, target, fx, fy)
            afterShow(n, gen)
            return
        }

        curPageSize = proxySize
        viewScale = target
        pendingPage = n
        if (shownBitmap == null) {
            showLoading("Rendering page $n…")
        } else {
            hideLoading()
            showHud("Page $n…")
        }
        // NOTE: shownBitmap/shownSize are deliberately left untouched - the old
        // page stays visible (no black flash) until the new bitmap is ready.
        engine.request(n, target, gen, PdfEngine.PRIORITY_NOW) { bmp ->
            if (gen != engine.generation) return@request
            pendingPage = null
            val sz = engine.cachedPageSize(n) ?: proxySize
            if (bmp == null) {
                if (shownBitmap == null) showLoading("Could not render page $n")
                else showHud("Could not render page $n")
                return@request
            }
            curPageSize = sz
            val realTarget = targetViewScale(sz)
            swapIn(bmp, realTarget, fx, fy)
            afterShow(n, gen)
        }
    }

    private fun swapIn(bmp: Bitmap, target: Float, fx: Float, fy: Float) {
        val size = curPageSize ?: return
        viewScale = target
        val dw = size.first * target
        val dh = size.second * target
        panX = if (dw <= vw()) (vw() - dw) / 2f else -fx * (dw - vw())
        panY = if (dh <= vh()) (vh() - dh) / 2f else -fy * (dh - vh())
        clampPan()
        shownBitmap = bmp
        shownSize = size
        shownScale = viewScale
        shownPanX = panX
        shownPanY = panY
        hideLoading()
        pageView.invalidate()
        showPageHud()
    }

    private fun afterShow(n: Int, gen: Int) {
        updateMenu()
        scheduleIdlePrefetch(n, gen)
    }

    /**
     * While the user reads, pre-render ONLY the next page in reading direction
     * at screen size (then the previous page, if the user keeps reading).
     * One bitmap ahead is what makes turns instant without hogging the weak CPU
     * or the 2 GB RAM. Any keypress bumps the generation and drops this work.
     */
    private fun scheduleIdlePrefetch(n: Int, gen: Int) {
        cancelIdle()
        val r = Runnable {
            idleRunnable = null
            if (gen != engine.generation || n != currentPage || pendingPage != null) return@Runnable
            val curSize = curPageSize ?: return@Runnable
            val next = n + lastDir
            if (next in 1..engine.pageCount) {
                val nextSize = engine.cachedPageSize(next) ?: curSize
                val nextTarget = targetViewScale(nextSize)
                if (engine.getCached(next, nextTarget) == null) {
                    engine.request(next, nextTarget, gen, PdfEngine.PRIORITY_IDLE) {
                        if (gen != engine.generation || n != currentPage) return@request
                        prefetchSecondAndPrev(n, gen)
                    }
                    return@Runnable
                }
            }
            prefetchSecondAndPrev(n, gen)
        }
        idleRunnable = r
        handler.postDelayed(r, IDLE_PREFETCH_DELAY_MS)
    }

    private fun prefetchSecondAndPrev(n: Int, gen: Int) {
        if (gen != engine.generation || n != currentPage) return
        val curSize = curPageSize ?: return
        val next2 = n + lastDir * 2
        if (next2 in 1..engine.pageCount) {
            val s2 = engine.cachedPageSize(next2) ?: curSize
            val t2 = targetViewScale(s2)
            if (engine.getCached(next2, t2) == null) {
                engine.request(next2, t2, gen, PdfEngine.PRIORITY_IDLE) {
                    if (gen != engine.generation || n != currentPage) return@request
                    prefetchPrev(n, gen)
                }
                return
            }
        }
        prefetchPrev(n, gen)
    }

    private fun prefetchPrev(n: Int, gen: Int) {
        if (gen != engine.generation || n != currentPage) return
        val curSize = curPageSize ?: return
        val prev = n - lastDir
        if (prev !in 1..engine.pageCount) return
        val prevSize = engine.cachedPageSize(prev) ?: curSize
        val prevTarget = targetViewScale(prevSize)
        if (engine.getCached(prev, prevTarget) == null) {
            engine.request(prev, prevTarget, gen, PdfEngine.PRIORITY_IDLE, null)
        }
    }

    // ---------------- zoom / pan ----------------

    private fun setZoom(newZoomIn: Float) {
        if (engine.pageCount == 0 || curPageSize == null || shownBitmap == null || pendingPage != null) return
        val newZoom = newZoomIn.coerceIn(1f, 8f)
        if (abs(newZoom - zoom) < 0.001f) return
        val size = curPageSize!!
        val cx = vw() / 2f
        val cy = vh() / 2f
        val pdfX = (cx - panX) / viewScale
        val pdfY = (cy - panY) / viewScale
        zoom = newZoom
        viewScale = targetViewScale(size)
        panX = cx - pdfX * viewScale
        panY = cy - pdfY * viewScale
        clampPan()
        // Stretch the bitmap already on screen immediately (same page - no
        // distortion), then re-render sharp at the new scale once keys settle.
        shownScale = viewScale
        shownPanX = panX
        shownPanY = panY
        pageView.invalidate()
        showHud("${currentPage} / ${engine.pageCount} · ${(zoom * 100).roundToInt()}%")
        updateMenuFitChecks()

        cancelIdle()
        cancelZoom()
        cancelPan()
        val gen = engine.bumpGeneration()
        val cached = engine.getCached(currentPage, viewScale)
        if (cached != null) {
            shownBitmap = cached
            pageView.invalidate()
            scheduleIdlePrefetch(currentPage, gen)
        } else {
            val r = Runnable {
                zoomRunnable = null
                if (gen != engine.generation || pendingPage != null) return@Runnable
                val sz = curPageSize ?: return@Runnable
                val t = targetViewScale(sz)
                engine.request(currentPage, t, gen, PdfEngine.PRIORITY_NOW) { bmp ->
                    if (gen != engine.generation || bmp == null) return@request
                    shownBitmap = bmp
                    shownSize = sz
                    pageView.invalidate()
                    scheduleIdlePrefetch(currentPage, gen)
                }
            }
            zoomRunnable = r
            handler.postDelayed(r, ZOOM_REFINE_DELAY_MS)
        }
    }

    private fun zoomInStep() {
        val next = ZOOM_LEVELS.firstOrNull { it > zoom * 1.02f } ?: 8f
        setZoom(min(next, 8f))
    }

    private fun zoomOutStep() {
        val prev = ZOOM_LEVELS.asSequence().filter { it < zoom * 0.98f }.lastOrNull() ?: 1f
        setZoom(prev)
    }

    private fun setFit(mode: Int) {
        if (fitMode == mode && zoom == 1f && shownBitmap != null && pendingPage == null) {
            showHud(if (mode == FIT_WIDTH) "Fit Width" else "Fit Page")
            return
        }
        fitMode = mode
        zoom = 1f
        updateMenuFitChecks()
        if (engine.pageCount > 0) showPage(currentPage, 1)
        showHud(if (mode == FIT_WIDTH) "Fit Width" else "Fit Page")
    }

    private fun tryPan(dx: Int, dy: Int): Boolean {
        if (shownBitmap == null || pendingPage != null) return false
        val ox = panX
        val oy = panY
        panX -= dx * vw() * 0.28f
        panY -= dy * vh() * 0.28f
        clampPan()
        if (panX == ox && panY == oy) return false
        cancelPan()
        val startX = shownPanX
        val startY = shownPanY
        val endX = panX
        val endY = panY
        panAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PAN_ANIM_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                shownPanX = startX + (endX - startX) * f
                shownPanY = startY + (endY - startY) * f
                pageView.invalidate()
            }
            start()
        }
        return true
    }

    /** true when the target page overflows the screen on an axis (zoomed, or Fit Width portrait) */
    private fun canPanAxis(axis: Int): Boolean {
        if (shownBitmap == null) return false
        val size = curPageSize ?: return false
        return if (axis == AXIS_X) size.first * viewScale > vw() + 1f
        else size.second * viewScale > vh() + 1f
    }

    private fun arrow(dx: Int, dy: Int) {
        if (engine.pageCount == 0) return
        if (pendingPage != null) {
            // A page is still rendering: chain the turn instead of panning a stale page.
            if (dx > 0 || dy > 0) showPage(currentPage + 1, 1) else showPage(currentPage - 1, -1)
            return
        }
        val axis = if (dx != 0) AXIS_X else AXIS_Y
        if (canPanAxis(axis)) {
            // pan first (Fit Width / zoomed); only at the edge turn the page
            if (tryPan(dx, dy)) return
            if (dx > 0 || dy > 0) showPage(currentPage + 1, 1, axis) else showPage(currentPage - 1, -1, axis)
        } else {
            if (dx > 0 || dy > 0) showPage(currentPage + 1, 1) else showPage(currentPage - 1, -1)
        }
    }

    // ---------------- keys ----------------

    private fun menuOpen() = menuPanel.visibility == View.VISIBLE

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> { toggleMenu(); return true }
                KeyEvent.KEYCODE_BACK -> if (menuOpen()) { closeMenu(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { toggleFullscreen(); return true }
            }
            if (menuOpen()) {
                // framework moves focus between buttons; keep only zoom/fit shortcuts
                when (event.keyCode) {
                    KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> { zoomInStep(); return true }
                    KeyEvent.KEYCODE_MINUS -> { zoomOutStep(); return true }
                    KeyEvent.KEYCODE_0 -> { setFit(FIT_PAGE); return true }
                }
                return super.dispatchKeyEvent(event)
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> { arrow(1, 0); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { arrow(-1, 0); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { arrow(0, 1); return true }
                KeyEvent.KEYCODE_DPAD_UP -> { arrow(0, -1); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { openMenu(); return true }
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { showPage(currentPage + 1, 1); return true }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { showPage(currentPage - 1, -1); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { showPage(currentPage + 10, 1); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { showPage(currentPage - 10, -1); return true }
                KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> { zoomInStep(); return true }
                KeyEvent.KEYCODE_MINUS -> { zoomOutStep(); return true }
                KeyEvent.KEYCODE_0 -> { setFit(FIT_PAGE); return true }
                KeyEvent.KEYCODE_F -> { toggleFullscreen(); return true }
                KeyEvent.KEYCODE_O -> { openPicker(); return true }
                KeyEvent.KEYCODE_M -> { openMenu(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------------- menu / hud / fullscreen ----------------

    private fun openMenu() {
        updateMenu()
        menuPanel.visibility = View.VISIBLE
        btnOpen.requestFocus()
    }

    private fun closeMenu() {
        menuPanel.visibility = View.GONE
        pageView.requestFocus()
    }

    private fun toggleMenu() {
        if (menuOpen()) closeMenu() else openMenu()
    }

    private fun updateMenu() {
        menuTitle.text = if (engine.pageCount > 0) {
            if (engine.isImageMode) {
                val imgName = engine.imageFileAt(currentPage)?.name ?: engine.fileName
                "$imgName      ${currentPage} / ${engine.pageCount}"
            } else {
                "${engine.fileName}      Page $currentPage / ${engine.pageCount}"
            }
        } else "No PDF or image open"
        updateMenuFitChecks()
    }

    private fun updateMenuFitChecks() {
        if (!this::btnFitPage.isInitialized) return
        btnFitPage.text = (if (fitMode == FIT_PAGE && zoom == 1f) "✓ " else "") + "Fit Page"
        btnFitWidth.text = (if (fitMode == FIT_WIDTH && zoom == 1f) "✓ " else "") + "Fit Width"
    }

    private val hideHudRunnable = Runnable { hud.visibility = View.GONE }
    private val hideNameRunnable = Runnable { nameView.visibility = View.GONE }

    private fun showHud(text: String) {
        hud.text = text
        hud.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
        handler.postDelayed(hideHudRunnable, 1700)
    }

    private fun showPageHud() {
        val base = "$currentPage / ${engine.pageCount}"
        showHud(if (zoom > 1.01f) "$base · ${(zoom * 100).roundToInt()}%" else base)
    }

    private fun showName() {
        nameView.text = engine.fileName
        nameView.visibility = View.VISIBLE
        handler.removeCallbacks(hideNameRunnable)
        handler.postDelayed(hideNameRunnable, 2600)
    }

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    private fun toggleFullscreen() {
        fullscreenOn = !fullscreenOn
        if (fullscreenOn) hideSystemUi()
        else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
        showHud(if (fullscreenOn) "Fullscreen on" else "Fullscreen off")
    }

    // ---------------- file opening / persistence ----------------

    private fun openPicker() {
        closeMenu()
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "image/*"))
            startActivityForResult(i, REQ_OPEN)
        } catch (_: Exception) {
            showHud("File picker unavailable")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_OPEN || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        // The file is copied into app storage (background thread) while this
        // transient grant is valid - no persistable permission needed afterwards.
        openUri(uri)
    }

    private fun resetShown() {
        shownBitmap = null
        shownSize = null
        shownScale = 1f
        shownPanX = 0f
        shownPanY = 0f
        pendingPage = null
        curPageSize = null
        zoom = 1f
        panX = 0f
        panY = 0f
        viewScale = 1f
        cancelIdle()
        cancelZoom()
        cancelPan()
    }

    private fun showNoDocument(text: String) {
        resetShown()
        docHash = null
        pageView.invalidate()
        loadingView.text = text
        loadingView.visibility = View.VISIBLE
        updateMenu()
    }

    private fun startDocument(pageHint: Int) {
        resetShown()
        closeMenu()
        lastDir = 1
        pageView.invalidate()
        val page = pageHint.coerceIn(1, engine.pageCount)
        showPage(page, 1)
        showName()
        updateMenu()
    }

    private fun openLocalAsync(file: File, hash: String, name: String, pageHint: Int, isImage: Boolean) {
        val seq = ++openSeq
        loadingView.text = if (isImage) "Opening image…" else "Opening PDF…"
        loadingView.visibility = View.VISIBLE
        Thread {
            val ok = if (isImage) {
                engine.openImages(listOf(file), name)
            } else {
                val pfd = try {
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                } catch (_: Exception) {
                    null
                }
                pfd != null && engine.open(pfd, name)
            }
            handler.post {
                if (seq != openSeq) return@post
                if (!ok) {
                    onOpenFailed(if (isImage) "image" else "PDF", quiet = true)
                    return@post
                }
                docHash = hash
                val p = prefs()
                var page = p.getInt(pageKey(hash), pageHint).coerceIn(1, engine.pageCount)
                p.edit()
                    .putString(KEY_LAST_HASH, hash)
                    .putString(KEY_LAST_FILE, file.name)
                    .putString(KEY_LAST_NAME, name)
                    .putInt(pageKey(hash), page)
                    .putInt(KEY_LAST_PAGE, page)
                    .apply()
                startDocument(page)
            }
        }.apply { isDaemon = true; setName("doc-open") }.start()
    }

    private fun restoreLastSession(): Boolean {
        val p = prefs()
        val hash = p.getString(KEY_LAST_HASH, null)
        val fileName = p.getString(KEY_LAST_FILE, null)
        val name = p.getString(KEY_LAST_NAME, null) ?: "document.pdf"
        if (hash != null && fileName != null) {
            val file = File(libDir(), fileName)
            val plausible = fileName.startsWith("doc_$hash") || fileName.startsWith("img_$hash") || fileName.startsWith("import_")
            if (plausible && file.isFile) {
                val pageHint = p.getInt(pageKey(hash), p.getInt(KEY_LAST_PAGE, 1))
                val isImage = fileName.startsWith("img_") || PdfEngine.isImageName(name)
                openLocalAsync(file, hash, name, pageHint, isImage)
                cleanupLibrary(file.name)
                return true
            }
        }
        val legacyUri = p.getString(LEGACY_LAST_URI, null)
        if (!legacyUri.isNullOrEmpty()) {
            loadingView.text = "Opening last file…"
            loadingView.visibility = View.VISIBLE
            try {
                val legacyPage = p.getInt("page_$legacyUri", 1)
                openUri(Uri.parse(legacyUri), initialPageHint = legacyPage, quiet = true)
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    /**
     * Open a PDF or image URI on a BACKGROUND thread.
     *  - file:// URIs open directly without copying or hashing the whole file.
     *  - file:// images also discover sibling images in the same folder for Left/Right flipping.
     *  - content:// URIs copy into app-private storage so the last file restores after reboot.
     */
    private fun openUri(uri: Uri, initialPageHint: Int = 0, quiet: Boolean = false) {
        val seq = ++openSeq
        val mime = try { contentResolver.getType(uri) } catch (_: Exception) { null }
        val nameGuess = displayNameOf(uri)
        val isImage = (mime?.startsWith("image/") == true) || PdfEngine.isImageName(nameGuess)
        loadingView.text = if (isImage) "Opening image…" else "Opening PDF…"
        loadingView.visibility = View.VISIBLE

        Thread {
            if (uri.scheme == "file" && uri.path != null) {
                val direct = File(uri.path!!)
                if (direct.isFile && direct.canRead()) {
                    if (isImage) {
                        val siblings = (direct.parentFile?.listFiles { f ->
                            f.isFile && PdfEngine.isImageName(f.name)
                        }?.sortedBy { it.name.lowercase() }) ?: listOf(direct)
                        val startIdx = siblings.indexOfFirst { it.absolutePath == direct.absolutePath }.coerceAtLeast(0)
                        val ok = engine.openImages(siblings, direct.name)
                        handler.post {
                            if (seq != openSeq) return@post
                            if (!ok) {
                                resetShown()
                                onOpenFailed("image", quiet)
                                return@post
                            }
                            docHash = null
                            startDocument(startIdx + 1)
                        }
                        return@Thread
                    } else {
                        val pfd = try {
                            ParcelFileDescriptor.open(direct, ParcelFileDescriptor.MODE_READ_ONLY)
                        } catch (_: Exception) {
                            null
                        }
                        if (pfd != null) {
                            val ok = engine.open(pfd, direct.name)
                            if (seq != openSeq) return@Thread
                            if (ok) {
                                val hash = fastFileHash(direct)
                                val p = prefs()
                                var page = p.getInt(pageKey(hash), -1)
                                if (page <= 0 && initialPageHint > 0) page = initialPageHint
                                if (page <= 0) page = 1
                                page = page.coerceIn(1, engine.pageCount)
                                handler.post {
                                    if (seq != openSeq) return@post
                                    docHash = hash
                                    p.edit()
                                        .putString(KEY_LAST_HASH, hash)
                                        .putString(KEY_LAST_NAME, direct.name)
                                        .putInt(pageKey(hash), page)
                                        .putInt(KEY_LAST_PAGE, page)
                                        .apply()
                                    startDocument(page)
                                }
                                return@Thread
                            }
                        }
                    }
                }
            }

            val lib = libDir()
            val tmp = File(lib, "import_${System.nanoTime()}.tmp")
            val hash = try {
                copyAndHash(uri, tmp)
            } catch (_: Throwable) {
                null
            }
            if (seq != openSeq) {
                tmp.delete()
                return@Thread
            }
            if (hash == null) {
                tmp.delete()
                handler.post {
                    if (seq == openSeq) onOpenFailed("file", quiet)
                }
                return@Thread
            }

            if (isImage) {
                val ext = nameGuess.substringAfterLast('.', "jpg").lowercase()
                val target = File(lib, "img_${hash}_${System.nanoTime()}.$ext")
                moveIntoLibrary(tmp, target)
                val persisted = if (target.isFile) target else tmp
                val ok = engine.openImages(listOf(persisted), nameGuess)
                handler.post {
                    if (seq != openSeq) return@post
                    if (!ok) {
                        persisted.delete()
                        resetShown()
                        onOpenFailed("image", quiet)
                        return@post
                    }
                    docHash = hash
                    prefs().edit()
                        .putString(KEY_LAST_HASH, hash)
                        .putString(KEY_LAST_FILE, persisted.name)
                        .putString(KEY_LAST_NAME, nameGuess)
                        .putInt(pageKey(hash), 1)
                        .putInt(KEY_LAST_PAGE, 1)
                        .remove(LEGACY_LAST_URI)
                        .apply()
                    cleanupLibrary(persisted.name)
                    startDocument(1)
                }
                return@Thread
            }

            val pfd = try {
                ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (_: Exception) {
                null
            }
            if (pfd == null) {
                tmp.delete()
                handler.post {
                    if (seq == openSeq) onOpenFailed("file", quiet)
                }
                return@Thread
            }
            if (!engine.open(pfd, nameGuess)) {
                tmp.delete()
                handler.post {
                    if (seq == openSeq) {
                        resetShown()
                        onOpenFailed("PDF", quiet)
                    }
                }
                return@Thread
            }
            val target = File(lib, "doc_${hash}_${System.nanoTime()}.pdf")
            moveIntoLibrary(tmp, target)
            val persisted = if (target.isFile) target else tmp

            val p = prefs()
            var page = p.getInt(pageKey(hash), -1)
            if (page <= 0 && initialPageHint > 0) page = initialPageHint
            if (page <= 0) page = p.getInt("page_$uri", -1)
            if (page <= 0) page = 1
            page = page.coerceIn(1, engine.pageCount)

            handler.post {
                if (seq != openSeq) return@post
                docHash = hash
                p.edit()
                    .putString(KEY_LAST_HASH, hash)
                    .putString(KEY_LAST_FILE, persisted.name)
                    .putString(KEY_LAST_NAME, nameGuess)
                    .putInt(pageKey(hash), page)
                    .putInt(KEY_LAST_PAGE, page)
                    .remove(LEGACY_LAST_URI)
                    .apply()
                cleanupLibrary(persisted.name)
                startDocument(page)
            }
        }.apply { isDaemon = true; name = "pdf-copy" }.start()
    }

    private fun fastFileHash(f: File): String {
        val raw = "${f.absolutePath}|${f.length()}|${f.lastModified()}"
        val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        val sb = StringBuilder(32)
        for (i in 0 until 16) {
            val v = bytes[i].toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0xf])
        }
        return sb.toString()
    }

    private fun onOpenFailed(what: String, quiet: Boolean) {
        if (engine.pageCount > 0) {
            hideLoading()
            if (!quiet) showHud("Could not open $what")
        } else {
            showNoDocument("Could not open $what\nPress OK for the menu, then “Open PDF”")
            if (!quiet) openMenu()
        }
    }

    private fun copyAndHash(uri: Uri, outFile: File): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val input: InputStream = contentResolver.openInputStream(uri) ?: return null
        input.use { ins ->
            FileOutputStream(outFile).use { out ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    digest.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
                out.flush()
            }
        }
        val bytes = digest.digest()
        val sb = StringBuilder(32)
        for (i in 0 until 16) {
            val v = bytes[i].toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0xf])
        }
        return sb.toString()
    }

    private fun moveIntoLibrary(tmp: File, target: File): Boolean {
        if (tmp.renameTo(target)) return true
        return try {
            tmp.inputStream().use { input ->
                target.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
            }
            tmp.delete()
            target.isFile
        } catch (_: Exception) {
            try {
                target.delete()
            } catch (_: Exception) {
            }
            false
        }
    }

    private fun cleanupLibrary(keepName: String) {
        try {
            libDir().listFiles()?.forEach { f ->
                if (f.name != keepName) {
                    try {
                        f.delete()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun displayNameOf(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx)?.let { return it }
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "document.pdf"
    }

    private fun saveCurrentPage(commit: Boolean) {
        if (engine.pageCount == 0) return
        val hash = docHash ?: return
        val e = prefs().edit()
            .putInt(pageKey(hash), currentPage)
            .putInt(KEY_LAST_PAGE, currentPage)
        if (commit) e.commit() else e.apply()
    }
}
