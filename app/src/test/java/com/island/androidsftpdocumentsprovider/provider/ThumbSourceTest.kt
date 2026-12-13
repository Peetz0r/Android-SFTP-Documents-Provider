package com.island.androidsftpdocumentsprovider.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import javax.imageio.ImageIO

/**
 * ThumbSource on sample photo files (not in the repository: THUMB_SAMPLES, a list of directories separated by ':';
 * skipped without it). Each file three times: with an exact reader (what is found must be what EXPECTED says, and
 * decode), and with readers that return less than asked (half, at most 100 bytes), as a slow or odd server might:
 * those must not throw. A report of each (where the image came from, its size, how many reads and bytes) goes to
 * THUMB_REPORT if set.
 */
class ThumbSourceTest {
    /** where each sample's image should come from (a prefix of Found.how); null: none to be found */
    private val expected = mapOf(
        "Sony-a7III.ARW" to "IFD1 JPEG", "Sony-DSC-R1.SR2" to "IFD1 JPEG", "Sony-DSC-F828.SRF" to "IFD1 JPEG",
        "Canon-5D-Mark-IV.CR2" to "IFD1 JPEG", "Canon-EOS-R.CR3" to "CR3 THMB", "Canon-EOS-D60.CRW" to null,
        "Nikon-Z6.NEF" to "IFD0 RGB", "Nikon-Coolpix-P1000.NRW" to "IFD0 JPEG", "OM-System-OM-1.ORF" to "maker note",
        "Fujifilm-X-T4.RAF" to "RAF JPEG, IFD1 JPEG", "Panasonic-G9.RW2" to "embedded JPEG, IFD1 JPEG",
        "Ricoh-GR-III.DNG" to "IFD0 RGB", "DJI-Mavic-3-Pro.DNG" to "IFD0 JPEG strip", "Apple-iPhone-12-Pro.DNG" to null,
        "DSC07540.ARW" to "IFD1 JPEG", "DSC07540.JPG" to "IFD1 JPEG", "P1190730.JPG" to "IFD1 JPEG",
        "P1190730.RW2" to "embedded JPEG, IFD1 JPEG", "20210419.DNG" to "IFD0 RGB", "20210419.JPG" to "whole JPEG",
    )

    private class Counting(val f: File, val most: (Int) -> Int = { it }) : ThumbSource.Reader {
        var reads = 0
        var bytes = 0L
        override fun read(offset: Long, length: Int): ByteArray {
            reads++
            RandomAccessFile(f, "r").use { r ->
                if (offset >= r.length()) return ByteArray(0)
                val n = minOf(most(length).toLong(), r.length() - offset).toInt()
                val b = ByteArray(n)
                r.seek(offset)
                r.readFully(b)
                bytes += n
                return b
            }
        }
    }

    private fun samples(): List<File> {
        val dirs = System.getenv("THUMB_SAMPLES")
        assumeTrue("THUMB_SAMPLES not set", dirs != null)
        return dirs!!.split(':').flatMap { (File(it).listFiles() ?: emptyArray()).toList() }
            .filter { it.isFile && it.name in expected }.sortedBy { it.name }
    }

    @Test
    fun everySample() {
        val files = samples()
        assertTrue("no samples found", files.isNotEmpty())
        val report = StringBuilder()
        val wrong = mutableListOf<String>()
        for (f in files) {
            val r = Counting(f)
            val found = ThumbSource.find(f.length(), r)
            val want = expected[f.name]
            val size = when (val i = found?.image) {
                is ThumbSource.Image.Jpeg -> ImageIO.read(ByteArrayInputStream(i.bytes))?.let { "${it.width}x${it.height}" } ?: "JPEG ImageIO can't read"
                is ThumbSource.Image.Rgb -> if (i.bytes.size == i.width * i.height * 3) "${i.width}x${i.height} RGB" else "RGB of the wrong length"
                null -> "-"
            }
            report.append(String.format("%-26s %-28s %-24s orient %s, %d read(s), %d bytes of %d%n", f.name,
                found?.how ?: "none", size, found?.orientation ?: "-", r.reads, r.bytes, f.length()))
            if (want == null && found != null || want != null && (found == null || !found.how.startsWith(want)))
                wrong.add("${f.name}: found ${found?.how}, want $want")
            if (found != null && (size.contains("can't") || size.contains("wrong"))) wrong.add("${f.name}: $size")
            if (found?.image is ThumbSource.Image.Jpeg && !found.whole && r.bytes > 256 * 1024) wrong.add("${f.name}: read ${r.bytes} bytes")
            // less than asked for: must not throw (null or a result are both fine)
            for (most in listOf<(Int) -> Int>({ it / 2 }, { minOf(it, 100) }))
                try { ThumbSource.find(f.length(), Counting(f, most)) }
                catch (e: Exception) { wrong.add("${f.name}: short reads: $e") }
        }
        System.getenv("THUMB_REPORT")?.let { File(it).writeText(report.toString() + wrong.joinToString("\n", "\n")) }
        assertEquals(report.toString(), emptyList<String>(), wrong)
    }
}
