package com.ygsandbox.secureclient.core

import android.net.Uri
import android.util.Base64
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.io.IOException

/**
 * ExoPlayer data source that never opens a socket itself. Every byte is pulled
 * through the native core, which re-checks the host allowlist on each range
 * request, follows no redirects and holds the only TLS configuration.
 */
@OptIn(UnstableApi::class)
class SecureMediaDataSource(
    private val url: String,
    private val allowed: List<String>,
) : DataSource {
    companion object {
        private const val PREFETCH_BYTES = 2 * 1024 * 1024L
        // The native range call buffers the whole requested window before it
        // returns. A 2 MiB first request stalls startup on slow links, so the
        // first read (and every seek, which reopens the source) asks for just
        // enough to fill ExoPlayer's initial buffers, then prefetches the rest.
        private const val INITIAL_RANGE_BYTES = 64 * 1024L
    }


    private var cursor = 0L
    private var contentLength = C.LENGTH_UNSET.toLong()
    private var sourceUri: Uri? = null
    private var pending: ByteArray = ByteArray(0)
    private var pendingOffset = 0
    private var primed = false

    override fun open(dataSpec: DataSpec): Long {
        cursor = dataSpec.position
        sourceUri = dataSpec.uri
        pending = ByteArray(0)
        pendingOffset = 0
        primed = false
        val meta = NativeBridge.mediaMetaDecoded(url, allowed)
        contentLength = if (meta.length > 0) meta.length else C.LENGTH_UNSET.toLong()
        if (contentLength != C.LENGTH_UNSET.toLong() && cursor >= contentLength) {
            throw IOException("playback position beyond media length")
        }
        return if (contentLength != C.LENGTH_UNSET.toLong()) {
            contentLength - cursor
        } else {
            C.LENGTH_UNSET.toLong()
        }
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (readLength == 0) return 0

        if (pendingOffset < pending.size) {
            val n = minOf(readLength, pending.size - pendingOffset)
            System.arraycopy(pending, pendingOffset, buffer, offset, n)
            pendingOffset += n
            cursor += n
            return n
        }

        if (contentLength != C.LENGTH_UNSET.toLong() && cursor >= contentLength) {
            return C.RESULT_END_OF_INPUT
        }

        // ExoPlayer asks for small buffers (tens of KB). Issuing one native
        // range request per read means dozens of cross-border round trips per
        // second of playback. Prefetch a larger window once and serve the rest
        // from `pending`, cutting network round trips by an order of magnitude.
        val window = if (primed) PREFETCH_BYTES else INITIAL_RANGE_BYTES
        val requestedEnd = if (contentLength != C.LENGTH_UNSET.toLong()) {
            minOf(cursor + window - 1, contentLength - 1)
        } else {
            cursor + window - 1
        }
        val reply = NativeBridge.streamRangeDecoded(url, allowed, cursor, requestedEnd)
        primed = true
        when (reply.status) {
            416 -> return C.RESULT_END_OF_INPUT
            206 -> {
                val bytes = Base64.decode(reply.body, Base64.DEFAULT)
                if (bytes.isEmpty()) return C.RESULT_END_OF_INPUT
                val n = minOf(readLength, bytes.size)
                System.arraycopy(bytes, 0, buffer, offset, n)
                cursor += n
                if (n < bytes.size) {
                    pending = bytes
                    pendingOffset = n
                }
                return n
            }
            200 -> {
                // Origin ignored Range: body starts at zero. Skip to the
                // requested cursor so seeking still lands on the right byte.
                val all = Base64.decode(reply.body, Base64.DEFAULT)
                val skip = cursor.coerceAtMost(all.size.toLong()).toInt()
                if (skip >= all.size) return C.RESULT_END_OF_INPUT
                pending = all
                pendingOffset = skip
                cursor = skip.toLong()
                val n = minOf(readLength, pending.size - pendingOffset)
                System.arraycopy(pending, pendingOffset, buffer, offset, n)
                pendingOffset += n
                cursor += n
                return n
            }
            else -> throw IOException("range request failed with status ${reply.status}")
        }
    }

    override fun getUri(): Uri? = sourceUri

    // This data source performs no transfer of its own; the native core owns
    // the only network I/O, so there is no listener to register.
    override fun addTransferListener(transferListener: TransferListener) = Unit

    override fun close() {
        pending = ByteArray(0)
        pendingOffset = 0
    }
}

/** Creates one data source per ExoPlayer render request. */
@OptIn(UnstableApi::class)
class SecureDataSourceFactory(
    private val url: String,
    private val allowed: List<String>,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = SecureMediaDataSource(url, allowed)

    fun asMediaSource() = ProgressiveMediaSource.Factory(this).createMediaSource(
        androidx.media3.common.MediaItem.fromUri(url),
    )
}
