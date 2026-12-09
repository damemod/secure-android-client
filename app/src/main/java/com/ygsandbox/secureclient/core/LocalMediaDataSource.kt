package com.ygsandbox.secureclient.core

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.ygsandbox.secureclient.domain.model.LocalMediaSession
import java.io.IOException

/**
 * Opens independent logical windows over one already-opened local session.
 * Closing a Media3 reader never closes the owner; playback owns that lifetime.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class LocalMediaDataSource(private val session: LocalMediaSession) : BaseDataSource(false) {
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        close()
        session.ensureOpen()
        if (dataSpec.position < 0 || dataSpec.position > session.length) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        transferInitializing(dataSpec)
        position = dataSpec.position
        val available = (session.length - position).coerceAtLeast(0)
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(available, dataSpec.length)
        uri = dataSpec.uri
        transferStarted(dataSpec)
        // FileDataSource returns the explicit request length even if EOF occurs first.
        return if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else dataSpec.length
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (readLength == 0) return 0
        if (uri == null) throw IOException("Local media reader not open")
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count = session.read(position, buffer, offset, minOf(readLength.toLong(), remaining).toInt())
        if (count < 0) return C.RESULT_END_OF_INPUT
        if (count == 0) throw IOException("Local media read made no progress")
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri
    override fun close() {
        if (uri != null) {
            uri = null
            transferEnded()
        }
        position = 0
        remaining = 0
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class LocalMediaDataSourceFactory(private val session: LocalMediaSession) : DataSource.Factory {
    override fun createDataSource(): DataSource = LocalMediaDataSource(session)
}
