package com.ygsandbox.secureclient.core

import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorization
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException

internal class RangePlaybackUnsupported : IOException("Full media response exceeded the playback read limit")
internal class PlaybackAuthorizationEnded : IOException("Media source authorization ended")

/**
 * ExoPlayer data source that never opens a socket itself. Every byte is pulled
 * through the native core, which re-checks the host allowlist on each range
 * request, follows no redirects and holds the only TLS configuration.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class SecureMediaDataSource(
    private val url: String,
    private val authorization: DownloadAuthorization,
) : DataSource {
    companion object {
        private const val PREFETCH_BYTES = 2 * 1024 * 1024
        // The native range call buffers the whole requested window before it
        // returns. A 2 MiB first request stalls startup on slow links, so the
        // first read (and every seek, which reopens the source) asks for just
        // enough to fill ExoPlayer's initial buffers, then prefetches the rest.
        private const val INITIAL_RANGE_BYTES = 64 * 1024
    }


    private var window: PlaybackReadWindow? = null
    private var sourceUri: Uri? = null
    private var pending = ByteArray(0)
    private var pendingOffset = 0
    private var primed = false

    override fun open(dataSpec: DataSpec): Long {
        close()
        val mediaLength = readNative { NativeBridge.mediaMetaDecoded(url, authorization) }.length.takeIf { it > 0 }
        if (mediaLength != null && dataSpec.position > mediaLength) {
            throw DataSourceException(androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        sourceUri = dataSpec.uri
        val requested = dataSpec.length.takeIf { it != C.LENGTH_UNSET.toLong() }
        val readWindow = PlaybackReadWindow(dataSpec.position, requested, mediaLength)
        window = readWindow
        return readWindow.openLength() ?: C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (readLength == 0) return 0
        val readWindow = window ?: return C.RESULT_END_OF_INPUT
        val allowedLength = readWindow.limit(readLength)
        if (allowedLength == 0) return C.RESULT_END_OF_INPUT

        if (pendingOffset >= pending.size) {
            val bytes = readWindow.limit(if (primed) PREFETCH_BYTES else INITIAL_RANGE_BYTES)
            val reply = readNative {
                NativeBridge.streamRangeDecoded(url, authorization, readWindow.position, readWindow.endFor(bytes))
            }
            primed = true
            if (reply.status == 416) return C.RESULT_END_OF_INPUT
            if (reply.status != 200 && reply.status != 206) {
                throw IOException("range request failed with status ${reply.status}")
            }
            pending = reply.body
            // A full 200 starts at zero even when a Range was requested.
            pendingOffset = if (reply.status == 200) {
                minOf(readWindow.position, pending.size.toLong()).toInt()
            } else 0
        }
        val count = minOf(allowedLength, pending.size - pendingOffset)
        if (count == 0) return C.RESULT_END_OF_INPUT
        synchronized(authorization.revoked) {
            ensureAuthorized()
            System.arraycopy(pending, pendingOffset, buffer, offset, count)
        }
        pendingOffset += count
        readWindow.advance(count)
        return count
    }

    // Media3 handles I/O failures and can retry them. Keep raw native errors,
    // which may contain private URLs, out of Media3's logs and UI.
    private fun ensureAuthorized() {
        if (!authorization.isCurrent) throw PlaybackAuthorizationEnded()
    }

    private inline fun <T> readNative(block: () -> T): T = try {
        ensureAuthorized()
        block().also { ensureAuthorized() }
    } catch (failure: NativeBridge.CoreException) {
        ensureAuthorized()
        if (failure.code == "media_range_required") throw RangePlaybackUnsupported()
        throw IOException("Media source request failed")
    }

    override fun getUri(): Uri? = sourceUri

    // This data source performs no transfer of its own; the native core owns
    // the only network I/O, so there is no listener to register.
    override fun addTransferListener(transferListener: TransferListener) = Unit

    override fun close() {
        sourceUri = null
        window = null
        primed = false
        pending = ByteArray(0)
        pendingOffset = 0
    }
}

/** Creates one data source per ExoPlayer render request. */
@androidx.annotation.OptIn(UnstableApi::class)
class SecureDataSourceFactory(
    private val url: String,
    private val authorization: DownloadAuthorization,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = SecureMediaDataSource(url, authorization)

    fun asMediaSource() = ProgressiveMediaSource.Factory(this).setLoadErrorHandlingPolicy(
        object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
                if (info.exception is RangePlaybackUnsupported || info.exception is PlaybackAuthorizationEnded) C.TIME_UNSET
                else super.getRetryDelayMsFor(info)
        },
    ).createMediaSource(
        androidx.media3.common.MediaItem.fromUri(url),
    )
}
