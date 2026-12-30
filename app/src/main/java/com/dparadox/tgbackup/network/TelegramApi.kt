package com.dparadox.tgbackup.network

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class TelegramApi(private val contentResolver: ContentResolver) {

    companion object {
        private const val BASE = "https://api.telegram.org"

        /** Bot API upload ceiling for sendDocument/sendVideo (50 MB). */
        const val MAX_BYTES = 50L * 1024L * 1024L

        /**
         * Bot API download ceiling: getFile refuses files above ~20 MB.
         * Anything we upload as a single message must stay well under this
         * or it can never be restored through the app (see
         * FileSyncEngine.SPLIT_THRESHOLD_BYTES = 18 MiB).
         */
        const val MAX_DOWNLOAD_BYTES = 20L * 1024L * 1024L

        /** sendPhoto refuses photos above 10 MB; those go as documents. */
        const val MAX_PHOTO_BYTES = 10L * 1000L * 1000L

        /** Never sleep longer than this for one 429, whatever Telegram asks. */
        const val MAX_RETRY_AFTER_SECONDS = 120
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Result of an upload whose streamed bytes were hashed on the way out. */
    data class UploadResult(
        val messageId: Long,
        val fileId: String,
        /** SHA-256 of the exact bytes streamed to Telegram, or null if unknown. */
        val sha256: String?
    )

    fun getMe(botToken: String): String {
        val request = Request.Builder().url("$BASE/bot$botToken/getMe").get().build()
        return execute(request).getJSONObject("result").getString("username")
    }

    fun formatChatId(chatId: String): String {
        val trimmed = chatId.trim()
        if (trimmed.startsWith("-")) return trimmed
        // If it's a long number, it's likely a group/supergroup ID missing the prefix
        return if (trimmed.length >= 9) "-100$trimmed" else trimmed
    }

    fun sendTestMessage(botToken: String, chatId: String) {
        val formattedId = formatChatId(chatId)
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", formattedId)
            .addFormDataPart("text", "TG x Media Backup connected to this chat!")
            .build()
        execute(Request.Builder().url("$BASE/bot$botToken/sendMessage").post(body).build())
    }

    fun createForumTopic(botToken: String, chatId: String, name: String): Int {
        val formattedId = formatChatId(chatId)
        // Telegram limits topic names to 128 characters
        val safeName = if (name.length > 128) name.substring(0, 125) + "..." else name

        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", formattedId)
            .addFormDataPart("name", safeName)
            .build()

        return try {
            val result = execute(Request.Builder().url("$BASE/bot$botToken/createForumTopic").post(body).build()).getJSONObject("result")
            result.getInt("message_thread_id")
        } catch (e: TelegramException) {
            // Rethrow with more context for the common setup errors, keeping
            // the error code so callers can still classify it.
            val msg = e.message.orEmpty()
            when {
                msg.contains("not enough rights", ignoreCase = true) ->
                    throw TelegramException("Bot needs 'Manage Topics' permission.", e.errorCode)
                msg.contains("TOPICS_NOT_ENABLED", ignoreCase = true) ||
                    msg.contains("not a forum", ignoreCase = true) ->
                    throw TelegramException("Enable 'Topics' in your Telegram Group settings.", e.errorCode)
                else -> throw e
            }
        }
    }

    /**
     * Uploads one media file. Photos larger than [MAX_PHOTO_BYTES] are sent
     * as documents instead of photos, because sendPhoto permanently rejects
     * them. [fileSizeBytes] may be -1 if unknown; the size is then queried
     * from the content resolver when possible.
     */
    fun uploadMedia(
        botToken: String,
        chatId: String,
        fileUri: Uri,
        fileName: String,
        mimeType: String,
        asDocument: Boolean,
        threadId: Int? = null,
        fileSizeBytes: Long = -1L
    ): Pair<Long, String> {
        val result = uploadMediaVerified(botToken, chatId, fileUri, fileName, mimeType, asDocument, threadId, fileSizeBytes)
        return result.messageId to result.fileId
    }

    /**
     * Same as [uploadMedia], but also returns the SHA-256 of the exact
     * bytes streamed to Telegram so the caller can verify the file did not
     * change between scanning/hashing and uploading before recording the
     * upload as a successful backup of the scanned hash.
     */
    fun uploadMediaVerified(
        botToken: String,
        chatId: String,
        fileUri: Uri,
        fileName: String,
        mimeType: String,
        asDocument: Boolean,
        threadId: Int? = null,
        fileSizeBytes: Long = -1L
    ): UploadResult {
        val formattedId = formatChatId(chatId)
        val knownSize = if (fileSizeBytes >= 0) fileSizeBytes else querySize(fileUri)
        val isPhoto = !asDocument &&
            !mimeType.startsWith("video/") &&
            !mimeType.startsWith("audio/")
        val photoTooLarge = isPhoto && knownSize > MAX_PHOTO_BYTES
        val (method, fieldName) = when {
            asDocument || photoTooLarge -> "sendDocument" to "document"
            mimeType.startsWith("video/") -> "sendVideo" to "video"
            mimeType.startsWith("audio/") -> "sendAudio" to "audio"
            else -> "sendPhoto" to "photo"
        }

        var streamedSha256: String? = null
        val fileBody = object : RequestBody() {
            override fun contentType() =
                runCatching { mimeType.toMediaType() }.getOrElse { "application/octet-stream".toMediaType() }

            override fun contentLength(): Long = knownSize

            override fun writeTo(sink: BufferedSink) {
                // OkHttp may call writeTo more than once (retries); reset
                // the digest each time so it always covers exactly one
                // complete pass over the file.
                val digest = MessageDigest.getInstance("SHA-256")
                openStream(fileUri).use { input ->
                    val buffer = ByteArray(65_536)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            digest.update(buffer, 0, read)
                            sink.write(buffer, 0, read)
                        }
                    }
                }
                streamedSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            }
        }
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", formattedId)
            .addFormDataPart(fieldName, fileName, fileBody)

        threadId?.let { multipart.addFormDataPart("message_thread_id", it.toString()) }

        val result = execute(Request.Builder().url("$BASE/bot$botToken/$method").post(multipart.build()).build()).getJSONObject("result")
        return UploadResult(result.getLong("message_id"), getFileIdFromResult(result), streamedSha256)
    }

    fun uploadByteArray(botToken: String, chatId: String, bytes: ByteArray, fileName: String, caption: String, threadId: Int? = null): Pair<Long, String> {
        if (bytes.size.toLong() > MAX_BYTES) {
            throw TelegramException(
                "File is too large for the Telegram Bot API upload limit (${bytes.size} bytes).",
                413
            )
        }
        val formattedId = formatChatId(chatId)
        val fileBody = bytes.toRequestBody("application/octet-stream".toMediaType())
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", formattedId)
            // Telegram captions cap at 1024 characters.
            .addFormDataPart("caption", caption.take(1024))
            .addFormDataPart("document", fileName, fileBody)

        threadId?.let { multipart.addFormDataPart("message_thread_id", it.toString()) }

        val result = execute(Request.Builder().url("$BASE/bot$botToken/sendDocument").post(multipart.build()).build()).getJSONObject("result")
        return Pair(result.getLong("message_id"), getFileIdFromResult(result))
    }

    /** Sends a plain text message and returns its message_id. */
    fun sendMessage(botToken: String, chatId: String, text: String): Long {
        val formattedId = formatChatId(chatId)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", formattedId)
            .addFormDataPart("text", text.take(4096))
            .build()
        return execute(Request.Builder().url("$BASE/bot$botToken/sendMessage").post(body).build())
            .getJSONObject("result").getLong("message_id")
    }

    /**
     * Edits a text message previously sent by this bot. Throws
     * [TelegramException] if the message was sent by another bot/user or
     * is gone; "message is not modified" also surfaces as an exception and
     * callers treat that specific case as success.
     */
    fun editMessageText(botToken: String, chatId: String, messageId: Long, text: String) {
        val formattedId = formatChatId(chatId)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", formattedId)
            .addFormDataPart("message_id", messageId.toString())
            .addFormDataPart("text", text.take(4096))
            .build()
        execute(Request.Builder().url("$BASE/bot$botToken/editMessageText").post(body).build())
    }

    fun pinMessage(botToken: String, chatId: String, messageId: Long) {
        val formattedId = formatChatId(chatId)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("chat_id", formattedId).addFormDataPart("message_id", messageId.toString()).build()
        execute(Request.Builder().url("$BASE/bot$botToken/pinChatMessage").post(body).build())
    }

    fun getChat(botToken: String, chatId: String): JSONObject {
        val formattedId = formatChatId(chatId)
        return execute(Request.Builder().url("$BASE/bot$botToken/getChat?chat_id=$formattedId").get().build()).getJSONObject("result")
    }

    /**
     * Re-posts an existing message (by ID) into the same or another chat,
     * using [botToken] as the acting bot. This is the key trick behind
     * bot-migration: a message's `file_id` is only valid for the bot that
     * originally sent/received it, but forwarding the message with a NEW
     * bot produces a fresh copy whose `document`/`photo`/`video` file_id
     * IS valid for that new bot — without ever needing the old (possibly
     * revoked) bot's token. Works as long as the acting bot is currently a
     * member of the chat and the original message still exists there.
     */
    fun forwardMessage(botToken: String, toChatId: String, fromChatId: String, messageId: Long, threadId: Int? = null): JSONObject {
        val toId = formatChatId(toChatId)
        val fromId = formatChatId(fromChatId)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", toId)
            .addFormDataPart("from_chat_id", fromId)
            .addFormDataPart("message_id", messageId.toString())
            .apply { threadId?.let { addFormDataPart("message_thread_id", it.toString()) } }
            .build()
        return execute(Request.Builder().url("$BASE/bot$botToken/forwardMessage").post(body).build()).getJSONObject("result")
    }

    /** Returns the file_id (photo/video/audio/document) embedded in a message JSON, or null if none. */
    fun extractFileId(message: JSONObject): String? = try {
        getFileIdFromResult(message).ifBlank { null }
    } catch (e: Exception) { null }

    fun deleteMessage(botToken: String, chatId: String, messageId: Long): Boolean {
        val formattedId = formatChatId(chatId)
        return try {
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", formattedId)
                .addFormDataPart("message_id", messageId.toString())
                .build()
            execute(Request.Builder().url("$BASE/bot$botToken/deleteMessage").post(body).build())
            true
        } catch (e: Exception) {
            false // message may already be gone, or bot lacks delete rights — non-fatal
        }
    }

    /**
     * Downloads a file into memory. Only suitable for small payloads (DB
     * snapshots); media restore uses [downloadFileTo]. The HTTP status is
     * checked: an error body must never be mistaken for file content.
     */
    fun downloadFile(botToken: String, fileId: String): ByteArray {
        val path = getFilePath(botToken, fileId)
        client.newCall(Request.Builder().url("$BASE/file/bot$botToken/$path").get().build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw TelegramException(
                    "Download failed with HTTP ${response.code}.",
                    response.code
                )
            }
            val body = response.body ?: throw Exception("Empty download body")
            val declared = body.contentLength()
            if (declared > MAX_BYTES) {
                throw TelegramException("Downloaded file is unexpectedly large ($declared bytes).", 413)
            }
            val bytes = body.bytes()
            if (bytes.isEmpty()) throw Exception("Empty download body")
            if (declared > 0 && bytes.size.toLong() != declared) {
                throw Exception("Download truncated: got ${bytes.size} of $declared bytes.")
            }
            return bytes
        }
    }

    /**
     * Streams a file download into [dest] (created/truncated) and returns
     * the number of bytes written. HTTP status and, when declared, the
     * content length are verified; on failure [dest] may hold partial data
     * and must be discarded by the caller.
     */
    fun downloadFileTo(botToken: String, fileId: String, dest: File): Long {
        val path = getFilePath(botToken, fileId)
        client.newCall(Request.Builder().url("$BASE/file/bot$botToken/$path").get().build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw TelegramException(
                    "Download failed with HTTP ${response.code}.",
                    response.code
                )
            }
            val body = response.body ?: throw Exception("Empty download body")
            val declared = body.contentLength()
            dest.parentFile?.mkdirs()
            var written = 0L
            body.byteStream().use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(65_536)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            output.write(buffer, 0, read)
                            written += read
                        }
                    }
                }
            }
            if (written == 0L) throw Exception("Empty download body")
            if (declared > 0 && written != declared) {
                throw Exception("Download truncated: got $written of $declared bytes.")
            }
            return written
        }
    }

    private fun getFilePath(botToken: String, fileId: String): String {
        val encoded = URLEncoder.encode(fileId, "UTF-8")
        return execute(
            Request.Builder().url("$BASE/bot$botToken/getFile?file_id=$encoded").get().build()
        ).getJSONObject("result").getString("file_path")
    }

    fun getUpdates(botToken: String, offset: Int = 0): JSONArray {
        return execute(Request.Builder().url("$BASE/bot$botToken/getUpdates?offset=$offset&limit=100").get().build()).getJSONArray("result")
    }

    private fun querySize(uri: Uri): Long = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else -1L
            } else -1L
        } ?: -1L
    } catch (e: Exception) {
        -1L
    }

    private fun getFileIdFromResult(result: JSONObject): String {
        return when {
            result.has("photo") -> { val photos = result.getJSONArray("photo"); photos.getJSONObject(photos.length() - 1).getString("file_id") }
            result.has("video") -> result.getJSONObject("video").getString("file_id")
            result.has("audio") -> result.getJSONObject("audio").getString("file_id")
            result.has("document") -> result.getJSONObject("document").getString("file_id")
            else -> ""
        }
    }

    private fun execute(request: Request): JSONObject {
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = try {
                if (text.isBlank()) JSONObject() else JSONObject(text)
            } catch (e: Exception) {
                throw TelegramException(
                    "Telegram returned HTTP ${response.code} with an unreadable response.",
                    response.code
                )
            }
            if (response.code == 429 || json.optInt("error_code", 0) == 429) {
                val retryAfter = json.optJSONObject("parameters")?.optInt("retry_after", 5) ?: 5
                throw RateLimitException("Rate limited", retryAfter)
            }
            if (!json.optBoolean("ok", false)) {
                val code = json.optInt("error_code", response.code)
                throw TelegramException(json.optString("description", "Telegram error (HTTP ${response.code})"), code)
            }
            if (!response.isSuccessful) {
                throw TelegramException("Telegram returned HTTP ${response.code}.", response.code)
            }
            return json
        }
    }

    private fun openStream(uri: Uri): InputStream =
        contentResolver.openInputStream(uri) ?: throw Exception("Could not open file stream")
}

/**
 * A Telegram Bot API error with its numeric error_code, so callers can
 * fail fast on permanent errors (revoked token, bot kicked, wrong chat)
 * instead of retrying every file for hours.
 */
class TelegramException(message: String, val errorCode: Int = 0) : Exception(message) {

    private val text: String get() = message.orEmpty().lowercase()

    /** Retrying the same request unchanged will not help. */
    val isPermanent: Boolean
        get() = errorCode in setOf(400, 401, 403, 404, 413) ||
            text.contains("chat not found") ||
            text.contains("unauthorized") ||
            text.contains("bot was kicked") ||
            text.contains("bot is not a member") ||
            text.contains("file is too big") ||
            text.contains("wrong file identifier") ||
            text.contains("message to forward not found") ||
            text.contains("message to delete not found")

    /**
     * The bot token / chat configuration itself is broken, so every
     * remaining file in the run would fail the same way: abort the run.
     */
    val isAuthOrChatPermanent: Boolean
        get() = errorCode == 401 || errorCode == 403 ||
            text.contains("chat not found") ||
            text.contains("unauthorized") ||
            text.contains("bot was kicked") ||
            text.contains("bot is not a member") ||
            text.contains("bot was blocked")

    /** Cached topic ID points at a deleted/closed topic: invalidate + recreate. */
    val isThreadNotFound: Boolean
        get() = text.contains("message thread not found") ||
            text.contains("topic_closed") ||
            text.contains("topic is closed") ||
            text.contains("thread not found")

    /** Group has Topics/forum mode off: General-chat fallback is legitimate. */
    val isTopicsNotEnabled: Boolean
        get() = text.contains("topics") && text.contains("enable") ||
            text.contains("not a forum") ||
            text.contains("topics_not_enabled")

    val isFileTooBig: Boolean
        get() = errorCode == 413 || text.contains("file is too big")
}

class RateLimitException(message: String, retryAfterSeconds: Int) : Exception(message) {
    /** Telegram's retry_after, capped so one 429 cannot park a worker for hours. */
    val retryAfterSeconds: Int =
        retryAfterSeconds.coerceIn(1, TelegramApi.MAX_RETRY_AFTER_SECONDS)
}
