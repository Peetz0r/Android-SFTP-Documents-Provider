package com.island.androidsftpdocumentsprovider.provider

/**
 * Where a photo file keeps a small image of itself, fetching as little of the file as it can (no Android here, so
 * it can be tested on any JVM: ThumbSourceTest; Thumbnails turns what it finds into a thumbnail):
 *  - JPEG: the EXIF thumbnail (EXIF must fit in the first 64 KB); a JPEG without one (a phone's, say) whole, if it
 *    is at most SMALL_JPEG;
 *  - raw files that are TIFF inside (Sony ARW, SR2, SRF; Panasonic RW2 with its own magic; Canon CR2; Nikon NEF,
 *    NRW; Olympus and OM System ORF; DNG): the JPEG thumbnail of IFD1; else the EXIF thumbnail of the JPEG a
 *    Panasonic RW2 embeds (tag 0x2e); else a small uncompressed RGB image in IFD0 (DNG, NEF); else a small JPEG in
 *    IFD0 (NRW) or as IFD0's strip (DJI's DNG); else the maker note's (Olympus, OM System). A DNG may keep its
 *    directories at the end of the file: those are read where they are;
 *  - Fujifilm RAF: the EXIF thumbnail of the JPEG its header points to;
 *  - Canon CR3: its THMB box (and the orientation from CMT1).
 * None: Canon's old CRW (none in it: its camera wrote a .THM file), DNGs with only a big preview (an iPhone's).
 */
object ThumbSource {
    const val HEAD = 65536
    /** the largest JPEG without an EXIF thumbnail that is fetched whole for one */
    const val SMALL_JPEG = 1 shl 20
    /** the largest thumbnail data fetched from elsewhere in a file */
    const val MAX_DATA = 256 * 1024

    /** LENGTH bytes of the file from OFFSET (fewer at its end) */
    fun interface Reader { fun read(offset: Long, length: Int): ByteArray }

    sealed class Image {
        class Jpeg(val bytes: ByteArray) : Image()
        /** 8 bits per sample, R G B, rows top down */
        class Rgb(val width: Int, val height: Int, val bytes: ByteArray) : Image()
    }

    /** IMAGE, its EXIF ORIENTATION; LETTERBOXED: a camera's thumbnail (black bars possible); WHOLE: a whole JPEG
     *  (decode it scaled down); HOW: where it came from (for logs and tests) */
    class Found(val image: Image, val orientation: Int, val letterboxed: Boolean, val whole: Boolean, val how: String)

    private val RAW = setOf("arw", "sr2", "srf", "rw2", "dng", "cr2", "cr3", "nef", "nrw", "orf", "raf")
    private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()
    fun isRaw(name: String) = ext(name) in RAW
    /** worth asking for a thumbnail */
    fun supports(name: String) = isRaw(name) || ext(name) == "jpg" || ext(name) == "jpeg"

    /** the small image in a file of SIZE bytes, or null */
    fun find(size: Long, read: Reader): Found? {
        val head = read.read(0, minOf(HEAD.toLong(), size).toInt().coerceAtLeast(0))
        val tiffAt = tiffStart(head)
        if (tiffAt >= 0) {
            val t = Tiff(head, tiffAt, read)
            t.thumbnail()?.let { (img, how) -> return Found(img, t.orientation, true, false, how) }
        } else if (head.size >= 92 && String(head, 0, 16, Charsets.ISO_8859_1) == "FUJIFILMCCD-RAW ") {
            val off = beU32(head, 84)                  // where its JPEG is (big endian)
            if (off in 1 until head.size) {
                val at = tiffStart(head.copyOfRange(off.toInt(), head.size))
                if (at >= 0) {
                    val t = Tiff(head, off.toInt() + at, read)
                    t.thumbnail()?.let { (img, how) -> return Found(img, t.orientation, true, false, "RAF JPEG, $how") }
                }
            }
        } else if (head.size >= 12 && String(head, 4, 8, Charsets.ISO_8859_1) == "ftypcrx ") {
            cr3(head, read)?.let { return it }
        }
        if (isJpeg(head) && size <= SMALL_JPEG) {
            val whole = if (size <= head.size) head else head + read.read(head.size.toLong(), (size - head.size).toInt())
            if (whole.size.toLong() == size) {
                val t = tiffStart(head).let { if (it >= 0) Tiff(head, it, read) else null }
                val orientation = t?.let { tt -> tt.bytes(4, 4)?.let { h -> tt.ifd(tt.u32(h, 0))?.first?.get(0x112)?.toInt() } } ?: 1
                return Found(Image.Jpeg(whole), orientation, false, true, "whole JPEG")
            }
        }
        return null
    }

    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xff
    private fun beU32(b: ByteArray, o: Int) = (u8(b, o).toLong() shl 24) or (u8(b, o + 1).toLong() shl 16) or
                                              (u8(b, o + 2).toLong() shl 8) or u8(b, o + 3).toLong()
    private fun isJpeg(b: ByteArray) = b.size >= 3 && u8(b, 0) == 0xff && u8(b, 1) == 0xd8 && u8(b, 2) == 0xff

    /** where the TIFF structure starts: at 0 (a raw file: "II"/"MM", any magic, so RW2's and ORF's too), or in a
     *  JPEG's APP1 "Exif" segment; -1 if none */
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

    /** Canon CR3 (ISO base media, like MP4): moov, then Canon's uuid box, holds THMB (a JPEG from its 24th byte on,
     *  its length at 16) and CMT1 (a TIFF structure: the orientation). Its boxes are near the start, in HEAD. */
    private const val CANON_UUID = "85c0b687820f11e08111f4ce462b6a48"
    private fun cr3(head: ByteArray, read: Reader): Found? {
        fun box(o: Int): Pair<String, Int>? {
            if (o < 0 || o + 8 > head.size) return null
            val n = beU32(head, o)
            if (n < 8 || n > Int.MAX_VALUE) return null
            return Pair(String(head, o + 4, 4, Charsets.ISO_8859_1), n.toInt())
        }
        fun find(start: Int, end: Int, name: String, uuid: String? = null): Int {
            var o = start
            while (o + 8 <= minOf(end, head.size)) {
                val (t, n) = box(o) ?: return -1
                if (t == name && (uuid == null || o + 24 <= head.size &&
                        head.copyOfRange(o + 8, o + 24).joinToString("") { "%02x".format(it) } == uuid)) return o
                o += n
            }
            return -1
        }
        val moov = find(0, head.size, "moov")
        if (moov < 0) return null
        val canon = find(moov + 8, moov + box(moov)!!.second, "uuid", CANON_UUID)
        if (canon < 0) return null
        val canonEnd = canon + box(canon)!!.second
        val thmb = find(canon + 24, canonEnd, "THMB")
        if (thmb < 0 || thmb + 24 > head.size) return null
        val len = beU32(head, thmb + 16)
        if (len <= 0 || len > MAX_DATA) return null
        val jpeg = if (thmb + 24 + len <= head.size) head.copyOfRange(thmb + 24, thmb + 24 + len.toInt())
                   else read.read((thmb + 24).toLong(), len.toInt())
        if (jpeg.size.toLong() != len || !isJpeg(jpeg)) return null
        var orientation = 1
        val cmt1 = find(canon + 24, canonEnd, "CMT1")
        if (cmt1 >= 0 && cmt1 + 16 <= head.size) {
            val t = Tiff(head, cmt1 + 8, read)
            t.bytes(4, 4)?.let { h -> t.ifd(t.u32(h, 0))?.let { orientation = (it.first[0x112] ?: 1L).toInt() } }
        }
        return Found(Image.Jpeg(jpeg), orientation, true, false, "CR3 THMB")
    }

    /** a TIFF structure at BASE of the file: what is in HEAD is taken from there, the rest read */
    private class Tiff(val head: ByteArray, val base: Int, val reader: Reader, littleEndian: Boolean? = null) {
        val le = littleEndian ?: (head[base] == 'I'.code.toByte())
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

        /** one IFD: its tags with a single SHORT or LONG value; for UNDEFINED data (a JPEG, a maker note) where
         *  (tag) and how long (-tag); and where the next IFD is (0: none) */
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
                if (type == 7 && count > 4) {
                    tags[tag] = u32(e, p + 8)
                    tags[-tag] = count
                }
            }
            return Pair(tags, u32(e, n * 12))
        }

        private fun jpegAt(off: Long, len: Long, max: Int): Image? {
            if (len <= 0 || len > max) return null
            val b = bytes(off, len.toInt()) ?: return null
            return if (isJpeg(b)) Image.Jpeg(b) else null
        }

        /** tags 0x201, 0x202: a JPEG */
        fun jpeg(tags: Map<Int, Long>, max: Int): Image? {
            val off = tags[0x201] ?: return null
            val len = tags[0x202] ?: return null
            return jpegAt(off, len, max)
        }

        /** a JPEG stored as the IFD's one strip (DNG's preview as DJI writes it: compression 6 or 7) */
        fun jpegStrip(tags: Map<Int, Long>, max: Int): Image? {
            val c = tags[0x103]
            if (c != 6L && c != 7L) return null
            return jpegAt(tags[0x111] ?: return null, tags[0x117] ?: return null, max)
        }

        /** a small uncompressed 8-bit RGB image in one strip (DNG's and NEF's) */
        fun rgb(tags: Map<Int, Long>): Image? {
            if (tags[0x103] != 1L || tags[0x106] != 2L || tags[0x115] != 3L || (tags[0x11c] ?: 1L) != 1L) return null
            val w = (tags[0x100] ?: return null).toInt()
            val h = (tags[0x101] ?: return null).toInt()
            val off = tags[0x111] ?: return null
            if (w <= 0 || h <= 0 || w > 1024 || h > 1024 || tags[0x117] != w.toLong() * h * 3 || w * h * 3 > MAX_DATA)
                return null                                   // the byte count says 8 bits per sample
            return Image.Rgb(w, h, bytes(off, w * h * 3) ?: return null)
        }

        /** Olympus' and OM System's thumbnail, in their maker note (EXIF tag 0x927c; its tag 0x100): "OM SYSTEM"
         *  (directory at 16), "OLYMPUS" (at 12), offsets from the maker note; the oldest "OLYMP" (at 8), offsets
         *  from the TIFF start */
        fun makerNote(ifd0: Map<Int, Long>): Image? {
            val exifAt = ifd0[0x8769] ?: return null
            val (exif, _) = ifd(exifAt) ?: return null
            val mn = exif[0x927c] ?: return null
            val h = bytes(mn, 16) ?: return null
            val id = String(h, 0, 12, Charsets.ISO_8859_1)
            val (t, at) = when {
                id == "OM SYSTEM\u0000\u0000\u0000" -> Pair(Tiff(head, base + mn.toInt(), reader, h[12] == 'I'.code.toByte()), 16L)
                id.startsWith("OLYMPUS\u0000") -> Pair(Tiff(head, base + mn.toInt(), reader, h[8] == 'I'.code.toByte()), 12L)
                id.startsWith("OLYMP\u0000") -> Pair(this, mn + 8)
                else -> return null
            }
            val (m, _) = t.ifd(at) ?: return null
            return t.jpegAt(m[0x100] ?: return null, m[-0x100] ?: return null, MAX_DATA)
        }

        /** the first of: IFD1's JPEG thumbnail, the EXIF thumbnail of a JPEG embedded in IFD0 (Panasonic's RW2),
         *  IFD0's small RGB image (DNG, NEF), a small JPEG in IFD0 (NRW) or as its strip (DJI's DNG), the maker
         *  note's (Olympus, OM System); the orientation from IFD0. With where it came from. */
        fun thumbnail(): Pair<Image, String>? {
            val h = bytes(4, 4) ?: return null
            val (ifd0, next) = ifd(u32(h, 0)) ?: return null
            orientation = (ifd0[0x112] ?: 1L).toInt()
            if (next != 0L) ifd(next)?.let { (ifd1, _) -> jpeg(ifd1, MAX_DATA)?.let { return Pair(it, "IFD1 JPEG") } }
            val inner = ifd0[0x2e]
            if (inner != null) {
                val start = bytes(inner, minOf((ifd0[-0x2e] ?: 0L).toInt(), 4096))     // its EXIF header is near its start
                val at = if (start == null) -1 else tiffStart(start)
                if (at >= 0) {
                    val t = Tiff(head, base + inner.toInt() + at, reader)
                    t.thumbnail()?.let { orientation = t.orientation; return Pair(it.first, "embedded JPEG, " + it.second) }
                }
            }
            rgb(ifd0)?.let { return Pair(it, "IFD0 RGB") }
            jpeg(ifd0, MAX_DATA / 2)?.let { return Pair(it, "IFD0 JPEG") }
            jpegStrip(ifd0, MAX_DATA / 2)?.let { return Pair(it, "IFD0 JPEG strip") }
            makerNote(ifd0)?.let { return Pair(it, "maker note") }
            return null
        }
    }
}
