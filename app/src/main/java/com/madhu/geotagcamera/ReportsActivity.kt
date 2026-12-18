package com.madhu.geotagcamera

import android.Manifest
import android.app.AlertDialog
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

private enum class ReportType { PHOTO, BEFORE_AFTER, KMZ, KML }

private const val NAVY = 0xFF14213D.toInt()
private const val GRAY = 0xFF5F6B7A.toInt()
private const val LINE = 0xFFDDE3EC.toInt()

/** Square grid cell with a thumbnail and a selection-order badge. */
private class Cell(ctx: Context, d: Float) : FrameLayout(ctx) {
    val iv = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(0xFFE0E4EA.toInt())
    }
    val badge = TextView(ctx).apply {
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF1E5FBF.toInt())
            setStroke((2 * d).toInt(), Color.WHITE)
        }
        visibility = View.GONE
    }
    var key = ""

    init {
        addView(iv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val lp = LayoutParams((26 * d).toInt(), (26 * d).toInt(), Gravity.TOP or Gravity.END)
        lp.setMargins(0, (6 * d).toInt(), (6 * d).toInt(), 0)
        addView(badge, lp)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}

class ReportsActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences
    private val bg = Executors.newFixedThreadPool(3)
    private val ui = Handler(Looper.getMainLooper())
    private val thumbs = LruCache<String, Bitmap>(90)

    private var photos: List<ReportPhoto> = emptyList()
    private var mode = ReportType.PHOTO
    private val selected = ArrayList<ReportPhoto>()
    private var inPicker = false
    private var adapter: BaseAdapter? = null
    private var countText: TextView? = null
    private var emptyText: TextView? = null
    private var loading = false

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        loadPhotos()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("geotag", MODE_PRIVATE)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (inPicker) showHome() else finish()
            }
        })
        showHome()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        bg.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ home

    private fun showHome() {
        inPicker = false
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        root.addView(topBar("Reports", null))
        val sv = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        col.addView(card("PDF", 0xFF1E5FBF.toInt(), "Photo Report",
            "Turn captured photos into a PDF report with your company details, project info, and GPS data.",
            ReportType.PHOTO))
        col.addView(card("B/A", 0xFF2E7D32.toInt(), "Before / After",
            "Document changes with side-by-side photos, descriptions, and location.",
            ReportType.BEFORE_AFTER))
        col.addView(card("KMZ", 0xFFE65100.toInt(), "KMZ Report",
            "Export photos and their locations together in one file to view in Google Earth.",
            ReportType.KMZ))
        col.addView(card("KML", 0xFF6A1B9A.toInt(), "KML Report",
            "Export photo locations as map pins for Google Earth and compatible mapping apps.",
            ReportType.KML))
        sv.addView(col)
        root.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun topBar(title: String, action: Pair<String, () -> Unit>?): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(10), dp(12), dp(10))
            elevation = dp(3).toFloat()
        }
        val back = TextView(this).apply {
            text = "‹"
            textSize = 34f
            setTextColor(NAVY)
            setPadding(dp(12), 0, dp(14), dp(4))
            contentDescription = "Back"
            setOnClickListener { if (inPicker) showHome() else finish() }
        }
        val t = TextView(this).apply {
            text = title
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(NAVY)
        }
        bar.addView(back)
        bar.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        if (action != null) {
            bar.addView(TextView(this).apply {
                text = action.first
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFF1E5FBF.toInt())
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setOnClickListener { action.second() }
            })
        }
        return bar
    }

    private fun card(badge: String, color: Int, title: String, desc: String, type: ReportType): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), LINE)
            }
            isClickable = true
            setOnClickListener { openPicker(type) }
        }
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.setMargins(0, dp(10), 0, dp(4))
        row.layoutParams = lp

        row.addView(TextView(this).apply {
            text = badge
            gravity = Gravity.CENTER
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(14).toFloat()
            }
        }, LinearLayout.LayoutParams(dp(68), dp(68)))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(8), 0)
        }
        col.addView(TextView(this).apply {
            text = title
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(NAVY)
        })
        col.addView(TextView(this).apply {
            text = desc
            textSize = 14f
            setTextColor(GRAY)
            setPadding(0, dp(4), 0, 0)
        })
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(TextView(this).apply {
            text = "›"
            textSize = 30f
            setTextColor(NAVY)
        })
        return row
    }

    // ------------------------------------------------------------ picker

    private fun openPicker(type: ReportType) {
        mode = type
        selected.clear()
        inPicker = true

        val title = when (type) {
            ReportType.PHOTO -> "Photo Report"
            ReportType.BEFORE_AFTER -> "Before / After"
            ReportType.KMZ -> "KMZ Report"
            ReportType.KML -> "KML Report"
        }
        val hint = when (type) {
            ReportType.PHOTO -> "Tap photos to include. They appear in the order you pick them."
            ReportType.BEFORE_AFTER -> "Pick photos in pairs: first the Before, then the After."
            ReportType.KMZ, ReportType.KML -> "Pick photos to put on the map. Photos without a GPS position are skipped."
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        root.addView(topBar(title, Pair("Select all", { toggleAll() })))
        root.addView(TextView(this).apply {
            text = hint
            textSize = 13f
            setTextColor(GRAY)
            setPadding(dp(16), dp(10), dp(16), dp(6))
        })

        val d = resources.displayMetrics.density
        val grid = GridView(this).apply {
            numColumns = 3
            horizontalSpacing = dp(4)
            verticalSpacing = dp(4)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            setPadding(dp(4), dp(4), dp(4), dp(4))
            clipToPadding = false
        }
        val ad = object : BaseAdapter() {
            override fun getCount() = photos.size
            override fun getItem(position: Int) = photos[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val cell = (convertView as? Cell) ?: Cell(this@ReportsActivity, d)
                val p = photos[position]
                loadThumb(p, cell)
                val idx = selected.indexOf(p)
                if (idx >= 0) {
                    cell.badge.text = (idx + 1).toString()
                    cell.badge.visibility = View.VISIBLE
                    cell.iv.alpha = 0.55f
                } else {
                    cell.badge.visibility = View.GONE
                    cell.iv.alpha = 1f
                }
                return cell
            }
        }
        adapter = ad
        grid.adapter = ad
        grid.setOnItemClickListener { _, _, position, _ ->
            val p = photos[position]
            if (!selected.remove(p)) selected.add(p)
            ad.notifyDataSetChanged()
            updateCount()
        }

        val frame = FrameLayout(this)
        frame.addView(grid, FrameLayout.LayoutParams(-1, -1))
        val empty = TextView(this).apply {
            text = "Loading photos…"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(GRAY)
        }
        emptyText = empty
        frame.addView(empty, FrameLayout.LayoutParams(-1, -1))
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(Color.WHITE)
            elevation = dp(8).toFloat()
        }
        val count = TextView(this).apply {
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(NAVY)
        }
        countText = count
        bottom.addView(count, LinearLayout.LayoutParams(0, -2, 1f))
        bottom.addView(Button(this).apply {
            text = "Create report"
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = GradientDrawable().apply {
                setColor(NAVY)
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(22), dp(10), dp(22), dp(10))
            setOnClickListener { onCreateClicked() }
        })
        root.addView(bottom)

        setContentView(root)
        updateCount()
        ensureLoaded()
    }

    private fun updateCount() {
        countText?.text = selected.size.toString() + " selected"
    }

    private fun toggleAll() {
        if (selected.size == photos.size) selected.clear() else {
            selected.clear()
            selected.addAll(photos)
        }
        adapter?.notifyDataSetChanged()
        updateCount()
    }

    private fun loadThumb(p: ReportPhoto, cell: Cell) {
        val key = p.uri.toString()
        cell.key = key
        val hit = thumbs.get(key)
        if (hit != null) {
            cell.iv.setImageBitmap(hit)
            return
        }
        cell.iv.setImageDrawable(null)
        bg.execute {
            val bmp = Img.decode(this, p.uri, 320)
            if (bmp != null) {
                thumbs.put(key, bmp)
                ui.post { if (cell.key == key) cell.iv.setImageBitmap(bmp) }
            }
        }
    }

    // ------------------------------------------------------------ photo list

    private fun mediaPermission() =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun ensureLoaded() {
        if (ContextCompat.checkSelfPermission(this, mediaPermission()) != PackageManager.PERMISSION_GRANTED) {
            permLauncher.launch(mediaPermission())
        } else {
            loadPhotos()
        }
    }

    @Suppress("DEPRECATION")
    private fun loadPhotos() {
        if (loading) return
        loading = true
        bg.execute {
            val out = ArrayList<ReportPhoto>()
            try {
                val proj = arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.DATE_ADDED
                )
                val sel: String
                val args: Array<String>
                if (Build.VERSION.SDK_INT >= 29) {
                    sel = MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?"
                    args = arrayOf("Pictures/GeotagCamera%")
                } else {
                    sel = MediaStore.Images.Media.DATA + " LIKE ?"
                    args = arrayOf("%/GeotagCamera/%")
                }
                contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, proj, sel, args,
                    MediaStore.Images.Media.DATE_ADDED + " DESC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val name = c.getString(1) ?: "photo.jpg"
                        val added = c.getLong(2) * 1000L
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        var lat: Double? = null
                        var lon: Double? = null
                        var desc = ""
                        var ms = added
                        try {
                            contentResolver.openInputStream(uri)?.use { s ->
                                val e = ExifInterface(s)
                                val ll = e.latLong
                                if (ll != null) {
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
                        out.add(ReportPhoto(uri, name, ms, lat, lon, desc))
                    }
                }
            } catch (e: Exception) {
            }
            ui.post {
                loading = false
                photos = out
                adapter?.notifyDataSetChanged()
                emptyText?.let {
                    it.text = "No photos yet.\nTake some photos with the camera first."
                    it.visibility = if (out.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    // ------------------------------------------------------------ create

    private fun onCreateClicked() {
        if (selected.isEmpty()) {
            toast("Select at least one photo")
            return
        }
        when (mode) {
            ReportType.BEFORE_AFTER -> {
                if (selected.size % 2 != 0) {
                    toast("Pick photos in pairs (Before, After)")
                    return
                }
                askDetails()
            }
            ReportType.PHOTO -> askDetails()
            ReportType.KMZ, ReportType.KML -> {
                if (selected.none { it.hasGps }) {
                    toast("None of the selected photos has a GPS position")
                    return
                }
                generate(ReportInfo("", prefs.getString("rep_project", "") ?: "", ""))
            }
        }
    }

    private fun askDetails() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
        }
        fun field(hint: String, key: String, lines: Int): EditText {
            val e = EditText(this).apply {
                this.hint = hint
                setText(prefs.getString(key, ""))
                if (lines > 1) {
                    minLines = lines
                    gravity = Gravity.TOP
                } else setSingleLine()
            }
            col.addView(e)
            return e
        }
        val company = field("Company name", "rep_company", 1)
        val project = field("Project / report title", "rep_project", 1)
        val notes = field(
            if (mode == ReportType.BEFORE_AFTER) "Description of the change" else "Notes (optional)",
            "rep_notes", 3
        )
        AlertDialog.Builder(this)
            .setTitle("Report details")
            .setView(col)
            .setPositiveButton("Create") { _, _ ->
                val info = ReportInfo(
                    company.text.toString().trim(),
                    project.text.toString().trim(),
                    notes.text.toString().trim()
                )
                prefs.edit()
                    .putString("rep_company", info.company)
                    .putString("rep_project", info.project)
                    .putString("rep_notes", info.notes)
                    .apply()
                generate(info)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun generate(info: ReportInfo) {
        val list = ArrayList(selected)
        val dlg = AlertDialog.Builder(this).setMessage("Creating report…").setCancelable(false).show()
        bg.execute {
            try {
                val dir = File(cacheDir, "reports").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val file: File
                val mime: String
                when (mode) {
                    ReportType.PHOTO -> {
                        file = File(dir, "PhotoReport_$stamp.pdf")
                        mime = "application/pdf"
                        ReportBuilders.photoReport(this, list, info, file)
                    }
                    ReportType.BEFORE_AFTER -> {
                        file = File(dir, "BeforeAfter_$stamp.pdf")
                        mime = "application/pdf"
                        ReportBuilders.beforeAfter(this, list, info, file)
                    }
                    ReportType.KMZ -> {
                        file = File(dir, "Photos_$stamp.kmz")
                        mime = "application/vnd.google-earth.kmz"
                        ReportBuilders.kmz(this, list, info, file)
                    }
                    ReportType.KML -> {
                        file = File(dir, "Locations_$stamp.kml")
                        mime = "application/vnd.google-earth.kml+xml"
                        ReportBuilders.kml(list, info, file)
                    }
                }
                val skipped = if (mode == ReportType.KMZ || mode == ReportType.KML) list.count { !it.hasGps } else 0
                ui.post {
                    dlg.dismiss()
                    finishReport(file, mime, skipped)
                }
            } catch (e: Throwable) {
                ui.post {
                    dlg.dismiss()
                    toast("Couldn’t create the report: " + e.message)
                }
            }
        }
    }

    private fun finishReport(file: File, mime: String, skipped: Int) {
        val saved = saveCopy(file, mime)
        var msg = if (saved) "Saved to Downloads/GeotagCamera" else "Report ready"
        if (skipped > 0) msg += " ($skipped photo(s) without GPS skipped)"
        toast(msg)
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, "Share report"))
        } catch (e: Exception) {
            toast("Couldn’t open the share menu")
        }
    }

    private fun saveCopy(f: File, mime: String): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/GeotagCamera")
            }
            val u = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return false
            contentResolver.openOutputStream(u)?.use { o -> f.inputStream().use { it.copyTo(o) } }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
