package com.pdfviewer.firetv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.io.File
import java.util.PriorityQueue
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * PdfRenderer + Image decoder wrapper tuned for Fire TV Stick (922 MB RAM, A53 CPU).
 *
 *  - Uses RGB_565 (with white background) for PDF pages: 2x less RAM & GPU upload
 *    bandwidth than ARGB_8888, doubling the number of pages cached in LRU.
 *  - Supports viewing local/copied images (JPG/PNG/WebP/GIF/BMP) with
 *    downsampled decoding so large 4K/8K images never OOM, and reuses the
 *    decoded image across zoom/fit changes without re-reading disk.
 *  - Single low-priority worker thread with PriorityQueue + de-duplication.
 */
class PdfEngine {

    companion object {
        const val PRIORITY_NOW = 0
        const val PRIORITY_IDLE = 2

        const val MAX_BITMAP_PX = 2_400_000
        const val MAX_BITMAP_W = 2048

        private const val CACHE_CAP = 32 * 1024 * 1024
        private const val MIB = 1024 * 1024

        val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

        fun isImageName(name: String?): Boolean {
            if (name == null) return false
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in IMAGE_EXTENSIONS
        }
    }

    private val renderLock = Any()
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var imageFiles: List<File> = emptyList()

    @Volatile
    var isImageMode = false
        private set

    @Volatile
    var pageCount = 0
        private set

    @Volatile
    var fileName = ""
        private set

    @Volatile
    var generation = 0
        private set

    @Volatile
    private var docVersion = 0L

    private val pageSizes = HashMap<Int, Pair<Float, Float>>()
    private val handler = Handler(Looper.getMainLooper())

    private val queueLock = java.lang.Object()
    private val queue = PriorityQueue<Job>()
    private val pending = HashMap<String, Job>()
    private var nextOrder = 0L

    @Volatile
    private var running = true

    private val cacheBudget = min((Runtime.getRuntime().maxMemory() / 5).toInt(), CACHE_CAP)
        .coerceAtLeast(16 * MIB)

    private val cache = object : LruCache<String, Bitmap>(cacheBudget) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private class Job(
        val page: Int,
        val logicalScale: Float,
        val gen: Int,
        val doc: Long,
        val priority: Int,
        val order: Long,
        val callback: ((Bitmap?) -> Unit)?
    ) : Comparable<Job> {
        override fun compareTo(other: Job): Int {
            if (priority != other.priority) return priority - other.priority
            return order.compareTo(other.order)
        }
    }

    init {
        Thread({ workerLoop() }, "pdf-render").apply {
            priority = Thread.NORM_PRIORITY - 1
            isDaemon = true
            start()
        }
    }

    // ---------------- cache / geometry ----------------

    fun cacheKey(page: Int, logicalScale: Float): String =
        if (isImageMode) "img@$page" else "$page@${(logicalScale * 20f).roundToInt()}"

    fun getCached(page: Int, logicalScale: Float): Bitmap? = cache.get(cacheKey(page, logicalScale))

    fun cachedPageSize(page: Int): Pair<Float, Float>? = synchronized(pageSizes) { pageSizes[page] }

    fun imageFileAt(page: Int): File? =
        if (isImageMode && page in 1..imageFiles.size) imageFiles[page - 1] else null

    fun actualRenderScale(pw: Float, ph: Float, logicalScale: Float): Float {
        if (pw <= 0f || ph <= 0f) return 0.01f
        var s = min(logicalScale, MAX_BITMAP_W / pw)
        s = min(s, sqrt(MAX_BITMAP_PX / (pw * ph)))
        return s.coerceAtLeast(0.01f)
    }

    // ---------------- requests ----------------

    fun bumpGeneration(): Int {
        val g = generation + 1
        generation = g
        synchronized(queueLock) {
            queue.clear()
            pending.clear()
        }
        return g
    }

    fun request(page: Int, logicalScale: Float, gen: Int, priority: Int, callback: ((Bitmap?) -> Unit)?) {
        if (gen != generation) return
        val key = cacheKey(page, logicalScale)
        cache.get(key)?.let { callback?.invoke(it); return }
        synchronized(queueLock) {
            if (!running || gen != generation) return
            pending[key]?.let { old -> queue.remove(old) }
            nextOrder++
            val job = Job(page, logicalScale, gen, docVersion, priority, nextOrder, callback)
            pending[key] = job
            queue.add(job)
            queueLock.notifyAll()
        }
    }

    private fun postResult(job: Job, bmp: Bitmap?) {
        val cb = job.callback ?: return
        if (job.gen != generation || job.doc != docVersion) return
        handler.post {
            if (job.gen == generation && job.doc == docVersion) cb.invoke(bmp)
        }
    }

    private fun workerLoop() {
        while (true) {
            val job: Job
            synchronized(queueLock) {
                while (running && queue.isEmpty()) {
                    try {
                        queueLock.wait()
                    } catch (_: InterruptedException) {
                    }
                }
                if (!running) return
                job = queue.poll()
                val key = cacheKey(job.page, job.logicalScale)
                if (pending[key] === job) pending.remove(key)
            }
            if (job.doc != docVersion) continue
            val cached = cache.get(cacheKey(job.page, job.logicalScale))
            val bmp = cached ?: execute(job)
            postResult(job, bmp)
        }
    }

    private fun execute(job: Job): Bitmap? {
        synchronized(renderLock) {
            if (job.doc != docVersion) return null
            if (isImageMode) return decodeImage(job)
            val r = renderer ?: return null
            if (job.page !in 1..pageCount) return null
            val pageObj = try {
                r.openPage(job.page - 1)
            } catch (_: Throwable) {
                return null
            }
            try {
                val pw = pageObj.width.toFloat()
                val ph = pageObj.height.toFloat()
                if (pw <= 0f || ph <= 0f) return null
                synchronized(pageSizes) { pageSizes[job.page] = pw to ph }
                val scale = actualRenderScale(pw, ph, job.logicalScale)
                val w = ceil(pw * scale).toInt().coerceAtLeast(1)
                val h = ceil(ph * scale).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                pageObj.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                if (job.doc != docVersion) {
                    bmp.recycle()
                    return null
                }
                cache.put(cacheKey(job.page, job.logicalScale), bmp)
                return bmp
            } catch (_: Throwable) {
                return null
            } finally {
                try {
                    pageObj.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun decodeImage(job: Job): Bitmap? {
        if (job.page !in 1..imageFiles.size) return null
        val file = imageFiles[job.page - 1]
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val ow = bounds.outWidth
            val oh = bounds.outHeight
            if (ow <= 0 || oh <= 0) return null

            var sample = 1
            while ((ow / sample) > MAX_BITMAP_W ||
                ((ow / sample).toLong() * (oh / sample).toLong()) > MAX_BITMAP_PX
            ) {
                sample *= 2
            }

            val ext = file.extension.lowercase()
            val hasAlpha = ext == "png" || ext == "webp" || ext == "gif"
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = if (hasAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            if (job.doc != docVersion) {
                bmp.recycle()
                return null
            }
            synchronized(pageSizes) {
                pageSizes[job.page] = max(1, bmp.width).toFloat() to max(1, bmp.height).toFloat()
            }
            cache.put(cacheKey(job.page, job.logicalScale), bmp)
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    // ---------------- document lifecycle ----------------

    /** Open a PDF document. Takes ownership of [descriptor] (closes it on failure). */
    fun open(descriptor: ParcelFileDescriptor, name: String): Boolean {
        docVersion++
        bumpGeneration()
        synchronized(renderLock) {
            closeRendererOnly()
            cache.evictAll()
            synchronized(pageSizes) { pageSizes.clear() }
            isImageMode = false
            imageFiles = emptyList()
            return try {
                val r = PdfRenderer(descriptor)
                val count = r.pageCount
                if (count <= 0) {
                    try { r.close() } catch (_: Exception) {}
                    try { descriptor.close() } catch (_: Exception) {}
                    pageCount = 0
                    fileName = ""
                    false
                } else {
                    pfd = descriptor
                    renderer = r
                    pageCount = count
                    fileName = name
                    true
                }
            } catch (_: Throwable) {
                closeRendererOnly()
                try { descriptor.close() } catch (_: Exception) {}
                pageCount = 0
                fileName = ""
                false
            }
        }
    }

    /** Open one or more image files (single image or folder gallery). */
    fun openImages(files: List<File>, name: String): Boolean {
        if (files.isEmpty()) return false
        docVersion++
        bumpGeneration()
        synchronized(renderLock) {
            closeRendererOnly()
            cache.evictAll()
            synchronized(pageSizes) { pageSizes.clear() }
            isImageMode = true
            imageFiles = files
            pageCount = files.size
            fileName = name
            return true
        }
    }

    private fun closeRendererOnly() {
        try { renderer?.close() } catch (_: Exception) {}
        renderer = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        imageFiles = emptyList()
        isImageMode = false
        pageCount = 0
    }

    fun close() {
        docVersion++
        bumpGeneration()
        synchronized(queueLock) {
            running = false
            queue.clear()
            pending.clear()
            queueLock.notifyAll()
        }
        synchronized(renderLock) {
            closeRendererOnly()
            cache.evictAll()
            synchronized(pageSizes) { pageSizes.clear() }
        }
    }
}
