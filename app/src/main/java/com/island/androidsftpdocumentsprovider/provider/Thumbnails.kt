package com.island.androidsftpdocumentsprovider.provider

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.io.ByteArrayOutputStream

/**
 * Thumbnails from the EXIF thumbnail that cameras put near the start of their files: JPEG (in the EXIF block,
 * which must fit in the first 64 KB) and Sony's ARW raw files (a TIFF file; the thumbnail follows the first IFDs).
 * Only the file's first HEAD bytes are fetched, so a thumbnail costs ~64 KB however big the photo is. The camera's
 * thumbnail (160x120, letterboxed: a 3:2 photo has black bars at the top and bottom) is cropped to the photo,
 * turned upright by its EXIF orientation (cameras store every photo landscape), and raw files get a "RAW" label.
 */
object Thumbnails {
    const val HEAD = 65536

    private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()

    /** worth asking for a thumbnail: the kinds that carry one in their first HEAD bytes */
    fun supports(name: String) = ext(name) in setOf("jpg", "jpeg", "arw")

    /** the thumbnail as JPEG, from the file's first bytes; null when there is none in them */
    fun make(name: String, head: ByteArray): ByteArray? {
        val t = find(head) ?: return null
        var bmp = BitmapFactory.decodeByteArray(head, t.offset, t.length) ?: return null
        bmp = cropBars(bmp)
        bmp = upright(bmp, t.orientation)
        if (ext(name) == "arw") bmp = label(bmp, "RAW")
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        return out.toByteArray()
    }

    private class Found(val offset: Int, val length: Int, val orientation: Int)

    /** the TIFF structure: at the start (ARW), or in a JPEG's APP1 "Exif" segment */
    private fun find(b: ByteArray): Found? {
        if (b.size >= 4 && (b[0] == 'I'.code.toByte() || b[0] == 'M'.code.toByte())) return tiff(b, 0)
        if (b.size < 4 || u8(b, 0) != 0xff || u8(b, 1) != 0xd8) return null
        var p = 2
        while (p + 4 <= b.size && u8(b, p) == 0xff) {
            val marker = u8(b, p + 1)
            val len = u8(b, p + 2) shl 8 or u8(b, p + 3)
            if (marker == 0xda || marker == 0xd9) return null        // the image data: no EXIF before it
            if (marker == 0xe1 && p + 10 <= b.size && String(b, p + 4, 6, Charsets.ISO_8859_1) == "Exif\u0000\u0000")
                return tiff(b, p + 10)
            p += 2 + len
        }
        return null
    }

    /** IFD0's orientation (tag 0x112) and IFD1's JPEG thumbnail (0x201 offset, 0x202 length), relative to BASE */
    private fun tiff(b: ByteArray, base: Int): Found? {
        if (base + 8 > b.size) return null
        val le = when (String(b, base, 2, Charsets.ISO_8859_1)) { "II" -> true; "MM" -> false; else -> return null }
        fun u16(o: Int) = if (le) u8(b, o) or (u8(b, o + 1) shl 8) else (u8(b, o) shl 8) or u8(b, o + 1)
        fun u32(o: Int) = if (le) u16(o).toLong() or (u16(o + 2).toLong() shl 16) else (u16(o).toLong() shl 16) or u16(o + 2).toLong()
        fun ok(o: Long, n: Int) = o >= 0 && base + o + n <= b.size
        var orientation = 1
        var thumbOff = -1L
        var thumbLen = -1L
        var ifd = u32(base + 4)
        for (k in 0..1) {                                   // IFD0, then IFD1
            if (ifd == 0L || !ok(ifd, 2)) break
            val start = base + ifd.toInt()
            val n = u16(start)
            if (!ok(ifd + 2, n * 12 + 4)) break
            for (i in 0 until n) {
                val e = start + 2 + i * 12
                val tag = u16(e)
                val value = if (u16(e + 2) == 3) u16(e + 8).toLong() else u32(e + 8)   // SHORT or LONG
                when {
                    k == 0 && tag == 0x112 -> orientation = value.toInt()
                    k == 1 && tag == 0x201 -> thumbOff = value
                    k == 1 && tag == 0x202 -> thumbLen = value
                }
            }
            ifd = u32(start + 2 + n * 12)
        }
        if (thumbOff <= 0 || thumbLen <= 0 || !ok(thumbOff, thumbLen.toInt())) return null
        return Found(base + thumbOff.toInt(), thumbLen.toInt(), orientation)
    }

    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xff

    /** the letterbox: equally thick black bands at the top and bottom (a photo of another shape than the
     *  thumbnail), cut off; a dark photo keeps its edges unless they are black all across on both sides */
    private fun cropBars(bmp: Bitmap): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val row = IntArray(w)
        fun black(y: Int): Boolean {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            return row.all { Color.red(it) < 24 && Color.green(it) < 24 && Color.blue(it) < 24 }
        }
        var top = 0
        while (top < h / 4 && black(top)) top++
        var bottom = 0
        while (bottom < h / 4 && black(h - 1 - bottom)) bottom++
        if (top == 0 || bottom == 0 || Math.abs(top - bottom) > 1) return bmp
        return Bitmap.createBitmap(bmp, 0, top, w, h - top - bottom)
    }

    /** EXIF orientation: 3 turned 180°, 6 turn 90° clockwise, 8 turn 90° anticlockwise (mirrored ones as is) */
    private fun upright(bmp: Bitmap, orientation: Int): Bitmap {
        val degrees = when (orientation) { 3 -> 180f; 6 -> 90f; 8 -> 270f; else -> return bmp }
        val m = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    /** TEXT at the bottom centre of the middle square: still there when a file picker crops thumbnails square */
    private fun label(src: Bitmap, text: String): Bitmap {
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(bmp)
        val s = minOf(bmp.width, bmp.height)
        val sx = (bmp.width - s) / 2f
        val sy = (bmp.height - s) / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
            textSize = s * 0.105f
        }
        val tw = paint.measureText(text)
        val pad = paint.textSize * 0.35f
        val bw = tw + 2 * pad
        val bh = paint.textSize * 1.3f
        val left = sx + (s - bw) / 2
        val top = sy + s - bh - s * 0.03f
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(160, 0, 0, 0) }
        c.drawRoundRect(RectF(left, top, left + bw, top + bh), bh * 0.22f, bh * 0.22f, bg)
        val fm = paint.fontMetrics
        c.drawText(text, left + pad, top + (bh - fm.ascent - fm.descent) / 2, paint)
        return bmp
    }
}
