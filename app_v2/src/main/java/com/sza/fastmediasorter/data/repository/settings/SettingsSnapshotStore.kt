package com.sza.fastmediasorter.data.repository.settings

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.sza.fastmediasorter.domain.model.BackupPreference
import com.sza.fastmediasorter.domain.model.SettingsRestoreException
import com.sza.fastmediasorter.domain.model.SettingsRestoreFailure
import java.io.File
import java.io.IOException
import java.lang.reflect.Type

/**
 * The settings as they were before the last restore or reset. One file, replaced by the next one, kept in
 * app-private storage that neither cloud backup nor device transfer copies.
 */
class SettingsSnapshotStore(private val directory: () -> File) {

    private val gson = Gson()

    fun exists(): Boolean = file().exists()

    /** Null when there is no snapshot or it cannot be read. */
    fun read(): List<BackupPreference>? = runCatching { decode(file()) }.getOrNull()

    /** Replaces the snapshot only after the new one reads back equal to [preferences]. */
    fun write(preferences: List<BackupPreference>) {
        val pending = File(directory(), "$FILE_NAME.new")
        try {
            pending.writeText(gson.toJson(preferences))
            if (decode(pending) != preferences || !replaceWith(pending)) {
                throw IOException("Snapshot did not read back or could not be moved into place")
            }
        } catch (e: IOException) {
            pending.delete()
            throw SettingsRestoreException(
                SettingsRestoreFailure.SNAPSHOT_FAILED,
                "Current settings could not be saved before the change",
                e
            )
        }
    }

    private fun file() = File(directory(), FILE_NAME)

    // Android renames over an existing file; the second attempt is for a host that refuses to.
    private fun replaceWith(pending: File): Boolean =
        pending.renameTo(file()) || (file().delete() && pending.renameTo(file()))

    private fun decode(source: File): List<BackupPreference> = gson.fromJson(source.readText(), PREFERENCES_TYPE)

    private companion object {
        const val FILE_NAME = "settings_before_restore.json"

        // Two class literals rather than an array class: the persistence gate (S1639) reads the model off a plain
        // class literal, and the snapshot outlives the build that wrote it, so its model must stay judged.
        val PREFERENCES_TYPE: Type = TypeToken.getParameterized(List::class.java, BackupPreference::class.java).type
    }
}
