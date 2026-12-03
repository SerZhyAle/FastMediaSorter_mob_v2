package com.sza.fastmediasorter.wear.domain.model

/**
 * S2130 raised this to 5 for [WearPhoneResourceResponseStatus.NO_RESOURCE_FOR_TYPE], S2981 to 6 for
 * [WearPhoneResourceResponseStatus.COMPANION_DISABLED], S3359 to 7 for the delete request and its ack,
 * S5146 to 8 for [WearPhoneResourceItem.isPinProtected].
 *
 * Both sides move together, in one change: an unknown enum name deserialises to null through Gson,
 * so a watch built before the value would read the new status as a malformed page rather than as an
 * unknown one. There is no installed base to negotiate with - the pair ships as one artifact set.
 *
 * S5146 is the one value the phone does negotiate: it sends a locked source row only to a request
 * stamped 8 or higher, because an older watch would draw it as an ordinary folder.
 */
const val WEAR_PHONE_RESOURCE_SCHEMA_VERSION = 8

enum class WearPhoneResourceRequestKind {
    ROOT,
    CHILDREN,
    OPEN,

    /**
     * S2129: one picture for the item named by `itemToken`.
     *
     * The answer is an ordinary page carrying that single item with its `thumbnailBase64` filled, so
     * this kind needs no response type and no transport of its own. Pictures left the page response
     * because a page-wide budget spent itself on the first few rows and the rest arrived blank.
     */
    THUMBNAIL
}

enum class WearPhoneResourceResponseStatus {
    OK,
    EMPTY,

    /**
     * S2130: the phone has resources to show, and not one of them is configured to hold the kind
     * this screen asked for.
     *
     * Kept apart from [EMPTY] because the watch can say something useful about it and nothing useful
     * about the other: EMPTY means a reachable place currently holds no files, this means no such
     * place exists for this category. The watch cannot work this out for itself - it never receives
     * the resource list or the per-resource type configuration the phone filters on.
     */
    NO_RESOURCE_FOR_TYPE,
    PHONE_UNAVAILABLE,

    /**
     * S1697: the phone replied, but the resource behind it did not - an unreachable SMB or SFTP
     * stand, not a lost watch link. Kept apart from [PHONE_UNAVAILABLE] so the screen can name the
     * thing that is actually down.
     */
    SOURCE_UNAVAILABLE,
    ACCESS_DENIED,
    UNSUPPORTED_MEDIA,
    TRANSFER_REJECTED,
    NOT_FOUND,

    /**
     * S2981: the phone answered, and its Wear Companion switch is off. Kept apart from
     * [PHONE_UNAVAILABLE] so the screen sends the wearer to that switch rather than telling them to
     * open an app that is already open.
     */
    COMPANION_DISABLED
}

data class WearPhoneResourceRequest(
    val schemaVersion: Int = WEAR_PHONE_RESOURCE_SCHEMA_VERSION,
    val requestId: String,
    val kind: WearPhoneResourceRequestKind,
    val parentToken: String? = null,
    val pageToken: String? = null,
    val itemToken: String? = null,
    /**
     * S1846: which kind of file the watch is asking for, or null for "everything".
     *
     * The accepted values are the watch route's own vocabulary, so the two sides cannot drift apart on
     * spelling: `photos`, `videos`, `music`, `documents`, `all`. `all` and null mean the same thing and
     * both leave the phone's answer unnarrowed; the unfiltered `Phone` entrance sends null.
     */
    val mediaType: String? = null,
    val isFlat: Boolean? = null
)

data class WearPhoneResourceItem(
    val token: String,
    val name: String,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
    val isDirectory: Boolean,
    /**
     * Base64 of a small image the phone prepared, or null when it prepared none.
     *
     * Nullable rather than an empty default: a missing key and an empty picture would otherwise
     * read the same, and only one of the two means "show the type icon".
     */
    val thumbnailBase64: String? = null,
    /**
     * S5146 (SOURCE-PIN rule 4): true on a source row the phone holds behind a PIN, absent everywhere
     * else, an older phone included. The watch cannot enter that PIN, so the row is drawn disabled.
     */
    val isPinProtected: Boolean? = null
)

data class WearPhoneResourcePage(
    val schemaVersion: Int = WEAR_PHONE_RESOURCE_SCHEMA_VERSION,
    val requestId: String,
    val status: WearPhoneResourceResponseStatus,
    // S2885: nullable because Gson leaves an absent field null whatever the Kotlin default says. A
    // page that carries no `items` key is an empty page, so every reader goes through `.orEmpty()`.
    val items: List<WearPhoneResourceItem>? = null,
    val nextPageToken: String? = null
)

/**
 * S3359: what the phone did with the original behind a delete request.
 *
 * Only [DELETED] lets the watch report a move; every other member, and a lost answer, mean the copy is
 * on the watch and the original is still on the phone - which strategic §7 requires to be said plainly
 * rather than rounded up to "moved".
 */
enum class WearPhoneResourceDeleteOutcome {

    /** The original is gone from the phone. */
    DELETED,

    /**
     * The phone can reach the file and may not remove it without a system dialog no listener can show.
     *
     * Kept apart from [NOT_FOUND] because nothing is wrong here: the copy is stored, the original is
     * where it was, and the owner can delete it on the phone if they want to.
     */
    COPIED_ONLY,

    /** The token resolved to nothing this phone serves - moved, renamed or on a withdrawn resource. */
    NOT_FOUND,

    /**
     * The file behind the token is no longer the size the watch copied.
     *
     * The refusal exists because the token carries no identity of its own beyond a path, so a file
     * replaced between the copy and this request would otherwise be deleted in the original's place.
     */
    SIZE_MISMATCH,

    /** The owner switched the Wear Companion off on the phone, so it acts on nothing the watch asks. */
    COMPANION_DISABLED
}

/**
 * S3359: one ask to remove the original of a file this watch has already published.
 *
 * [expectedSizeBytes] is the length of the copy the watch verified, not the size the browse page
 * announced - the point of the field is that the phone re-measures what it is about to delete.
 */
data class WearPhoneResourceDeleteRequest(
    val schemaVersion: Int = WEAR_PHONE_RESOURCE_SCHEMA_VERSION,
    val requestId: String,
    val token: String,
    val expectedSizeBytes: Long
)

/** S3359: the phone's answer to one [WearPhoneResourceDeleteRequest], correlated by `requestId`. */
data class WearPhoneResourceDeleteAck(
    val schemaVersion: Int = WEAR_PHONE_RESOURCE_SCHEMA_VERSION,
    val requestId: String,
    val outcome: WearPhoneResourceDeleteOutcome
)

/**
 * S2476: returns the file name without extension for compact display on watch screens.
 */
val WearPhoneResourceItem.displayName: String
    get() {
        if (isDirectory) return name
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }
