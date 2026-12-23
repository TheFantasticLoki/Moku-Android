package dev.moku.mobile.core

import dev.moku.mobile.core.ImageFormats.Kind
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

class ImageFormatsTest {
    private fun bytes(vararg parts: Any): ByteArray = Buffer().apply {
        parts.forEach { p ->
            when (p) {
                is String -> writeUtf8(p)
                is Int -> writeByte(p)
                else -> error("unexpected $p")
            }
        }
    }.readByteArray()

    private fun ftyp(major: String, vararg compatible: String): ByteArray {
        val size = 16 + compatible.size * 4
        return bytes(0, 0, 0, size, "ftyp", major, 0, 0, 0, 0, *compatible)
    }

    @Test fun `common formats stay with BitmapFactory`() {
        assertEquals(Kind.BITMAP_FACTORY, ImageFormats.kind(bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10, "JFIF")))
        assertEquals(Kind.BITMAP_FACTORY, ImageFormats.kind(bytes(0x89, "PNG", 0x0D, 0x0A, 0x1A, 0x0A)))
        assertEquals(Kind.BITMAP_FACTORY, ImageFormats.kind(bytes("RIFF", 0, 0, 0, 0, "WEBPVP8 ")))
        assertEquals(Kind.BITMAP_FACTORY, ImageFormats.kind(bytes("GIF89a")))
        // A video, not an image
        assertEquals(Kind.BITMAP_FACTORY, ImageFormats.kind(ftyp("isom", "iso2", "mp41")))
    }

    @Test fun `formats BitmapFactory can't read go to the native decoder`() {
        assertEquals(Kind.NATIVE, ImageFormats.kind(ftyp("avif", "mif1", "miaf")))
        assertEquals(Kind.NATIVE, ImageFormats.kind(ftyp("heic", "mif1")))
        // Major brand generic, image brand only among the compatible ones
        assertEquals(Kind.NATIVE, ImageFormats.kind(ftyp("miaf", "avif")))
        assertEquals(Kind.NATIVE, ImageFormats.kind(bytes(0xFF, 0x0A, 0xFA, 0x7F)))
        assertEquals(Kind.NATIVE, ImageFormats.kind(bytes(0, 0, 0, 0x0C, "JXL ", 0x0D, 0x0A, 0x87, 0x0A)))
        assertEquals(Kind.NATIVE, ImageFormats.kind(bytes(0, 0, 0, 0x0C, "jP  ", 0x0D, 0x0A, 0x87, 0x0A)))
        assertEquals(Kind.NATIVE, ImageFormats.kind(bytes("II", 0x2A, 0)))
    }

    @Test fun `web pages and JSON errors are text`() {
        assertEquals(Kind.TEXT, ImageFormats.kind(bytes("<!DOCTYPE html><html>")))
        assertEquals(Kind.TEXT, ImageFormats.kind(bytes(0xEF, 0xBB, 0xBF, "\n  <html>")))
        assertEquals(Kind.TEXT, ImageFormats.kind(bytes("{\"error\":\"forbidden\"}")))
    }

    @Test fun `head reads without consuming the source`() {
        val source = Buffer().writeUtf8("<html>" + "x".repeat(200))
        assertEquals(64, ImageFormats.head(source).size)
        assertEquals(206L, source.size)
    }
}
