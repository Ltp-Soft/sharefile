package com.voiddrop.app.network

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.google.gson.Gson
import com.voiddrop.app.data.CompletedPart
import com.voiddrop.app.data.FilesListResponse
import com.voiddrop.app.data.MultipartInitResponse
import com.voiddrop.app.data.MultipartPartTarget
import com.voiddrop.app.data.RegisterResponse
import com.voiddrop.app.data.StreamUrlResponse
import com.voiddrop.app.data.VoidFile
import com.voiddrop.app.data.VoidPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.max

object R2MultipartUploader {
    private const val CHUNK_SIZE_BYTES = 10 * 1024 * 1024 // 10MB chunks
    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    suspend fun registerDevice(
        prefs: VoidPrefs,
        serverUrl: String,
        pin: String,
        deviceName: String,
    ): Result<RegisterResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val base = serverUrl.trim().trimEnd('/')
            val payload = JSONObject().apply {
                put("pin", pin)
                put("deviceId", prefs.deviceId)
                put("name", deviceName)
                put("deviceType", "android")
            }
            val req = Request.Builder()
                .url("$base/api/auth/register-device")
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val parsed = gson.fromJson(raw, RegisterResponse::class.java)
                if (!resp.isSuccessful || !parsed.ok || parsed.token.isNullOrBlank()) {
                    error(parsed.error ?: "HTTP ${resp.code}")
                }
                prefs.serverUrl = base
                prefs.deviceName = deviceName
                prefs.jwt = parsed.token
                parsed
            }
        }
    }

    suspend fun fetchFiles(prefs: VoidPrefs): Result<FilesListResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val token = prefs.jwt ?: error("Not authenticated")
            val req = Request.Builder()
                .url("${prefs.serverUrl}/api/files")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val parsed = gson.fromJson(raw, FilesListResponse::class.java)
                if (!resp.isSuccessful || !parsed.ok) {
                    error(parsed.error ?: "HTTP ${resp.code}")
                }
                parsed
            }
        }
    }

    suspend fun getStreamUrl(prefs: VoidPrefs, fileId: String, download: Boolean = false): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val token = prefs.jwt ?: error("Not authenticated")
                val suffix = if (download) "?download=1" else ""
                val req = Request.Builder()
                    .url("${prefs.serverUrl}/api/files/$fileId/stream$suffix")
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val parsed = gson.fromJson(raw, StreamUrlResponse::class.java)
                    if (!resp.isSuccessful || !parsed.ok || parsed.url.isNullOrBlank()) {
                        error(parsed.error ?: "HTTP ${resp.code}")
                    }
                    parsed.url
                }
            }
        }

    suspend fun deleteFile(prefs: VoidPrefs, fileId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val token = prefs.jwt ?: error("Not authenticated")
            val req = Request.Builder()
                .url("${prefs.serverUrl}/api/files/$fileId")
                .header("Authorization", "Bearer $token")
                .delete()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Delete failed: HTTP ${resp.code}")
            }
        }
    }

    suspend fun uploadQuickText(
        prefs: VoidPrefs,
        fileName: String,
        text: String,
    ): Result<VoidFile?> = withContext(Dispatchers.IO) {
        runCatching {
            val token = prefs.jwt ?: error("Not authenticated")
            val payload = JSONObject().apply {
                put("fileName", fileName)
                put("mimeType", "text/plain; charset=utf-8")
                put("text", text)
            }
            val req = Request.Builder()
                .url("${prefs.serverUrl}/api/upload/quick")
                .header("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Quick text upload failed (${resp.code})")
                null
            }
        }
    }

    suspend fun uploadQuickBytes(
        prefs: VoidPrefs,
        bytes: ByteArray,
        fileName: String,
        mimeType: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val token = prefs.jwt ?: error("Not authenticated")
            val encodedName = Uri.encode(fileName)
            val encodedMime = Uri.encode(mimeType)
            val req = Request.Builder()
                .url("${prefs.serverUrl}/api/upload/quick?fileName=$encodedName&mimeType=$encodedMime")
                .header("Authorization", "Bearer $token")
                .post(bytes.toRequestBody(mimeType.toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Quick byte upload failed (${resp.code})")
            }
        }
    }

    /**
     * Streams a content:// Uri directly from Android ContentResolver in 10MB chunks
     * straight into R2 Multipart Upload without copying the file to local flash storage.
     */
    suspend fun uploadUriMultipart(
        context: Context,
        prefs: VoidPrefs,
        uri: Uri,
        onProgress: ((Int, Int) -> Unit)? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val token = prefs.jwt ?: error("Not authenticated")
            val meta = resolveUriMetadata(context, uri)

            // If ContentProvider (e.g. Zalo/Messenger) doesn't report size, stream dynamically in 10MB chunks
            if (meta.sizeBytes <= 0L) {
                val session = LiveMultipartStreamSession.start(
                    prefs = prefs,
                    fileName = meta.displayName,
                    mimeType = meta.mimeType,
                    maxParts = 512,
                    partSizeBytes = CHUNK_SIZE_BYTES,
                )
                val input = context.contentResolver.openInputStream(uri)
                    ?: error("Cannot open stream for $uri")
                try {
                    input.use { stream ->
                        val buf = ByteArray(CHUNK_SIZE_BYTES)
                        var partIdx = 0
                        while (true) {
                            val bytesRead = readFullChunk(stream, buf)
                            if (bytesRead == 0) {
                                if (partIdx == 0) {
                                    session.uploadNextChunk(ByteArray(0))
                                }
                                break
                            }
                            partIdx += 1
                            val chunk = if (bytesRead == buf.size) buf else buf.copyOf(bytesRead)
                            session.uploadNextChunk(chunk)
                            onProgress?.invoke(partIdx, partIdx)
                        }
                    }
                    session.finish()
                    return@runCatching
                } catch (t: Throwable) {
                    session.abort()
                    throw t
                }
            }

            val partCount = max(1, ceil(max(1L, meta.sizeBytes).toDouble() / CHUNK_SIZE_BYTES).toInt())

            val initPayload = JSONObject().apply {
                put("fileName", meta.displayName)
                put("sizeBytes", meta.sizeBytes)
                put("mimeType", meta.mimeType)
                put("partSize", CHUNK_SIZE_BYTES)
                put("partCount", partCount)
            }
            val initReq = Request.Builder()
                .url("${prefs.serverUrl}/api/upload/multipart/init")
                .header("Authorization", "Bearer $token")
                .post(initPayload.toString().toRequestBody(jsonMedia))
                .build()

            val initResp = client.newCall(initReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val parsed = gson.fromJson(raw, MultipartInitResponse::class.java)
                if (!resp.isSuccessful || !parsed.ok || parsed.fileId == null || parsed.r2Key == null || parsed.uploadId == null) {
                    error(parsed.error ?: "Init failed (${resp.code})")
                }
                parsed
            }

            val completedParts = mutableListOf<CompletedPart>()
            val input = context.contentResolver.openInputStream(uri)
                ?: error("Cannot open stream for $uri")

            input.use { stream ->
                val chunkBuf = ByteArray(minOf(initResp.partSize, CHUNK_SIZE_BYTES))
                for (part in initResp.parts) {
                    val bytesRead = readFullChunk(stream, chunkBuf)
                    if (bytesRead == 0 && part.partNumber > 1) break

                    val bodyBytes = if (bytesRead == chunkBuf.size) chunkBuf else chunkBuf.copyOf(bytesRead)
                    val putReq = Request.Builder()
                        .url(part.url)
                        .put(bodyBytes.toRequestBody("application/octet-stream".toMediaType()))
                        .build()

                    val etag = client.newCall(putReq).execute().use { putResp ->
                        if (!putResp.isSuccessful) {
                            error("Part ${part.partNumber} failed (${putResp.code})")
                        }
                        val headerEtag = putResp.header("ETag")
                        if (!headerEtag.isNullOrBlank()) {
                            headerEtag.trim('"')
                        } else {
                            val json = JSONObject(putResp.body?.string().orEmpty())
                            json.optString("etag").trim('"')
                        }
                    }

                    completedParts.add(CompletedPart(part.partNumber, etag))
                    onProgress?.invoke(completedParts.size, initResp.parts.size)
                }
            }

            val completePayload = mapOf(
                "fileId" to initResp.fileId,
                "r2Key" to initResp.r2Key,
                "uploadId" to initResp.uploadId,
                "fileName" to meta.displayName,
                "sizeBytes" to meta.sizeBytes,
                "mimeType" to meta.mimeType,
                "parts" to completedParts,
            )
            val completeReq = Request.Builder()
                .url("${prefs.serverUrl}/api/upload/multipart/complete")
                .header("Authorization", "Bearer $token")
                .post(gson.toJson(completePayload).toRequestBody(jsonMedia))
                .build()

            client.newCall(completeReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("Complete failed (${resp.code})")
                }
            }
        }
    }

    /**
     * Streaming session for Zero-Storage Live Screen Recording:
     * pre-allocates multipart upload and pushes 5MB memory ring-buffer chunks as they are produced.
     */
    class LiveMultipartStreamSession private constructor(
        private val prefs: VoidPrefs,
        private val fileId: String,
        private val r2Key: String,
        private val uploadId: String,
        private val fileName: String,
        private val mimeType: String,
        private val partUrls: List<MultipartPartTarget>,
    ) {
        private var nextIndex = 0
        private var totalBytes = 0L
        private val completedParts = mutableListOf<CompletedPart>()

        fun uploadNextChunk(chunk: ByteArray) {
            if (chunk.isEmpty() || nextIndex >= partUrls.size) return
            val target = partUrls[nextIndex]
            nextIndex += 1
            totalBytes += chunk.size

            val req = Request.Builder()
                .url(target.url)
                .put(chunk.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Live chunk ${target.partNumber} failed (${resp.code})")
                val headerEtag = resp.header("ETag")
                val etag = if (!headerEtag.isNullOrBlank()) {
                    headerEtag.trim('"')
                } else {
                    JSONObject(resp.body?.string().orEmpty()).optString("etag").trim('"')
                }
                completedParts.add(CompletedPart(target.partNumber, etag))
            }
        }

        fun finish() {
            val token = prefs.jwt ?: return
            if (completedParts.isEmpty()) {
                abort()
                return
            }
            val payload = mapOf(
                "fileId" to fileId,
                "r2Key" to r2Key,
                "uploadId" to uploadId,
                "fileName" to fileName,
                "sizeBytes" to totalBytes,
                "mimeType" to mimeType,
                "parts" to completedParts,
            )
            val req = Request.Builder()
                .url("${prefs.serverUrl}/api/upload/multipart/complete")
                .header("Authorization", "Bearer $token")
                .post(gson.toJson(payload).toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().close()
        }

        fun abort() {
            val token = prefs.jwt ?: return
            val payload = JSONObject().apply {
                put("r2Key", r2Key)
                put("uploadId", uploadId)
            }
            val req = Request.Builder()
                .url("${prefs.serverUrl}/api/upload/multipart/abort")
                .header("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
            runCatching { client.newCall(req).execute().close() }
        }

        companion object {
            fun start(
                prefs: VoidPrefs,
                fileName: String,
                mimeType: String,
                maxParts: Int = 120,
                partSizeBytes: Int = 5 * 1024 * 1024,
            ): LiveMultipartStreamSession {
                val token = prefs.jwt ?: error("Not authenticated")
                val payload = JSONObject().apply {
                    put("fileName", fileName)
                    put("sizeBytes", maxParts.toLong() * partSizeBytes.toLong())
                    put("mimeType", mimeType)
                    put("partSize", partSizeBytes)
                    put("partCount", maxParts)
                }
                val req = Request.Builder()
                    .url("${prefs.serverUrl}/api/upload/multipart/init")
                    .header("Authorization", "Bearer $token")
                    .post(payload.toString().toRequestBody(jsonMedia))
                    .build()
                val initResp = client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val parsed = gson.fromJson(raw, MultipartInitResponse::class.java)
                    if (!resp.isSuccessful || !parsed.ok || parsed.fileId == null || parsed.r2Key == null || parsed.uploadId == null) {
                        error(parsed.error ?: "Live stream init failed (${resp.code})")
                    }
                    parsed
                }
                return LiveMultipartStreamSession(
                    prefs = prefs,
                    fileId = initResp.fileId!!,
                    r2Key = initResp.r2Key!!,
                    uploadId = initResp.uploadId!!,
                    fileName = fileName,
                    mimeType = mimeType,
                    partUrls = initResp.parts,
                )
            }
        }
    }

    private fun readFullChunk(stream: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = stream.read(buffer, total, buffer.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private data class UriMeta(val displayName: String, val sizeBytes: Long, val mimeType: String)

    private fun resolveUriMetadata(context: Context, uri: Uri): UriMeta {
        var name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "void-share-${System.currentTimeMillis()}"
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                    }
                }
        }
        if (size <= 0L) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) size = afd.length
                }
            }
        }
        val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        return UriMeta(name, size, mime)
    }
}
