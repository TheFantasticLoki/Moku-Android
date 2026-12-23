package dev.moku.mobile.core

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.util.Log
import ca.mpreg.imagedecoder.ImageDecoder
import coil.ImageLoader
import coil.decode.DecodeResult
import coil.decode.DecodeUtils
import coil.decode.Decoder
import coil.decode.ImageSource
import coil.fetch.SourceResult
import coil.request.Options
import coil.size.pxOrElse
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okio.BufferedSource
import java.io.IOException

/**
 * What an image's first bytes say it is. Android's BitmapFactory, which Coil decodes with, only reads JPEG, PNG,
 * WebP, GIF and BMP everywhere; sources also serve AVIF, JPEG XL, HEIF, JPEG 2000 and TIFF, which a desktop
 * browser shows fine but BitmapFactory answers with a null bitmap.
 */
object ImageFormats {
    enum class Kind { BITMAP_FACTORY, NATIVE, TEXT }

    private const val HEAD = 64

    fun head(source: BufferedSource): ByteArray {
        val peek = source.peek()
        peek.request(HEAD.toLong())
        return peek.buffer.copy().readByteArray(minOf(peek.buffer.size, HEAD.toLong()))
    }

    fun kind(head: ByteArray): Kind = when {
        isNativeOnly(head) -> Kind.NATIVE
        isText(head) -> Kind.TEXT
        else -> Kind.BITMAP_FACTORY
    }

    /** A web page, JSON error or other text where an image should be: a block page, login wall or error the source sent. */
    fun isText(head: ByteArray): Boolean {
        var i = 0
        if (head.startsWith(0xEF, 0xBB, 0xBF)) i = 3
        while (i < head.size && head[i].toInt().toChar().isWhitespace()) i++
        if (i >= head.size) return head.isNotEmpty()
        return head[i].toInt().toChar() in "<{["
    }

    /** The start of [head] as printable text, for an error that says what came back. */
    fun preview(head: ByteArray, max: Int = 60): String =
        String(head, Charsets.UTF_8).replace(Regex("\\s+"), " ").filter { it.isLetterOrDigit() || it in " <>/!=\"'-_.:{}[]," }
            .trim().take(max)

    private fun isNativeOnly(h: ByteArray): Boolean {
        // JPEG XL: bare codestream, or ISO BMFF container
        if (h.startsWith(0xFF, 0x0A)) return true
        if (h.startsWith(0x00, 0x00, 0x00, 0x0C, 'J', 'X', 'L', ' ', 0x0D, 0x0A, 0x87, 0x0A)) return true
        // JPEG 2000: JP2 container, or bare J2K codestream
        if (h.startsWith(0x00, 0x00, 0x00, 0x0C, 'j', 'P', ' ', ' ', 0x0D, 0x0A, 0x87, 0x0A)) return true
        if (h.startsWith(0xFF, 0x4F, 0xFF, 0x51)) return true
        // TIFF
        if (h.startsWith('I', 'I', 0x2A, 0x00) || h.startsWith('M', 'M', 0x00, 0x2A)) return true
        // AVIF and HEIF: an ISO BMFF 'ftyp' box naming an image brand, as its major brand or a compatible one
        if (h.size >= 12 && h.ascii(4, 4) == "ftyp") {
            val boxSize = (0..3).fold(0L) { acc, i -> (acc shl 8) or (h[i].toLong() and 0xFF) }
            val boxEnd = boxSize.coerceIn(12, h.size.toLong()).toInt()
            var at = 8
            while (at + 4 <= boxEnd) {
                if (h.ascii(at, 4) in IMAGE_BRANDS) return true
                at += if (at == 8) 8 else 4 // skip the minor version after the major brand
            }
        }
        return false
    }

    private val IMAGE_BRANDS = setOf("avif", "avis", "heic", "heix", "heim", "heis", "hevc", "hevx", "mif1", "msf1")

    private fun ByteArray.ascii(from: Int, len: Int): String =
        if (from + len > size) "" else String(this, from, len, Charsets.ISO_8859_1)

    private fun ByteArray.startsWith(vararg expected: Any): Boolean {
        if (size < expected.size) return false
        return expected.withIndex().all { (i, e) ->
            val want = when (e) {
                is Char -> e.code
                is Int -> e
                else -> error("unexpected $e")
            }
            (this[i].toInt() and 0xFF) == want
        }
    }
}

/** Thrown for a response that isn't an image, so the reader says what the source sent instead of "null bitmap". */
class NotAnImageException(message: String) : IOException(message)

/**
 * Decodes what BitmapFactory can't (see [ImageFormats]) with the native decoder Mihon uses, and fails a response
 * that is a web page with an error saying so. Everything else falls through to Coil's own decoders.
 */
class ExtraImageDecoders : Decoder.Factory {
    override fun create(result: SourceResult, options: Options, imageLoader: ImageLoader): Decoder? {
        val head = ImageFormats.head(result.source.source())
        return when (ImageFormats.kind(head)) {
            ImageFormats.Kind.NATIVE -> NativeDecoder(result.source, options)
            ImageFormats.Kind.TEXT -> Decoder {
                val preview = ImageFormats.preview(head)
                Log.w(TAG, "expected an image (${result.mimeType ?: "no type"}), got: $preview")
                throw NotAnImageException("The source sent a page, not an image: $preview")
            }
            ImageFormats.Kind.BITMAP_FACTORY -> null
        }
    }

    override fun equals(other: Any?) = other is ExtraImageDecoders
    override fun hashCode() = javaClass.hashCode()

    private class NativeDecoder(private val source: ImageSource, private val options: Options) : Decoder {
        override suspend fun decode(): DecodeResult = permits.withPermit {
            runInterruptible {
                try {
                    source.source().inputStream().use { input ->
                        ImageDecoder.open(input).use { dec ->
                            val sample = DecodeUtils.calculateInSampleSize(
                                srcWidth = dec.width,
                                srcHeight = dec.height,
                                dstWidth = options.size.width.pxOrElse { dec.width },
                                dstHeight = options.size.height.pxOrElse { dec.height },
                                scale = options.scale,
                            )
                            val decoded = dec.decodeToBitmap(null, sample)
                            DecodeResult(BitmapDrawable(options.context.resources, decoded.toRequestedConfig()), isSampled = sample > 1)
                        }
                    }
                } catch (e: ImageDecoder.DecodeException) {
                    Log.w(TAG, "native decode failed", e)
                    throw IOException("Couldn't decode this image: ${e.message}", e)
                }
            }
        }

        // Coil hands BitmapFactory a hardware config so a tall page isn't one software bitmap the canvas refuses.
        private fun Bitmap.toRequestedConfig(): Bitmap {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || options.config != Bitmap.Config.HARDWARE) return this
            val hardware = copy(Bitmap.Config.HARDWARE, false) ?: return this
            recycle()
            return hardware
        }
    }

    private companion object {
        const val TAG = "ImageFormats"

        // A native frame is held whole while it becomes a bitmap; the reader prefetches several pages at once.
        val permits = Semaphore(2)
    }
}
