package com.sza.fastmediasorter.data.cloud

import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.net.URL
/**
 * Pure helpers for OneDriveRestClient: MSAL account JSON serialization, Graph DriveItem JSON
 * parsing, and stored cloud-item-reference normalization (`cloud://onedrive/...` prefix strip).
 *
 * Extracted to keep OneDriveRestClient below the 1000-line cap.
 */
object OneDriveRestClientUtils {

    /** Graph simple PUT upload ceiling (4 MiB); files at or above this use createUploadSession. */
    const val SIMPLE_UPLOAD_MAX_BYTES: Long = 4L * 1024L * 1024L
    private const val UPLOAD_SESSION_SLICE_UNIT_BYTES = 320 * 1024
    private const val UPLOAD_SESSION_SLICE_MULTIPLIER = 10
    const val UPLOAD_SESSION_CHUNK_BYTES: Int =
        UPLOAD_SESSION_SLICE_MULTIPLIER * UPLOAD_SESSION_SLICE_UNIT_BYTES
    private const val MS_PER_SECOND = 1000L

    sealed interface CopyMonitorState {
        data object InProgress : CopyMonitorState
        data class Completed(val resourceId: String?) : CopyMonitorState
        data class Failed(val errorMessage: String?) : CopyMonitorState
    }

    fun shouldUseUploadSession(fileSize: Long): Boolean = fileSize >= SIMPLE_UPLOAD_MAX_BYTES

    fun buildConflictBehavior(overwrite: Boolean): String = if (overwrite) "replace" else "fail"

    fun redactUrlForLog(url: URL): String = "${url.protocol}://${url.host}${url.path}"

    fun parseRetryAfterMs(headerValue: String?, defaultDelayMs: Long, maxDelayMs: Long): Long {
        val seconds = headerValue?.trim()?.toLongOrNull()
        return if (seconds != null && seconds > 0L) {
            (seconds * MS_PER_SECOND).coerceAtMost(maxDelayMs)
        } else {
            defaultDelayMs.coerceAtMost(maxDelayMs)
        }
    }

    fun parseCopyMonitorStatus(jsonText: String): CopyMonitorState {
        return try {
            val json = JSONObject(jsonText)
            val status = json.optString("status", "").lowercase()
            when (status) {
                "completed" -> {
                    val resourceId = json.optString("resourceId").takeIf { it.isNotBlank() }
                    CopyMonitorState.Completed(resourceId)
                }
                "failed" -> {
                    val errorDesc = json.optJSONObject("error")?.optString("message")
                        ?: json.optString("errorDescription").takeIf { it.isNotBlank() }
                    CopyMonitorState.Failed(errorDesc)
                }
                else -> CopyMonitorState.InProgress
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to parse OneDrive copy monitor payload")
            CopyMonitorState.Failed(e.message)
        }
    }

    /**
     * Serialize an MSAL account to a stable JSON envelope for persistence.
     *
     * S0403: takes the three fields rather than the MSAL `IAccount` itself. That is the whole
     * reason this file can stay in `src/main` while the client that calls it moved to
     * `src/cloudSdk` - and it lets the round-trip test drop its mocked SDK type.
     */
    fun serializeAccount(username: String, id: String, authority: String): String =
        JSONObject().apply {
            put("username", username)
            put("id", id)
            put("authority", authority)
        }.toString()

    /**
     * Read the username from a serialized account JSON. Returns empty for legacy/malformed JSON
     * (treated as "no account stored" by callers).
     */
    fun deserializeAccount(json: String): String =
        try {
            val obj = JSONObject(json)
            if (obj.has("username")) obj.getString("username") else ""
        } catch (e: Exception) {
            Timber.e(e, "Failed to deserialize account")
            ""
        }

    /**
     * Strip the optional `cloud://onedrive[ ~<account> ]/` scheme prefix from a stored reference.
     * The DB may persist either the bare item id ("01ABCDE..") or a scoped URI; downstream
     * Graph URL building expects the bare reference.
     */
    fun normalizeCloudItemReference(fileId: String): String =
        if (fileId.startsWith("cloud://onedrive", ignoreCase = true) ||
            fileId.startsWith("cloud://msdrive", ignoreCase = true)
        ) {
            CloudLocations.parse(fileId)?.rest ?: fileId.substringAfter("cloud://onedrive/")
        } else {
            fileId
        }

    /** Map a Graph `value` array of DriveItems to [CloudFile]s under [parentPath]. */
    fun parseItems(items: JSONArray, parentPath: String): List<CloudFile> {
        val cloudFiles = mutableListOf<CloudFile>()
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            cloudFiles.add(parseItem(item, parentPath))
        }
        return cloudFiles
    }

    /** Map a single Graph DriveItem JSON to a [CloudFile]. */
    fun parseItem(item: JSONObject, parentPath: String): CloudFile {
        val id = item.getString("id")
        val name = item.getString("name")
        val isFolder = item.has("folder")
        val size = item.optLong("size", 0L)
        val modifiedTime = item.optString("lastModifiedDateTime", "")
        val mimeType: String? = item.optString("mimeType").takeIf { it.isNotEmpty() }

        // ISO 8601 → epoch ms (e.g. 2024-11-17T12:00:00Z); fall back to 0 if missing/malformed.
        val modifiedDate = try {
            if (modifiedTime.isNotEmpty()) java.time.Instant.parse(modifiedTime).toEpochMilli() else 0L
        } catch (_: Exception) {
            0L
        }

        // $expand=thumbnails returns a top-level array; we want item.thumbnails[0].large.url
        val thumbnailUrl = item.optJSONArray("thumbnails")
            ?.optJSONObject(0)
            ?.optJSONObject("large")
            ?.optString("url")
            ?.takeIf { it.isNotEmpty() }

        val webViewUrl: String? = item.optString("webUrl").takeIf { it.isNotEmpty() }
        val parentId: String? = item.optJSONObject("parentReference")?.optString("id")?.takeIf { it.isNotEmpty() }

        return CloudFile(
            id = id,
            name = name,
            path = parentPath,
            isFolder = isFolder,
            size = size,
            modifiedDate = modifiedDate,
            mimeType = mimeType,
            thumbnailUrl = thumbnailUrl,
            webViewUrl = webViewUrl,
            parentId = parentId
        )
    }

    /** Internal envelope used by makeAuthenticatedRequest (kept here so callers can return it). */
    @Keep
    data class ApiResponse(
        val isSuccess: Boolean,
        val data: String?,
        val errorMessage: String?,
        val httpCode: Int? = null,
        val locationHeader: String? = null,
        val retryAfterSeconds: Long? = null
    )
}
