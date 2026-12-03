package com.audiobookbay.app.data.remote

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A TorBox API rejection explained in words a person can act on. */
class TorBoxException(message: String, val status: Int? = null) : Exception(message)

/** One file inside a TorBox torrent, identified by TorBox's own [id] (not a torrent index). */
data class TorBoxFile(val id: Long, val name: String, val sizeBytes: Long)

data class TorBoxTorrent(
    val id: Long,
    val hash: String?,
    val name: String,
    val sizeBytes: Long,
    val state: String,
    val progress: Float,
    val downloadSpeed: Long,
    val uploadSpeed: Long,
    val seeds: Int,
    val peers: Int,
    val eta: Long,
    /** TorBox finished fetching server-side, so files can now be downloaded. */
    val ready: Boolean,
    val files: List<TorBoxFile>,
)

data class TorBoxAccount(val planName: String, val expiresAt: String?)

/**
 * Minimal TorBox client. The key never reaches a log, and errors are translated before they leave
 * this class so no server-provided text is shown to the user.
 */
@Singleton
class TorBoxApi @Inject constructor(client: OkHttpClient, private val json: Json) {
    // Dedicated client: TorBox URLs carry keys and signed CDN paths, so logging must stay off.
    private val api = client.newBuilder().apply {
        interceptors().clear()
        networkInterceptors().clear()
    }.followRedirects(false).build()

    /** File transfers need long reads and no overall call timeout. */
    val transfers: OkHttpClient = api.newBuilder()
        .callTimeout(0, TimeUnit.SECONDS)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun verify(key: String): TorBoxAccount {
        val data = execute({ "-/user/me" }, key)
        return TorBoxAccount(
            planName = planLabel(data.text("plan").orEmpty().ifBlank { "0" }),
            expiresAt = data.text("premium_expires_at"),
        )
    }

    suspend fun addMagnet(key: String, magnet: String, name: String): Long = add(key, name) {
        addFormDataPart("magnet", magnet)
    }

    suspend fun addTorrentFile(key: String, bytes: ByteArray, name: String): Long = add(key, name) {
        addFormDataPart("file", "audiobook.torrent", bytes.toRequestBody("application/x-bittorrent".toMediaType()))
    }

    suspend fun torrent(key: String, id: Long): TorBoxTorrent? {
        val data = execute({ "-/torrents/mylist?id=$id&bypass_cache=true" }, key)
        return torrentById(data)
    }

    suspend fun torrents(key: String): List<TorBoxTorrent> =
        parseTorrents(execute({ "-/torrents/mylist?limit=1000" }, key))

    internal fun planLabel(plan: String): String = planName(plan)

    /** Opens a time-limited CDN link for one file. Links are never cached on disk. */
    suspend fun downloadLink(key: String, torrentId: Long, fileId: Long): String {
        val data = execute({
            "-/torrents/requestdl?token=${encode(key)}&torrent_id=$torrentId&file_id=$fileId&append_name=true"
        })
        return data.asString()?.takeIf { it.startsWith("http") }
            ?: data.elements().asSequence().mapNotNull { it.asString() }.firstOrNull { it.startsWith("http") }
            ?: throw TorBoxException("TorBox did not return a download link")
    }

    private suspend fun add(key: String, name: String, fields: MultipartBody.Builder.() -> Unit): Long {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM).apply(fields).apply {
            addFormDataPart("seed", "3")
            addFormDataPart("allow_zip", "false")
            name.takeIf { it.isNotBlank() }?.let { addFormDataPart("name", it) }
        }.build()
        val data = post(key, "-/torrents/createtorrent", body)
        return data.longOrNull("torrent_id") ?: throw TorBoxException("TorBox accepted the torrent but returned no ID")
    }

    private suspend fun post(key: String, path: String, body: RequestBody): JsonElement {
        val request = Request.Builder().url(BASE + path).header("Authorization", "Bearer $key").post(body).build()
        return execute(request)
    }

    /** Test seam: the same envelope handling without a network call. */
    internal fun parseEnvelope(text: String, status: Int): JsonElement {
        val envelope = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject
        if (status !in 200..299 || envelope?.boolean("success") != true) {
            throw TorBoxException(errorText(envelope, status), status)
        }
        return envelope["data"] ?: JsonNull
    }

    internal fun parseTorrents(data: JsonElement): List<TorBoxTorrent> =
        data.elements().mapNotNull { (it as? JsonObject)?.let(::parseTorrent) }.filter { it.id > 0 }

    internal fun torrentById(data: JsonElement): TorBoxTorrent? =
        (data.objectOrNull() ?: data.firstOrNullObject())?.let(::parseTorrent)?.takeIf { it.id > 0 }

    private suspend fun execute(path: () -> String, key: String? = null): JsonElement {
        val builder = Request.Builder().url(BASE + path())
        if (key != null) builder.header("Authorization", "Bearer $key")
        return execute(builder.build())
    }

    private suspend fun execute(request: Request): JsonElement {
        val response = api.newCall(request).await()
        return response.use {
            val text = try { it.body?.string().orEmpty() } catch (_: IOException) { "" }
            val envelope = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject
            if (!it.isSuccessful || envelope?.boolean("success") != true) {
                throw TorBoxException(errorText(envelope, it.code), it.code)
            }
            envelope["data"] ?: JsonNull
        }
    }

    private fun parseTorrent(item: JsonObject): TorBoxTorrent {
        val files = item["files"].elements().mapNotNull { element ->
            val file = element as? JsonObject ?: return@mapNotNull null
            val id = file.long("id") ?: return@mapNotNull null
            TorBoxFile(id, file.text("name") ?: file.text("short_name") ?: "track", file.long("size") ?: 0L)
        }
        // Completion is decided by download_present/download_finished, never by the state name.
        val ready = item.boolean("download_present") == true && item.boolean("download_finished") == true && files.isNotEmpty()
        return TorBoxTorrent(
            id = item.long("id") ?: 0L,
            hash = item.text("hash")?.lowercase(),
            name = item.text("name").orEmpty(),
            sizeBytes = item.long("size") ?: 0L,
            state = item.text("download_state").orEmpty(),
            progress = (item["progress"].number() ?: 0.0).toFloat().coerceIn(0f, 1f),
            downloadSpeed = (item["download_speed"].number() ?: 0.0).toLong(),
            uploadSpeed = (item["upload_speed"].number() ?: 0.0).toLong(),
            seeds = (item["seeds"].number() ?: 0.0).toInt(),
            peers = (item["peers"].number() ?: 0.0).toInt(),
            eta = (item["eta"].number() ?: -1.0).toLong(),
            ready = ready,
            files = files,
        )
    }

    private fun errorText(envelope: JsonObject?, status: Int): String {
        val code = listOfNotNull(envelope?.text("error"), envelope?.text("detail")).joinToString(" ").uppercase()
        Timber.w("TorBox request failed with HTTP %d", status)
        return when {
            status == 401 || "BAD_TOKEN" in code || "NO_AUTH" in code -> "TorBox rejected the API key. Check it in Settings."
            status == 403 -> "Your TorBox plan does not allow this download."
            "ACTIVE_LIMIT" in code -> "Your TorBox plan's active download limit is reached. Wait for another download to finish."
            "DOWNLOAD_TOO_LARGE" in code -> "This book is larger than your TorBox plan allows."
            "DOWNLOAD_NOT_CACHED" in code -> "TorBox has not finished fetching this book yet. Try again shortly."
            "DOWNLOAD_NOT_FOUND" in code -> "TorBox no longer has this download."
            "COULD_NOT_ADD" in code || "INVALID_MAGNET" in code -> "TorBox could not read this torrent."
            status == 429 || "RATE_LIMIT" in code -> "TorBox is busy. Try again in a few minutes."
            status == 404 -> "TorBox could not find this download."
            status >= 500 -> "TorBox is temporarily unavailable. Try again later."
            else -> "TorBox could not complete this request (HTTP $status)."
        }
    }

    private fun planName(plan: String): String = when (plan.trim().lowercase()) {
        "0", "free" -> "Free plan"
        "1", "essential" -> "Essential plan"
        "2", "pro" -> "Pro plan"
        "3", "standard" -> "Standard plan"
        else -> plan.replaceFirstChar { it.uppercase() }
    }

    private fun encode(value: String) = java.net.URLEncoder.encode(value, "UTF-8")

    companion object {
        const val BASE = "https://api.torbox.app/v1/api/"
    }
}

internal fun JsonElement?.objectOrNull(): JsonObject? = this as? JsonObject

internal fun JsonElement?.firstOrNullObject(): JsonObject? = (this as? JsonArray)?.firstOrNull() as? JsonObject

internal fun JsonElement?.elements(): List<JsonElement> =
    if (this is JsonArray) this else if (this is JsonObject) listOf(this) else emptyList()

internal fun JsonElement?.asString(): String? = when (this) {
    null, JsonNull, is JsonObject, is JsonArray -> null
    else -> runCatching { jsonPrimitive.content }.getOrNull()
}

internal fun JsonElement?.text(key: String): String? = (this as? JsonObject)?.get(key).asString()

private fun JsonObject.text(key: String): String? = get(key).asString()

internal fun JsonElement?.long(key: String): Long? = (this as? JsonObject)?.get(key).number()?.toLong()

internal fun JsonElement?.longOrNull(key: String): Long? = (this as? JsonObject)?.get(key).number()?.toLong()

private fun JsonElement?.number(): Double? = when (this) {
    null, JsonNull, is JsonObject, is JsonArray -> null
    else -> runCatching { jsonPrimitive.doubleOrNull }.getOrNull()
}

internal fun JsonElement?.boolean(key: String): Boolean? = (this as? JsonObject)?.get(key)?.asBoolean()

private fun JsonObject.boolean(key: String): Boolean? = get(key)?.asBoolean()

private fun JsonElement.asBoolean(): Boolean? = runCatching { jsonPrimitive.booleanOrNull }.getOrNull()

internal suspend fun Call.await(): okhttp3.Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : okhttp3.Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!continuation.isCancelled) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: okhttp3.Response) {
            continuation.resume(response)
        }
    })
}
