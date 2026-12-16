package tv.own.owntv.player

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BdmvTrackLanguagesTest {

    private fun clpi(langs: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        // Header: "HDMV0300" + addresses; ProgramInfo starts at 0x20 (only field the parser reads).
        out.write("HDMV0300".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, 0xdc.toByte(), 0, 0, 0, 0x20, 0, 0, 0, 0, 0, 0, 0, 0))
        out.write(ByteArray(8)) // padding up to ProgramInfoStart 0x20
        val section = ByteArrayOutputStream()
        val body = ByteArrayOutputStream()
        body.write(byteArrayOf(0x00, 0x00))
        var pid = 0x12a0
        for (lang in langs) {
            body.write(byteArrayOf((pid shr 8).toByte(), pid.toByte(), 0x15, 0x90.toByte()))
            body.write(lang.toByteArray(Charsets.US_ASCII))
            repeat(17) { body.write(0) }
            pid++
        }
        val bodyBytes = body.toByteArray()
        val len = bodyBytes.size
        section.write(byteArrayOf((len shr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte()))
        section.write(bodyBytes)
        out.write(section.toByteArray())
        return out.toByteArray()
    }

    @Test
    fun parsesSubtitleLanguagesInStreamOrder() {
        val langs = listOf("eng", "fra", "zho", "zho", "jpn")
        assertEquals(langs, BdmvTrackLanguages.parseClpi(clpi(langs)))
    }

    @Test
    fun rejectsNonClpiAndEmptyTables() {
        assertNull(BdmvTrackLanguages.parseClpi(ByteArray(0)))
        assertNull(BdmvTrackLanguages.parseClpi("not a clip".toByteArray()))
        assertNull(BdmvTrackLanguages.parseClpi(clpi(emptyList())))
    }

    @Test
    fun derivesClipInfoUrlFromBluRayStreamPath() {
        val base = "http://10.0.0.4:5055/video/%e7%94%b5%e5%bd%b1/film"
        assertEquals(
            "$base/BDMV/CLIPINF/00589.clpi",
            BdmvTrackLanguages.clpiUrlFor("$base/BDMV/STREAM/00589.m2ts?token=1"),
        )
        assertNull(BdmvTrackLanguages.clpiUrlFor("$base/movie.mkv"))
        assertNull(BdmvTrackLanguages.clpiUrlFor("$base/BDMV/STREAM/notes.txt"))
    }
}
