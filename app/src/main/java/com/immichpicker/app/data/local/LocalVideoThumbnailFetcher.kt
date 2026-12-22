package com.immichpicker.app.data.local

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Size
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options

/**
 * Wraps a local MediaStore video URI so Coil 3 decodes a real video frame thumbnail using
 * Android's native ContentResolver.loadThumbnail (API 29+) or MediaMetadataRetriever.
 */
data class LocalVideoThumbRequest(val uri: Uri)

class LocalVideoThumbnailFetcher(
    private val context: Context,
    private val uri: Uri
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val bitmap: Bitmap? = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.loadThumbnail(uri, Size(420, 420), null)
            } else {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    retriever.getFrameAtTime(0)
                } finally {
                    retriever.release()
                }
            }
        }.getOrNull()

        return bitmap?.let {
            ImageFetchResult(
                image = it.asImage(),
                isSampled = true,
                dataSource = DataSource.DISK
            )
        }
    }

    class Factory(private val context: Context) : Fetcher.Factory<LocalVideoThumbRequest> {
        override fun create(
            data: LocalVideoThumbRequest,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher = LocalVideoThumbnailFetcher(context.applicationContext, data.uri)
    }
}
