package com.ygsandbox.secureclient.core
import com.ygsandbox.secureclient.domain.model.FavoriteRecoveryPreview
import com.ygsandbox.secureclient.domain.model.FavoriteRecoveryScope
import com.ygsandbox.secureclient.domain.model.LocalMarks
import com.ygsandbox.secureclient.domain.model.MarkChange
import com.ygsandbox.secureclient.domain.model.MarkKind


import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.HomeContent
import com.ygsandbox.secureclient.domain.model.StagingCleanup
import com.ygsandbox.secureclient.domain.model.FetchOptions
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
import android.util.Log

/**
 * Thin wrapper over the Rust core. Media ranges return a JVM byte array; most
 * other results use JSON. Media and download calls borrow a revocation signal.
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
        val code: String? = null,
        val rule: String? = null,
        val path: String? = null,
    )

    class CoreException(
        message: String,
        internal val code: String? = null,
        internal val manifestPath: String? = null,
    ) : Exception(message)

    private fun envelope(raw: String?): Envelope {
        val value = json.decodeFromString<Envelope>(raw ?: throw CoreException("missing core response"))
        if (!value.ok) {
            // host-free: logs only the error class and stable code, never URL/path/host.
            Log.w("SecureClient", "core error code=${value.code} rule=${value.rule} error=${value.error}")
            throw CoreException(
                value.error ?: "unknown core error", value.rule ?: value.code, value.path?.ifEmpty { "$" },
            )
        }
        return value
    }

    private inline fun <reified T> unwrap(raw: String?): T {
        val data = envelope(raw).data ?: throw CoreException("empty core response")
        // Pass the deserializer explicitly: the extension overload is ambiguous
        // across kotlinx-serialization versions and resolved to the wrong
        // signature on CI.
        return json.decodeFromJsonElement(serializer<T>(), data)
    }

    /** Operations whose native return type is unit produce a null data field. */
    private fun unwrapUnit(raw: String?) {
        envelope(raw)
    }

    external fun importPlugin(raw: String): String?
    private external fun parseHome(document: String, plugin: String): String?
    external fun parseListing(html: String, plugin: String): String?
    external fun parseDetail(html: String, plugin: String): String?
    private external fun validateRelayPolicy(raw: String, httpsOnly: Boolean): String?
    private external fun fetchDocumentWithPolicy(
        url: String,
        allowed: String,
        mode: String,
        relay: String,
        httpsOnly: Boolean,
        revoked: AtomicBoolean,
        transportRevoked: AtomicBoolean,
        remainingMillis: Long,
    ): String?
    private external fun resumeAuthorizedDownload(
        root: String,
        record: String,
        url: String,
        allowed: String,
        revoked: AtomicBoolean,
    ): String?
    external fun storageOp(op: String, root: String, payload: String): String?
    private external fun fetchAuthorizedThumbnail(root: String, url: String, allowed: String, revoked: AtomicBoolean): String?
    external fun clearThumbnails(root: String): String?
    private external fun authorizedStreamRangeBinary(
        url: String, allowed: String, start: Long, end: Long, revoked: AtomicBoolean,
    ): NativeRangeReply?
    private external fun authorizedMediaMeta(url: String, allowed: String, revoked: AtomicBoolean): String?
    external fun mediaPath(root: String, title: String): String?

    fun fetchDocumentDecoded(url: String, options: FetchOptions): com.ygsandbox.secureclient.domain.model.DocumentReceipt {
        val authorization = requireNotNull(options.authorization)
        return unwrap(fetchDocumentWithPolicy(
            url, json.encodeToString(authorization.allowedHosts), options.connectionMode, options.relayUrl,
            options.relayHttpsOnly, authorization.revoked, options.transportRevoked, options.remainingMillis(),
        ))
    }

    fun parseHomeDecoded(document: String, pluginJson: String): HomeContent =
        unwrap(parseHome(document, pluginJson))

    fun parseListingDecoded(html: String, pluginJson: String) =
        unwrap<List<com.ygsandbox.secureclient.domain.model.Card>>(parseListing(html, pluginJson))

    fun parseDetailDecoded(html: String, pluginJson: String) =
        unwrap<com.ygsandbox.secureclient.domain.model.Detail>(parseDetail(html, pluginJson))

    fun importPluginDecoded(raw: String) =
        unwrap<com.ygsandbox.secureclient.domain.model.InstalledPlugin>(importPlugin(raw))

    fun validateBridgeUrlDecoded(raw: String, httpsOnly: Boolean): String = unwrap(validateRelayPolicy(raw, httpsOnly))

    fun resumeDownloadDecoded(
        root: String, record: DownloadRecord, url: String, authorization: DownloadAuthorization,
    ) = unwrapUnit(resumeAuthorizedDownload(
        root, json.encodeToString(record), url, json.encodeToString(authorization.allowedHosts),
        authorization.revoked,
    ))

    /** Fetch a thumbnail through the allowlisted native channel. Returns the
     * app-private relative path, or throws if host/type/size is rejected. */
    fun fetchThumbnailDecoded(root: String, url: String, authorization: DownloadAuthorization): String =
        unwrap(fetchAuthorizedThumbnail(root, url, json.encodeToString(authorization.allowedHosts), authorization.revoked))

    fun clearThumbnailsDecoded(root: String) = unwrapUnit(clearThumbnails(root))

    // Constructor descriptor (I[BI)V is used by Rust. This carrier is private to JNI.
    private class NativeRangeReply(val status: Int, val body: ByteArray?, val failure: Int)

    internal class RangeReply(val status: Int, val body: ByteArray) {
        val contentLength: Long get() = body.size.toLong()
        val contentType: String get() = "video/mp4"
    }

    @Serializable
    data class MediaMeta(
        val length: Long = 0,
        val contentType: String = "video/mp4",
    )

    private const val RANGE_OK = 0
    private const val RANGE_REQUIRED = 2

    internal fun streamRangeDecoded(url: String, authorization: DownloadAuthorization, start: Long, end: Long): RangeReply {
        val reply = authorizedStreamRangeBinary(
            url, json.encodeToString(authorization.allowedHosts), start, end, authorization.revoked,
        ) ?: throw CoreException("missing core response")
        if (reply.failure == RANGE_REQUIRED) {
            throw CoreException("full media response exceeded read cap", "media_range_required")
        }
        val body = reply.body
        if (reply.failure != RANGE_OK || body == null) throw CoreException("Media source request failed")
        return RangeReply(reply.status, body)
    }

    fun mediaMetaDecoded(url: String, authorization: DownloadAuthorization): MediaMeta =
        unwrap(authorizedMediaMeta(url, json.encodeToString(authorization.allowedHosts), authorization.revoked))

    /** Absolute app-private path for a previously downloaded media title. */
    fun mediaPathDecoded(root: String, title: String): String =
        unwrap(mediaPath(root, title))

    fun storageLoadSettings(root: String) =
        unwrap<com.ygsandbox.secureclient.domain.model.Settings>(storageOp("loadSettings", root, "{}"))

    fun storageSaveSettings(root: String, settings: com.ygsandbox.secureclient.domain.model.Settings) =
        unwrapUnit(storageOp("saveSettings", root, json.encodeToString(settings)))

    fun previewRegistry(root: String) =
        unwrap<com.ygsandbox.secureclient.domain.usecase.RecoveryPreview>(storageOp("previewRegistryRecovery", root, "{}"))

    fun restoreRegistry(root: String, selection: com.ygsandbox.secureclient.domain.usecase.RecoverySelection) =
        unwrapUnit(storageOp("restoreRegistrySelection", root, json.encodeToString(selection)))

    fun storageLoadPlugins(root: String) =
        unwrap<List<com.ygsandbox.secureclient.domain.model.InstalledPlugin>>(storageOp("loadPlugins", root, "{}"))

    fun storageSavePlugins(root: String, plugins: List<com.ygsandbox.secureclient.domain.model.InstalledPlugin>) =
        unwrapUnit(storageOp("savePlugins", root, json.encodeToString(plugins)))

    @Serializable private data class MarkRequest(val kind: String, val change: MarkChange)
    @Serializable private data class MarkReply(val marks: LocalMarks? = null)
    fun localMarks(root: String, kind: MarkKind, change: MarkChange): LocalMarks? =
        unwrap<MarkReply>(storageOp("localMarks", root, json.encodeToString(MarkRequest(kind.token,change)))).marks

    fun favorites(root: String): com.ygsandbox.secureclient.domain.model.Favorites =
        unwrap(storageOp("favorites", root, "{}"))

    @Serializable
    private data class FavoriteSelection(val card: com.ygsandbox.secureclient.domain.model.Card, val wanted: Boolean)

    @Serializable private data class FavoriteChoice(val key: String, val action: String)
    @Serializable
    private data class UnavailableFavoriteSelection(val missing: List<String>, val unresolved: List<String>)

    fun removeUnavailableFavorites(root: String, missing: List<String>, unresolved: List<String>): com.ygsandbox.secureclient.domain.model.Favorites =
        unwrap(storageOp("removeUnavailableFavorites", root, json.encodeToString(UnavailableFavoriteSelection(missing, unresolved))))

    @Serializable
    private data class BulkPreviewRequest(val scope: String)

    @Serializable
    private data class BulkApplyRequest(val scope: String, val snapshot: String)

    fun previewFavoriteBulkRecovery(root: String, scope: FavoriteRecoveryScope): FavoriteRecoveryPreview =
        unwrap(storageOp("previewFavoriteBulkRecovery", root, json.encodeToString(BulkPreviewRequest(scope.token))))

    fun applyFavoriteBulkRecovery(root: String, scope: FavoriteRecoveryScope, snapshot: String): com.ygsandbox.secureclient.domain.model.Favorites =
        unwrap(storageOp("applyFavoriteBulkRecovery", root, json.encodeToString(BulkApplyRequest(scope.token, snapshot))))

    fun resolveFavorite(root: String, key: String, action: com.ygsandbox.secureclient.domain.model.FavoriteResolution): com.ygsandbox.secureclient.domain.model.Favorites =
        unwrap(storageOp("resolveFavorite", root, json.encodeToString(FavoriteChoice(key, action.token))))

    fun setFavorite(root: String, card: com.ygsandbox.secureclient.domain.model.Card, wanted: Boolean): com.ygsandbox.secureclient.domain.model.Favorites =
        unwrap(storageOp("setFavorite", root, json.encodeToString(FavoriteSelection(card, wanted))))

    fun storageLoadCards(root: String, name: String): List<com.ygsandbox.secureclient.domain.model.Card> =
        unwrap(storageOp("loadCards", root, json.encodeToString(IdOnly(name))))

    fun storageSaveCards(root: String, name: String, cards: List<com.ygsandbox.secureclient.domain.model.Card>) =
        unwrapUnit(storageOp("saveCards", root, json.encodeToString(CardStore(name, cards))))

    private external fun openDownloadDescriptor(root: String, record: String): android.os.ParcelFileDescriptor?

    fun openDownload(root: String, record: DownloadRecord): com.ygsandbox.secureclient.domain.model.LocalMediaSession {
        val descriptor = openDownloadDescriptor(root, json.encodeToString(record))
            ?: throw CoreException("offline media unavailable")
        try {
            val fd = descriptor.fileDescriptor
            return com.ygsandbox.secureclient.domain.model.LocalMediaSession(
                android.system.Os.fstat(fd).st_size,
                descriptor,
                { fd.valid() },
                { position, buffer, offset, count ->
                    // A positional syscall does not close the shared descriptor
                    // when one logical Media3 reader is interrupted.
                    val bytes = try {
                        android.system.Os.pread(fd, buffer, offset, count, position)
                    } catch (error: android.system.ErrnoException) {
                        throw java.io.IOException("Unable to read offline media", error)
                    }
                    if (bytes == 0) -1 else bytes
                },
            )
        } catch (error: Throwable) {
            descriptor.close()
            throw error
        }
    }

    fun storageVerifyFile(root: String, title: String): Long =
        unwrap(storageOp("verifyFile", root, json.encodeToString(title)))

    fun storageLoadDownloads(root: String): List<com.ygsandbox.secureclient.domain.model.DownloadRecord> =
        unwrap(storageOp("loadDownloads", root, "{}"))


    fun storageDiscardUnindexedStaging(root: String): StagingCleanup =
        unwrap(storageOp("discardUnindexedStaging", root, "{}"))

    fun storageRemoveDownload(root: String, record: DownloadRecord): List<DownloadRecord> =
        unwrap(storageOp("removeDownload", root, json.encodeToString(record)))

    @Serializable
    private data class IdOnly(val id: String)

    @Serializable
    private data class CardStore(
        val name: String,
        val cards: List<com.ygsandbox.secureclient.domain.model.Card>,
    )
}
