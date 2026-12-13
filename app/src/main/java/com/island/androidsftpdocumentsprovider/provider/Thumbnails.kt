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
 * Thumbnails from what cameras put in their files, fetching as little of a file as it can:
 *  - JPEG: the EXIF thumbnail (EXIF must fit in the first 64 KB); a JPEG without one (a phone's, say) is decoded
 *    whole, scaled down, if it is at most SMALL_JPEG;
 *  - raw files that are TIFF inside (Sony ARW, Panasonic RW2 with its own magic, DNG): the JPEG thumbnail of IFD1;
 *    else the EXIF thumbnail of the JPEG a Panasonic RW2 embeds (tag 0x2e); else a small uncompressed RGB image in
 *    IFD0 (DNG's preview, as a PinePhone writes it); else a small JPEG in IFD0. A DNG may keep its directories at
 *    the end of the file: those are read where they are.
 * A camera's thumbnail is letterboxed (a 3:2 photo in 160x120 has black bars at the top and bottom): cropped. All
 * are turned upright by their EXIF orientation (cameras store every photo landscape), and raw files get a "RAW"
 * label. Tested with Sony ILCE-7M2 (ARW, JPEG), Panasonic DC-FZ82 (RW2, JPEG) and PinePhone (DNG, JPEG) files.
 */
object Thumbnails {
    const val HEAD = 65536
    /** the largest JPEG without an EXIF thumbnail that is fetched whole for one */
    const val SMALL_JPEG = 1 shl 20
    /** the largest thumbnail data fetched from elsewhere in a file (an IFD0 image or JPEG) */
    private const val MAX_DATA = 256 * 1024

    /** LENGTH bytes of the file from OFFSET (fewer at its end) */
    fun interface Reader { fun read(offset: Long, length: Int): ByteArray }

    private val RAW = setOf("arw", "rw2", "dng")
    private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()

    /** worth asking for a thumbnail */
    fun supports(name: String) = ext(name) in RAW || ext(name) == "jpg" || ext(name) == "jpeg"

    /** the thumbnail as JPEG; null when the file has none we can get cheaply */
    fun make(name: String, size: Long, read: Reader): ByteArray? {
        val head = read.read(0, HEAD)
        var bmp: Bitmap? = null
        var orientation = 1
        var crop = false
        val tiffAt = tiffStart(head)
        if (tiffAt >= 0) {
            val t = Tiff(head, tiffAt, read)
            orientation = t.orientation
            bmp = t.thumbnail()
            crop = bmp != null
        }
        if (bmp == null && isJpeg(head) && size <= SMALL_JPEG) {
            bmp = decodeSmall(if (size <= head.size) head else head + read.read(head.size.toLong(), (size - head.size).toInt()))
        }
        if (bmp == null) return null
        if (crop) bmp = cropBars(bmp)
        bmp = upright(bmp, orientation)
        if (ext(name) in RAW) bmp = label(bmp, "RAW")
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        return out.toByteArray()
    }

    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xff
    private fun isJpeg(b: ByteArray) = b.size >= 3 && u8(b, 0) == 0xff && u8(b, 1) == 0xd8 && u8(b, 2) == 0xff

    /** where the TIFF structure starts: at 0 (a raw file: "II"/"MM", any magic, so RW2's too), or in a JPEG's APP1
     *  "Exif" segment; -1 if none */
    private fun tiffStart(b: ByteArray): Int {
        if (b.size >= 8 && (b[0] == 'I'.code.toByte() && b[1] == 'I'.code.toByte() ||
                            b[0] == 'M'.code.toByte() && b[1] == 'M'.code.toByte())) return 0
        if (!isJpeg(b)) return -1
        var p = 2
        while (p + 4 <= b.size && u8(b, p) == 0xff) {
            val marker = u8(b, p + 1)
            val len = u8(b, p + 2) shl 8 or u8(b, p + 3)
            if (marker == 0xda || marker == 0xd9) return -1        // the image data: no EXIF before it
            if (marker == 0xe1 && p + 10 <= b.size && String(b, p + 4, 6, Charsets.ISO_8859_1) == "Exif\u0000\u0000")
                return p + 10
            p += 2 + len
        }
        return -1
    }

    /** a TIFF structure at BASE of the file: what is in HEAD is taken from there, the rest read */
    private class Tiff(val head: ByteArray, val base: Int, val reader: Reader) {
        val le = head[base] == 'I'.code.toByte()
        var orientation = 1

        private var extra = ByteArray(0)
        private var extraAt = -1L

        /** N bytes at O (relative to the TIFF start); null if past the end. Past HEAD at least 4 KB are read at once
         *  and kept, so an IFD far into the file (a DNG's, at its end) costs one read, not two. */
        fun bytes(o: Long, n: Int): ByteArray? {
            if (o < 0 || n < 0) return null
            val abs = base + o
            if (abs + n <= head.size) return head.copyOfRange(abs.toInt(), (abs + n).toInt())
            if (extraAt < 0 || abs < extraAt || abs + n > extraAt + extra.size) {
                extra = reader.read(abs, maxOf(n, 4096))
                extraAt = abs
            }
            if (abs + n > extraAt + extra.size) return null
            return extra.copyOfRange((abs - extraAt).toInt(), (abs - extraAt + n).toInt())
        }
        fun u16(b: ByteArray, o: Int) = if (le) (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
                                        else ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)
        fun u32(b: ByteArray, o: Int) = if (le) u16(b, o).toLong() or (u16(b, o + 2).toLong() shl 16)
                                        else (u16(b, o).toLong() shl 16) or u16(b, o + 2).toLong()

        /** one IFD's tags (a single SHORT or LONG value each) and where the next IFD is (0: none) */
        fun ifd(o: Long): Pair<Map<Int, Long>, Long>? {
            val c = bytes(o, 2) ?: return null
            val n = u16(c, 0)
            if (n == 0 || n > 1000) return null
            val e = bytes(o + 2, n * 12 + 4) ?: return null
            val tags = HashMap<Int, Long>()
            for (i in 0 until n) {
                val p = i * 12
                val tag = u16(e, p)
                val type = u16(e, p + 2)
                val count = u32(e, p + 4)
                if (count == 1L && (type == 3 || type == 4))
                    tags[tag] = if (type == 3) u16(e, p + 8).toLong() else u32(e, p + 8)
                if (tag == 0x2e && type == 7 && count > 4) {          // Panasonic's JpgFromRaw: where, how long
                    tags[0x2e] = u32(e, p + 8)
                    tags[-0x2e] = count
                }
            }
            return Pair(tags, u32(e, n * 12))
        }

        fun jpeg(tags: Map<Int, Long>, max: Int): Bitmap? {
            val off = tags[0x201] ?: return null
            val len = tags[0x202] ?: return null
            if (len <= 0 || len > max) return null
            val b = bytes(off, len.toInt()) ?: return null
            return BitmapFactory.decodeByteArray(b, 0, b.size)
        }

        /** a small uncompressed 8-bit RGB image in one strip (DNG's preview) */
        fun rgb(tags: Map<Int, Long>): Bitmap? {
            if (tags[0x103] != 1L || tags[0x106] != 2L || tags[0x115] != 3L || (tags[0x11c] ?: 1L) != 1L) return null
            val w = (tags[0x100] ?: return null).toInt()
            val h = (tags[0x101] ?: return null).toInt()
            val off = tags[0x111] ?: return null
            if (w <= 0 || h <= 0 || w > 1024 || h > 1024 || tags[0x117] != w.toLong() * h * 3 || w * h * 3 > MAX_DATA)
                return null                                   // the byte count says 8 bits per sample
            val b = bytes(off, w * h * 3) ?: return null
            val px = IntArray(w * h) { i -> Color.rgb(b[3 * i].toInt() and 0xff, b[3 * i + 1].toInt() and 0xff, b[3 * i + 2].toInt() and 0xff) }
            return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        }

        /** IFD1's JPEG thumbnail, else the EXIF thumbnail of a JPEG embedded in IFD0 (Panasonic's RW2), else IFD0's
         *  small RGB image, else a small JPEG in IFD0 (orientation from IFD0) */
        fun thumbnail(): Bitmap? {
            val h = bytes(4, 4) ?: return null
            val (ifd0, next) = ifd(u32(h, 0)) ?: return null
            orientation = (ifd0[0x112] ?: 1L).toInt()
            if (next != 0L) ifd(next)?.let { (ifd1, _) -> jpeg(ifd1, MAX_DATA)?.let { return it } }
            val inner = ifd0[0x2e]
            if (inner != null) {
                val start = bytes(inner, minOf((ifd0[-0x2e] ?: 0L).toInt(), 4096))     /* its EXIF header is near its start */
                val at = if (start == null) -1 else tiffStart(start)
                if (at >= 0) {
                    val t = Tiff(head, base + inner.toInt() + at, reader)
                    t.thumbnail()?.let { orientation = t.orientation; return it }
                }
            }
            return rgb(ifd0) ?: jpeg(ifd0, MAX_DATA / 2)
        }
    }

    /** a whole JPEG, decoded at 1/2, 1/4, ... so that its longer side is still at least 320 pixels */
    private fun decodeSmall(b: ByteArray): Bitmap? {
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= 320) sample *= 2
        val d = BitmapFactory.Options()
        d.inSampleSize = sample
        return BitmapFactory.decodeByteArray(b, 0, b.size, d)
    }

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
