package com.sza.fastmediasorter.core.cache

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Unified file cache for all network files.
 * Eliminates duplicate downloads by providing a single cache for:
 * - Image/GIF/Video playback (Glide/ExoPlayer)
 * - PDF/TEXT/EPUB viewing (NetworkFileManager)
 * - Metadata extraction (MediaMetadataHelper)
 * - Thumbnail generation (NetworkPdfThumbnailLoader)
 * 
 * Cache key format: {sha256(path)}_{fileSize}
 * - Ensures same file from different contexts reuses cache
 * - Size validation prevents stale cache hits
 * 
 * Cache location: {cacheDir}/unified_network_cache/
 *
 * Lifetime: no screen lifecycle clears this cache. Opening or closing Browse and finishing the main
 * window used to wipe it, so every folder re-entry downloaded the same files again and the age and
 * size rules below never got to act. Entries live by [MAX_CACHE_AGE_MS], the size check and the
 * LRU budget; [clearAll] is reserved for the explicit Settings "Clear cache" action.
 */
@Singleton
class UnifiedFileCache @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    // S1153: lazy so neither context.cacheDir access nor the mkdirs() disk touch runs in the
    // constructor. The singleton is built during Activity field injection on the main thread at
    // startup; keeping the ctor pure removes that StrictMode disk-read/write. Every write path
    // (putFile/getCacheFile) already ensures the dir exists before use, so lazy creation on first
    // real (background) cache access is behaviour-preserving.
    private val cacheDir: File by lazy {
        File(context.cacheDir, "unified_network_cache").also {
            if (!it.exists()) it.mkdirs()
        }
    }

    companion object {
        private const val MAX_CACHE_AGE_MS = 24 * 60 * 60 * 1000L // 24 hours
        private const val DEFAULT_MAX_CACHE_SIZE_BYTES = 500L * 1024 * 1024 // 500 MB (ML-006)

        /** S1294: bytes handed out through [getCacheFile] before the budget is re-checked. */
        private const val EVICTION_CHECK_BYTES = 64L * 1024 * 1024

        /** S1294: upper bound between budget checks when downloads are small but constant. */
        private const val EVICTION_CHECK_INTERVAL_MS = 5 * 60 * 1000L

        /** A file this fresh may still be downloading or feeding the active player - never evict. */
        private const val EVICTION_MIN_AGE_MS = 2 * 60 * 1000L

        private const val PARTIAL_PREFIX = "partial_"
        private const val STAGING_PREFIX = "tmp_"
        private const val STAGING_SUFFIX = ".part"
    }

    // S1294: the ML-006 budget used to be enforced only in putFile(), which no real download path
    // calls - every writer takes a getCacheFile() handle and streams into it, so an overnight
    // network-audio session grew the directory to many GB. Checking there instead, throttled:
    // a full stat sweep per metadata read (thousands while browsing) would be its own regression.
    private val bytesSinceEvictionCheck = AtomicLong(0L)
    private val stagingSequence = AtomicLong(0L)

    @Volatile
    private var lastEvictionCheckMs = 0L

    /**
     * Get cached file if exists and valid.
     * 
     * @param path Original network path (smb://, sftp://, ftp://)
     * @param size Expected file size in bytes
     * @return Cached file or null if not found/invalid
     */
    fun getCachedFile(path: String, size: Long): File? {
        val cacheKey = generateCacheKey(path, size)
        val cachedFile = File(cacheDir, cacheKey)
        
        // Validate: file exists, size matches, not too old
        if (cachedFile.exists()) {
            if (cachedFile.length() != size) {
                Timber.w("UnifiedFileCache: Size mismatch for $path - expected $size, got ${cachedFile.length()}. Deleting stale cache.")
                cachedFile.delete()
                return null
            }
            
            val age = System.currentTimeMillis() - cachedFile.lastModified()
            if (age > MAX_CACHE_AGE_MS) {
                Timber.d("UnifiedFileCache: Cache expired for $path (age: ${age / 1000 / 60} minutes)")
                cachedFile.delete()
                return null
            }
            
            Timber.d("UnifiedFileCache: Cache HIT - $path (${size / 1024} KB, age: ${age / 1000} sec)")
            return cachedFile
        }
        
        Timber.d("UnifiedFileCache: Cache MISS - $path")
        return null
    }
    
    /**
     * Store file in cache.
     * 
     * @param path Original network path
     * @param size File size in bytes
     * @param sourceFile File to cache (will be copied)
     * @return Cached file reference
     */
    fun putFile(path: String, size: Long, sourceFile: File): File {
        val cacheKey = generateCacheKey(path, size)
        val cachedFile = File(cacheDir, cacheKey)
        
        try {
            if (sourceFile.absolutePath == cachedFile.absolutePath) {
                // Source is already in cache location
                Timber.d("UnifiedFileCache: File already in cache - $path")
                return cachedFile
            }
            
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            
            sourceFile.copyTo(cachedFile, overwrite = true)
            
            // Check if cache exceeds size limit and evict oldest files if needed (ML-006)
            evictIfNeeded()
            
            Timber.d("UnifiedFileCache: Stored file - $path (${size / 1024} KB)")
            return cachedFile
        } catch (e: IOException) {
            Timber.e(e, "UnifiedFileCache: Failed to cache file - $path")
            throw e
        }
    }
    
    /**
     * Get or create file in cache directory directly.
     * Used when downloading directly to cache location.
     * 
     * @param path Original network path
     * @param size File size in bytes
     * @return File reference in cache (may not exist yet)
     */
    fun getCacheFile(path: String, size: Long): File {
        // Ensure cache directory exists before returning file reference
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }

        maybeEvict(size)

        val cacheKey = generateCacheKey(path, size)
        return File(cacheDir, cacheKey)
    }

    /**
     * Allocate a unique staging file inside [cacheDir] for an in-flight download.
     * Staging names never match [getCachedFile], so concurrent lookups cannot delete a running write.
     */
    fun createStagingFile(path: String, size: Long): File {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }

        maybeEvict(size)

        val cacheKey = generateCacheKey(path, size)
        val seq = stagingSequence.incrementAndGet()
        return File(cacheDir, "$STAGING_PREFIX${cacheKey}_$seq$STAGING_SUFFIX")
    }

    /**
     * Promote a completed staging file to the final cache key.
     * Uses atomic same-directory rename when supported, with fallback for platforms where renameTo
     * does not overwrite an existing target.
     */
    fun commitStagingFile(path: String, size: Long, stagingFile: File): File {
        if (!stagingFile.exists()) {
            throw IOException("UnifiedFileCache: Staging file missing for $path (${stagingFile.name})")
        }
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }

        val finalFile = File(cacheDir, generateCacheKey(path, size))
        if (stagingFile.absolutePath != finalFile.absolutePath && !stagingFile.renameTo(finalFile)) {
            promoteStagingFallback(stagingFile, finalFile, size)
        }
        return finalFile
    }

    private fun promoteStagingFallback(stagingFile: File, finalFile: File, size: Long) {
        // Another concurrent writer may already have committed a valid final file, or the platform
        // (e.g. Windows JVM tests) refuses renameTo onto an existing target.
        if (finalFile.exists() && (size <= 0L || finalFile.length() == size)) {
            stagingFile.delete()
            return
        }
        if (finalFile.exists()) {
            finalFile.delete()
            if (stagingFile.renameTo(finalFile)) {
                return
            }
        }
        stagingFile.copyTo(finalFile, overwrite = true)
        stagingFile.delete()
    }

    /**
     * Destination for a bounded prefix read (metadata, thumbnail). It never shares the full-file key:
     * a 64 KB prefix written there truncates a player download streaming into the same file.
     */
    fun getPartialCacheFile(path: String, size: Long, limitBytes: Long): File {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }

        maybeEvict(limitBytes)

        return File(cacheDir, "$PARTIAL_PREFIX${generateCacheKey(path, size)}_$limitBytes")
    }

    /** True only for a file produced by [getPartialCacheFile]; its reader owns it and may delete it. */
    fun isPartialFile(file: File): Boolean =
        file.name.startsWith(PARTIAL_PREFIX) && file.parentFile?.absolutePath == cacheDir.absolutePath

    /**
     * S1294: run the LRU budget check on the direct-download path, throttled by accumulated bytes
     * and elapsed time so a browse-driven burst of small reads does not stat the whole directory
     * every call. A duplicate concurrent sweep is harmless, so plain atomics are enough.
     */
    private fun maybeEvict(incomingBytes: Long) {
        val pending = bytesSinceEvictionCheck.addAndGet(incomingBytes.coerceAtLeast(0L))
        val now = System.currentTimeMillis()
        if (pending < EVICTION_CHECK_BYTES && now - lastEvictionCheckMs < EVICTION_CHECK_INTERVAL_MS) {
            return
        }
        bytesSinceEvictionCheck.set(0L)
        lastEvictionCheckMs = now
        evictIfNeeded()
    }
    
    /**
     * Check if file exists in cache and is valid.
     */
    fun isCached(path: String, size: Long): Boolean {
        return getCachedFile(path, size) != null
    }
    
    /**
     * Clear all cached files.
     */
    fun clearAll() {
        try {
            val deletedCount = cacheDir.listFiles()?.count { it.delete() } ?: 0
            Timber.i("UnifiedFileCache: Cleared cache - deleted $deletedCount files")
        } catch (e: Exception) {
            Timber.e(e, "UnifiedFileCache: Failed to clear cache")
        }
    }
    
    /**
     * Evict oldest files (LRU by lastModified timestamp) if cache exceeds maximum size limit.
     * Called after every putFile() and, throttled by [maybeEvict], from getCacheFile() (ML-006, S1294).
     */
    private fun evictIfNeeded() {
        val allFiles = cacheDir.listFiles() ?: return
        var totalSize = allFiles.sumOf { it.length() }
        
        if (totalSize <= DEFAULT_MAX_CACHE_SIZE_BYTES) {
            return  // Within limit, no eviction needed
        }
        
        // Sort by lastModified (oldest first) for LRU eviction. S1294: eviction now also runs while
        // downloads are in flight, so anything just written is off limits - deleting the file the
        // player or an active download is streaming into would surface as a playback failure.
        val now = System.currentTimeMillis()
        val sortedByAge = allFiles
            .filter { now - it.lastModified() >= EVICTION_MIN_AGE_MS }
            .sortedBy { it.lastModified() }

        val limitMb = DEFAULT_MAX_CACHE_SIZE_BYTES / 1024 / 1024
        Timber.d("UnifiedFileCache: ${totalSize / 1024 / 1024}MB over ${limitMb}MB limit - LRU eviction")

        for (file in sortedByAge) {
            if (totalSize <= DEFAULT_MAX_CACHE_SIZE_BYTES) {
                break  // Cache is now within limit
            }
            
            try {
                val fileSize = file.length()
                file.delete()
                totalSize -= fileSize
                Timber.d("UnifiedFileCache: Evicted ${file.name} (${fileSize / 1024}KB, LRU)")
            } catch (e: Exception) {
                Timber.w(e, "UnifiedFileCache: Failed to delete file ${file.name} during eviction")
            }
        }
        
        if (totalSize > DEFAULT_MAX_CACHE_SIZE_BYTES) {
            Timber.w("UnifiedFileCache: over budget after eviction - remaining files too fresh to drop")
        }
        Timber.d("UnifiedFileCache: LRU eviction complete, new total size: ${totalSize / 1024 / 1024}MB")
    }
    
    
    /**
     * Get cache statistics.
     */
    fun getCacheStats(): CacheStats {
        val files = cacheDir.listFiles() ?: emptyArray()
        val totalSize = files.sumOf { it.length() }
        val fileCount = files.size
        
        return CacheStats(
            fileCount = fileCount,
            totalSizeBytes = totalSize,
            totalSizeMB = totalSize / 1024 / 1024
        )
    }
    
    /**
     * Keys on a SHA-256 of the path: a 32-bit hashCode collides across paths of equal size, and
     * getCachedFile validates only length and age, so a collision would serve one file as another.
     * Entries written under the old hashCode keys are orphaned and removed by age/LRU eviction.
     */
    private fun generateCacheKey(path: String, size: Long): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "", postfix = "_$size") { "%02x".format(it) }
    }
    
    data class CacheStats(
        val fileCount: Int,
        val totalSizeBytes: Long,
        val totalSizeMB: Long
    )
}
