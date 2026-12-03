package com.sza.fastmediasorter.domain.usecase

import com.google.gson.Gson
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.sza.fastmediasorter.domain.model.BackupPreference
import com.sza.fastmediasorter.domain.model.SettingsRestoreException
import com.sza.fastmediasorter.domain.model.SettingsRestoreFailure
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader

/**
 * Reads a settings backup as untrusted input: the whole document is bounded and checked before any
 * setting changes (contract SETTINGS-BACKUP rules 3-4).
 */
object BackupPayloadReader {

    const val MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_DEPTH = 32

    fun readText(input: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var read = input.read(buffer)
        while (read >= 0) {
            output.write(buffer, 0, read)
            requireSize(output.size().toLong())
            read = input.read(buffer)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    fun requireSize(bytes: Long) {
        if (bytes > MAX_BYTES) {
            throw SettingsRestoreException(
                SettingsRestoreFailure.FILE_TOO_LARGE,
                "Backup file is larger than $MAX_BYTES bytes"
            )
        }
    }

    fun parse(json: String): BackupPayload {
        checkStructure(json)
        val payload = runCatching { Gson().fromJson(json, BackupPayload::class.java) }
            .getOrElse { throw damaged("Backup file does not match the backup format", it) }
            ?: throw damaged("Backup file is empty")
        requireApplicable(payload)
        return payload
    }

    /**
     * Walks the document without building it. Gson keeps the last of two equal names in silence, and a
     * deeply nested document exhausts the stack of a recursive reader, so both are refused here.
     */
    fun checkStructure(json: String) {
        runCatching { JsonReader(StringReader(json)).use(::walk) }
            .onFailure { throw it as? SettingsRestoreException ?: damaged("Backup file is not valid JSON", it) }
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

    private fun walk(reader: JsonReader) {
        reader.isLenient = true
        val openNames = ArrayDeque<MutableSet<String>>()
        do {
            when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    openNames.addLast(hashSetOf())
                }
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    openNames.addLast(hashSetOf())
                }
                JsonToken.END_OBJECT -> {
                    reader.endObject()
                    openNames.removeLast()
                }
                JsonToken.END_ARRAY -> {
                    reader.endArray()
                    openNames.removeLast()
                }
                JsonToken.NAME ->
                    if (!openNames.last().add(reader.nextName())) throw damaged("Backup file repeats a key")
                else -> reader.skipValue()
            }
            if (openNames.size > MAX_DEPTH) throw damaged("Backup file is nested too deeply")
        } while (openNames.isNotEmpty())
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
