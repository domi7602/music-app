package com.offline.musicplayer.ui.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import coil.ImageLoader
import coil.decode.DataSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.key.Keyer
import coil.request.Options
import coil.size.Dimension

data class AlbumArtRequest(
    val albumArtUri: Uri,
    val songUri: Uri
)

object AlbumArtLoader {
    @Volatile
    private var instance: ImageLoader? = null

    fun get(context: Context): ImageLoader {
        return instance ?: synchronized(this) {
            instance ?: buildImageLoader(context.applicationContext).also { instance = it }
        }
    }

    private fun buildImageLoader(appContext: Context): ImageLoader {
        return ImageLoader.Builder(appContext)
            .components {
                add(AlbumArtKeyer())
                add(AlbumArtFetcher.Factory())
            }
            .crossfade(true)
            .build()
    }
}

private class AlbumArtKeyer : Keyer<AlbumArtRequest> {
    override fun key(data: AlbumArtRequest, options: Options): String {
        val targetSize = maxTargetDim(options)
        return "art:${data.albumArtUri}|${data.songUri}|$targetSize"
    }
}

private class AlbumArtFetcher(
    private val data: AlbumArtRequest,
    private val options: Options
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val targetPx = maxTargetDim(options)
        val bitmap = loadFromAlbumArtUri(targetPx) ?: loadEmbeddedFromSong(targetPx) ?: return null
        return DrawableResult(
            drawable = BitmapDrawable(options.context.resources, bitmap),
            isSampled = true,
            dataSource = DataSource.DISK
        )
    }

    private fun loadFromAlbumArtUri(targetPx: Int): Bitmap? {
        return runCatching {
            val resolver = options.context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(data.albumArtUri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, targetPx)
            }
            resolver.openInputStream(data.albumArtUri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            }
        }.getOrNull()
    }

    private fun loadEmbeddedFromSong(targetPx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(options.context, data.songUri)
            val bytes = retriever.embeddedPicture ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, targetPx)
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    class Factory : Fetcher.Factory<AlbumArtRequest> {
        override fun create(
            data: AlbumArtRequest,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher = AlbumArtFetcher(data, options)
    }
}

private fun maxTargetDim(options: Options): Int {
    val w = (options.size.width as? Dimension.Pixels)?.px ?: 512
    val h = (options.size.height as? Dimension.Pixels)?.px ?: 512
    return maxOf(w, h).coerceIn(128, 1024)
}

private fun calculateInSampleSize(width: Int, height: Int, reqSize: Int): Int {
    var inSampleSize = 1
    if (height > reqSize || width > reqSize) {
        val halfHeight = height / 2
        val halfWidth = width / 2
        while (halfHeight / inSampleSize >= reqSize && halfWidth / inSampleSize >= reqSize) {
            inSampleSize *= 2
        }
    }
    return inSampleSize.coerceAtLeast(1)
}
