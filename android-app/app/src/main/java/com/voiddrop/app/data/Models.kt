package com.voiddrop.app.data

import com.google.gson.annotations.SerializedName

data class VoidDevice(
    val id: String,
    val name: String,
    @SerializedName("device_type") val deviceType: String,
    @SerializedName("last_seen") val lastSeen: Long,
    @SerializedName("is_active") val isActive: Int,
)

data class SyncReceipt(
    @SerializedName("file_id") val fileId: String,
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("synced_at") val syncedAt: Long,
)

data class VoidFile(
    val id: String,
    @SerializedName("r2_key") val r2Key: String,
    @SerializedName("original_name") val originalName: String,
    @SerializedName("size_bytes") val sizeBytes: Long,
    @SerializedName("mime_type") val mimeType: String,
    @SerializedName("origin_device") val originDevice: String,
    @SerializedName("note_text") val noteText: String?,
    @SerializedName("created_at") val createdAt: Long,
    @SerializedName("expires_at") val expiresAt: Long,
    @SerializedName("stream_url") val streamUrl: String?,
    val receipts: List<SyncReceipt> = emptyList(),
)

data class MultipartPartTarget(
    val partNumber: Int,
    val url: String,
)

data class MultipartInitResponse(
    val ok: Boolean,
    val fileId: String?,
    val r2Key: String?,
    val uploadId: String?,
    val partSize: Int = 10 * 1024 * 1024,
    val parts: List<MultipartPartTarget> = emptyList(),
    val error: String? = null,
)

data class CompletedPart(
    val partNumber: Int,
    val etag: String,
)

data class RegisterResponse(
    val ok: Boolean,
    val token: String?,
    val device: VoidDevice?,
    val error: String? = null,
)

data class FilesListResponse(
    val ok: Boolean,
    val files: List<VoidFile> = emptyList(),
    val activePcs: List<VoidDevice> = emptyList(),
    val error: String? = null,
)

data class StreamUrlResponse(
    val ok: Boolean,
    val url: String?,
    val expiresInSeconds: Int = 3600,
    val error: String? = null,
)
