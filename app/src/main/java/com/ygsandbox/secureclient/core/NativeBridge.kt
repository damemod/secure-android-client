package com.ygsandbox.secureclient.core

import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorization
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNamingStrategy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thin wrapper over the Rust core. Results use JSON envelopes. Downloads also
 * lend a host-owned revocation signal to the synchronous native call.
 */
object NativeBridge {
    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        namingStrategy = JsonNamingStrategy.SnakeCase
        ignoreUnknownKeys = true
        explicitNulls = false
        // The native core uses serde structs whose fields are all required.
        // Emitting defaults keeps Kotlin -> Rust payloads structurally complete.
        encodeDefaults = true
    }

    init {
        System.loadLibrary("secure_core")
    }

    @Serializable
    private data class Envelope(
        val ok: Boolean = false,
        val data: JsonElement? = null,
        val error: String? = null,
    )

    class CoreException(message: String) : Exception(message)

    private fun envelope(raw: String): Envelope {
        val value = json.decodeFromString<Envelope>(raw)
        if (!value.ok) throw CoreException(value.error ?: "unknown core error")
        return value
    }

    private inline fun <reified T> unwrap(raw: String): T {
        val data = envelope(raw).data ?: throw CoreException("empty core response")
        // Pass the deserializer explicitly: the extension overload is ambiguous
        // across kotlinx-serialization versions and resolved to the wrong
        // signature on CI.
        return json.decodeFromJsonElement(serializer<T>(), data)
    }

    /** Operations whose native return type is unit produce a null data field. */
    private fun unwrapUnit(raw: String) {
        envelope(raw)
    }

    external fun importPlugin(raw: String): String
    external fun parseListing(html: String, plugin: String): String
    external fun parseDetail(html: String, plugin: String): String
    external fun validateBridgeUrl(raw: String): String
    external fun fetchDocument(url: String, allowed: String, mode: String, relay: String): String
    private external fun resumeAuthorizedDownload(
        root: String,
        record: String,
        url: String,
        allowed: String,
        revoked: AtomicBoolean,
    ): String
    external fun storageOp(op: String, root: String, payload: String): String
    external fun fetchThumbnail(root: String, url: String, allowed: String): String
    external fun clearThumbnails(root: String): String
    external fun streamRange(url: String, allowed: String, start: Long, end: Long): String
    external fun mediaMeta(url: String, allowed: String): String
    external fun mediaPath(root: String, title: String): String

    fun fetchDocumentDecoded(url: String, allowed: List<String>, mode: String = "direct", relay: String = ""): String =
        unwrap(fetchDocument(url, json.encodeToString(allowed), mode, relay))

    fun parseListingDecoded(html: String, pluginJson: String) =
        unwrap<List<com.ygsandbox.secureclient.domain.model.Card>>(parseListing(html, pluginJson))

    fun parseDetailDecoded(html: String, pluginJson: String) =
        unwrap<com.ygsandbox.secureclient.domain.model.Detail>(parseDetail(html, pluginJson))

    fun importPluginDecoded(raw: String) =
        unwrap<com.ygsandbox.secureclient.domain.model.InstalledPlugin>(importPlugin(raw))

    fun validateBridgeUrlDecoded(raw: String): String = unwrap(validateBridgeUrl(raw))

    fun resumeDownloadDecoded(
        root: String, record: DownloadRecord, url: String, authorization: DownloadAuthorization,
    ) = unwrapUnit(resumeAuthorizedDownload(
        root, json.encodeToString(record), url, json.encodeToString(authorization.allowedHosts),
        authorization.revoked,
    ))

    /** Fetch a thumbnail through the allowlisted native channel. Returns the
     * app-private relative path, or throws if host/type/size is rejected. */
    fun fetchThumbnailDecoded(root: String, url: String, allowed: List<String>): String =
        unwrap(fetchThumbnail(root, url, json.encodeToString(allowed)))

    fun clearThumbnailsDecoded(root: String) = unwrapUnit(clearThumbnails(root))

    @Serializable
    data class RangeReply(
        val status: Int = 0,
        val body: String = "",
        val contentType: String = "video/mp4",
        val contentLength: Long = 0,
    )

    @Serializable
    data class MediaMeta(
        val length: Long = 0,
        val contentType: String = "video/mp4",
    )

    fun streamRangeDecoded(url: String, allowed: List<String>, start: Long, end: Long): RangeReply =
        unwrap(streamRange(url, json.encodeToString(allowed), start, end))

    fun mediaMetaDecoded(url: String, allowed: List<String>): MediaMeta =
        unwrap(mediaMeta(url, json.encodeToString(allowed)))

    /** Absolute app-private path for a previously downloaded media title. */
    fun mediaPathDecoded(root: String, title: String): String =
        unwrap(mediaPath(root, title))

    fun storageLoadSettings(root: String) =
        unwrap<com.ygsandbox.secureclient.domain.model.Settings>(storageOp("loadSettings", root, "{}"))

    fun storageSaveSettings(root: String, settings: com.ygsandbox.secureclient.domain.model.Settings) =
        unwrapUnit(storageOp("saveSettings", root, json.encodeToString(settings)))

    fun storageLoadPlugins(root: String) =
        unwrap<List<com.ygsandbox.secureclient.domain.model.InstalledPlugin>>(storageOp("loadPlugins", root, "{}"))

    fun storageSavePlugins(root: String, plugins: List<com.ygsandbox.secureclient.domain.model.InstalledPlugin>) =
        unwrapUnit(storageOp("savePlugins", root, json.encodeToString(plugins)))

    fun storageWatchedSet(root: String): Set<String> =
        unwrap(storageOp("watchedSet", root, "{}"))

    fun storageFavoriteSet(root: String): Set<String> =
        unwrap(storageOp("favoriteSet", root, "{}"))

    fun storageMarkWatched(root: String, id: String, watched: Boolean) =
        unwrapUnit(storageOp("markWatched", root, json.encodeToString(WatchedPayload(id, watched))))

    fun storageToggleFavorite(root: String, id: String): Boolean =
        unwrap(storageOp("toggleFavorite", root, json.encodeToString(IdOnly(id))))

    fun storageLoadCards(root: String, name: String): List<com.ygsandbox.secureclient.domain.model.Card> =
        unwrap(storageOp("loadCards", root, json.encodeToString(IdOnly(name))))

    fun storageSaveCards(root: String, name: String, cards: List<com.ygsandbox.secureclient.domain.model.Card>) =
        unwrapUnit(storageOp("saveCards", root, json.encodeToString(CardStore(name, cards))))

    fun storageVerifyFile(root: String, title: String): Long =
        unwrap(storageOp("verifyFile", root, json.encodeToString(title)))

    fun storageLoadDownloads(root: String): List<com.ygsandbox.secureclient.domain.model.DownloadRecord> =
        unwrap(storageOp("loadDownloads", root, "{}"))


    fun storageRemoveDownload(root: String, title: String): List<com.ygsandbox.secureclient.domain.model.DownloadRecord> =
        unwrap(storageOp("removeDownload", root, json.encodeToString(title)))

    @Serializable
    private data class WatchedPayload(val id: String, val watched: Boolean)

    @Serializable
    private data class IdOnly(val id: String)

    @Serializable
    private data class CardStore(
        val name: String,
        val cards: List<com.ygsandbox.secureclient.domain.model.Card>,
    )
}
