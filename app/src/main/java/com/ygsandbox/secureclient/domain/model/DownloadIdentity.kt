package com.ygsandbox.secureclient.domain.model

import java.nio.ByteBuffer
import java.security.MessageDigest

/** A local filename identity; neither the URL nor its credentials are stored. */
object DownloadIdentity {
    fun key(sourceId: String, cardId: String, url: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        listOf(sourceId, cardId, url).forEach { part ->
            val bytes = part.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return "dl_" + digest.digest().take(24).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun storedKey(record: DownloadRecord): String = record.storageKey.ifEmpty { record.title }
}
