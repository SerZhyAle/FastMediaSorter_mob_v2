package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import com.sza.fastmediasorter.domain.ocr.OcrLanguageCatalog
import com.sza.fastmediasorter.domain.ocr.OcrModelArtifact
import com.sza.fastmediasorter.domain.ocr.OcrModelTier
import com.sza.fastmediasorter.domain.ocr.OcrPackDownloadResult
import com.sza.fastmediasorter.domain.ocr.OcrPackFailure
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns every Tesseract language model on disk, both tiers (`OCR-OVERLAY` 1.5 F112 rules 3 and 6): explicit
 * download from the catalogue's pinned URL, SHA-256 verification before the file becomes visible, and removal.
 * The engine only opens files this class published; it never downloads.
 *
 * Hilt-injectable (S0386 audit); flavor source sets that need it before a Hilt graph exists may
 * still construct it directly with an application context.
 */
@Singleton
class TesseractModelManager @Inject constructor(@param:ApplicationContext private val context: Context) {

    companion object {
        private const val TESS_DATA_DIR = "tessdata"
        private const val BEST_DIR_NAME = "tesseract_best"
        private const val FAST_DIR_NAME = "tesseract"
        private const val PREFS_NAME = "tesseract_models_prefs"
        private const val CONNECT_READ_TIMEOUT_MS = 15_000
        private const val BUFFER_SIZE = 8192
        private const val PERCENT = 100
    }

    private val validatedModels = ConcurrentHashMap<String, String>()

    // One install per language and tier: a second request waits and then finds the published file.
    private val installLocks = ConcurrentHashMap<String, Mutex>()

    // Active HTTP connections keyed by "$language/$tier" so user cancellation unblocks a waiting read immediately.
    private val activeConnections = ConcurrentHashMap<String, HttpURLConnection>()

    /** Parent directory handed to `TessBaseAPI.init` for [tier]. */
    fun getDataDir(tier: OcrModelTier = OcrModelTier.BEST): File =
        File(context.filesDir, if (tier == OcrModelTier.BEST) BEST_DIR_NAME else FAST_DIR_NAME)

    fun getTessdataDir(tier: OcrModelTier = OcrModelTier.BEST): File = File(getDataDir(tier), TESS_DATA_DIR)

    private fun modelFile(language: String, tier: OcrModelTier) = File(getTessdataDir(tier), "$language.traineddata")

    /**
     * True when the [tier] model of [language] is published and matches its pinned size and digest.
     * Retains validated status in memory and preferences to avoid re-hashing on each check, and never hashes
     * on the main thread.
     */
    fun isModelInstalled(language: String, tier: OcrModelTier = OcrModelTier.BEST): Boolean {
        val expectedSize = OcrLanguageCatalog.artifact(language, tier)?.sizeBytes
        val modelFile = modelFile(language, tier)
        val fileSize = if (modelFile.isFile) modelFile.length() else -1L
        if (expectedSize == null || fileSize != expectedSize) {
            clearValidationStamp(language, tier)
            return false
        }

        val currentStamp = "${fileSize}_${modelFile.lastModified()}"
        return when {
            isValidated(language, tier, currentStamp) -> true
            isMainThread() -> {
                Timber.d("TesseractModelManager: Model $language/$tier unvalidated on main thread, skipping sync hash")
                false
            }
            else -> validateAndStamp(modelFile, language, tier, currentStamp)
        }
    }

    /** True when any tier of [language] is published and verified. */
    fun isAnyTierInstalled(language: String): Boolean =
        OcrModelTier.entries.any { isModelInstalled(language, it) }

    private fun validateAndStamp(modelFile: File, language: String, tier: OcrModelTier, stamp: String): Boolean {
        val isValid = hasExpectedSha256(modelFile, language, tier)
        if (isValid) {
            recordValidationStamp(language, tier, stamp)
        } else {
            Timber.w("TesseractModelManager: Model %s/%s failed integrity validation", language, tier)
            clearValidationStamp(language, tier)
        }
        return isValid
    }

    /** Verify the published model on the IO dispatcher and retain the validated status if valid. */
    suspend fun verifyModelIntegrity(language: String, tier: OcrModelTier = OcrModelTier.BEST): Boolean =
        withContext(Dispatchers.IO) { isModelInstalled(language, tier) }

    /**
     * Delete the [tier] model of [language] with its staging file and validation stamp. The language preference
     * and the user's recognized text are not touched.
     * @return true if the model file does not exist after the call.
     */
    fun deleteModel(language: String, tier: OcrModelTier = OcrModelTier.BEST): Boolean {
        clearValidationStamp(language, tier)
        File(getTessdataDir(tier), "$language.traineddata.tmp").delete()
        val modelFile = modelFile(language, tier)
        if (!modelFile.exists()) return true
        val deleted = modelFile.delete()
        Timber.i("TesseractModelManager: Deleted model $language/$tier: $deleted")
        return deleted
    }

    /**
     * Abort an in-flight download of [language]/[tier] by disconnecting its active HTTP connection on IO
     * so a blocked socket read wakes immediately. Removes any leftover staging file when idle.
     */
    suspend fun cancelDownload(language: String, tier: OcrModelTier) = withContext(Dispatchers.IO) {
        val key = "$language/$tier"
        val active = activeConnections.remove(key)
        if (active != null) {
            Timber.i("TesseractModelManager: Cancelling active download $key")
            runCatching { active.disconnect() }
        } else if (installLocks[key]?.isLocked != true) {
            File(getTessdataDir(tier), "$language.traineddata.tmp").delete()
        }
    }

    /**
     * Download the [tier] model of [language] from its pinned catalogue URL into a staging file, verify size and
     * SHA-256, then publish it by rename. Partial bytes are never visible to the engine.
     *
     * @param onProgress invoked on IO block writes: (percent, bytesDownloaded, totalBytes).
     */
    suspend fun downloadModel(
        language: String,
        tier: OcrModelTier = OcrModelTier.BEST,
        onProgress: (percent: Int, bytes: Long, total: Long) -> Unit,
    ): OcrPackDownloadResult = withContext(Dispatchers.IO) {
        val artifact = OcrLanguageCatalog.artifact(language, tier)
            ?: return@withContext OcrPackDownloadResult.Failed(OcrPackFailure.UNSUPPORTED_LANGUAGE)
        installLocks.getOrPut("$language/$tier") { Mutex() }.withLock {
            if (isModelInstalled(language, tier)) {
                OcrPackDownloadResult.Installed
            } else {
                stageVerifyAndPublish(language, tier, artifact, onProgress)
            }
        }
    }

    private suspend fun stageVerifyAndPublish(
        language: String,
        tier: OcrModelTier,
        artifact: OcrModelArtifact,
        onProgress: (percent: Int, bytes: Long, total: Long) -> Unit,
    ): OcrPackDownloadResult = withContext(Dispatchers.IO) {
        val tessDir = getTessdataDir(tier)
        tessDir.mkdirs()
        val tmpFile = File(tessDir, "$language.traineddata.tmp")
        val finalFile = modelFile(language, tier)
        tmpFile.delete()

        val key = "$language/$tier"
        var connection: HttpURLConnection? = null
        var published = false
        try {
            Timber.d("TesseractModelManager: Downloading $language/$tier model")
            connection = URL(artifact.url).openConnection() as HttpURLConnection
            connection.connectTimeout = CONNECT_READ_TIMEOUT_MS
            connection.readTimeout = CONNECT_READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            activeConnections[key] = connection
            connection.connect()
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                Timber.w("TesseractModelManager: HTTP %d for %s/%s", connection.responseCode, language, tier)
                return@withContext OcrPackDownloadResult.Failed(OcrPackFailure.SOURCE_UNREACHABLE)
            }
            copyWithProgress(connection, tmpFile, artifact.sizeBytes, onProgress)

            if (tmpFile.length() != artifact.sizeBytes || !hasExpectedSha256(tmpFile, language, tier)) {
                Timber.w("TesseractModelManager: Downloaded %s/%s failed size or digest check", language, tier)
                return@withContext OcrPackDownloadResult.Failed(OcrPackFailure.CORRUPT)
            }
            finalFile.delete()
            if (!tmpFile.renameTo(finalFile)) {
                Timber.w("TesseractModelManager: Could not publish %s/%s", language, tier)
                return@withContext OcrPackDownloadResult.Failed(OcrPackFailure.NO_SPACE)
            }
            published = true
            recordValidationStamp(language, tier, "${finalFile.length()}_${finalFile.lastModified()}")
            Timber.i("TesseractModelManager: Installed $language/$tier model")
            OcrPackDownloadResult.Installed
        } catch (e: IOException) {
            // Re-throw CancellationException when disconnect() aborted a blocked read during user cancel.
            currentCoroutineContext().ensureActive()
            Timber.w(e, "TesseractModelManager: Download of %s/%s failed", language, tier)
            OcrPackDownloadResult.Failed(OcrPackFailure.classify(e))
        } catch (e: SecurityException) {
            Timber.w(e, "TesseractModelManager: Write denied for %s/%s", language, tier)
            OcrPackDownloadResult.Failed(OcrPackFailure.NO_SPACE)
        } finally {
            // Runs on cancellation too, so an aborted transfer never leaves bytes beside the published model.
            if (connection != null) activeConnections.remove(key, connection)
            if (!published) tmpFile.delete()
            connection?.disconnect()
        }
    }

    private suspend fun copyWithProgress(
        connection: HttpURLConnection,
        target: File,
        expectedBytes: Long,
        onProgress: (percent: Int, bytes: Long, total: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val total = connection.contentLengthLong.takeIf { it > 0 } ?: expectedBytes
        connection.inputStream.use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                var written = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    ensureActive()
                    output.write(buffer, 0, read)
                    written += read
                    onProgress(((written * PERCENT) / total).toInt().coerceAtMost(PERCENT), written, total)
                }
            }
        }
    }

    // BEST keeps the pre-tier key so models validated by earlier builds are not re-hashed.
    private fun validationKey(language: String, tier: OcrModelTier) =
        if (tier == OcrModelTier.BEST) "validated_model_$language" else "validated_model_fast_$language"

    private fun isValidated(language: String, tier: OcrModelTier, expectedStamp: String): Boolean {
        val key = validationKey(language, tier)
        if (validatedModels[key] == expectedStamp) return true
        val matches = getPrefs()?.getString(key, null) == expectedStamp
        if (matches) validatedModels[key] = expectedStamp
        return matches
    }

    private fun recordValidationStamp(language: String, tier: OcrModelTier, stamp: String) {
        val key = validationKey(language, tier)
        validatedModels[key] = stamp
        getPrefs()?.edit()?.putString(key, stamp)?.apply()
    }

    private fun clearValidationStamp(language: String, tier: OcrModelTier) {
        val key = validationKey(language, tier)
        validatedModels.remove(key)
        getPrefs()?.edit()?.remove(key)?.apply()
    }

    private fun getPrefs(): android.content.SharedPreferences? = runCatching {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrNull()

    private fun isMainThread(): Boolean {
        val looper = runCatching { android.os.Looper.getMainLooper() }.getOrNull() ?: return false
        return runCatching { android.os.Looper.myLooper() == looper }.getOrDefault(false)
    }

    private fun hasExpectedSha256(file: File, language: String, tier: OcrModelTier): Boolean {
        val expected = OcrLanguageCatalog.artifact(language, tier)?.sha256 ?: return false
        val matches = file.sha256().equals(expected, ignoreCase = true)
        if (!matches) Timber.w("TesseractModelManager: SHA-256 mismatch for $language/$tier model")
        return matches
    }

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString(separator = "") { byte ->
            "%02x".format(Locale.US, byte.toInt() and 0xff)
        }
    }
}
