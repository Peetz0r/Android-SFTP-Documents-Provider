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
 * A file's thumbnail, from the small image ThumbSource finds in it (fetching only that): decoded; a camera's
 * letterboxed one (a 3:2 photo in 160x120 has black bars at the top and bottom) cropped; turned upright by its
 * EXIF orientation (cameras store every photo landscape); raw files labelled "RAW".
 */
object Thumbnails {
    fun supports(name: String) = ThumbSource.supports(name)

    /** the thumbnail as JPEG; null when the file has none we can get cheaply */
    fun make(name: String, size: Long, read: ThumbSource.Reader): ByteArray? {
        val f = ThumbSource.find(size, read) ?: return null
        var bmp = when (val i = f.image) {
            is ThumbSource.Image.Jpeg -> if (f.whole) decodeSmall(i.bytes) else BitmapFactory.decodeByteArray(i.bytes, 0, i.bytes.size)
            is ThumbSource.Image.Rgb -> {
                val b = i.bytes
                val px = IntArray(i.width * i.height) { k -> Color.rgb(b[3 * k].toInt() and 0xff, b[3 * k + 1].toInt() and 0xff, b[3 * k + 2].toInt() and 0xff) }
                Bitmap.createBitmap(px, i.width, i.height, Bitmap.Config.ARGB_8888)
            }
        } ?: return null
        if (f.letterboxed) bmp = cropBars(bmp)
        bmp = upright(bmp, f.orientation)
        if (ThumbSource.isRaw(name)) bmp = label(bmp, "RAW")
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        return out.toByteArray()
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
