package com.sza.fastmediasorter.ui.main

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.menu.MenuActionSurface
import com.sza.fastmediasorter.core.menu.ResourceActionCatalog
import com.sza.fastmediasorter.core.menu.ResourceMenuAction
import com.sza.fastmediasorter.databinding.ItemResourceBinding
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceProfile
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.allowsWriteOperations
import com.sza.fastmediasorter.domain.model.isAllFilesPredefined
import com.sza.fastmediasorter.domain.model.isFileCountUnknown
import com.sza.fastmediasorter.ui.common.MediaColorCategory
import com.sza.fastmediasorter.ui.common.MediaTypeColorCatalog
import com.sza.fastmediasorter.ui.common.RowTouchTarget
import com.sza.fastmediasorter.ui.common.tintIconsFromTheme
import com.sza.fastmediasorter.ui.icon.ResourceIconComposer
import com.sza.fastmediasorter.ui.main.helpers.ResourceRowPathPlacementManager
import com.sza.fastmediasorter.util.LimitedStorageReach
import com.sza.fastmediasorter.util.VirtualPathUtils
import com.sza.fastmediasorter.utils.SafHelper
import com.sza.fastmediasorter.utils.keepLongestWordOnOneLine
import com.sza.fastmediasorter.utils.setOnClickListenerDebounced
import com.sza.fastmediasorter.utils.setOnLongClickListenerDebounced

/** Callback from the adapter to the host (MainActivity) to start an ItemTouchHelper drag. */
interface DragStartListener {
    fun onStartDrag(viewHolder: RecyclerView.ViewHolder)
}

@android.annotation.SuppressLint("SetTextI18n")
// S2370: the constructor was already past the threshold and absorbed by a detekt baseline entry that
// quotes the whole parameter list, so any addition invalidates the suppression and re-fires the rule
// on a declaration nobody widened on purpose. Suppressed at the source the way MainViewModel is,
// rather than re-generated into the baseline (S1356 forbids that). Bundling these into typed
// dependency objects is the real fix and belongs to a ticket that owns this constructor.
@Suppress("LongParameterList")
class ResourceAdapter(
    private val onItemClick: (MediaResource) -> Unit,
    private val onIconClick: (MediaResource) -> Unit,
    private val onItemLongClick: (MediaResource) -> Unit,
    private val onEditClick: (MediaResource) -> Unit,
    private val onCopyFromClick: (MediaResource) -> Unit,
    private val onDeleteClick: (MediaResource) -> Unit,
    private val onMoveUpClick: (MediaResource) -> Unit,
    private val onMoveDownClick: (MediaResource) -> Unit,
    private val onMoveToTopClick: (MediaResource) -> Unit,
    private val onMoveToBottomClick: (MediaResource) -> Unit,
    private val onScanClick: (MediaResource) -> Unit = {},
    // S0422: export a single resource to a share file.
    private val onExportClick: (MediaResource) -> Unit = {},
    // S0984: share an SFTP resource's access as a .fmscfg config file (SFTP resources only).
    private val onShareSftpAccessClick: (MediaResource) -> Unit = {},
    // S0661: pin the configurable resource-launch widget for this resource from the row overflow.
    private val onAddToHomeScreenClick: (MediaResource) -> Unit = {},
    // S0293 Phase 08: per-resource "Open in new window" entry on the main list. Optional - when
    // null, the menu item is hidden (e.g. on devices where allowSeparateWindow=false).
    private val onOpenInNewWindowClick: ((MediaResource) -> Unit)? = null,
    // S0727: mutable so MainActivity can fold in the persisted allowSeparateWindow preference off the
    // Main thread (the initial value is the non-blocking runtime multi-window capability).
    private var isOpenInNewWindowVisible: Boolean = false,
    // S0963 (Pillar 2): per-resource "Open in VR Cinema" entry. Optional - when null the item is
    // hidden; visibility is also gated by isOpenInVrCinemaVisible (XR availability mirror).
    private val onOpenInVrCinemaClick: ((MediaResource) -> Unit)? = null,
    private var isOpenInVrCinemaVisible: Boolean = false,
    // S2370: reconnect a direct-path resource onto a system folder tree. Optional - a null callback
    // hides the row, and the flag is the build-level half of the candidate test (the resource-level
    // half is evaluated per row in applyActionVisibility).
    private val onReconnectClick: ((MediaResource) -> Unit)? = null,
    private val isDirectPathReconnectCandidate: Boolean = false,
    private val onReadOnlyInfoClick: ((MediaResource) -> Unit)? = null,
    private val onItemFocused: (MediaResource) -> Unit = {}
) : ListAdapter<MediaResource, RecyclerView.ViewHolder>(ResourceDiffCallback()) {

    /**
     * S1424: one pass over [ResourceActionCatalog] decides which rows an inflated resource menu
     * shows. Both view holders call this - each used to carry its own copy of these six rules, and a
     * copy is what lets the main window and the launcher desktop drift apart about what a resource
     * offers (strategic ADR-1).
     */
    private fun applyActionVisibility(menu: Menu, resource: MediaResource, context: Context) {
        val visible = availableActions(context, resource)
        ResourceMenuAction.entries.forEach { action ->
            menu.findItem(action.menuItemId)?.isVisible = action in visible
        }
    }

    /**
     * S4041: the actions this resource offers on the main window - the same set the row menu shows, so the
     * table's details panel can never enable an action the menu hides.
     */
    fun availableActions(context: Context, resource: MediaResource): Set<ResourceMenuAction> {
        val facts = ResourceActionCatalog.Facts(
            isPredefinedVirtual = resource.path in VirtualPathUtils.ALL_VIRTUAL_PATHS,
            isSftp = resource.type == ResourceType.SFTP,
            isQuickSlideshowEligible = isQuickSlideshowEligible(resource),
            // The callback being null is as good a reason to hide the row as the capability being
            // absent: without it the row would have nothing to call.
            isNewWindowAvailable = isOpenInNewWindowVisible && onOpenInNewWindowClick != null,
            isVrCinemaAvailable = isOpenInVrCinemaVisible &&
                onOpenInVrCinemaClick != null &&
                resource.type == ResourceType.LOCAL,
            isDirectPathReconnectCandidate = isReconnectCandidate(context, resource),
        )
        return ResourceActionCatalog.actionsFor(MenuActionSurface.MAIN_WINDOW, facts).toSet()
    }

    /** S4041: the row menu, anchored on any view - the table's rows reuse it instead of keeping a copy. */
    fun showActionsMenu(anchor: android.view.View, resource: MediaResource) {
        val popup = androidx.appcompat.widget.PopupMenu(anchor.context, anchor)
        popup.menuInflater.inflate(R.menu.resource_item_actions, popup.menu)
        applyActionVisibility(popup.menu, resource, anchor.context)
        popup.setForceShowIcon(true)
        popup.menu.tintIconsFromTheme(anchor.context)
        popup.setOnMenuItemClickListener { item -> onActionSelected(item.itemId, resource) }
        popup.show()
    }

    /** S4041: runs one catalog action for a resource, the way the row menu would. */
    fun performAction(action: ResourceMenuAction, resource: MediaResource) = perform(action, resource)

    /**
     * S2370: the resource half of the reconnect candidate test. Only a LOCAL resource still addressed
     * by a file path has anything to reconnect - one already on a tree address, and a virtual
     * aggregate that points at no folder at all, would swap an address they do not own.
     * S2375: offered only when the resource reach is actually limited (e.g. all-files or documents
     * requested on a build where direct file access is unobtainable).
     */
    internal fun isReconnectCandidate(context: Context, resource: MediaResource): Boolean =
        isReconnectCandidate(
            resource = resource,
            isDirectPathReconnectCandidate = isDirectPathReconnectCandidate,
            hasReconnectCallback = onReconnectClick != null,
            isReachLimited = LimitedStorageReach.isReachLimited(context, resource),
        )

    internal fun isReconnectCandidate(
        resource: MediaResource,
        isDirectPathReconnectCandidate: Boolean,
        hasReconnectCallback: Boolean,
        isReachLimited: Boolean,
    ): Boolean =
        isDirectPathReconnectCandidate &&
            hasReconnectCallback &&
            isReachLimited &&
            resource.type == ResourceType.LOCAL &&
            resource.path.isNotBlank() &&
            !resource.path.startsWith(CONTENT_URI_SCHEME_PREFIX) &&
            resource.path !in VirtualPathUtils.ALL_VIRTUAL_PATHS

    /**
     * S1424: one routing table for both view holders, replacing two hand-kept `when` blocks.
     *
     * The grid copy was missing "Add to home screen" outright, so in tile mode that row drew, took
     * the tap and did nothing (strategic 7). One table cannot be missing an entry for a row it also
     * decides the visibility of.
     */
    private fun onActionSelected(itemId: Int, resource: MediaResource): Boolean {
        val action = ResourceMenuAction.byMenuItemId(itemId) ?: return false
        perform(action, resource)
        return true
    }

    private fun perform(action: ResourceMenuAction, resource: MediaResource) {
        when (action) {
            ResourceMenuAction.OPEN -> onItemClick(resource)
            ResourceMenuAction.LAUNCH_PLAYER -> onIconClick(resource)
            ResourceMenuAction.OPEN_IN_VR_CINEMA -> onOpenInVrCinemaClick?.invoke(resource)
            ResourceMenuAction.ADD_TO_HOME_SCREEN -> onAddToHomeScreenClick(resource)
            ResourceMenuAction.EDIT -> onEditClick(resource)
            ResourceMenuAction.COPY -> onCopyFromClick(resource)
            ResourceMenuAction.EXPORT -> onExportClick(resource)
            ResourceMenuAction.SHARE_SFTP_ACCESS -> onShareSftpAccessClick(resource)
            ResourceMenuAction.SCAN -> onScanClick(resource)
            ResourceMenuAction.RECONNECT_RESOURCE -> onReconnectClick?.invoke(resource)
            ResourceMenuAction.MOVE_UP -> onMoveUpClick(resource)
            ResourceMenuAction.MOVE_DOWN -> onMoveDownClick(resource)
            ResourceMenuAction.MOVE_TO_TOP -> onMoveToTopClick(resource)
            ResourceMenuAction.MOVE_TO_BOTTOM -> onMoveToBottomClick(resource)
            ResourceMenuAction.DELETE -> onDeleteClick(resource)
            ResourceMenuAction.OPEN_IN_SEPARATE_WINDOW -> onOpenInNewWindowClick?.invoke(resource)
        }
    }

    companion object {
        const val VIEW_TYPE_LIST = 0
        const val VIEW_TYPE_GRID = 1

        // S2370: a resource path already on this scheme is a document tree, not a raw file path.
        private const val CONTENT_URI_SCHEME_PREFIX = "content://"

        // C-213: partial-rebind payload to refresh only the selection visual on a selection change.
        private const val PAYLOAD_SELECTION = "payload_selection"

        // B-514: dark text color for the resource-type chip on light backgrounds (was per-bind Color.parseColor).
        private const val DARK_TEXT_COLOR = 0xFF1A1A1A.toInt()
        private const val OPAQUE_ALPHA = 255
        private const val DESTINATION_ARROW = "→"
        private const val COMPACT_DETAIL_TEXT_SP = 10f
        private const val NORMAL_DETAIL_TEXT_SP = 12f

        internal fun destinationBadgeTextColor(backgroundColor: Int): Int {
            val opaqueBg = ColorUtils.setAlphaComponent(backgroundColor, OPAQUE_ALPHA)
            val whiteContrast = ColorUtils.calculateContrast(Color.WHITE, opaqueBg)
            val darkContrast = ColorUtils.calculateContrast(DARK_TEXT_COLOR, opaqueBg)
            return if (whiteContrast >= darkContrast) Color.WHITE else DARK_TEXT_COLOR
        }

        // Rec. 601 luma weights; above LIGHT_CHIP_LUMINANCE the chip is light enough to need dark text.
        private const val LUMA_RED = 0.299
        private const val LUMA_GREEN = 0.587
        private const val LUMA_BLUE = 0.114
        private const val CHANNEL_MAX = 255.0
        private const val LIGHT_CHIP_LUMINANCE = 0.4

        private val DOCUMENT_TYPES = setOf(MediaType.TEXT, MediaType.PDF, MediaType.EPUB, MediaType.OFFICE_DOCUMENT)
        private val IMAGE_TYPES = setOf(MediaType.IMAGE, MediaType.GIF)

        private const val FAVORITES_ENTRY_ID = -100L

        internal fun shouldShowReadOnlyLock(resource: MediaResource): Boolean =
            !resource.isDestination &&
                !resource.allowsWriteOperations() &&
                !VirtualPathUtils.isVirtualPath(resource.path) &&
                resource.id != FAVORITES_ENTRY_ID

        // Badge order is the on-screen order of the letters; the letter carries the sub-type, which is
        // why sub-types of one family may share that family's colour (S2046).
        private val BADGE_LETTERS = MediaTypeColorCatalog.badgeEntries.map { it.type to it.letter }

        private fun categoryColor(context: android.content.Context, category: MediaColorCategory): Int =
            ContextCompat.getColor(context, MediaTypeColorCatalog.colorFor(category))

        private const val MEDIA_TYPE_CACHE_INITIAL = 64
        private const val MEDIA_TYPE_CACHE_LOAD = 0.75f
        private const val MEDIA_TYPE_CACHE_MAX = 128

        // Bounded main-thread memo for formatMediaTypes; the built SpannableString is immutable after
        // build, so the same instance is safely shared across TextViews for identical type-sets.
        // S2046: the third key component is the night-mode bit. The colours baked into the spannable
        // now come from theme-dependent resources, and this cache is companion-scoped, so it outlives
        // Activity recreation - without the bit a spannable built in light theme would keep serving
        // light-theme colours after the user switches to dark. The icon size is the fourth component for
        // the same reason: a font-scale change resizes the single-category icon span but keeps this cache.
        // The drawable inside that span has fixed bounds and tint and no callback, so one instance is
        // shared across rows exactly like the letter spannable.
        private val mediaTypeFormatCache =
            object : LinkedHashMap<MediaTypeFormatKey, CharSequence>(
                MEDIA_TYPE_CACHE_INITIAL,
                MEDIA_TYPE_CACHE_LOAD,
                true,
            ) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<MediaTypeFormatKey, CharSequence>?
                ): Boolean = size > MEDIA_TYPE_CACHE_MAX
            }

        private fun nightModeOf(context: android.content.Context): Int =
            context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK

        private data class MediaTypeFormatKey(
            val types: Set<MediaType>,
            val allFiles: Boolean,
            val nightMode: Int,
            val iconSizePx: Int,
        )

        private data class SingleCategoryIndicator(
            val iconRes: Int,
            val color: Int
        )

        /** Above this the tile stops printing an exact number and says "over a thousand" instead. */
        private const val FILE_COUNT_SHOWN_EXACTLY_BELOW = 1000

        /** Joins a file count to the type badge that says which types the count covers. */
        private const val COUNT_BADGE_SEPARATOR = " - "

        /**
         * S2369: a bare count is a claim about the whole folder. A resource read through the
         * permission-narrowed provider cannot see its documents, so printing the number alone would
         * present a partial listing as a complete one - the tile has to name what the number covers.
         * Where the narrowing leaves no readable type at all, as on the "all documents" aggregate,
         * there is no honest number to print and the tile says so instead of showing a zero.
         *
         * S4354: the types the number covers are named by the same coloured badge the row's type column
         * uses, not by a sentence, so a half-width row keeps the wording short in every language.
         */
        fun formatFileCount(context: android.content.Context, resource: MediaResource): CharSequence {
            val exact = when {
                resource.fileCount >= FILE_COUNT_SHOWN_EXACTLY_BELOW ->
                    context.getString(R.string.file_count_over_1000)
                else -> context.resources.getQuantityString(
                    R.plurals.file_count_format_plural,
                    resource.fileCount,
                    resource.fileCount
                )
            }
            val reachable = LimitedStorageReach.narrowToReachable(LimitedStorageReach.promisedTypes(resource))
            return when {
                !LimitedStorageReach.isReachLimited(context, resource) -> exact
                reachable.isEmpty() -> context.getString(R.string.reach_limited_nothing_readable)
                else -> SpannableStringBuilder(exact)
                    .append(COUNT_BADGE_SEPARATOR)
                    .append(formatMediaTypes(context, reachable, allFiles = false))
            }
        }

        /**
         * S4040: the list row's count. A zero that only means "never counted" (the pinned All files entry, a
         * network or cloud resource that was never synced) gets its own wording instead of "0 files", which
         * would read as a verified empty folder. The tile keeps [formatFileCount] untouched.
         */
        fun formatListFileCount(context: android.content.Context, resource: MediaResource): CharSequence {
            if (!resource.isFileCountUnknown) return formatFileCount(context, resource)
            // Exchange remote drives and folders are browsed live without pre-indexing, so an uncounted
            // zero must not display "Not counted yet" like a failed scan.
            val nothingReadable = LimitedStorageReach.isReachLimited(context, resource) &&
                LimitedStorageReach.narrowToReachable(LimitedStorageReach.promisedTypes(resource)).isEmpty()
            return when {
                resource.isExchangeRemoteResource -> ""
                // The nothing-readable wording already says "no number" more precisely than "not counted yet".
                nothingReadable -> formatFileCount(context, resource)
                else -> context.getString(R.string.file_count_unknown)
            }
        }

        /**
         * Status line for remote resources: exchange drives report their computer name and current
         * reachability instead of sync placeholders; plain network/cloud resources keep sync timestamps.
         */
        fun formatRemoteStatusLine(context: Context, resource: MediaResource): String? {
            val isNetworkResource = resource.type == ResourceType.SMB ||
                resource.type == ResourceType.SFTP ||
                resource.type == ResourceType.FTP ||
                resource.type == ResourceType.CLOUD
            return when {
                resource.isExchangeRemoteResource -> {
                    val computer = resource.exchangeDeviceName?.trim()?.takeIf { it.isNotEmpty() }
                    when {
                        resource.isExchangeWithdrawn && computer != null ->
                            context.getString(R.string.exchange_remote_drive_not_shared_named, computer)
                        resource.isExchangeWithdrawn ->
                            context.getString(R.string.exchange_remote_drive_not_shared)
                        computer != null && resource.isAvailable ->
                            context.getString(R.string.exchange_remote_drive_reachable_named, computer)
                        computer != null ->
                            context.getString(R.string.exchange_remote_drive_unreachable_named, computer)
                        resource.isAvailable ->
                            context.getString(R.string.exchange_remote_drive_reachable)
                        else ->
                            context.getString(R.string.exchange_remote_drive_unreachable)
                    }
                }
                !isNetworkResource -> null
                resource.lastSyncDate == null -> context.getString(R.string.never_synced)
                else -> {
                    val syncTimeAgo = DateUtils.getRelativeTimeSpanString(
                        resource.lastSyncDate,
                        System.currentTimeMillis(),
                        DateUtils.MINUTE_IN_MILLIS,
                        DateUtils.FORMAT_ABBREV_RELATIVE
                    )
                    context.getString(R.string.last_sync_time, syncTimeAgo)
                }
            }
        }

        /** Formats supported media types as colored IVAGTPE string, or the localized "ALL" word for allFiles mode. */
        fun formatMediaTypes(context: android.content.Context, types: Set<MediaType>, allFiles: Boolean): CharSequence {
            val iconSizePx = iconSizePxOf(context)
            val key = MediaTypeFormatKey(types, allFiles, nightModeOf(context), iconSizePx)
            mediaTypeFormatCache[key]?.let { return it }

            if (allFiles) {
                // Never stored in mediaTypeFormatCache: the key carries no locale, so a cached word would
                // outlive a live language switch. The resource tab's word is reused because it already
                // exists in every declared locale.
                return context.getString(R.string.tab_all_resources)
            }

            // Single category: audio=note, docs=book, video=video icon, images=image icon.
            val indicator = when {
                types == setOf(MediaType.AUDIO) -> SingleCategoryIndicator(
                    iconRes = R.drawable.ic_audio,
                    color = categoryColor(context, MediaColorCategory.MUSIC)
                )
                types.isNotEmpty() && types.all { it in DOCUMENT_TYPES } -> SingleCategoryIndicator(
                    iconRes = R.drawable.ic_book,
                    color = categoryColor(context, MediaColorCategory.DOCUMENT)
                )
                types == setOf(MediaType.VIDEO) -> SingleCategoryIndicator(
                    iconRes = R.drawable.ic_video,
                    color = categoryColor(context, MediaColorCategory.VIDEO)
                )
                types.isNotEmpty() && types.all { it in IMAGE_TYPES } -> SingleCategoryIndicator(
                    iconRes = R.drawable.ic_image,
                    color = categoryColor(context, MediaColorCategory.IMAGE)
                )
                else -> null
            }

            if (indicator != null) {
                val span = createIconSpan(context, indicator.iconRes, indicator.color, iconSizePx)
                mediaTypeFormatCache[key] = span
                return span
            }

            val present = BADGE_LETTERS.filter { it.first in types }
            if (present.isEmpty()) return ""

            val spannable = SpannableString(present.joinToString(separator = "") { it.second })
            val colorByCategory = HashMap<MediaColorCategory, Int>()
            present.forEachIndexed { position, (type, _) ->
                val category = MediaTypeColorCatalog.categoryOf(type)
                val color = colorByCategory.getOrPut(category) { categoryColor(context, category) }
                spannable.setSpan(
                    ForegroundColorSpan(color),
                    position,
                    position + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }

            mediaTypeFormatCache[key] = spannable
            return spannable
        }

        internal fun exchangeDriveSubtitle(context: Context, resource: MediaResource): String {
            // The Windows publisher adds its product label to the computer name.
            val computer = resource.exchangeDeviceName?.trim()?.removeSuffix(" (FMS Share)")?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (resource.isExchangeWithdrawn) {
                return if (computer == null) {
                    context.getString(R.string.exchange_remote_drive_not_shared)
                } else {
                    context.getString(R.string.exchange_remote_drive_not_shared_named, computer)
                }
            }
            val status = if (resource.isAvailable) {
                R.string.exchange_devices_device_online
            } else {
                R.string.exchange_devices_device_offline
            }
            return context.getString(
                R.string.exchange_devices_device_details,
                computer ?: context.getString(R.string.exchange_cast_unknown_device),
                context.getString(status),
            )
        }

        /** The source name the row chip shows; the table's Source column reads the same label. */
        fun sourceLabel(context: Context, resource: MediaResource): String {
            val friendlyDevice = resource.exchangeDeviceName?.takeIf { it.isNotBlank() }
            return when {
                friendlyDevice != null -> friendlyDevice
                resource.exchangeAccount != null -> context.getString(R.string.add_resource_my_devices)
                else -> context.getString(sourceTypeLabelRes(resource.type))
            }
        }

        private fun sourceTypeLabelRes(type: ResourceType): Int = when (type) {
            ResourceType.LOCAL -> R.string.resource_type_local
            ResourceType.SMB -> R.string.resource_type_smb
            ResourceType.SFTP -> R.string.resource_type_sftp
            ResourceType.FTP -> R.string.resource_type_ftp
            ResourceType.CLOUD -> R.string.resource_type_cloud
            ResourceType.HTTP_STREAM, ResourceType.RTSP_STREAM -> R.string.resource_type_stream
            ResourceType.WEAR_WATCH -> R.string.resource_type_wear_watch
        }

        /** Tints the source chip by type and picks a text colour that stays readable on it. */
        fun applySourceChip(chip: android.widget.TextView, resource: MediaResource) {
            val chipColorRes = when (resource.type) {
                ResourceType.LOCAL -> R.color.chip_local_bg
                ResourceType.SMB -> R.color.chip_smb_bg
                ResourceType.SFTP -> R.color.chip_sftp_bg
                ResourceType.FTP -> R.color.chip_ftp_bg
                ResourceType.CLOUD -> R.color.chip_cloud_bg
                ResourceType.HTTP_STREAM, ResourceType.RTSP_STREAM -> R.color.chip_cloud_bg
                ResourceType.WEAR_WATCH -> R.color.chip_wear_watch_bg
            }
            val chipColor = ContextCompat.getColor(chip.context, chipColorRes)
            chip.backgroundTintList = ColorStateList.valueOf(chipColor)
            // Ensure text contrast: dark text on light bg (light theme), white on dark bg (dark theme)
            val r = android.graphics.Color.red(chipColor)
            val g = android.graphics.Color.green(chipColor)
            val b = android.graphics.Color.blue(chipColor)
            val luminance = (LUMA_RED * r + LUMA_GREEN * g + LUMA_BLUE * b) / CHANNEL_MAX
            chip.setTextColor(if (luminance > LIGHT_CHIP_LUMINANCE) DARK_TEXT_COLOR else android.graphics.Color.WHITE)
        }

        /**
         * Every type [resource]'s list row prints as a letter, so the legend can name them all. A row whose
         * file count is narrowed by the storage permission prints letters after the count even when its type
         * column says "ALL".
         */
        fun letterBadgeTypes(context: android.content.Context, resource: MediaResource): Set<MediaType> {
            val typeColumn = resource.supportedMediaTypes
                .takeIf { usesLetterBadges(it, resource.allFiles) }
                .orEmpty()
            val hasCountBadge = !resource.isFileCountUnknown && LimitedStorageReach.isReachLimited(context, resource)
            if (!hasCountBadge) return typeColumn
            val reachable = LimitedStorageReach.narrowToReachable(LimitedStorageReach.promisedTypes(resource))
            return if (usesLetterBadges(reachable, allFiles = false)) typeColumn + reachable else typeColumn
        }

        /** True when [formatMediaTypes] renders multi-type letter badges rather than All or a single icon. */
        private fun usesLetterBadges(types: Set<MediaType>, allFiles: Boolean): Boolean {
            val isSingleCategory = types == setOf(MediaType.AUDIO) ||
                types == setOf(MediaType.VIDEO) ||
                (types.isNotEmpty() && types.all { it in DOCUMENT_TYPES }) ||
                (types.isNotEmpty() && types.all { it in IMAGE_TYPES })
            return !allFiles && !isSingleCategory && BADGE_LETTERS.any { it.first in types }
        }

        internal fun bindMediaTypeDescription(view: android.widget.TextView, resource: MediaResource) {
            val description = if (resource.id == FAVORITES_ENTRY_ID) {
                ""
            } else {
                MediaTypeColorCatalog.formatDescription(
                    view.context,
                    resource.supportedMediaTypes,
                    resource.allFiles,
                )
            }
            view.contentDescription = description.ifEmpty { null }
            TooltipCompat.setTooltipText(view, description.ifEmpty { null })
        }

        /** The address a row shows: SAF URIs are formatted cleanly; cloud names its provider and account. */
        fun displayPath(resource: MediaResource): String {
            val friendlyDevice = resource.exchangeDeviceName?.takeIf { it.isNotBlank() }
            val provider = resource.cloudProvider
            return when {
                friendlyDevice != null -> {
                    val folder = exchangeFolderName(resource)
                    "$friendlyDevice / $folder"
                }
                resource.exchangeAccount != null -> exchangeFolderName(resource)
                resource.type != ResourceType.CLOUD || provider == null -> SafHelper.formatDisplayPath(resource.path)
                else -> {
                    val account = resource.accountId?.takeIf { it.isNotEmpty() }
                    if (account != null) "${provider.name} ($account)" else "${provider.name} / ${resource.name}"
                }
            }
        }

        private fun exchangeFolderName(resource: MediaResource): String =
            com.sza.fastmediasorter.utils.SftpPathUtils.parseSftpPath(resource.path)
                ?.remotePath
                ?.trim('/')
                ?.takeIf { it.isNotEmpty() }
                ?: resource.name

        /**
         * A device path says nothing to a person, and a predefined virtual resource has no address at all.
         * Both keep the address in the resource editor; the list names network and cloud addresses only.
         */
        fun showsAddressInList(resource: MediaResource): Boolean =
            resource.type != ResourceType.LOCAL && !VirtualPathUtils.isVirtualPath(resource.path)

        /** The stock description of a virtual collection repeats its name and badge; a typed one stays. */
        fun listComment(context: Context, resource: MediaResource): String? {
            val comment = resource.comment?.takeIf { it.isNotBlank() } ?: return null
            val isStock = VirtualPathUtils.isVirtualPath(resource.path) &&
                STOCK_VIRTUAL_COMMENTS.any { context.getString(it) == comment }
            return comment.takeUnless { isStock }
        }

        private val STOCK_VIRTUAL_COMMENTS = listOf(
            R.string.virtual_comment_recent,
            R.string.virtual_comment_all_music,
            R.string.virtual_comment_all_video,
            R.string.virtual_comment_camera_photos,
            R.string.virtual_comment_all_images,
            R.string.virtual_comment_all_docs,
        )

        /** A shared drive root ("D", "D:") is drawn as a drive, any other shared folder as a folder. */
        @DrawableRes
        internal fun exchangeIconRes(resource: MediaResource): Int =
            if (DRIVE_ROOT.matches(exchangeFolderName(resource))) R.drawable.ic_storage else R.drawable.ic_folder

        private val DRIVE_ROOT = Regex("[A-Za-z][:$]?")

        fun isQuickSlideshowEligible(resource: MediaResource): Boolean =
            resource.profile == ResourceProfile.AUDIO_LIBRARY ||
                resource.profile == ResourceProfile.VIDEO_LIBRARY ||
                resource.profile == ResourceProfile.PHOTO_STORAGE

        // Match indicator text height (~12sp) with slight extra for readability
        @Suppress("DEPRECATION")
        private fun iconSizePxOf(context: android.content.Context): Int =
            (12f * context.resources.displayMetrics.scaledDensity).toInt()

        private fun createIconSpan(
            context: android.content.Context,
            iconRes: Int,
            tintColor: Int,
            sizePx: Int,
        ): CharSequence {
            val drawable = ContextCompat.getDrawable(context, iconRes)?.mutate()
                ?: return ""

            drawable.setBounds(0, 0, sizePx, sizePx)
            DrawableCompat.setTint(drawable, ColorStateList.valueOf(tintColor).defaultColor)

            val builder = SpannableStringBuilder(" ")
            builder.setSpan(ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return builder
        }
    }

    private var isGridMode: Boolean = false
    private var useCompactElements: Boolean = false
    private var selectedResourceId: Long? = null
    private var attachedRecyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (attachedRecyclerView === recyclerView) attachedRecyclerView = null
        super.onDetachedFromRecyclerView(recyclerView)
    }

    /**
     * S4354: the layout manager is the only owner of the column count and it changes on rotation and on
     * the cell-size step, so the row asks it at bind time instead of keeping a copy that could go stale.
     */
    private fun isMultiColumnList(): Boolean =
        (attachedRecyclerView?.layoutManager as? GridLayoutManager)?.let { it.spanCount > 1 } == true

    /** Optional drag listener; when non-null, drag handles become visible. */
    var dragStartListener: DragStartListener? = null

    // S0160: when true, ⋮ button is forced visible on every resource row; inline buttons hidden.
    private var overflowModeEnabled: Boolean = false

    fun setOverflowModeEnabled(enabled: Boolean) {
        if (this.overflowModeEnabled != enabled) {
            this.overflowModeEnabled = enabled
            notifyItemRangeChanged(0, itemCount)
        }
    }

    /** Live-reorder shadow of currentList (ADR-2); reconciled via submitList() in clearView(). */
    private val _items = mutableListOf<MediaResource>()

    override fun submitList(list: List<MediaResource>?) {
        _items.clear()
        if (list != null) _items.addAll(list)
        super.submitList(list)
    }

    /** Moves an item in _items for live animation; commit via submitList() in clearView(). */
    fun moveItem(from: Int, to: Int) {
        // submitList() replaces the shadow mid-drag when the DB emits; a shrunk list leaves stale indices.
        if (from == to || from !in _items.indices || to !in _items.indices) return
        val item = _items.removeAt(from)
        _items.add(to, item)
        notifyItemMoved(from, to)
    }

    /** Returns the current in-memory order after a drag, for persistence in clearView(). */
    fun getDragOrderedList(): List<MediaResource> = _items.toList()

    fun setSelectedResource(resourceId: Long?) {
        if (resourceId == selectedResourceId) return
        val previousId = selectedResourceId
        selectedResourceId = resourceId
        currentList.forEachIndexed { index, resource ->
            if (resource.id == previousId || resource.id == resourceId) {
                notifyItemChanged(index, PAYLOAD_SELECTION)
            }
        }
    }

    fun setViewMode(isGrid: Boolean) {
        if (this.isGridMode != isGrid) {
            this.isGridMode = isGrid
            // Ranged rebind re-resolves item view types on rebind, so the grid/list switch keeps animations
            notifyItemRangeChanged(0, itemCount)
        }
    }

    fun setUseCompactElements(enabled: Boolean) {
        if (this.useCompactElements != enabled) {
            this.useCompactElements = enabled
            notifyItemRangeChanged(0, itemCount)
        }
    }

    // UI-SIZING 1.2 rule 4: ordinary mode gives a card action button the 48dp hit target; compact keeps the
    // declared size, which is larger than 24dp on tablets and must not shrink there.
    private fun cardActionButtonPx(resources: android.content.res.Resources): Int =
        if (useCompactElements) {
            resources.getDimensionPixelSize(R.dimen.item_icon_size_small)
        } else {
            RowTouchTarget.targetPx(resources, compact = false)
        }

    // Only the quick-slideshow icon is a target of its own: any other icon forwards its tap to the row body, and
    // compact mode keeps the declared 24dp floor, so neither grows a hit area.
    private fun quickIconHitAreaPx(resources: android.content.res.Resources, quickEligible: Boolean): Int =
        if (quickEligible && !useCompactElements) RowTouchTarget.targetPx(resources, compact = false) else 0

    // S0727: toggle the per-row "Open in new window" menu entry after construction, so the persisted
    // allowSeparateWindow preference can be applied off the Main thread.
    fun setOpenInNewWindowVisible(visible: Boolean) {
        if (this.isOpenInNewWindowVisible != visible) {
            this.isOpenInNewWindowVisible = visible
            notifyItemRangeChanged(0, itemCount)
        }
    }

    // S0963: toggle the per-row "Open in VR Cinema" entry after construction, mirroring XR availability.
    fun setOpenInVrCinemaVisible(visible: Boolean) {
        if (this.isOpenInVrCinemaVisible != visible) {
            this.isOpenInVrCinemaVisible = visible
            notifyItemRangeChanged(0, itemCount)
        }
    }

    private fun bindDestinationIndicators(
        borderView: View,
        badgeView: android.widget.TextView,
        markView: android.widget.TextView,
        resource: MediaResource,
    ) {
        if (resource.isDestination) {
            borderView.visibility = View.VISIBLE
            val borderDrawable = ContextCompat.getDrawable(
                borderView.context,
                R.drawable.destination_border
            )?.mutate() as? GradientDrawable
            borderDrawable?.setStroke(
                borderView.context.resources.getDimensionPixelSize(R.dimen.destination_border_width),
                resource.destinationColor
            )
            borderView.background = borderDrawable

            markView.visibility = View.VISIBLE
            markView.text = DESTINATION_ARROW

            val order = resource.destinationOrder
            if (order != null) {
                badgeView.visibility = View.VISIBLE
                badgeView.text = (order + 1).toString()
                badgeView.contentDescription = badgeView.context.getString(
                    R.string.main_destination_badge_description,
                    order + 1,
                )
                badgeView.setTextColor(destinationBadgeTextColor(resource.destinationColor))
                badgeView.setTextSize(
                    TypedValue.COMPLEX_UNIT_SP,
                    if (useCompactElements) COMPACT_DETAIL_TEXT_SP else NORMAL_DETAIL_TEXT_SP
                )
                val badgeDrawable = ContextCompat.getDrawable(
                    badgeView.context,
                    R.drawable.badge_destination_background
                )?.mutate()
                if (badgeDrawable is GradientDrawable) {
                    badgeDrawable.setColor(resource.destinationColor)
                } else {
                    badgeDrawable?.setTint(resource.destinationColor)
                }
                badgeView.background = badgeDrawable
            } else {
                badgeView.visibility = View.GONE
            }
        } else {
            borderView.visibility = View.GONE
            badgeView.visibility = View.GONE
            markView.visibility = View.GONE
            markView.text = ""
        }
    }

    private fun bindFileCount(
        view: android.widget.TextView,
        resource: MediaResource,
        hideForFavorites: Boolean,
    ) {
        if (resource.id == FAVORITES_ENTRY_ID) {
            view.text = ""
            view.visibility = if (hideForFavorites) View.GONE else View.VISIBLE
            view.setTypeface(null, Typeface.NORMAL)
        } else if (resource.isExchangeRemoteResource && (hideForFavorites || resource.isFileCountUnknown)) {
            view.visibility = View.VISIBLE
            view.text = if (hideForFavorites) {
                exchangeDriveSubtitle(view.context, resource)
            } else {
                ""
            }
            view.setTypeface(null, Typeface.NORMAL)
        } else {
            view.visibility = View.VISIBLE
            view.text = formatListFileCount(view.context, resource)
            view.setTypeface(
                null,
                if (resource.isFileCountUnknown) Typeface.ITALIC else Typeface.NORMAL
            )
        }
        view.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            if (useCompactElements) COMPACT_DETAIL_TEXT_SP else NORMAL_DETAIL_TEXT_SP
        )
    }

    private fun bindWritableIndicator(view: View, resource: MediaResource) {
        if (shouldShowReadOnlyLock(resource)) {
            view.visibility = View.VISIBLE
            val label = view.context.getString(R.string.cd_resource_read_only)
            view.contentDescription = label
            TooltipCompat.setTooltipText(view, label)
            RowTouchTarget.expandHitArea(view, RowTouchTarget.targetPx(view.resources, useCompactElements))
            view.isClickable = true
            view.isFocusable = true
            view.setOnClickListenerDebounced { onReadOnlyInfoClick?.invoke(resource) }
        } else {
            view.visibility = View.GONE
            TooltipCompat.setTooltipText(view, null)
            RowTouchTarget.expandHitArea(view, 0)
            view.setOnClickListener(null)
            view.isClickable = false
            view.isFocusable = false
        }
    }

    override fun getItemViewType(position: Int) = if (isGridMode) VIEW_TYPE_GRID else VIEW_TYPE_LIST

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == VIEW_TYPE_GRID) {
            val binding = com.sza.fastmediasorter.databinding.ItemResourceGridBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            GridViewHolder(binding)
        } else {
            val binding = ItemResourceBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            ResourceViewHolder(binding)
        }
    }

    // C-213: refresh only the selection visual on a selection change instead of rebinding the whole row.
    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_SELECTION)) {
            val resource = getItem(position)
            when (holder) {
                is GridViewHolder -> holder.applySelectionVisual(resource, selectedResourceId)
                is ResourceViewHolder -> holder.applySelectionVisual(resource, selectedResourceId)
            }
        } else {
            onBindViewHolder(holder, position)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val resource = getItem(position)
        when (holder) {
            is GridViewHolder -> holder.bind(resource, selectedResourceId)
            is ResourceViewHolder -> holder.bind(resource, selectedResourceId)
        }
    }

    inner class GridViewHolder(
        private val binding: com.sza.fastmediasorter.databinding.ItemResourceGridBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        val moreActionsButton: android.view.View get() = binding.btnMoreActions

        init {
            binding.tvResourceName.keepLongestWordOnOneLine(
                binding.root.resources.getDimension(R.dimen.text_size_tiny)
            )
        }

        fun bind(resource: MediaResource, selectedId: Long?) {
            binding.apply {
                tvResourceName.text = resource.name
                // One size for every tile: a size chosen by name length made neighbouring tiles read as
                // different fonts. Only keepLongestWordOnOneLine may shrink a name, and only for a word
                // wider than the tile.
                var textSize = binding.root.context.resources.getDimension(R.dimen.text_size_normal)
                if (useCompactElements) textSize *= 0.8f
                tvResourceName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textSize)

                if (useCompactElements) {
                    val iconSize = (24 * root.resources.displayMetrics.density).toInt()
                    ivResourceTypeIcon.layoutParams.width = iconSize
                    ivResourceTypeIcon.layoutParams.height = iconSize
                    tvMediaTypes.setTextSize(TypedValue.COMPLEX_UNIT_SP, COMPACT_DETAIL_TEXT_SP)
                } else {
                    val iconSize = (40 * root.resources.displayMetrics.density).toInt()
                    ivResourceTypeIcon.layoutParams.width = iconSize
                    ivResourceTypeIcon.layoutParams.height = iconSize
                    tvMediaTypes.setTextSize(TypedValue.COMPLEX_UNIT_SP, NORMAL_DETAIL_TEXT_SP)
                }

                val remoteDrive = resource.isExchangeRemoteResource
                if (remoteDrive) {
                    ivResourceTypeIcon.setImageResource(exchangeIconRes(resource))
                } else {
                    // Set icon using S0034 composer (falls back to legacy type-based icon when no custom icon)
                    ivResourceTypeIcon.setImageDrawable(ResourceIconComposer.compose(root.context, resource))
                }

                val quickEligibleGrid = isQuickSlideshowEligible(resource)
                val iconHitAreaPx = quickIconHitAreaPx(root.resources, quickEligibleGrid)
                RowTouchTarget.expandHitArea(ivResourceTypeIcon, iconHitAreaPx)
                if (quickEligibleGrid) {
                    ivResourceTypeIcon.isClickable = true
                    ivResourceTypeIcon.isFocusable = true
                    ivResourceTypeIcon.foreground = ContextCompat.getDrawable(
                        root.context,
                        R.drawable.ripple_icon_quick_slideshow
                    )
                    ivResourceTypeIcon.contentDescription =
                        root.context.getString(R.string.cd_resource_icon_quick_slideshow)
                    ivResourceTypeIcon.setOnClickListenerDebounced { onIconClick(resource) }
                    ivResourceTypeIcon.background = ContextCompat.getDrawable(
                        root.context,
                        R.drawable.bg_icon_media_storage_frame
                    )
                } else {
                    // Non-library resources: tapping the icon opens the resource in Browse, identical
                    // to tapping the card body. The listener must be set explicitly - setOnClickListener(null)
                    // leaves the view clickable (View.setOnClickListener calls setClickable(true)) with no
                    // handler, so the icon would swallow the tap instead of letting it bubble to the row.
                    ivResourceTypeIcon.isClickable = true
                    ivResourceTypeIcon.isFocusable = false
                    ivResourceTypeIcon.foreground = null
                    ivResourceTypeIcon.background = null
                    ivResourceTypeIcon.setOnClickListenerDebounced { onItemClick(resource) }
                    ivResourceTypeIcon.contentDescription =
                        root.context.getString(R.string.resource_type_icon)
                }

                bindDestinationIndicators(viewDestinationBorder, tvDestinationBadge, tvDestinationMark, resource)
                bindFileCount(tvFileCount, resource, hideForFavorites = true)

                this@GridViewHolder.applySelectionVisual(resource, selectedId)

                // SOURCE-PIN 0.1 rule 1: every protected source says so, destinations included.
                ivPinProtected.isVisible = resource.isPinProtected

                bindWritableIndicator(tvWritableIndicator, resource)

                if (resource.id == FAVORITES_ENTRY_ID || remoteDrive) {
                    tvMediaTypes.text = ""
                    tvMediaTypes.contentDescription = null
                    TooltipCompat.setTooltipText(tvMediaTypes, null)
                } else {
                    tvMediaTypes.text = formatMediaTypes(
                        root.context,
                        resource.supportedMediaTypes,
                        resource.allFiles,
                    )
                    bindMediaTypeDescription(tvMediaTypes, resource)
                }
                root.setOnClickListenerDebounced { onItemClick(resource) }
                root.setOnLongClickListenerDebounced {
                    if (resource.id != -100L) {
                        onItemLongClick(resource)
                        true
                    } else {
                        false
                    }
                }

                // Mouse right-click support (triggers long click action)
                root.setOnGenericMotionListener { _, event ->
                    if (event.action == android.view.MotionEvent.ACTION_BUTTON_PRESS &&
                        event.buttonState == android.view.MotionEvent.BUTTON_SECONDARY
                    ) {
                        if (resource.id != -100L) {
                            onItemLongClick(resource)
                        }
                        true
                    } else {
                        false
                    }
                }

                root.isFocusable = true
                root.isFocusableInTouchMode = false
                bindSelectionOnFocus(resource, root, ivResourceTypeIcon, btnMoreActions, tvWritableIndicator)

                // Drag handle - visible for real resources when drag is wired up.
                // S0488: the pinned All-files row stays first, so it is non-draggable like Favorites (-100L).
                val isDraggable = dragStartListener != null && resource.id != -100L && !resource.isAllFilesPredefined
                ivDragHandle.visibility = if (isDraggable) android.view.View.VISIBLE else android.view.View.GONE
                ivDragHandle.setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        dragStartListener?.onStartDrag(this@GridViewHolder)
                    }
                    false
                }

                // Overflow menu for grid items (S0160).
                // S2644: the tile layout carries no inline action row, so gating this button on
                // overflowModeEnabled left a tile with no action surface at all - on every device and
                // every orientation - and seven of the ten device profile presets ship that setting
                // off. The button is now present for any real resource.
                // S4791: the button is pinned to the bottom-end corner, so the strip that holds the media
                // types must be as tall as the button or it rises over the last line of the name. Set for
                // every tile, the button-less one included, so a recycled holder never keeps a stale height
                // and neighbouring tiles stay one height.
                tvMediaTypes.minHeight = cardActionButtonPx(root.resources)
                if (resource.id == -100L) {
                    btnMoreActions.visibility = android.view.View.GONE
                } else {
                    btnMoreActions.visibility = android.view.View.VISIBLE
                    RowTouchTarget.resize(btnMoreActions, cardActionButtonPx(root.resources))
                    // S0977: the name in the spoken label keeps each card's overflow uniquely targetable by E2E
                    btnMoreActions.contentDescription =
                        btnMoreActions.context.getString(R.string.resource_more_actions_for, resource.name)
                    btnMoreActions.setOnClickListener { view ->
                        val popup = androidx.appcompat.widget.PopupMenu(view.context, view)
                        popup.menuInflater.inflate(R.menu.resource_item_actions, popup.menu)
                        applyActionVisibility(popup.menu, resource, view.context)
                        popup.setForceShowIcon(true)
                        popup.menu.tintIconsFromTheme(view.context)
                        popup.setOnMenuItemClickListener { item -> onActionSelected(item.itemId, resource) }
                        popup.show()
                    }
                }
            }
        }

        // S3247: selection is the row's own state, read by item_focus_selector. Shared by the full
        // bind and the PAYLOAD_SELECTION partial rebind so both produce identical state.
        fun applySelectionVisual(resource: MediaResource, selectedId: Long?) {
            applyRowSelectionState(binding.root, resource.id == selectedId)
            applyUnavailableSurface(binding.rootLayout, resource.isAvailable)
        }
    }

    private fun bindSelectionOnFocus(resource: MediaResource, vararg views: View) {
        val listener = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) onItemFocused(resource)
        }
        views.forEach { it.onFocusChangeListener = listener }
    }

    inner class ResourceViewHolder(
        private val binding: ItemResourceBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        val moreActionsButton: android.view.View get() = binding.btnMoreActions

        private val inlineActionButtons by lazy {
            listOf(binding.btnEdit, binding.btnCopy, binding.btnMoveUp, binding.btnMoveDown, binding.btnDelete)
        }

        init {
            ResourceRowPathPlacementManager(binding).attach()
        }

        fun bind(resource: MediaResource, selectedId: Long?) {
            binding.apply {
                tvResourceName.text = resource.name
                if (useCompactElements) {
                    tvResourceName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                    tvResourcePath.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f)
                    tvResourceComment.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f)
                } else {
                    tvResourceName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
                    tvResourcePath.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                    tvResourceComment.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                }
                if (isMultiColumnList()) {
                    // Half-width cells wrap the address one character per line at the regular size.
                    tvResourcePath.setTextSize(
                        android.util.TypedValue.COMPLEX_UNIT_PX,
                        root.resources.getDimension(R.dimen.item_detail_text_size_tiny)
                    )
                }

                val remoteDrive = resource.isExchangeRemoteResource
                if (remoteDrive || showsAddressInList(resource)) {
                    tvResourcePath.text = if (remoteDrive) {
                        exchangeDriveSubtitle(root.context, resource)
                    } else {
                        displayPath(resource)
                    }
                    tvResourcePath.visibility = android.view.View.VISIBLE
                } else {
                    tvResourcePath.text = ""
                    tvResourcePath.visibility = android.view.View.GONE
                }

                val comment = listComment(root.context, resource)
                if (comment != null) {
                    tvResourceComment.text = comment
                    tvResourceComment.visibility = android.view.View.VISIBLE
                } else {
                    tvResourceComment.visibility = android.view.View.GONE
                }

                tvResourceType.isVisible = !remoteDrive
                if (remoteDrive) {
                    ivResourceTypeIcon.setImageResource(exchangeIconRes(resource))
                } else {
                    tvResourceType.text = sourceLabel(root.context, resource)
                    applySourceChip(tvResourceType, resource)
                    ivResourceTypeIcon.setImageDrawable(ResourceIconComposer.compose(root.context, resource))
                }

                val quickEligibleList = isQuickSlideshowEligible(resource)
                val iconHitAreaPx = quickIconHitAreaPx(root.resources, quickEligibleList)
                RowTouchTarget.expandHitArea(ivResourceTypeIcon, iconHitAreaPx)
                if (quickEligibleList) {
                    ivResourceTypeIcon.isClickable = true
                    ivResourceTypeIcon.isFocusable = true
                    ivResourceTypeIcon.foreground = ContextCompat.getDrawable(
                        root.context,
                        R.drawable.ripple_icon_quick_slideshow
                    )
                    ivResourceTypeIcon.contentDescription =
                        root.context.getString(R.string.cd_resource_icon_quick_slideshow)
                    ivResourceTypeIcon.setOnClickListenerDebounced { onIconClick(resource) }
                    ivResourceTypeIcon.background = ContextCompat.getDrawable(
                        root.context,
                        R.drawable.bg_icon_media_storage_frame
                    )
                } else {
                    // Non-library resources: tapping the icon opens the resource in Browse, identical
                    // to tapping the card body. The listener must be set explicitly - setOnClickListener(null)
                    // leaves the view clickable (View.setOnClickListener calls setClickable(true)) with no
                    // handler, so the icon would swallow the tap instead of letting it bubble to the row.
                    ivResourceTypeIcon.isClickable = true
                    ivResourceTypeIcon.isFocusable = false
                    ivResourceTypeIcon.foreground = null
                    ivResourceTypeIcon.background = null
                    ivResourceTypeIcon.setOnClickListenerDebounced { onItemClick(resource) }
                    ivResourceTypeIcon.contentDescription =
                        root.context.getString(R.string.resource_type_icon)
                }

                bindFileCount(tvFileCount, resource, hideForFavorites = false)

                if (useCompactElements) {
                    tvMediaTypes.setTextSize(TypedValue.COMPLEX_UNIT_SP, COMPACT_DETAIL_TEXT_SP)
                    tvLastSync.setTextSize(TypedValue.COMPLEX_UNIT_SP, COMPACT_DETAIL_TEXT_SP)
                    tvResourceType.setTextSize(TypedValue.COMPLEX_UNIT_SP, COMPACT_DETAIL_TEXT_SP)

                    val p4 = (4 * root.resources.displayMetrics.density).toInt()
                    val p8 = (8 * root.resources.displayMetrics.density).toInt()
                    layoutRowContent.setPadding(p8, p4, p8, p4)

                    val iconSize = (24 * root.resources.displayMetrics.density).toInt()
                    ivResourceTypeIcon.layoutParams.width = iconSize
                    ivResourceTypeIcon.layoutParams.height = iconSize
                } else {
                    tvMediaTypes.setTextSize(TypedValue.COMPLEX_UNIT_SP, NORMAL_DETAIL_TEXT_SP)
                    tvLastSync.setTextSize(TypedValue.COMPLEX_UNIT_SP, NORMAL_DETAIL_TEXT_SP)
                    tvResourceType.setTextSize(TypedValue.COMPLEX_UNIT_SP, NORMAL_DETAIL_TEXT_SP)

                    val paddingH = root.resources.getDimensionPixelSize(R.dimen.item_row_padding_horizontal)
                    val paddingV = root.resources.getDimensionPixelSize(R.dimen.item_row_padding_vertical)
                    layoutRowContent.setPadding(paddingH, paddingV, paddingH, paddingV)

                    val iconSize = root.resources.getDimensionPixelSize(R.dimen.resource_row_icon_size)
                    ivResourceTypeIcon.layoutParams.width = iconSize
                    ivResourceTypeIcon.layoutParams.height = iconSize
                }

                tvMediaTypes.isVisible = !remoteDrive
                if (!remoteDrive) {
                    tvMediaTypes.text = if (resource.id == FAVORITES_ENTRY_ID) {
                        ""
                    } else {
                        formatMediaTypes(root.context, resource.supportedMediaTypes, resource.allFiles)
                    }
                    bindMediaTypeDescription(tvMediaTypes, resource)
                }

                bindDestinationIndicators(viewDestinationBorder, tvDestinationBadge, tvDestinationMark, resource)

                ivPinProtected.isVisible = resource.isPinProtected

                bindWritableIndicator(tvWritableIndicator, resource)

                // S0200 Phase 06: needs-sign-in indicator for Drive resources whose primary account
                // is unbound or stale. Takes priority over the generic isAvailable indicator.
                val driveNeedsSignIn = resource.type == ResourceType.CLOUD &&
                    resource.cloudProvider == com.sza.fastmediasorter.data.cloud.CloudProvider.GOOGLE_DRIVE &&
                    resource.needsSignIn
                // S1861: an unreachable watch is named in words rather than left as an empty folder
                // and a tinted row - the state must read without relying on colour (strategic 3.2).
                val watchOffline = resource.type == ResourceType.WEAR_WATCH && !resource.isAvailable
                when {
                    driveNeedsSignIn -> {
                        tvAvailabilityIndicator.visibility = android.view.View.VISIBLE
                        tvAvailabilityIndicator.text =
                            root.context.getString(R.string.s0200_resource_needs_sign_in_label)
                    }
                    watchOffline -> {
                        tvAvailabilityIndicator.visibility = android.view.View.VISIBLE
                        tvAvailabilityIndicator.text =
                            root.context.getString(R.string.paired_watch_not_connected)
                    }
                    resource.isExchangeRemoteResource -> {
                        tvAvailabilityIndicator.visibility = android.view.View.GONE
                    }
                    else -> {
                        // Restored explicitly: the two branches above overwrite the text, and a
                        // recycled row would otherwise keep their wording for an unrelated resource.
                        tvAvailabilityIndicator.setText(R.string.item_resource_tvAvailabilityIndicator_text)
                        tvAvailabilityIndicator.visibility = if (resource.isAvailable) {
                            android.view.View.GONE
                        } else {
                            android.view.View.VISIBLE
                        }
                    }
                }

                val statusLine = if (remoteDrive) null else formatRemoteStatusLine(root.context, resource)
                if (statusLine != null) {
                    tvLastSync.text = statusLine
                    tvLastSync.visibility = android.view.View.VISIBLE
                } else {
                    tvLastSync.visibility = android.view.View.GONE
                }

                applySelectionVisual(resource, selectedId)
                root.setOnClickListenerDebounced {
                    onItemClick(resource)
                }

                root.setOnLongClickListenerDebounced {
                    if (resource.id != -100L) {
                        onItemLongClick(resource)
                        true
                    } else {
                        false
                    }
                }

                // Mouse right-click support (triggers long click action)
                root.setOnGenericMotionListener { _, event ->
                    if (event.action == android.view.MotionEvent.ACTION_BUTTON_PRESS &&
                        event.buttonState == android.view.MotionEvent.BUTTON_SECONDARY
                    ) {
                        if (resource.id != -100L) {
                            onItemLongClick(resource)
                        }
                        true
                    } else {
                        false
                    }
                }

                root.isFocusable = true
                root.isFocusableInTouchMode = false
                bindSelectionOnFocus(resource, root, ivResourceTypeIcon, btnMoreActions, tvWritableIndicator)

                // Hide actions for Favorites
                if (resource.id == -100L) {
                    btnMoreActions.visibility = android.view.View.GONE
                    layoutInlineActions.visibility = android.view.View.GONE
                    ivDragHandle.visibility = android.view.View.GONE
                } else {
                    val isPredefinedVirtualResource = resource.path in VirtualPathUtils.ALL_VIRTUAL_PATHS

                    val showInlineActions = !overflowModeEnabled &&
                        root.resources.getBoolean(R.bool.is_resource_actions_inline)
                    if (showInlineActions) {
                        layoutInlineActions.visibility = android.view.View.VISIBLE
                        val inlineButtonPx = cardActionButtonPx(root.resources)
                        for (inlineButton in inlineActionButtons) {
                            RowTouchTarget.resize(inlineButton, inlineButtonPx)
                        }
                        btnEdit.setOnClickListenerDebounced { onEditClick(resource) }
                        if (isPredefinedVirtualResource) {
                            btnCopy.visibility = android.view.View.INVISIBLE
                            btnCopy.isClickable = false
                            btnCopy.isFocusable = false
                            btnCopy.importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            btnCopy.setOnClickListener(null)
                        } else {
                            btnCopy.visibility = android.view.View.VISIBLE
                            btnCopy.isClickable = true
                            btnCopy.isFocusable = true
                            btnCopy.importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                            btnCopy.setOnClickListenerDebounced { onCopyFromClick(resource) }
                        }
                        btnMoveUp.setOnClickListenerDebounced { onMoveUpClick(resource) }
                        btnMoveDown.setOnClickListenerDebounced { onMoveDownClick(resource) }
                        btnDelete.setOnClickListenerDebounced { onDeleteClick(resource) }
                    } else {
                        layoutInlineActions.visibility = android.view.View.GONE
                    }

                    // S2644: the overflow is the action catalogue's only surface, so it is present for
                    // every real resource. The inline row carries five of sixteen ResourceMenuAction
                    // entries and is a shortcut beside it, never a replacement: while it replaced the
                    // menu, the other eleven - reconnect among them - had no entry point on a tablet
                    // or on any phone in landscape, and the storage-reach banner sends the user to one
                    // of those eleven.
                    btnMoreActions.visibility = android.view.View.VISIBLE
                    RowTouchTarget.resize(btnMoreActions, cardActionButtonPx(root.resources))
                    // S0977: the name in the spoken label keeps each card's overflow uniquely targetable by E2E
                    btnMoreActions.contentDescription =
                        btnMoreActions.context.getString(R.string.resource_more_actions_for, resource.name)
                    btnMoreActions.setOnClickListenerDebounced { view -> showActionsMenu(view, resource) }

                    // Drag handle - visible for real resources when drag is wired up
                    // S0488: the pinned All-files row stays first, so it is non-draggable.
                    val isDraggable = dragStartListener != null && !resource.isAllFilesPredefined
                    ivDragHandle.visibility = if (isDraggable) android.view.View.VISIBLE else android.view.View.GONE
                    ivDragHandle.setOnTouchListener { _, event ->
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                            dragStartListener?.onStartDrag(this@ResourceViewHolder)
                        }
                        false
                    }
                }
            }
        }

        // S3247: selection is the row's own state, read by item_focus_selector. Shared by the full
        // bind and the PAYLOAD_SELECTION partial rebind.
        fun applySelectionVisual(resource: MediaResource, selectedId: Long?) {
            applyRowSelectionState(binding.root, resource.id == selectedId)
            applyUnavailableSurface(binding.layoutRowContent, resource.isAvailable)
        }
    }

    private class ResourceDiffCallback : DiffUtil.ItemCallback<MediaResource>() {
        override fun areItemsTheSame(oldItem: MediaResource, newItem: MediaResource) = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: MediaResource, newItem: MediaResource) = oldItem == newItem
    }
}

/**
 * S3247: the row's single selection mechanism. `item_focus_selector` keys its selected layer off
 * `state_activated`, while the rest of the app reads `isSelected`, so both flags are set from one
 * place - and nothing paints the root, which is what keeps the focus ring alive on a selected row
 * (`docs/ui/PHONE_UI_COMPONENT_PATTERNS.md` section 2.2).
 */
private fun applyRowSelectionState(root: android.view.View, selected: Boolean) {
    root.isSelected = selected
    root.isActivated = selected
}

/**
 * S3247: an unreachable resource is tinted on the tile surface INSIDE the row, never on the row
 * root, so the state-list drawable above it survives. The wording added by S1861 stays the primary
 * signal; this is only its colour half.
 */
private fun applyUnavailableSurface(surface: android.view.View, isAvailable: Boolean) {
    if (isAvailable) {
        surface.setBackgroundColor(android.graphics.Color.TRANSPARENT)
    } else {
        surface.setBackgroundColor(
            ContextCompat.getColor(surface.context, R.color.unavailable_resource_bg)
        )
    }
}
