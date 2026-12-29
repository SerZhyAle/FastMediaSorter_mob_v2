package com.sza.fastmediasorter.domain.port

import java.io.File
import java.io.InputStream

/** S4231: what one received file came to - placed under [path], or refused with nothing left behind. */
sealed interface IncomingFileResult {
    data class Placed(val path: String) : IncomingFileResult

    data class Rejected(val reason: String) : IncomingFileResult
}

/** FMSAND-5621: atomic placement outcome of a multi-file batch into the incoming directory. */
sealed interface IncomingBatchResult {
    data class Placed(val paths: List<String>) : IncomingBatchResult

    data class Rejected(val reason: String) : IncomingBatchResult
}

/**
 * S3040: where a media file accepted from another device lands.
 *
 * Declared in the domain layer so the receiving use case never names a filesystem path, and
 * implemented once in the data layer - the destination is a product decision, not a per-caller one.
 *
 * S4231: a file arrives as a stream and is placed only after every byte matched its manifest - contract
 * DEVICE-EXCHANGE item CN never lets a partial or altered file appear, and never overwrites one.
 */
interface IncomingTransferFileSink {

    /**
     * Copy [source] into the incoming folder under [fileName], checking [expectedSize] and [expectedSha256]
     * when known. [fileName] arrives from another device's manifest, so the implementation owns refusing
     * anything that is not a plain file name.
     */
    suspend fun receive(
        fileName: String,
        expectedSize: Long?,
        expectedSha256: String?,
        source: InputStream
    ): IncomingFileResult

    /** Remove a file this sink placed, when a later file of the same packet failed its check. */
    suspend fun discard(path: String)

    /** Creates an empty temporary staging file inside the incoming partial workspace. */
    suspend fun createStagingFile(prefix: String = "in-"): File

    /**
     * Directory for durable `file-resume` checkpoints alongside staged partial files, or null when
     * resume persistence is disabled for this sink.
     */
    fun checkpointDirectory(): File? = null

    /**
     * Validates all target names and moves every `(stagedFile, targetName)` atomically into the incoming
     * directory without overwriting existing files. On any failure, deletes all placed files of this batch
     * and every remaining staged file.
     */
    suspend fun placeStagedBatch(stagedFiles: List<Pair<File, String>>): IncomingBatchResult
}
