package com.madhu.geotagcamera

import android.Manifest
import android.app.AlertDialog
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

private class Media(
    val uri: Uri,
    val name: String,
    val isVideo: Boolean,
    val dateMs: Long,
    val lat: Double?,
    val lon: Double?,
    val desc: String
)

/** Image view with pinch-to-zoom, drag, double-tap zoom and swipe-to-change callbacks. */
private class ZoomImageView(ctx: Context) : ImageView(ctx) {
    var onSwipe: ((Int) -> Unit)? = null
    var onTap: (() -> Unit)? = null

    private val m = Matrix()
    private var cur = 1f
    private var bw = 0
    private var bh = 0

    init {
        scaleType = ScaleType.MATRIX
    }

    fun show(b: Bitmap?) {
        bw = b?.width ?: 0
        bh = b?.height ?: 0
        setImageBitmap(b)
        fit()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        fit()
    }

    private fun fit() {
        if (bw == 0 || bh == 0 || width == 0 || height == 0) return
        val s = minOf(width.toFloat() / bw, height.toFloat() / bh)
        m.reset()
        m.postScale(s, s)
        m.postTranslate((width - bw * s) / 2f, (height - bh * s) / 2f)
        cur = 1f
        imageMatrix = m
    }

    private fun clamp() {
        val r = RectF(0f, 0f, bw.toFloat(), bh.toFloat())
        m.mapRect(r)
        var dx = 0f
        var dy = 0f
        if (r.width() <= width) dx = (width - r.width()) / 2f - r.left
        else if (r.left > 0f) dx = -r.left
        else if (r.right < width) dx = width - r.right
        if (r.height() <= height) dy = (height - r.height()) / 2f - r.top
        else if (r.top > 0f) dy = -r.top
        else if (r.bottom < height) dy = height - r.bottom
        m.postTranslate(dx, dy)
    }

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val target = (cur * detector.scaleFactor).coerceIn(1f, 6f)
            val f = target / cur
            m.postScale(f, f, detector.focusX, detector.focusY)
            cur = target
            clamp()
            imageMatrix = m
            return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (cur > 1.05f) {
                fit()
            } else if (bw > 0) {
                m.postScale(2.5f, 2.5f, e.x, e.y)
                cur = 2.5f
                clamp()
                imageMatrix = m
            }
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (cur > 1.05f && !scaler.isInProgress) {
                m.postTranslate(-dx, -dy)
                clamp()
                imageMatrix = m
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (cur <= 1.05f && abs(vx) > 900f && abs(vx) > abs(vy)) {
                onSwipe?.invoke(if (vx < 0f) 1 else -1)
                return true
            }
            return false
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }
}

class ViewerActivity : ComponentActivity() {

    private val bg = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val items = ArrayList<Media>()
    private var index = 0
    private var token = 0
    private var overlayOn = true
    private var pendingDelete: Media? = null

    private lateinit var zoom: ZoomImageView
    private lateinit var video: VideoView
    private lateinit var counter: TextView
    private lateinit var infoTitle: TextView
    private lateinit var infoBody: TextView
    private lateinit var empty: TextView
    private lateinit var top: View
    private lateinit var bottom: View
    private lateinit var prev: View
    private lateinit var next: View

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        loadItems()
    }

    private val deleteLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val m = pendingDelete
        pendingDelete = null
        if (r.resultCode == RESULT_OK && m != null) {
            if (Build.VERSION.SDK_INT < 30) {
                try { contentResolver.delete(m.uri, null, null) } catch (e: Exception) {}
            }
            removed(m)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            need.add(Manifest.permission.READ_MEDIA_IMAGES)
            need.add(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = need.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) loadItems() else permLauncher.launch(missing.toTypedArray())
    }

    override fun onPause() {
        video.stopPlayback()
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        bg.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ UI

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        zoom = ZoomImageView(this).apply {
            onSwipe = { d -> go(d) }
            onTap = { toggleOverlay() }
        }
        root.addView(zoom, FrameLayout.LayoutParams(-1, -1))

        video = VideoView(this).apply { visibility = View.GONE }
        val mc = MediaController(this)
        mc.setAnchorView(video)
        video.setMediaController(mc)
        root.addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        empty = TextView(this).apply {
            text = "No photos or videos yet.\nTake one with the camera first."
            textSize = 16f
            setTextColor(0xFFB8BDC6.toInt())
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(empty, FrameLayout.LayoutParams(-1, -1))

        // Top bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        bar.addView(label("‹", 34f).apply {
            contentDescription = "Back"
            setPadding(dp(12), 0, dp(14), dp(4))
            setOnClickListener { finish() }
        })
        counter = label("", 16f).apply { typeface = Typeface.DEFAULT_BOLD }
        bar.addView(counter, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(label("Share", 15f).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { shareCurrent() }
        })
        bar.addView(label("Delete", 15f).apply {
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFF6B63.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { confirmDelete() }
        })
        top = bar
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Bottom info
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(16), dp(12), dp(16), dp(28))
        }
        infoTitle = label("", 17f).apply { typeface = Typeface.DEFAULT_BOLD }
        infoBody = label("", 13f).apply { setTextColor(0xFFD5DAE1.toInt()) }
        info.addView(infoTitle)
        info.addView(infoBody)
        bottom = info
        root.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // Side arrows (work for photos and videos)
        prev = arrow("‹", Gravity.START or Gravity.CENTER_VERTICAL) { go(-1) }
        next = arrow("›", Gravity.END or Gravity.CENTER_VERTICAL) { go(1) }
        root.addView(prev)
        root.addView(next)

        setContentView(root)
    }

    private fun label(t: String, size: Float) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(Color.WHITE)
    }

    private fun arrow(t: String, gravity: Int, click: () -> Unit): View {
        val v = TextView(this).apply {
            text = t
            textSize = 28f
            setTextColor(Color.WHITE)
            this.gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x66000000)
            }
            setOnClickListener { click() }
        }
        v.layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), gravity).apply {
            setMargins(dp(8), 0, dp(8), 0)
        }
        return v
    }

    private fun toggleOverlay() {
        overlayOn = !overlayOn
        val vis = if (overlayOn) View.VISIBLE else View.GONE
        top.visibility = vis
        bottom.visibility = vis
        updateArrows()
    }

    private fun updateArrows() {
        prev.visibility = if (overlayOn && index > 0) View.VISIBLE else View.GONE
        next.visibility = if (overlayOn && index < items.size - 1) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------ data

    @Suppress("DEPRECATION")
    private fun loadItems() {
        bg.execute {
            val out = ArrayList<Media>()
            try {
                query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, "Pictures/GeotagCamera%", out)
                query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, "Movies/GeotagCamera%", out)
            } catch (e: Exception) {
            }
            out.sortByDescending { it.dateMs }
            ui.post {
                items.clear()
                items.addAll(out)
                val want = intent.getStringExtra("uri")
                val start = if (want != null) items.indexOfFirst { it.uri.toString() == want } else 0
                showItem(start.coerceAtLeast(0))
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun query(base: Uri, isVideo: Boolean, relPath: String, out: ArrayList<Media>) {
        val proj = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED
        )
        val sel: String
        val args: Array<String>
        if (Build.VERSION.SDK_INT >= 29) {
            sel = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?"
            args = arrayOf(relPath)
        } else {
            sel = MediaStore.MediaColumns.DATA + " LIKE ?"
            args = arrayOf("%/GeotagCamera/%")
        }
        contentResolver.query(base, proj, sel, args, null)?.use { c ->
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(base, c.getLong(0))
                val name = c.getString(1) ?: if (isVideo) "video.mp4" else "photo.jpg"
                var ms = c.getLong(2) * 1000L
                var lat: Double? = null
                var lon: Double? = null
                var desc = ""
                if (!isVideo) {
                    try {
                        contentResolver.openInputStream(uri)?.use { s ->
                            val e = ExifInterface(s)
                            e.latLong?.let { ll ->
                                lat = ll[0]
                                lon = ll[1]
                            }
                            desc = e.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION) ?: ""
                            e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.let { t ->
                                try {
                                    SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(t)?.let { ms = it.time }
                                } catch (x: Exception) {
                                }
                            }
                        }
                    } catch (e: Exception) {
                    }
                }
                out.add(Media(uri, name, isVideo, ms, lat, lon, desc))
            }
        }
    }

    // ------------------------------------------------------------ paging

    private fun go(delta: Int) {
        val n = index + delta
        if (n in 0 until items.size) showItem(n)
    }

    private fun showItem(i: Int) {
        video.stopPlayback()
        if (items.isEmpty()) {
            empty.visibility = View.VISIBLE
            zoom.visibility = View.GONE
            video.visibility = View.GONE
            top.visibility = View.VISIBLE
            bottom.visibility = View.GONE
            counter.text = ""
            prev.visibility = View.GONE
            next.visibility = View.GONE
            return
        }
        empty.visibility = View.GONE
        index = i.coerceIn(0, items.size - 1)
        val m = items[index]
        token++
        val mine = token
        counter.text = (index + 1).toString() + " / " + items.size
        bottom.visibility = if (overlayOn) View.VISIBLE else View.GONE
        top.visibility = if (overlayOn) View.VISIBLE else View.GONE

        val date = SimpleDateFormat("dd/MM/yyyy  hh:mm a", Locale.US).format(Date(m.dateMs))
        if (m.isVideo) {
            infoTitle.text = "Video"
            infoBody.text = m.name + "\n" + date
        } else {
            infoTitle.text = m.desc.substringBefore(" - ").ifBlank { m.name }
            val sb = StringBuilder()
            if (m.desc.contains(" - ")) sb.append(m.desc.substringAfter(" - ")).append("\n")
            if (m.lat != null && m.lon != null) {
                sb.append(String.format(Locale.US, "Lat %.6f,  Long %.6f", m.lat, m.lon)).append("\n")
            }
            sb.append(date)
            infoBody.text = sb.toString()
        }
        updateArrows()

        if (m.isVideo) {
            zoom.visibility = View.GONE
            video.visibility = View.VISIBLE
            video.setVideoURI(m.uri)
            video.setOnPreparedListener { it.isLooping = false }
            video.start()
        } else {
            video.visibility = View.GONE
            zoom.visibility = View.VISIBLE
            zoom.show(null)
            bg.execute {
                val bmp = Img.decode(this, m.uri, 2400)
                ui.post { if (mine == token) zoom.show(bmp) }
            }
        }
    }

    // ------------------------------------------------------------ share / delete

    private fun shareCurrent() {
        if (items.isEmpty()) return
        val m = items[index]
        try {
            val type = contentResolver.getType(m.uri) ?: if (m.isVideo) "video/mp4" else "image/jpeg"
            val send = Intent(Intent.ACTION_SEND)
                .setType(type)
                .putExtra(Intent.EXTRA_STREAM, m.uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, "Share"))
        } catch (e: Exception) {
            toast("Couldn’t open the share menu")
        }
    }

    private fun confirmDelete() {
        if (items.isEmpty()) return
        val m = items[index]
        AlertDialog.Builder(this)
            .setTitle(if (m.isVideo) "Delete this video?" else "Delete this photo?")
            .setMessage("It will be removed from your phone.")
            .setPositiveButton("Delete") { _, _ -> doDelete(m) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun doDelete(m: Media) {
        try {
            val n = contentResolver.delete(m.uri, null, null)
            if (n > 0) removed(m) else askSystemDelete(m, null)
        } catch (e: SecurityException) {
            askSystemDelete(m, e)
        } catch (e: Exception) {
            toast("Couldn’t delete: " + e.message)
        }
    }

    private fun askSystemDelete(m: Media, e: SecurityException?) {
        val sender = try {
            if (Build.VERSION.SDK_INT >= 30) {
                MediaStore.createDeleteRequest(contentResolver, listOf(m.uri)).intentSender
            } else if (Build.VERSION.SDK_INT >= 29 && e is RecoverableSecurityException) {
                e.userAction.actionIntent.intentSender
            } else null
        } catch (x: Exception) {
            null
        }
        if (sender == null) {
            toast("Couldn’t delete this file")
            return
        }
        pendingDelete = m
        deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
    }

    private fun removed(m: Media) {
        val at = items.indexOf(m)
        items.remove(m)
        toast(if (m.isVideo) "Video deleted" else "Photo deleted")
        showItem(if (at >= 0) minOf(at, items.size - 1) else 0)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
