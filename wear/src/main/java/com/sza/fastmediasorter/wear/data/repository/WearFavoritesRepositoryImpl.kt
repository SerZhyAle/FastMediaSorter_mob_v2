package com.sza.fastmediasorter.wear.data.repository

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_STREAM
import com.sza.fastmediasorter.wear.domain.model.WearComplicationKind
import com.sza.fastmediasorter.wear.domain.model.WearFavoriteDeltaItem
import com.sza.fastmediasorter.wear.domain.model.WearFavoriteRecord
import com.sza.fastmediasorter.wear.domain.model.appendFavoriteDelta
import com.sza.fastmediasorter.wear.domain.model.favoriteIdentityKey
import com.sza.fastmediasorter.wear.domain.model.foldWearStreamIdentity
import com.sza.fastmediasorter.wear.domain.model.mergeFavorites
import com.sza.fastmediasorter.wear.domain.repository.WearFavoritesRepository
import com.sza.fastmediasorter.wear.domain.usecase.RequestWearComplicationRefreshUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

class WearFavoritesRepositoryImpl internal constructor(
    private val openPrefs: () -> SharedPreferences,
    private val gson: Gson,
    private val requestWearComplicationRefreshUseCase: RequestWearComplicationRefreshUseCase
) : WearFavoritesRepository {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        gson: Gson,
        requestWearComplicationRefreshUseCase: RequestWearComplicationRefreshUseCase
    ) : this({ openEncryptedPrefs(context) }, gson, requestWearComplicationRefreshUseCase)

    private val prefs: SharedPreferences by lazy { openPrefs() }

    private val keyFavorites = "wear_favorites"
    private val keyDelta = "wear_favorites_delta"

    /**
     * S1846: records live under their OWN key, beside the pre-record set rather than replacing it.
     *
     * Rewriting the old key in place would mean either dropping entries this build cannot enrich, or
     * migrating on read - and a read that writes turns listing the favourites into a way to lose them if
     * the process dies mid-write. Both keys are read; only this one is written.
     */
    private val keyRecords = "wear_favorites_records"

    override suspend fun addFavorite(sourceId: String, filePath: String) = storeWrite {
        val key = favoriteIdentityKey(sourceId, filePath)
        val favorites = readFavorites().toMutableSet()
        // S2039: presence is judged by the canonical key, so re-marking a stream already stored under
        // another spelling of its address does not append a second entry for the same station.
        if (favorites.none { legacyIdentityOf(it) == key } && favorites.add("$sourceId:$filePath")) {
            saveFavorites(favorites)
            appendDelta(WearFavoriteDeltaItem(sourceId, filePath, true, System.currentTimeMillis()))
            requestWearComplicationRefreshUseCase(WearComplicationKind.FAVOURITES_COUNT)
            markStreamChange(sourceId)
        }
    }

    override suspend fun addFavorite(record: WearFavoriteRecord) = storeWrite {
        val records = readRecords().toMutableList()
        if (records.none { it.identity == record.identity }) {
            records.add(record)
            saveRecords(records)
            appendDelta(
                WearFavoriteDeltaItem(record.sourceId, record.filePath, true, System.currentTimeMillis())
            )
            requestWearComplicationRefreshUseCase(WearComplicationKind.FAVOURITES_COUNT)
            markStreamChange(record.sourceId)
        }
    }

    override suspend fun getFavorites(): List<WearFavoriteRecord> = withContext(Dispatchers.IO) {
        // The merge itself is a pure function so it can be tested without an Android runtime; this store
        // only supplies the two shapes it reads. Neither read writes anything back.
        mergeFavorites(records = readRecords(), legacyKeys = readFavorites())
    }

    override suspend fun removeFavorite(sourceId: String, filePath: String) = storeWrite {
        val key = favoriteIdentityKey(sourceId, filePath)
        // Unmarking has to reach BOTH stores: a file marked before this ticket and unmarked after it would
        // otherwise come straight back on the next read.
        // S2039: and it has to clear EVERY entry matching the key, not the first. A station marked by an
        // older build under a raw address and again by this one under the normalized address leaves two
        // entries, and a single unmark that dropped one would let the star come back on the next read.
        val favorites = readFavorites()
        val keptFavorites = favorites.filterNot { legacyIdentityOf(it) == key }.toSet()
        val removedLegacy = keptFavorites.size != favorites.size
        if (removedLegacy) {
            saveFavorites(keptFavorites)
        }
        val records = readRecords()
        val kept = records.filterNot { it.identity == key }
        if (kept.size != records.size) {
            saveRecords(kept)
        }
        if (removedLegacy || kept.size != records.size) {
            appendDelta(WearFavoriteDeltaItem(sourceId, filePath, false, System.currentTimeMillis()))
            requestWearComplicationRefreshUseCase(WearComplicationKind.FAVOURITES_COUNT)
            markStreamChange(sourceId)
        }
    }

    override suspend fun isFavorite(sourceId: String, filePath: String): Boolean = withContext(Dispatchers.IO) {
        val key = favoriteIdentityKey(sourceId, filePath)
        readFavorites().any { legacyIdentityOf(it) == key } || readRecords().any { it.identity == key }
    }

    /**
     * S2039: the canonical key of a legacy entry, which is a raw `sourceId:filePath` string on disk.
     *
     * Parsing it back into a record is what applies the stream-address rule to it, so an entry written
     * before that rule existed is still recognised as the favourite it is.
     */
    private fun legacyIdentityOf(storedKey: String): String? =
        WearFavoriteRecord.fromLegacyKey(storedKey)?.identity

    override suspend fun getPendingDelta(): List<WearFavoriteDeltaItem> = withContext(Dispatchers.IO) {
        readDelta()
    }

    override suspend fun removeSentDelta(sent: List<WearFavoriteDeltaItem>) = storeWrite {
        val sentSet = sent.toSet()
        prefs.edit().putString(keyDelta, gson.toJson(readDelta().filterNot { it in sentSet })).apply()
    }

    override suspend fun applyPhoneStreamStars(added: List<WearFavoriteRecord>, removed: Set<String>) =
        storeWrite {
            val pending = readDelta()
                .filter { it.sourceId == SOURCE_ID_STREAM }
                .map { foldWearStreamIdentity(it.filePath) }
                .toSet()
            mergeStreamStars(added, removed, pending)
        }

    override suspend fun applySyncedStreamStars(added: List<WearFavoriteRecord>, removed: Set<String>) =
        storeWrite { mergeStreamStars(added, removed, held = emptySet()) }

    /** [held] are the identities that stay as they are here; call inside [storeWrite]. */
    private fun mergeStreamStars(added: List<WearFavoriteRecord>, removed: Set<String>, held: Set<String>) {
        val dropped = removed - held
        val favorites = readFavorites()
        val keptFavorites = favorites
            .filterNot { isStreamIn(WearFavoriteRecord.fromLegacyKey(it), dropped) }
            .toSet()
        val records = readRecords()
        val kept = records.filterNot { isStreamIn(it, dropped) }
        val present = mergeFavorites(records = kept, legacyKeys = keptFavorites)
            .filter { it.sourceId == SOURCE_ID_STREAM }
            .map { foldWearStreamIdentity(it.filePath) }
            .toMutableSet()
        val fresh = added.filter {
            val identity = foldWearStreamIdentity(it.filePath)
            identity !in held && present.add(identity)
        }
        if (fresh.isNotEmpty() || kept.size != records.size || keptFavorites.size != favorites.size) {
            saveFavorites(keptFavorites)
            saveRecords(kept + fresh)
            requestWearComplicationRefreshUseCase(WearComplicationKind.FAVOURITES_COUNT)
        }
    }

    private fun markStreamChange(sourceId: String) {
        if (sourceId == SOURCE_ID_STREAM) WearStreamMarksUserChanges.mark()
    }

    private fun isStreamIn(record: WearFavoriteRecord?, identities: Set<String>): Boolean =
        record != null && record.sourceId == SOURCE_ID_STREAM &&
            foldWearStreamIdentity(record.filePath) in identities

    /**
     * S3797: every write reads a whole key, edits it in memory and writes it back, and one edit
     * touches up to three keys. Two such edits interleaved would each write back a copy missing the
     * other's change, so all of them take one turn.
     */
    private suspend fun <T> storeWrite(block: () -> T): T = withContext(Dispatchers.IO) {
        writeTurn.withLock { block() }
    }

    private fun readFavorites(): Set<String> {
        return try {
            val json = prefs.getString(keyFavorites, null) ?: return emptySet()
            val type = TypeToken.getParameterized(Set::class.java, String::class.java).type
            gson.fromJson<Set<String>>(json, type) ?: emptySet()
        } catch (e: Exception) {
            Timber.e(e, "WearFavoritesRepositoryImpl: failed to read favorites")
            emptySet()
        }
    }

    private fun saveFavorites(favorites: Set<String>) {
        prefs.edit().putString(keyFavorites, gson.toJson(favorites)).apply()
    }

    private fun readRecords(): List<WearFavoriteRecord> {
        return try {
            val json = prefs.getString(keyRecords, null) ?: return emptyList()
            val type = TypeToken.getParameterized(List::class.java, WearFavoriteRecord::class.java).type
            gson.fromJson<List<WearFavoriteRecord>>(json, type) ?: emptyList()
        } catch (e: Exception) {
            Timber.e(e, "WearFavoritesRepositoryImpl: failed to read favorite records")
            emptyList()
        }
    }

    private fun saveRecords(records: List<WearFavoriteRecord>) {
        prefs.edit().putString(keyRecords, gson.toJson(records)).apply()
    }

    private fun readDelta(): List<WearFavoriteDeltaItem> {
        return try {
            val json = prefs.getString(keyDelta, null) ?: return emptyList()
            val type = TypeToken.getParameterized(List::class.java, WearFavoriteDeltaItem::class.java).type
            gson.fromJson<List<WearFavoriteDeltaItem>>(json, type) ?: emptyList()
        } catch (e: Exception) {
            Timber.e(e, "WearFavoritesRepositoryImpl: failed to read delta")
            emptyList()
        }
    }

    private fun appendDelta(item: WearFavoriteDeltaItem) {
        val queued = appendFavoriteDelta(readDelta(), item)
        prefs.edit().putString(keyDelta, gson.toJson(queued)).apply()
    }

    private companion object {
        /**
         * Process-wide rather than per instance: the class is bound unscoped, so two injected
         * instances share the one preferences file and must share the one lock with it.
         */
        val writeTurn = Mutex()

        fun openEncryptedPrefs(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                "wear_favorites_encrypted",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
    }
}
