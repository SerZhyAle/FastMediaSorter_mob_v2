package com.sza.fastmediasorter.domain.usecase

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.sza.fastmediasorter.domain.model.BackupPreference
import com.sza.fastmediasorter.domain.model.SettingsBackupDocument
import com.sza.fastmediasorter.domain.model.SettingsRestoreException
import com.sza.fastmediasorter.domain.model.SettingsRestoreFailure
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.math.BigDecimal

/**
 * Reads a settings backup as untrusted input: the whole document is bounded and checked before any
 * setting changes (contract SETTINGS-BACKUP rules 3-4).
 */
object BackupPayloadReader {

    const val MAX_BYTES = SharedSettingsKeyRegistry.MAX_BACKUP_BYTES
    private const val MAX_DEPTH = SharedSettingsKeyRegistry.MAX_BACKUP_DEPTH
    private const val KEY_FORMAT = "format"
    private const val KEY_VERSION = "version"

    fun readText(input: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var read = input.read(buffer)
        while (read >= 0) {
            output.write(buffer, 0, read)
            requireSize(output.size().toLong())
            read = input.read(buffer)
        }
        return SharedSettingsBackupCodec.decodeUtf8Strict(output.toByteArray())
    }

    fun requireSize(bytes: Long) {
        if (bytes > MAX_BYTES) {
            throw SettingsRestoreException(
                SettingsRestoreFailure.FILE_TOO_LARGE,
                "Backup file is larger than $MAX_BYTES bytes"
            )
        }
    }

    /**
     * Parses either the shared `sza-settings-backup` envelope or an explicit legacy `BackupPayload`
     * identified by its integer `version` field (never guessed by JSON structure alone).
     */
    fun parseDocument(json: String): SettingsBackupDocument {
        val clean = SharedSettingsBackupCodec.stripLeadingBom(json)
        requireSize(clean.toByteArray(Charsets.UTF_8).size.toLong())
        checkStructure(clean)
        val root = runCatching { JsonParser.parseString(clean).asJsonObject }
            .getOrElse { throw damaged("Backup file is not valid JSON", it) }

        return when {
            root.has(KEY_FORMAT) -> {
                SettingsBackupDocument.SharedEnvelope(SharedSettingsBackupCodec.parseEnvelope(root))
            }
            root.has(KEY_VERSION) -> parseLegacyNative(clean, root)
            else -> throw damaged("Unrecognized backup format")
        }
    }

    private fun parseLegacyNative(
        clean: String,
        root: JsonObject
    ): SettingsBackupDocument.LegacyNative {
        requireExactLegacyVersion(root.get(KEY_VERSION))
        val payload = runCatching { Gson().fromJson(clean, BackupPayload::class.java) }
            .getOrElse { throw damaged("Backup file does not match the backup format", it) }
            ?: throw damaged("Backup file is empty")
        requireApplicable(payload)
        return SettingsBackupDocument.LegacyNative(payload)
    }

    fun parse(json: String): BackupPayload =
        when (val doc = parseDocument(json)) {
            is SettingsBackupDocument.LegacyNative -> doc.payload
            is SettingsBackupDocument.SharedEnvelope ->
                throw damaged("Expected native BackupPayload format")
        }

    /**
     * Walks the document without building it. Gson keeps the last of two equal names in silence, and a
     * deeply nested document exhausts the stack of a recursive reader, so both are refused here.
     */
    fun checkStructure(json: String) {
        SharedSettingsBackupCodec.checkStrictJsonBounds(json, MAX_DEPTH)
    }

    /** The checks every restore path shares, whichever reader produced [payload]. */
    fun requireApplicable(payload: BackupPayload) {
        if (payload.version > BackupPayload.CURRENT_VERSION) {
            throw SettingsRestoreException(
                SettingsRestoreFailure.NEWER_VERSION,
                "Backup was created by a newer app version (${payload.appVersionName.orEmpty()}). " +
                    "Please update the app."
            )
        }
        val names = payload.rawSettings.orEmpty().map(::nameOf)
        if (null in names || names.distinct().size != names.size) {
            throw damaged("Backup file repeats a setting or holds an incomplete one")
        }
    }

    private fun requireExactLegacyVersion(elem: JsonElement?) {
        val prim = elem as? JsonPrimitive
        if (prim == null || !prim.isNumber) {
            throw damaged("Backup file does not match the backup format")
        }
        val exact = runCatching { BigDecimal(prim.asString).intValueExact() }.getOrNull()
        if (exact == null || exact < 1) {
            throw damaged("Backup file does not match the backup format")
        }
    }

    // Gson bypasses Kotlin's null safety, so an explicit null in the file reaches these fields.
    private fun nameOf(entry: BackupPreference?): String? {
        val type: String? = entry?.type
        val value: String? = entry?.value
        return entry?.key.takeIf { type != null && value != null }
    }

    private fun damaged(message: String, cause: Throwable? = null) =
        SettingsRestoreException(SettingsRestoreFailure.FILE_DAMAGED, message, cause)
}
