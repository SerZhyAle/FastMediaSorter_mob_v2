package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.WearPhoneResourceItem
import com.sza.fastmediasorter.domain.model.WearPhoneResourcePage
import com.sza.fastmediasorter.domain.model.WearPhoneResourceRequest
import com.sza.fastmediasorter.domain.model.WearPhoneResourceRequestKind
import com.sza.fastmediasorter.domain.model.WearPhoneResourceResponseStatus
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.util.VirtualPathUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * S1697: resolves one paired-watch browse request into a bounded page of metadata the phone is
 * willing to expose. The watch never carries phone policy, so every visibility and permission
 * decision is taken here, per request, and a rejected request comes back as a protocol status
 * rather than as an exception the watch would have to interpret.
 */
class ListPhoneResourcePageUseCase @Inject constructor(
    private val resourceRepository: ResourceRepository,
    private val mediaScannerFactory: MediaScannerFactory,
    private val buildWatchThumbnail: BuildWatchThumbnailUseCase,
    private val mediaStoreRepository: com.sza.fastmediasorter.domain.repository.MediaStoreRepository,
    // S1860: the scan runs here rather than in the caller's job, so a scanner blocked on a dead host
    // can be abandoned. See `withinScanBudget`.
    @ApplicationScope private val applicationScope: CoroutineScope
) {

    suspend operator fun invoke(request: WearPhoneResourceRequest): WearPhoneResourcePage {
        // S3160: a token this build does not know is refused, never widened. Answering it with every
        // media kind produces a list the wearer did not ask for and looks exactly like a success.
        val requestedFilter = request.mediaType
        if (requestedFilter != null && requestedFilter !in KNOWN_MEDIA_TYPE_FILTERS) {
            Timber.w("Watch asked for unknown mediaType '%s' - refusing the page", requestedFilter)
            return failure(request, WearPhoneResourceResponseStatus.UNSUPPORTED_MEDIA)
        }
        return when (request.kind) {
            WearPhoneResourceRequestKind.ROOT -> {
                if (request.isFlat == true || requestedFilter == FILTER_RECENTS) {
                    listFlatItems(request)
                } else {
                    listRoots(request)
                }
            }
            WearPhoneResourceRequestKind.CHILDREN -> listChildren(request)
            WearPhoneResourceRequestKind.OPEN -> failure(request, WearPhoneResourceResponseStatus.NOT_FOUND)
            WearPhoneResourceRequestKind.THUMBNAIL -> thumbnailFor(request)
        }
    }

    /**
     * S2129: one picture for one item, answered as a page carrying that item alone.
     *
     * No clock allowance guards this branch, deliberately. S1860 records below that the decoder is
     * blocking and does not answer cancellation, so an allowance can only stop the NEXT decode and
     * never the running one - which is why the page-wide clock protected nothing and starved the
     * items behind it instead. One request carrying one picture is already bounded by the watch's
     * own ten-second wait, and an overrun now costs that single row rather than every row behind it.
     *
     * A file that cannot produce a picture answers OK with a null picture, never an error: the watch
     * draws its type glyph either way, and a failure status would be reported to the owner as one.
     */
    private suspend fun thumbnailFor(request: WearPhoneResourceRequest): WearPhoneResourcePage {
        val token = request.itemToken?.let { PhoneResourceToken.parse(it) }
            ?: return failure(request, WearPhoneResourceResponseStatus.NOT_FOUND)

        val lookup = runCatching { resourceRepository.getResourceById(token.resourceId) }
            .onFailure { it.warnUnlessCancellation("Phone resource lookup failed for thumbnail") }
        val resource = lookup.getOrNull()

        return when {
            lookup.isFailure -> failure(request, WearPhoneResourceResponseStatus.PHONE_UNAVAILABLE)
            resource == null -> failure(request, WearPhoneResourceResponseStatus.NOT_FOUND)
            !resource.isExposedToWatch() -> failure(request, WearPhoneResourceResponseStatus.ACCESS_DENIED)
            else -> singleItemPage(request, token, resource)
        }
    }

    private suspend fun singleItemPage(
        request: WearPhoneResourceRequest,
        token: PhoneResourceToken,
        resource: MediaResource
    ): WearPhoneResourcePage {
        val file = locateFile(token, resource)
            ?: return failure(request, WearPhoneResourceResponseStatus.NOT_FOUND)

        // The parent the wire token is rebuilt against, so the answer addresses the item exactly as
        // the request did rather than under a second spelling of the same file.
        val parent = PhoneResourceToken(
            resourceId = token.resourceId,
            relativePath = token.relativePath.substringBeforeLast('/', "")
        )
        // The picture is built here rather than left to the page path's gate: that gate is the page's
        // shared allowance and step 05.3 removes it, after which the page answers with no picture at
        // all and this branch is the only producer. The per-picture ceiling still applies - it lives
        // inside BuildWatchThumbnailUseCase, not in the gate.
        val picture = buildWatchThumbnail(file)
        return WearPhoneResourcePage(
            requestId = request.requestId,
            status = WearPhoneResourceResponseStatus.OK,
            items = listOf(file.toWireItem(parent, picture))
        )
    }

    /**
     * The file a token addresses, or null when the resource no longer holds it.
     *
     * A MediaStore id is resolved directly via MediaStoreRepository first. Otherwise, the folder
     * path named by relativePath is scanned.
     */
    // S1911: same plugin boundary as the listing paths - any host or provider failure becomes one
    // domain answer, and only CancellationException is let through.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun locateFile(token: PhoneResourceToken, resource: MediaResource): MediaFile? {
        if (token.mediaStoreId != null) {
            val file = runCatching { mediaStoreRepository.getFileByMediaStoreId(token.mediaStoreId) }
                .onFailure { it.rethrowIfCancellation() }
                .getOrNull()
            if (file != null) {
                return file
            }
        }

        val scanPath = PhoneResourceToken(token.resourceId, token.relativePath.substringBeforeLast('/', ""))
            .resolveAgainst(resource)

        val children = runCatching { mediaScannerFactory.getScanner(resource.type) }.getOrNull()
            ?.let { scanner ->
                try {
                    withinScanBudget(scanDeadline()) {
                        scanner.listDirectoryContents(
                            path = scanPath,
                            supportedTypes = resource.supportedMediaTypes,
                            credentialsId = resource.credentialsId,
                            showHiddenFiles = resource.showHiddenFiles
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Phone resource thumbnail listing failed")
                    null
                }
            }

        val visible = children?.visibleTo(resource)?.filterNot { it.isDirectory }.orEmpty()
        return if (token.mediaStoreId != null) {
            visible.firstOrNull { it.mediaStoreIdOrNull() == token.mediaStoreId }
        } else {
            visible.firstOrNull { it.name == token.relativePath.substringAfterLast('/') }
        }
    }

    private suspend fun listFlatItems(request: WearPhoneResourceRequest): WearPhoneResourcePage {
        val filter = request.mediaTypeFilter()
        val listed = runCatching { resourceRepository.getAllResourcesSync() }
            .getOrElse { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "Phone resource roots unavailable for flat list")
                return failure(request, WearPhoneResourceResponseStatus.PHONE_UNAVAILABLE)
            }
            .filter { it.isListedFor(request) }

        // The gap is answered before the walk, not after it: scanning every exposed resource to
        // produce an empty page would spend the watch's whole wait to learn what the resource
        // configuration already said. S5146: a locked source holding the type means one is set up
        // for it, so it is judged here and still never scanned.
        return typeGapOrNull(request, listed, filter)
            ?: scanFlatItems(request, listed.filter { it.isExposedToWatch() && it.holdsAnyOf(filter) }, filter)
    }

    // S1911: the scan is a plugin boundary - any host, protocol or provider failure must become one
    // domain answer, so the broad arm is the contract rather than laziness. The one throwable that
    // must NOT be folded in, CancellationException, is rethrown as the first arm above it.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun scanFlatItems(
        request: WearPhoneResourceRequest,
        resources: List<MediaResource>,
        filter: Set<MediaType>?
    ): WearPhoneResourcePage {
        // S1860: one allowance for the whole walk, not one per resource - this list scans every
        // exposed resource in turn, so a single dead host must not spend the watch's whole wait.
        val deadline = scanDeadline()
        val allFiles = mutableListOf<Pair<MediaResource, MediaFile>>()
        for (resource in resources) {
            val scanner = runCatching { mediaScannerFactory.getScanner(resource.type) }.getOrNull()
            if (scanner != null) {
                val children = try {
                    withinScanBudget(deadline) {
                        scanner.listDirectoryContents(
                            path = resource.path,
                            supportedTypes = resource.supportedMediaTypes.narrowedBy(filter),
                            credentialsId = resource.credentialsId,
                            showHiddenFiles = resource.showHiddenFiles
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Phone resource flat listing failed")
                    null
                }
                if (children != null) {
                    val visibleFiles = children.visibleTo(resource).filter { !it.isDirectory }
                    for (file in visibleFiles) {
                        allFiles.add(resource to file)
                    }
                }
            }
        }

        // S2860: the default virtual resources overlap - virtual://recent, virtual://all_images
        // and virtual://camera_photos all return the same MediaStore row for one physical file.
        // Without deduplication each file appears once per resource that covers it, so the watch
        // renders it once per overlapping resource. The MediaStore id is the stable identity when
        // the scanner carried a content URI; the physical path is the fallback for File-API entries.
        // S2982: a file covered by a virtual resource (MediaStore id key) AND a local folder resource
        // (path key) survived twice - two different keys for one file. Both keys are now entered into
        // the seen set, and a file is kept only when every key it carries is new. The path is the
        // stronger identity of the two: it names at most one physical file, so two MediaStore rows
        // pointing at one path are one file (a stale row beside the fresh one) and collapse here.
        val seen = mutableSetOf<String>()
        val unique = allFiles.filter { (_, file) ->
            val mediaStoreId = file.mediaStoreIdOrNull()?.toString()
            val pathIsNew = seen.add(file.path)
            val idIsNew = mediaStoreId == null || seen.add(mediaStoreId)
            pathIsNew && idIsNew
        }

        val sorted = unique.sortedByDescending { pair ->
            pair.second.lastModified.coerceAtLeast(pair.second.createdDate)
        }
        return page(request, sorted) { (resource, file) ->
            file.toWireItem(PhoneResourceToken(resource.id, ""))
        }
    }

    private suspend fun listRoots(request: WearPhoneResourceRequest): WearPhoneResourcePage {
        val filter = request.mediaTypeFilter()
        val listed = runCatching { resourceRepository.getAllResourcesSync() }
            .getOrElse { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "Phone resource roots unavailable")
                return failure(request, WearPhoneResourceResponseStatus.PHONE_UNAVAILABLE)
            }
            .filter { it.isListedFor(request) }

        return typeGapOrNull(request, listed, filter)
            ?: page(request, listed.filter { it.holdsAnyOf(filter) }) { resource ->
                resource.toRootItem()
            }
    }

    /**
     * S2130 ADR-5: the answer that names why this category is empty, or null when that is not what
     * emptied it.
     *
     * Both conditions matter. With no filter there is no category to blame - the watch asked for
     * everything and everything is what it got. With nothing exposed at all the phone is simply
     * showing the watch nothing, which is the ordinary EMPTY answer about the phone rather than a
     * statement about this category, and answering otherwise would tell someone with no configured
     * resources that their videos are misconfigured.
     *
     * The narrowing itself is not revisited here: strategic ADR-5 keeps it, because it carries out
     * the owner's own per-resource choice. What changes is that the choice now explains itself.
     */
    private fun typeGapOrNull(
        request: WearPhoneResourceRequest,
        exposed: List<MediaResource>,
        filter: Set<MediaType>?
    ): WearPhoneResourcePage? {
        val blamesTheCategory = filter != null &&
            exposed.isNotEmpty() &&
            exposed.none { it.holdsAnyOf(filter) }
        return if (blamesTheCategory) {
            Timber.i("No exposed resource holds %s - answering the watch with the reason", request.mediaType)
            failure(request, WearPhoneResourceResponseStatus.NO_RESOURCE_FOR_TYPE)
        } else {
            null
        }
    }

    private suspend fun listChildren(request: WearPhoneResourceRequest): WearPhoneResourcePage {
        val parent = request.parentToken?.let { PhoneResourceToken.parse(it) }
            ?: return failure(request, WearPhoneResourceResponseStatus.NOT_FOUND)

        val lookup = runCatching { resourceRepository.getResourceById(parent.resourceId) }
            .onFailure { it.warnUnlessCancellation("Phone resource lookup failed") }
        val resource = lookup.getOrNull()

        return when {
            lookup.isFailure -> failure(request, WearPhoneResourceResponseStatus.PHONE_UNAVAILABLE)
            resource == null -> failure(request, WearPhoneResourceResponseStatus.NOT_FOUND)
            !resource.isExposedToWatch() -> failure(request, WearPhoneResourceResponseStatus.ACCESS_DENIED)
            else -> listChildrenOf(request, parent, resource)
        }
    }

    // S1911: the scan is a plugin boundary - any host, protocol or provider failure must become one
    // domain answer, so the broad arm is the contract rather than laziness. The one throwable that
    // must NOT be folded in, CancellationException, is rethrown as the first arm above it.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun listChildrenOf(
        request: WearPhoneResourceRequest,
        parent: PhoneResourceToken,
        resource: MediaResource
    ): WearPhoneResourcePage {
        val scanner = runCatching { mediaScannerFactory.getScanner(resource.type) }.getOrNull()
        val deadline = scanDeadline()
        val children = scanner?.let { active ->
            try {
                withinScanBudget(deadline) {
                    active.listDirectoryContents(
                        path = parent.resolveAgainst(resource),
                        supportedTypes = resource.supportedMediaTypes.narrowedBy(request.mediaTypeFilter()),
                        credentialsId = resource.credentialsId,
                        showHiddenFiles = resource.showHiddenFiles
                    )
                }
            } catch (e: CancellationException) {
                // S1911: an abandoned request is not a failed scan. `runCatching` caught this too and
                // answered the watch SOURCE_UNAVAILABLE, which nothing could deliver anyway - the same
                // cancelled scope publishes the page - so it only mislabelled the log and the status.
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Phone resource listing failed")
                null
            }
        }

        return when {
            scanner == null -> failure(request, WearPhoneResourceResponseStatus.UNSUPPORTED_MEDIA)
            // S1697: the scan failed, not the link. The phone took this request and is answering it,
            // so blaming the watch connection would send the user to reconnect a phone already in hand.
            // S1860: a scan that outran its allowance lands here too, and for the same reason - the
            // source is what did not answer, and saying so beats the watch's silent ten-second give-up.
            children == null -> failure(request, WearPhoneResourceResponseStatus.SOURCE_UNAVAILABLE)
            else -> page(request, children.visibleTo(resource)) { file ->
                file.toWireItem(parent)
            }
        }
    }

    private fun List<MediaFile>.visibleTo(resource: MediaResource): List<MediaFile> =
        filter { resource.showHiddenFiles || !it.isHidden() }

    private suspend fun MediaFile.toWireItem(
        parent: PhoneResourceToken,
        thumbnailBase64: String? = null
    ): WearPhoneResourceItem =
        WearPhoneResourceItem(
            // A folder is always addressed by its path; a file prefers its MediaStore identity,
            // which is the only thing that separates two same-named files merged into one
            // virtual resource from different folders.
            token = PhoneResourceToken(
                resourceId = parent.resourceId,
                relativePath = parent.childPath(name),
                mediaStoreId = if (isDirectory) null else mediaStoreIdOrNull()
            ).serialize(),
            name = name,
            mimeType = if (isDirectory) null else type.toWireMimeType(),
            sizeBytes = size,
            isDirectory = isDirectory,
            // S2129: page items carry no embedded picture (thumbnailBase64 is null); pictures
            // are fetched on-demand per visible row via THUMBNAIL requests.
            thumbnailBase64 = if (isDirectory) null else thumbnailBase64
        )

    /**
     * The trailing segment of a MediaStore `content://` URI is the row id. Null here is an ordinary
     * state, not a failure: the File-API scan fallback produces entries without a `contentUri`, and
     * those keep being addressed by their path.
     */
    private fun MediaFile.mediaStoreIdOrNull(): Long? =
        contentUri?.substringAfterLast('/')?.toLongOrNull()

    /**
     * The page window is applied here rather than by the scanner: a scanner page would count
     * entries the phone is about to hide, so the watch would receive short or empty pages while
     * `nextPageToken` still promised more.
     *
     * The wire item is built only for the window, never for the whole folder: since S1730 building
     * one costs a decode, and a folder of thousands would otherwise pay for thousands of pictures
     * to ship fifty.
     *
     * S1860: the same argument one level down. The window is fifty, but `MAX_PAGE_THUMBNAIL_CHARS`
     * over the per-item ceiling is about six pictures, so trimming the surplus after the decode
     * still paid for fifty of them - on a camera folder, tens of megabytes read and no answer at
     * all before the watch gave up at ten seconds. The gate below is consulted before each decode
     * instead, by size and by clock: one video frame can cost seconds while spending almost no
     * chars, so size alone would not have bounded the wait.
     */
    private suspend fun <T> page(
        request: WearPhoneResourceRequest,
        source: List<T>,
        toItem: suspend (T) -> WearPhoneResourceItem
    ): WearPhoneResourcePage {
        val offset = request.pageToken?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val window = source.drop(offset).take(PAGE_SIZE).map { toItem(it) }
        val nextOffset = offset + window.size
        // EMPTY describes the folder, not the window: a page past the last item is still a valid OK
        // answer about a folder that does have content.
        val status = if (source.isEmpty()) {
            WearPhoneResourceResponseStatus.EMPTY
        } else {
            WearPhoneResourceResponseStatus.OK
        }

        return WearPhoneResourcePage(
            requestId = request.requestId,
            status = status,
            items = window,
            nextPageToken = if (nextOffset < source.size) nextOffset.toString() else null
        )
    }

    /**
     * S1860: the moment from which one request's scans stop being worth waiting for.
     *
     * The watch stops waiting after ten seconds and then reports the phone as unreachable. A refused
     * SFTP connect costs ten on its own and a dead SMB host three, so the phone has to give up first
     * and answer `SOURCE_UNAVAILABLE`, which names the thing the user can actually fix. One deadline
     * covers every scan a request makes, because the flat list walks each exposed resource in turn.
     */
    private fun scanDeadline(): Long =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SCAN_BUDGET_MS)

    /**
     * S1860: the scan is started OUTSIDE this call's job on purpose, and abandoned when it overruns.
     *
     * A timeout only ends a coroutine at a suspension point, and a scanner sitting in a blocking
     * socket connect never reaches one - so a plain `withTimeoutOrNull` around the scan waits for the
     * host to give up and is not a timeout at all. Measured on a paired run: a flat list over a
     * resource set holding dead SFTP hosts produced its page 11.2 s after the request, and the watch
     * had already declared the phone unreachable at 10. Abandoning the scan costs one thread until
     * the socket times out on its own; waiting for it costs the user the whole feature.
     */
    private suspend fun <T> withinScanBudget(deadlineNanos: Long, scan: suspend () -> T): T? {
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (remainingMs <= 0) {
            return null
        }
        val running = applicationScope.async { scan() }
        return withTimeoutOrNull(remainingMs) { running.await() }
    }

    private fun failure(
        request: WearPhoneResourceRequest,
        status: WearPhoneResourceResponseStatus
    ): WearPhoneResourcePage = WearPhoneResourcePage(requestId = request.requestId, status = status)

    /**
     * S1846: the media kinds one watch chip asks for, or null when it asks for everything.
     *
     * The strings are the watch route's vocabulary rather than a second enum: the value travels from the
     * route through the request unchanged, so a mapping here is the only place the two spellings meet.
     *
     * S3160: `else` reaches exactly the two values that mean "no filter" - a null `mediaType` and
     * [FILTER_ALL] - because `invoke` refuses anything outside [KNOWN_MEDIA_TYPE_FILTERS] before the
     * request gets this far. It used to reach an unknown token as well, on the reasoning that refusing
     * would turn a future chip into a dead end; that reasoning is void, because the pair ships as one
     * artifact set (`WEAR_PHONE_RESOURCE_SCHEMA_VERSION`) and a list silently widened back to every
     * kind is the worse of the two answers - it looks like a success.
     */
    private fun WearPhoneResourceRequest.mediaTypeFilter(): Set<MediaType>? = when (mediaType) {
        FILTER_PHOTOS -> setOf(MediaType.IMAGE, MediaType.GIF)
        FILTER_VIDEOS -> setOf(MediaType.VIDEO)
        FILTER_MUSIC -> setOf(MediaType.AUDIO)
        FILTER_DOCUMENTS -> setOf(MediaType.TEXT, MediaType.PDF, MediaType.EPUB, MediaType.OFFICE_DOCUMENT)
        FILTER_RECENTS -> setOf(
            MediaType.IMAGE,
            MediaType.GIF,
            MediaType.VIDEO,
            MediaType.AUDIO,
            MediaType.TEXT,
            MediaType.PDF,
            MediaType.EPUB,
            MediaType.OFFICE_DOCUMENT
        )
        else -> null
    }

    /** A resource is worth listing under a chip only when it is configured to hold that kind at all. */
    private fun MediaResource.holdsAnyOf(filter: Set<MediaType>?): Boolean =
        filter == null || supportedMediaTypes.any { it in filter }

    /**
     * The chip narrows the resource's own configuration and never widens it: a resource that was never
     * configured to show video must not start showing it because a watch asked for video.
     */
    private fun Set<MediaType>.narrowedBy(filter: Set<MediaType>?): Set<MediaType> =
        if (filter == null) this else intersect(filter)

    /**
     * S2911: the section covers exactly what the open channel delivers - phone-owned storage only.
     * Every file a network resource (SMB, SFTP, FTP, CLOUD) contributes is a tile the open channel
     * then refuses, because `OpenPhoneResourceChannelUseCase` deliberately does not relay network
     * content: the watch reaches those hosts itself. Streams stay out for the same reason, plus
     * they are not scannable. An unavailable resource stays out too.
     */
    private fun MediaResource.isOnPhoneStorage(): Boolean =
        isAvailable && (type == ResourceType.LOCAL || VirtualPathUtils.isVirtualPath(path))

    /** Whose content the watch may read. The watch has no way to satisfy a PIN, so a protected one is not. */
    private fun MediaResource.isExposedToWatch(): Boolean = isOnPhoneStorage() && !isPinProtected

    /**
     * S5146 (SOURCE-PIN rule 4): who gets a row. A protected source is named, and drawn disabled, rather
     * than dropped without a reason - but only to a watch that knows how to draw it that way.
     */
    private fun MediaResource.isListedFor(request: WearPhoneResourceRequest): Boolean =
        isOnPhoneStorage() && (!isPinProtected || request.schemaVersion >= LOCKED_ROW_MIN_SCHEMA)

    private fun MediaResource.toRootItem(): WearPhoneResourceItem = WearPhoneResourceItem(
        token = PhoneResourceToken(id, "").serialize(),
        name = name,
        isDirectory = true,
        isPinProtected = isPinProtected.takeIf { it }
    )

    private fun MediaFile.isHidden(): Boolean = attributes?.hidden == true || name.startsWith(".")

    /**
     * The watch decides playability from a coarse family, not from a container-exact type: it hosts
     * fewer decoders than the phone, and a precise subtype would invite it to try a stream it cannot
     * render. Anything outside the three renderable families stays null, which the watch reads as
     * "metadata only".
     */
    private fun MediaType.toWireMimeType(): String? = when (this) {
        MediaType.IMAGE, MediaType.GIF -> "image/*"
        MediaType.VIDEO -> "video/*"
        MediaType.AUDIO -> "audio/*"
        else -> null
    }

    companion object {
        /** S1846: the watch route's media-kind vocabulary, mirrored from `WearRoutes.browsePhone`. */
        private const val FILTER_PHOTOS = "photos"
        private const val FILTER_VIDEOS = "videos"
        private const val FILTER_MUSIC = "music"
        private const val FILTER_DOCUMENTS = "documents"
        private const val FILTER_RECENTS = "recents"
        private const val FILTER_ALL = "all"

        /**
         * S3160: every `mediaType` value this build accepts off the wire.
         *
         * The phone's half of a vocabulary whose other half is `BrowseCategoryCatalog.PHONE_FILTER_TOKENS`
         * in the watch module. Declared as one set rather than left implicit in the branches of
         * [mediaTypeFilter] for two reasons: a branch list cannot tell a token it refuses from a token it
         * forgot, and the two sides compile separately, so only a set either side can be read out of is
         * comparable at all - `assert-wear-wire-vocabulary-parity.ps1` compares these two by value.
         *
         * [FILTER_ALL] is in here and maps to no filter: the watch sends null for the All chip today,
         * and the request KDoc has promised both spellings since S1846.
         */
        private val KNOWN_MEDIA_TYPE_FILTERS: Set<String> = setOf(
            FILTER_PHOTOS,
            FILTER_VIDEOS,
            FILTER_MUSIC,
            FILTER_DOCUMENTS,
            FILTER_RECENTS,
            FILTER_ALL
        )

        /** Upper bound of items in one watch-bound page. */
        const val PAGE_SIZE = 50

        /** S1860: how long one request may spend scanning, across every resource it touches. */
        private const val SCAN_BUDGET_MS = 4_000L

        /** S5146: the first watch schema that draws [WearPhoneResourceItem.isPinProtected]. */
        private const val LOCKED_ROW_MIN_SCHEMA = 8
    }
}

/**
 * Opaque-to-the-watch handle for one browsable node: a resource id plus a path relative to that
 * resource root. It deliberately carries no absolute phone path - the watch can neither learn where
 * the resource lives on the phone nor address anything outside it, because the path is re-anchored
 * to the resource root on every request. Being stateless also keeps a token valid across a restart
 * of the phone-side listener service, which a server-held token table would not.
 */
internal data class PhoneResourceToken(
    val resourceId: Long,
    val relativePath: String,
    val mediaStoreId: Long? = null
) {

    fun serialize(): String =
        if (mediaStoreId == null) {
            "$resourceId$SEPARATOR$relativePath"
        } else {
            "$resourceId$SEPARATOR$MEDIA_ID_PREFIX$mediaStoreId"
        }

    fun childPath(name: String): String = if (relativePath.isEmpty()) name else "$relativePath/$name"

    fun resolveAgainst(resource: MediaResource): String =
        if (relativePath.isEmpty()) resource.path else "${resource.path.trimEnd('/')}/$relativePath"

    companion object {
        private const val SEPARATOR = ':'

        /**
         * Marks a token addressing its item by MediaStore id rather than by a path inside the
         * resource. An element of a virtual resource has no path within its resource - only a
         * MediaStore record - so resolving it by name would pick an arbitrary one of several
         * same-named files merged into that resource from different folders.
         */
        private const val MEDIA_ID_PREFIX = "media:"

        fun parse(raw: String): PhoneResourceToken? {
            val separator = raw.indexOf(SEPARATOR)
            val resourceId = if (separator > 0) raw.substring(0, separator).toLongOrNull() else null
            val payload = if (separator > 0) raw.substring(separator + 1) else ""
            // A traversal segment would let the watch address a folder the resource does not own.
            val escapesResource = payload.startsWith("/") || payload.split('/').contains("..")

            return when {
                resourceId == null -> null
                payload.startsWith(MEDIA_ID_PREFIX) ->
                    payload.removePrefix(MEDIA_ID_PREFIX).toLongOrNull()
                        ?.let { PhoneResourceToken(resourceId, "", it) }
                escapesResource -> null
                else -> PhoneResourceToken(resourceId, payload)
            }
        }
    }
}
