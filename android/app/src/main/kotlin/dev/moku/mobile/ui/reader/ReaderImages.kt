package dev.moku.mobile.ui.reader

import android.content.Context
import android.util.Log
import coil.ImageLoader
import coil.annotation.ExperimentalCoilApi
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.disk.DiskCache
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.key.Keyer
import coil.memory.MemoryCache
import coil.request.ImageRequest
import coil.request.Options
import dev.moku.mobile.backend.BackendPageImage
import dev.moku.mobile.backend.fetch
import dev.moku.mobile.core.ExtraImageDecoders
import dev.moku.mobile.core.ImageFormats
import dev.moku.mobile.core.NotAnImageException
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import uy.kohesive.injekt.injectLazy
import java.io.File

internal object ReaderImages {
    @Volatile
    private var instance: ImageLoader? = null

    fun loader(context: Context): ImageLoader = instance ?: synchronized(this) {
        instance ?: ImageLoader.Builder(context.applicationContext)
            .components {
                add(PageKeyer())
                add(PageFetcher.Factory())
                add(ExtraImageDecoders())
            }
            .memoryCache { MemoryCache.Builder(context.applicationContext).maxSizePercent(0.2).build() }
            .diskCache { DiskCache.Builder().directory(context.cacheDir.resolve("reader_pages")).maxSizeBytes(400L * 1024 * 1024).build() }
            .crossfade(120)
            .build()
            .also { instance = it }
    }

    fun prefetch(context: Context, pages: List<BackendPageImage>) {
        val loader = loader(context)
        pages.forEach { loader.enqueue(ImageRequest.Builder(context).data(it).build()) }
    }
}

private class PageKeyer : Keyer<BackendPageImage> {
    override fun key(data: BackendPageImage, options: Options) = data.imageUrl
}

@OptIn(ExperimentalCoilApi::class)
private class PageFetcher(
    private val page: BackendPageImage,
    private val options: Options,
    private val diskCache: DiskCache?,
) : Fetcher {
    private val network: NetworkHelper by injectLazy()

    override suspend fun fetch(): FetchResult {
        if (page.imageUrl.startsWith("/")) {
            return SourceResult(ImageSource(File(page.imageUrl).toOkioPath(), FileSystem.SYSTEM), null, DataSource.DISK)
        }
        val key = page.imageUrl
        // Retry skips the cache, so a page that was cached bad can be fetched again.
        val cache = diskCache
        if (cache != null && options.diskCachePolicy.readEnabled) cache.openSnapshot(key)?.let { snapshot ->
            // Builds before this check cached whatever came back, block pages included; those would fail forever.
            val cachedText = runCatching {
                cache.fileSystem.read(snapshot.data) { ImageFormats.isText(ImageFormats.head(this)) }
            }.getOrDefault(true)
            if (!cachedText) {
                return SourceResult(ImageSource(snapshot.data, cache.fileSystem, key, snapshot), null, DataSource.DISK)
            }
            snapshot.close()
            cache.remove(key)
        }
        val (bytes, type) = page.fetch(network.appClient).use { response ->
            val body = response.body
            withContext(Dispatchers.IO) { body.bytes() } to response.header("Content-Type")
        }
        val head = bytes.copyOf(minOf(bytes.size, 64))
        if (bytes.isEmpty() || ImageFormats.isText(head)) {
            val what = if (bytes.isEmpty()) "an empty response" else "a page (${type ?: "no type"}): ${ImageFormats.preview(head)}"
            Log.w("ReaderImages", "page ${page.index + 1} at ${page.imageUrl} isn't an image, got $what")
            throw NotAnImageException("The source sent $what, not an image")
        }
        if (options.diskCachePolicy.writeEnabled) diskCache?.openEditor(key)?.let { editor ->
            try {
                diskCache.fileSystem.write(editor.data) { write(bytes) }
                editor.commitAndOpenSnapshot()?.let { snapshot ->
                    return SourceResult(ImageSource(snapshot.data, diskCache.fileSystem, key, snapshot), null, DataSource.NETWORK)
                }
            } catch (e: Exception) {
                runCatching { editor.abort() }
            }
        }
        return SourceResult(ImageSource(Buffer().write(bytes), options.context), null, DataSource.NETWORK)
    }

    class Factory : Fetcher.Factory<BackendPageImage> {
        override fun create(data: BackendPageImage, options: Options, imageLoader: ImageLoader): Fetcher =
            PageFetcher(data, options, imageLoader.diskCache)
    }
}
