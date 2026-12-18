package com.madhu.geotagcamera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ReportPhoto(
    val uri: Uri,
    val name: String,
    val dateMs: Long,
    val lat: Double?,
    val lon: Double?,
    val desc: String
) {
    val hasGps: Boolean get() = lat != null && lon != null
    val title: String get() = desc.substringBefore(" - ").ifBlank { name }
    val address: String get() = if (desc.contains(" - ")) desc.substringAfter(" - ") else ""
}

data class ReportInfo(val company: String, val project: String, val notes: String)

data class BAGroup(
    val title: String,
    val before: ReportPhoto,
    val after: ReportPhoto,
    val beforeDesc: String,
    val afterDesc: String
)

object Img {
    /** Decodes an image so its longest side is at most maxDim (keeps memory small). */
    fun decode(ctx: Context, uri: Uri, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            val big = maxOf(bounds.outWidth, bounds.outHeight)
            while (big / (sample * 2) >= maxDim) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (e: Throwable) {
            null
        }
    }
}

object ReportBuilders {

    private const val PW = 595
    private const val PH = 842
    private const val M = 36f
    private const val NAVY = 0xFF14213D.toInt()
    private const val GRAY = 0xFF5F6B7A.toInt()
    private const val LINE = 0xFFDDE3EC.toInt()

    private val dateFmt get() = SimpleDateFormat("dd/MM/yyyy hh:mm a", Locale.US)

    private fun fmt(ms: Long): String = dateFmt.format(Date(ms))
    private fun f6(v: Double) = String.format(Locale.US, "%.6f", v)

    private fun coords(p: ReportPhoto): String =
        if (p.hasGps) "Lat " + f6(p.lat!!) + ",  Long " + f6(p.lon!!) else "Location not available"

    private fun mapsLink(p: ReportPhoto): String =
        if (p.hasGps) "https://www.google.com/maps?q=" + f6(p.lat!!) + "," + f6(p.lon!!) else ""

    // ---------------------------------------------------------------- PDF helpers

    private fun paint(size: Float, color: Int = Color.BLACK, bold: Boolean = false, align: Paint.Align = Paint.Align.LEFT) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            this.color = color
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            textAlign = align
        }

    private fun wrap(p: Paint, text: String, maxW: Float, maxLines: Int): List<String> {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val lines = ArrayList<String>()
        var cur = ""
        for (w in words) {
            val t = if (cur.isEmpty()) w else "$cur $w"
            if (p.measureText(t) > maxW && cur.isNotEmpty()) {
                lines.add(cur)
                cur = w
            } else cur = t
        }
        if (cur.isNotEmpty()) lines.add(cur)
        if (lines.size > maxLines) {
            val kept = ArrayList(lines.subList(0, maxLines))
            var last = kept[maxLines - 1]
            while (p.measureText("$last…") > maxW && last.length > 1) last = last.dropLast(1)
            kept[maxLines - 1] = "$last…"
            return kept
        }
        return lines
    }

    private fun drawLines(c: Canvas, p: Paint, lines: List<String>, x: Float, y: Float, lead: Float): Float {
        var yy = y
        for (l in lines) {
            c.drawText(l, x, yy, p)
            yy += lead
        }
        return yy
    }

    private fun drawFit(c: Canvas, bmp: Bitmap?, left: Float, top: Float, w: Float, h: Float) {
        val frame = Paint().apply { style = Paint.Style.STROKE; color = LINE; strokeWidth = 1f }
        val bgp = Paint().apply { color = 0xFFF3F5F8.toInt() }
        c.drawRect(left, top, left + w, top + h, bgp)
        if (bmp != null) {
            val s = minOf(w / bmp.width, h / bmp.height)
            val dw = bmp.width * s
            val dh = bmp.height * s
            val l = left + (w - dw) / 2f
            val t = top + (h - dh) / 2f
            c.drawBitmap(bmp, null, RectF(l, t, l + dw, t + dh), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        c.drawRect(left, top, left + w, top + h, frame)
    }

    private fun header(c: Canvas, info: ReportInfo, right: String) {
        c.drawText(info.company.ifBlank { "Geotag Camera" }, M, 46f, paint(15f, NAVY, true))
        c.drawText(right, PW - M, 46f, paint(11f, GRAY, false, Paint.Align.RIGHT))
        if (info.project.isNotBlank()) c.drawText(info.project, M, 62f, paint(11f, GRAY))
        val ln = Paint().apply { color = LINE; strokeWidth = 1.2f }
        c.drawLine(M, 72f, PW - M, 72f, ln)
    }

    private fun footer(c: Canvas, n: Int) {
        c.drawText("Created with Geotag Camera", M, 824f, paint(9f, GRAY))
        c.drawText("Page $n", PW - M, 824f, paint(9f, GRAY, false, Paint.Align.RIGHT))
    }

    // ---------------------------------------------------------------- Photo report (PDF)

    fun photoReport(ctx: Context, photos: List<ReportPhoto>, info: ReportInfo, out: File) {
        val doc = PdfDocument()
        var pageNo = 1

        // Summary page
        run {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(PW, PH, pageNo).create())
            val c = page.canvas
            c.drawText(info.company.ifBlank { "Geotag Camera" }, M, 110f, paint(16f, GRAY, true))
            c.drawText("Photo Report", M, 160f, paint(34f, NAVY, true))
            var y = 196f
            if (info.project.isNotBlank()) {
                y = drawLines(c, paint(18f, NAVY), wrap(paint(18f, NAVY), info.project, PW - 2 * M, 2), M, y, 24f)
            }
            y += 12f
            val label = paint(11f, GRAY)
            val value = paint(13f, Color.BLACK, true)
            c.drawText("Created", M, y, label); c.drawText(fmt(System.currentTimeMillis()), M + 90f, y, value); y += 22f
            c.drawText("Photos", M, y, label); c.drawText(photos.size.toString(), M + 90f, y, value); y += 22f
            photos.firstOrNull { it.hasGps }?.let {
                c.drawText("First location", M, y, label)
                c.drawText(coords(it), M + 90f, y, paint(12f, Color.BLACK, true)); y += 22f
            }
            if (info.notes.isNotBlank()) {
                y += 14f
                c.drawText("Notes", M, y, paint(12f, NAVY, true)); y += 20f
                drawLines(c, paint(12f), wrap(paint(12f), info.notes, PW - 2 * M, 14), M, y, 17f)
            }
            footer(c, pageNo)
            doc.finishPage(page)
        }

        var i = 0
        while (i < photos.size) {
            pageNo++
            val page = doc.startPage(PdfDocument.PageInfo.Builder(PW, PH, pageNo).create())
            val c = page.canvas
            header(c, info, "Photo Report")
            for (slot in 0..1) {
                if (i >= photos.size) break
                val p = photos[i]
                val top = 90f + slot * 365f
                val bmp = Img.decode(ctx, p.uri, 1400)
                drawFit(c, bmp, M, top, PW - 2 * M, 235f)
                bmp?.recycle()
                var y = top + 235f + 18f
                c.drawText("Photo ${i + 1}  -  ${p.title}", M, y, paint(12f, NAVY, true)); y += 16f
                if (p.address.isNotBlank()) {
                    y = drawLines(c, paint(10f), wrap(paint(10f), p.address, PW - 2 * M, 2), M, y, 13f)
                }
                c.drawText(coords(p), M, y, paint(10f, Color.BLACK, true)); y += 14f
                c.drawText(fmt(p.dateMs), M, y, paint(10f, GRAY)); y += 14f
                val link = mapsLink(p)
                if (link.isNotEmpty()) c.drawText(link, M, y, paint(9f, 0xFF1E5FBF.toInt()))
                i++
            }
            footer(c, pageNo)
            doc.finishPage(page)
        }

        FileOutputStream(out).use { doc.writeTo(it) }
        doc.close()
    }

    // ---------------------------------------------------------------- Before / After (PDF)

    fun beforeAfter(ctx: Context, groups: List<BAGroup>, info: ReportInfo, out: File) {
        val doc = PdfDocument()
        val boxW = (PW - 2 * M - 16f) / 2f
        var pageNo = 1

        // Summary page
        run {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(PW, PH, pageNo).create())
            val c = page.canvas
            c.drawText(info.company.ifBlank { "Geotag Camera" }, M, 110f, paint(16f, GRAY, true))
            c.drawText("Before / After Report", M, 160f, paint(30f, NAVY, true))
            var y = 196f
            if (info.project.isNotBlank()) {
                y = drawLines(c, paint(18f, NAVY), wrap(paint(18f, NAVY), info.project, PW - 2 * M, 2), M, y, 24f)
            }
            y += 12f
            val label = paint(11f, GRAY)
            val value = paint(13f, Color.BLACK, true)
            c.drawText("Created", M, y, label); c.drawText(fmt(System.currentTimeMillis()), M + 100f, y, value); y += 22f
            c.drawText("Comparisons", M, y, label); c.drawText(groups.size.toString(), M + 100f, y, value); y += 22f
            if (info.notes.isNotBlank()) {
                y += 14f
                c.drawText("Summary", M, y, paint(12f, NAVY, true)); y += 20f
                drawLines(c, paint(12f), wrap(paint(12f), info.notes, PW - 2 * M, 16), M, y, 17f)
            }
            footer(c, pageNo)
            doc.finishPage(page)
        }

        class Side(val p: ReportPhoto, val label: String, val color: Int, val desc: String)

        groups.forEachIndexed { gi, g ->
            pageNo++
            val page = doc.startPage(PdfDocument.PageInfo.Builder(PW, PH, pageNo).create())
            val c = page.canvas
            header(c, info, "Before / After")
            c.drawText(g.title.ifBlank { "Comparison " + (gi + 1) }, M, 104f, paint(20f, NAVY, true))

            val sides = listOf(
                Side(g.before, "BEFORE", 0xFFE53935.toInt(), g.beforeDesc),
                Side(g.after, "AFTER", 0xFF16A34A.toInt(), g.afterDesc)
            )
            sides.forEachIndexed { k, s ->
                val x = M + k * (boxW + 16f)
                val chip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = s.color }
                c.drawRoundRect(RectF(x, 120f, x + 70f, 140f), 6f, 6f, chip)
                c.drawText(s.label, x + 35f, 134f, paint(10f, Color.WHITE, true, Paint.Align.CENTER))
                val bmp = Img.decode(ctx, s.p.uri, 1200)
                drawFit(c, bmp, x, 146f, boxW, 300f)
                bmp?.recycle()
                var y = 146f + 300f + 18f
                c.drawText(fmt(s.p.dateMs), x, y, paint(10f, GRAY)); y += 14f
                c.drawText(if (s.p.hasGps) "Lat " + f6(s.p.lat!!) else "Location not available", x, y, paint(10f, Color.BLACK, true)); y += 13f
                if (s.p.hasGps) { c.drawText("Long " + f6(s.p.lon!!), x, y, paint(10f, Color.BLACK, true)); y += 14f }
                val text = if (s.p.address.isNotBlank()) s.p.address else s.p.title
                y = drawLines(c, paint(10f), wrap(paint(10f), text, boxW, 3), x, y, 13f)
                if (s.desc.isNotBlank()) {
                    y += 8f
                    c.drawText("Description", x, y, paint(10f, NAVY, true)); y += 14f
                    drawLines(c, paint(11f), wrap(paint(11f), s.desc, boxW, 8), x, y, 15f)
                }
            }
            footer(c, pageNo)
            doc.finishPage(page)
        }

        FileOutputStream(out).use { doc.writeTo(it) }
        doc.close()
    }

    // ---------------------------------------------------------------- KML / KMZ

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun cdata(s: String) = "<![CDATA[" + s.replace("]]>", "]]]]><![CDATA[>") + "]]>"

    private fun iso(ms: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date(ms))
    }

    private fun kmlText(photos: List<ReportPhoto>, info: ReportInfo, imgHref: (ReportPhoto) -> String?): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n<Document>\n")
        sb.append("<name>").append(esc(info.project.ifBlank { "Geotag Camera" })).append("</name>\n")
        if (info.notes.isNotBlank()) sb.append("<description>").append(cdata(info.notes)).append("</description>\n")
        for (p in photos) {
            if (!p.hasGps) continue
            val href = imgHref(p)
            val d = StringBuilder()
            if (href != null) d.append("<img src=\"").append(href).append("\" width=\"400\"/><br/>")
            if (p.address.isNotBlank()) d.append(esc(p.address)).append("<br/>")
            d.append(esc(coords(p))).append("<br/>").append(esc(fmt(p.dateMs))).append("<br/>")
            d.append("<a href=\"").append(mapsLink(p)).append("\">Open in Google Maps</a>")
            sb.append("<Placemark>\n")
            sb.append("<name>").append(esc(p.title)).append("</name>\n")
            sb.append("<description>").append(cdata(d.toString())).append("</description>\n")
            sb.append("<TimeStamp><when>").append(iso(p.dateMs)).append("</when></TimeStamp>\n")
            sb.append("<Point><coordinates>").append(f6(p.lon!!)).append(",").append(f6(p.lat!!)).append(",0</coordinates></Point>\n")
            sb.append("</Placemark>\n")
        }
        sb.append("</Document>\n</kml>\n")
        return sb.toString()
    }

    fun kml(photos: List<ReportPhoto>, info: ReportInfo, out: File) {
        out.writeText(kmlText(photos, info) { null }, Charsets.UTF_8)
    }

    fun kmz(ctx: Context, photos: List<ReportPhoto>, info: ReportInfo, out: File) {
        ZipOutputStream(FileOutputStream(out)).use { zip ->
            val kml = kmlText(photos, info) { "files/" + it.name }
            zip.putNextEntry(ZipEntry("doc.kml"))
            zip.write(kml.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for (p in photos) {
                if (!p.hasGps) continue
                val bmp = Img.decode(ctx, p.uri, 1280) ?: continue
                zip.putNextEntry(ZipEntry("files/" + p.name))
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, zip)
                zip.closeEntry()
                bmp.recycle()
            }
        }
    }
}
