package com.sza.fastmediasorter.data.local.db

import android.database.Cursor
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.sza.fastmediasorter.utils.SshFingerprintNormalizer

private const val SCHEMA_VERSION_FROM = 68
private const val SCHEMA_VERSION_TO = 69
private const val SFTP_PREFIX = "sftp://"
private const val SFTP_TYPE = "SFTP"
private const val ALT_PATH_SEPARATOR = ";"

/**
 * FMSAND-6107: deduplicates existing exchange-bound resource rows while keeping the row the user
 * interacted with and configured, repoints dependent tables, and adds a unique index on
 * `(exchange_account, exchange_resource_id)`.
 */
val MIGRATION_68_69 = object : Migration(SCHEMA_VERSION_FROM, SCHEMA_VERSION_TO) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val rows = readExchangeRows(db)
        val survivors = mergeDuplicates(db, rows)
        val sftpByIdentity = survivors
            .mapNotNull { row -> row.sftpIdentity()?.let { it to row } }
            .groupBy(keySelector = { it.first }, valueTransform = { it.second })
        for (group in sftpByIdentity.values) {
            if (group.size > 1) {
                mergeGroup(db, group)
            }
        }
        db.execSQL(
            """
            CREATE UNIQUE INDEX IF NOT EXISTS `idx_resources_exchange_binding`
            ON `resources` (`exchange_account`, `exchange_resource_id`)
            """.trimIndent()
        )
    }
}

private data class ExchangeRowSnapshot(
    val id: Long,
    val exchangeAccount: String,
    val exchangeResourceId: String,
    val type: String?,
    val path: String?,
    val hostKeyFingerprint: String?,
    val altAccessPaths: String?,
    val exchangeDeviceName: String?,
    val lastBrowseDate: Long?,
    val lastViewedFile: String?,
    val isDestination: Boolean,
    val isReadOnly: Boolean,
    val accessPin: String?,
    val comment: String?,
    val showCommandPanelPresent: Boolean,
    val lastSyncDate: Long?,
    val fileCount: Int,
    val lastAccessedDate: Long,
    val displayOrder: Int,
) {
    val customizationCount: Int
        get() = listOf(
            isReadOnly,
            !accessPin.isNullOrBlank(),
            !comment.isNullOrBlank(),
            showCommandPanelPresent,
        ).count { it }

    fun sftpIdentity(): Pair<String, String>? {
        val canonicalFp = SshFingerprintNormalizer.canonical(hostKeyFingerprint)
        val rawPath = path?.takeIf { it.startsWith(SFTP_PREFIX, ignoreCase = true) }
        return if (type != SFTP_TYPE || canonicalFp == null || rawPath == null) {
            null
        } else {
            val afterScheme = rawPath.substring(SFTP_PREFIX.length)
            val slashIndex = afterScheme.indexOf('/')
            val rawRoot = if (slashIndex >= 0) afterScheme.substring(slashIndex) else ""
            canonicalFp to ("/" + rawRoot.trim().trim('/'))
        }
    }
}

private val WINNER_COMPARATOR = compareByDescending<ExchangeRowSnapshot> { it.lastBrowseDate != null }
    .thenByDescending { it.lastBrowseDate ?: Long.MIN_VALUE }
    .thenByDescending { !it.lastViewedFile.isNullOrBlank() }
    .thenByDescending { it.isDestination }
    .thenByDescending { it.customizationCount }
    .thenByDescending { it.lastSyncDate != null }
    .thenByDescending { it.fileCount }
    .thenByDescending { it.lastAccessedDate }
    .thenBy { it.displayOrder }
    .thenBy { it.id }

private fun readExchangeRows(db: SupportSQLiteDatabase): List<ExchangeRowSnapshot> {
    val rows = mutableListOf<ExchangeRowSnapshot>()
    db.query(
        "SELECT * FROM `resources` WHERE `exchange_account` IS NOT NULL AND `exchange_resource_id` IS NOT NULL"
    ).use { cursor ->
        while (cursor.moveToNext()) {
            cursor.toExchangeRowSnapshot()?.let(rows::add)
        }
    }
    return rows
}

private fun Cursor.toExchangeRowSnapshot(): ExchangeRowSnapshot? {
    val account = optString("exchange_account")
    val resourceId = optString("exchange_resource_id")
    return if (account == null || resourceId == null) {
        null
    } else {
        ExchangeRowSnapshot(
            id = getLong(getColumnIndexOrThrow("id")),
            exchangeAccount = account,
            exchangeResourceId = resourceId,
            type = optString("type"),
            path = optString("path"),
            hostKeyFingerprint = optString("host_key_fingerprint"),
            altAccessPaths = optString("alt_access_paths"),
            exchangeDeviceName = optString("exchange_device_name"),
            lastBrowseDate = optLong("lastBrowseDate"),
            lastViewedFile = optString("lastViewedFile"),
            isDestination = (optInt("isDestination") ?: 0) != 0,
            isReadOnly = (optInt("isReadOnly") ?: 0) != 0,
            accessPin = optString("accessPin"),
            comment = optString("comment"),
            showCommandPanelPresent = optInt("showCommandPanel") != null,
            lastSyncDate = optLong("lastSyncDate"),
            fileCount = optInt("fileCount") ?: 0,
            lastAccessedDate = optLong("lastAccessedDate") ?: 0L,
            displayOrder = optInt("displayOrder") ?: 0,
        )
    }
}

private fun mergeDuplicates(
    db: SupportSQLiteDatabase,
    rows: List<ExchangeRowSnapshot>,
): List<ExchangeRowSnapshot> {
    val byBinding = rows.groupBy { it.exchangeAccount to it.exchangeResourceId }
    val survivors = mutableListOf<ExchangeRowSnapshot>()
    for (group in byBinding.values) {
        survivors += if (group.size > 1) mergeGroup(db, group) else group.single()
    }
    return survivors
}

private fun mergeGroup(db: SupportSQLiteDatabase, group: List<ExchangeRowSnapshot>): ExchangeRowSnapshot {
    val ordered = group.sortedWith(WINNER_COMPARATOR)
    val winner = ordered.first()
    val losers = ordered.drop(1)

    val mergedAltPaths = mergeAltAccessPaths(winner, losers)
    val mergedDeviceName = winner.exchangeDeviceName?.takeIf { it.isNotBlank() }
        ?: losers.firstNotNullOfOrNull { it.exchangeDeviceName?.takeIf(String::isNotBlank) }
    val mergedFingerprint = winner.hostKeyFingerprint?.takeIf { it.isNotBlank() }
        ?: losers.firstNotNullOfOrNull { it.hostKeyFingerprint?.takeIf(String::isNotBlank) }

    updateWinnerMetadata(db, winner, mergedAltPaths, mergedDeviceName, mergedFingerprint)
    for (loser in losers) {
        repointDependents(db, loser.id, winner.id)
        db.execSQL("DELETE FROM `resources` WHERE `id` = ?", arrayOf<Any>(loser.id))
    }

    return winner.copy(
        altAccessPaths = mergedAltPaths,
        exchangeDeviceName = mergedDeviceName,
        hostKeyFingerprint = mergedFingerprint,
    )
}

private fun mergeAltAccessPaths(winner: ExchangeRowSnapshot, losers: List<ExchangeRowSnapshot>): String? {
    val seen = linkedSetOf<String>()
    for (source in listOf(winner) + losers) {
        source.altAccessPaths
            ?.split(ALT_PATH_SEPARATOR)
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.forEach(seen::add)
    }
    return if (seen.isEmpty()) null else seen.joinToString(ALT_PATH_SEPARATOR)
}

private fun updateWinnerMetadata(
    db: SupportSQLiteDatabase,
    winner: ExchangeRowSnapshot,
    mergedAltPaths: String?,
    mergedDeviceName: String?,
    mergedFingerprint: String?,
) {
    if (mergedAltPaths != winner.altAccessPaths && hasColumn(db, "resources", "alt_access_paths")) {
        db.execSQL(
            "UPDATE `resources` SET `alt_access_paths` = ? WHERE `id` = ?",
            arrayOf<Any?>(mergedAltPaths, winner.id),
        )
    }
    if (mergedDeviceName != winner.exchangeDeviceName && hasColumn(db, "resources", "exchange_device_name")) {
        db.execSQL(
            "UPDATE `resources` SET `exchange_device_name` = ? WHERE `id` = ?",
            arrayOf<Any?>(mergedDeviceName, winner.id),
        )
    }
    if (mergedFingerprint != winner.hostKeyFingerprint && hasColumn(db, "resources", "host_key_fingerprint")) {
        db.execSQL(
            "UPDATE `resources` SET `host_key_fingerprint` = ? WHERE `id` = ?",
            arrayOf<Any?>(mergedFingerprint, winner.id),
        )
    }
}

private fun repointDependents(db: SupportSQLiteDatabase, fromId: Long, toId: Long) {
    if (hasTable(db, "favorites")) {
        db.execSQL(
            "UPDATE `favorites` SET `resourceId` = ? WHERE `resourceId` = ?",
            arrayOf<Any>(toId, fromId),
        )
    }
    if (hasTable(db, "scheduled_operations")) {
        db.execSQL(
            "UPDATE `scheduled_operations` SET `source_resource_id` = ? WHERE `source_resource_id` = ?",
            arrayOf<Any>(toId, fromId),
        )
        db.execSQL(
            "UPDATE `scheduled_operations` SET `target_resource_id` = ? WHERE `target_resource_id` = ?",
            arrayOf<Any>(toId, fromId),
        )
    }
    if (hasTable(db, "auto_sort_rules")) {
        db.execSQL(
            "UPDATE `auto_sort_rules` SET `source_resource_id` = ? WHERE `source_resource_id` = ?",
            arrayOf<Any>(toId, fromId),
        )
        db.execSQL(
            "UPDATE `auto_sort_rules` SET `target_resource_id` = ? WHERE `target_resource_id` = ?",
            arrayOf<Any>(toId, fromId),
        )
    }
    if (hasTable(db, "cached_file_lists")) {
        db.execSQL(
            "UPDATE OR IGNORE `cached_file_lists` SET `resourceId` = ? WHERE `resourceId` = ?",
            arrayOf<Any>(toId, fromId),
        )
    }
    if (hasTable(db, "file_metadata_cache")) {
        db.execSQL(
            "UPDATE OR IGNORE `file_metadata_cache` SET `resourceId` = ? WHERE `resourceId` = ?",
            arrayOf<Any>(toId, fromId),
        )
    }
    if (hasTable(db, "duplicate_hash_cache")) {
        db.execSQL(
            "UPDATE OR IGNORE `duplicate_hash_cache` SET `resourceId` = ? WHERE `resourceId` = ?",
            arrayOf<Any>(toId, fromId),
        )
        db.execSQL(
            "DELETE FROM `duplicate_hash_cache` WHERE `resourceId` = ?",
            arrayOf<Any>(fromId),
        )
    }
}

private fun hasTable(db: SupportSQLiteDatabase, tableName: String): Boolean {
    db.query(
        "SELECT 1 FROM `sqlite_master` WHERE `type` = 'table' AND `name` = ?",
        arrayOf<Any>(tableName),
    ).use { cursor ->
        return cursor.moveToFirst()
    }
}

private fun hasColumn(db: SupportSQLiteDatabase, tableName: String, columnName: String): Boolean {
    db.query("PRAGMA table_info(`$tableName`)").use { cursor ->
        val nameIndex = cursor.getColumnIndex("name")
        while (cursor.moveToNext()) {
            if (nameIndex >= 0 && cursor.getString(nameIndex) == columnName) {
                return true
            }
        }
    }
    return false
}

private fun Cursor.optString(column: String): String? {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getString(index) else null
}

private fun Cursor.optLong(column: String): Long? {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getLong(index) else null
}

private fun Cursor.optInt(column: String): Int? {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getInt(index) else null
}
