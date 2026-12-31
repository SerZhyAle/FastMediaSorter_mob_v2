package com.sza.fastmediasorter.ui.exchange.helpers

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.LayerDrawable
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemResourceBinding
import com.sza.fastmediasorter.databinding.ItemResourceGridBinding
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.ui.exchange.LinkDeviceActivity
import com.sza.fastmediasorter.ui.main.ResourceAdapter
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceAndRemoteSentencesTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `offlinePresenceResId maps all six bucket and command-v1 combinations`() {
        assertEquals(
            R.string.exchange_devices_offline_seen_today,
            ExchangeTimeFormatter.offlinePresenceResId(LastSeenBucket.TODAY, supportsCommandV1 = true),
        )
        assertEquals(
            R.string.exchange_devices_offline_seen_yesterday,
            ExchangeTimeFormatter.offlinePresenceResId(LastSeenBucket.YESTERDAY, supportsCommandV1 = true),
        )
        assertEquals(
            R.string.exchange_devices_offline_seen_date,
            ExchangeTimeFormatter.offlinePresenceResId(LastSeenBucket.OTHER_DATE, supportsCommandV1 = true),
        )
        assertEquals(
            R.string.exchange_devices_seen_today,
            ExchangeTimeFormatter.offlinePresenceResId(LastSeenBucket.TODAY, supportsCommandV1 = false),
        )
        assertEquals(
            R.string.exchange_devices_seen_yesterday,
            ExchangeTimeFormatter.offlinePresenceResId(LastSeenBucket.YESTERDAY, supportsCommandV1 = false),
        )
        assertEquals(
            R.string.exchange_devices_seen_date,
            ExchangeTimeFormatter.offlinePresenceResId(LastSeenBucket.OTHER_DATE, supportsCommandV1 = false),
        )
    }

    @Test
    fun `all 13 declared locales define complete whole sentences for today yesterday and date`() {
        val locales = declaredLocales()
        assertEquals(EXPECTED_LOCALE_COUNT, locales.size)

        val problems = mutableListOf<String>()
        for (locale in locales) {
            val dir = valuesDirFor(locale)
            val exchange = parseStrings(File("src/main/res/$dir/$EXCHANGE_XML"))
            for (key in REQUIRED_KEYS) {
                val raw = exchange[key]
                if (raw.isNullOrBlank()) {
                    problems += "$dir/$key: missing or blank"
                    continue
                }
                if (FORBIDDEN_PUNCTUATION.any { raw.contains(it) }) {
                    problems += "$dir/$key: forbidden punctuation in '$raw'"
                }
                val rendered = formatSample(key, raw)
                if (rendered.contains("%1\$s") || rendered.contains("%2\$s")) {
                    problems += "$dir/$key: unformatted placeholder in '$rendered'"
                }
                if (key in TIME_KEYS && !rendered.contains(SAMPLE_TIME)) {
                    problems += "$dir/$key: missing time in '$rendered'"
                }
                if (key in DATE_KEYS && !rendered.contains(SAMPLE_DATE)) {
                    problems += "$dir/$key: missing date in '$rendered'"
                }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `russian offline presence sentences match expected natural wording`() {
        val ru = parseStrings(File("src/main/res/values-ru/$EXCHANGE_XML"))
        assertEquals(
            "Не в сети, был в 00:43 сегодня",
            formatSample("exchange_devices_offline_seen_today", ru.getValue("exchange_devices_offline_seen_today")),
        )
        assertEquals(
            "Не в сети, был в 00:43 вчера",
            formatSample(
                "exchange_devices_offline_seen_yesterday",
                ru.getValue("exchange_devices_offline_seen_yesterday"),
            ),
        )
        assertEquals(
            "Не в сети, был 2026-12-20 в 00:43",
            formatSample("exchange_devices_offline_seen_date", ru.getValue("exchange_devices_offline_seen_date")),
        )
    }

    @Test
    fun `no sentence in this group embeds another phrase in XML across all 13 locales`() {
        val problems = mutableListOf<String>()
        for (locale in declaredLocales()) {
            val dir = valuesDirFor(locale)
            val exchange = parseStrings(File("src/main/res/$dir/$EXCHANGE_XML"))
            val external = parseStrings(File("src/main/res/$dir/$EXTERNAL_CONTROL_XML"))
            val all = exchange + external

            for (outerKey in WHOLE_SENTENCE_KEYS) {
                val outerRaw = all[outerKey] ?: continue
                val outerText = formatSample(outerKey, outerRaw)
                for (bad in FORBIDDEN_ASSEMBLED_PHRASES) {
                    if (outerText.contains(bad, ignoreCase = true)) {
                        problems += "$dir/$outerKey contains assembled phrase '$bad' in '$outerText'"
                    }
                }
                for (stem in DUPLICATE_STEMS) {
                    if (countOccurrences(outerText, stem) > 1) {
                        problems += "$dir/$outerKey repeats '$stem' in '$outerText'"
                    }
                }
            }
            for (legacyKey in listOf("external_control_offline_since", "external_control_last_seen")) {
                val raw = all[legacyKey] ?: continue
                val rendered = String.format(Locale.ROOT, raw, SAMPLE_TIME)
                for (bad in FORBIDDEN_ASSEMBLED_PHRASES) {
                    if (rendered.contains(bad, ignoreCase = true)) {
                        problems += "$dir/$legacyKey contains assembled phrase '$bad' in '$rendered'"
                    }
                }
                if (raw.contains("%2\$s")) {
                    problems += "$dir/$legacyKey must remain a single-argument standalone template"
                }
            }
            val handoverTitle = exchange["link_local_handover_title"]
            val handoverAction = exchange["link_local_handover_action"]
            if (!handoverTitle.isNullOrBlank() && !handoverAction.isNullOrBlank()) {
                val rendered = String.format(Locale.ROOT, handoverAction, SAMPLE_APP_LABEL)
                if (rendered.contains(handoverTitle, ignoreCase = true)) {
                    problems += "$dir/link_local_handover_action embeds link_local_handover_title"
                }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `kotlin call sites never nest last seen phrases and handover resolves app label`() {
        val problems = mutableListOf<String>()
        val sourceRoot = File("src/main/java")
        val nestedCallPattern = Regex(
            """external_control_(?:offline_since|last_seen)[^)]*""" +
                """(?:formatLastSeen|exchange_devices_(?:last_|offline_)?seen_)""",
        )
        sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val text = file.readText(Charsets.UTF_8)
                if (nestedCallPattern.containsMatchIn(text)) {
                    problems += "${file.path}: nests a presence resource inside external_control_*"
                }
                val lines = text.lines()
                for (index in lines.indices) {
                    val line = lines[index]
                    if (line.contains("external_control_offline_since") ||
                        line.contains("external_control_last_seen")
                    ) {
                        val windowEnd = minOf(lines.size, index + CALL_SITE_WINDOW_LINES)
                        val window = lines.subList(index, windowEnd).joinToString(" ")
                        if (window.contains("formatLastSeen(")) {
                            problems += "${file.path}:${index + 1}: passes formatLastSeen into external_control_*"
                        }
                    }
                }
            }
        val linkActivity = File("src/main/java/com/sza/fastmediasorter/ui/exchange/LinkDeviceActivity.kt")
            .readText(Charsets.UTF_8)
        assertFalse(
            "LinkDeviceActivity must resolve applicationInfo label, not candidate.loadLabel",
            linkActivity.contains("candidate.loadLabel("),
        )
        val manifest = File("src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        val handoverBlock = Regex("""CircleLocalHandoverActivity"[^>]*>""").find(manifest)?.value.orEmpty()
        assertFalse(
            "CircleLocalHandoverActivity must not use link_local_handover_title as android:label",
            handoverBlock.contains("@string/link_local_handover_title"),
        )
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `resolvePeerAppLabel returns application label instead of activity button title`() {
        val pm = mockk<PackageManager>()
        val appInfo = ApplicationInfo()
        val activityInfo = mockk<ActivityInfo>()
        activityInfo.packageName = "com.sza.streamsplayer"
        activityInfo.applicationInfo = appInfo
        every { activityInfo.loadLabel(pm) } returns "Связать другое приложение на этом устройстве"
        every { pm.getApplicationLabel(appInfo) } returns "StreamsPlayer"

        val label = LinkDeviceActivity.resolvePeerAppLabel(pm, activityInfo)

        assertEquals("StreamsPlayer", label)
        val action = context.getString(R.string.link_local_handover_action, label)
        assertEquals("Join through StreamsPlayer", action)
        assertFalse(action.contains(context.getString(R.string.link_local_handover_title)))
    }

    @Test
    fun `exchange remote drives show computer and reachability without unknown count or never synced`() {
        val named = sampleExchangeResource(deviceName = "SZAMEDIA", isAvailable = true)
        assertEquals("", ResourceAdapter.formatListFileCount(context, named))
        assertEquals("SZAMEDIA - reachable now", ResourceAdapter.formatRemoteStatusLine(context, named))
        assertEquals(
            "SZAMEDIA - not reachable now",
            ResourceAdapter.formatRemoteStatusLine(context, named.copy(isAvailable = false)),
        )

        val unnamed = sampleExchangeResource(deviceName = null, isAvailable = true)
        assertEquals("", ResourceAdapter.formatListFileCount(context, unnamed))
        assertEquals("Remote device - reachable now", ResourceAdapter.formatRemoteStatusLine(context, unnamed))
        assertEquals(
            "Remote device - not reachable now",
            ResourceAdapter.formatRemoteStatusLine(context, unnamed.copy(isAvailable = false)),
        )

        val plainSmb = MediaResource(
            id = 2L,
            name = "NAS",
            path = "smb://192.168.1.20/share",
            type = ResourceType.SMB,
            fileCount = 0,
            lastSyncDate = null,
        )
        assertEquals(
            context.getString(R.string.file_count_unknown),
            ResourceAdapter.formatListFileCount(context, plainSmb),
        )
        assertEquals(
            context.getString(R.string.never_synced),
            ResourceAdapter.formatRemoteStatusLine(context, plainSmb),
        )
    }

    @Test
    fun `drive row shows one computer and restores regular metadata after recycling`() {
        val themed = ContextThemeWrapper(context, R.style.Theme_FastMediaSorter)
        val row = ItemResourceBinding.inflate(LayoutInflater.from(themed))
        val adapter = ResourceAdapter(
            onItemClick = {},
            onIconClick = {},
            onItemLongClick = {},
            onEditClick = {},
            onCopyFromClick = {},
            onDeleteClick = {},
            onMoveUpClick = {},
            onMoveDownClick = {},
            onMoveToTopClick = {},
            onMoveToBottomClick = {},
        )
        val holder = adapter.ResourceViewHolder(row)
        val drive = sampleExchangeResource("HW11 (FMS Share)", isAvailable = true)
        holder.bind(drive, null)
        assertEquals("C", row.tvResourceName.text.toString())
        assertEquals("HW11, Online", row.tvResourcePath.text.toString())
        assertEquals(View.GONE, row.tvResourceType.visibility)
        assertEquals(View.GONE, row.tvMediaTypes.visibility)
        assertEquals(View.GONE, row.tvLastSync.visibility)
        assertEquals("HW11 (FMS Share) / C", ResourceAdapter.displayPath(drive))

        val ordinary = drive.copy(exchangeAccount = null, exchangeResourceId = null, exchangeDeviceName = null)
        holder.bind(ordinary, null)
        assertEquals(ordinary.path, row.tvResourcePath.text.toString())
        assertEquals(View.VISIBLE, row.tvResourceType.visibility)
        assertEquals(View.VISIBLE, row.tvMediaTypes.visibility)
        assertEquals(View.VISIBLE, row.tvLastSync.visibility)
    }

    @Test
    fun `drive tile matches row subtitle, storage icon and restores regular metadata after recycling`() {
        val themed = ContextThemeWrapper(context, R.style.Theme_FastMediaSorter)
        val row = ItemResourceBinding.inflate(LayoutInflater.from(themed))
        val tile = ItemResourceGridBinding.inflate(LayoutInflater.from(themed))
        val adapter = ResourceAdapter(
            onItemClick = {},
            onIconClick = {},
            onItemLongClick = {},
            onEditClick = {},
            onCopyFromClick = {},
            onDeleteClick = {},
            onMoveUpClick = {},
            onMoveDownClick = {},
            onMoveToTopClick = {},
            onMoveToBottomClick = {},
        )
        val rowHolder = adapter.ResourceViewHolder(row)
        val gridHolder = adapter.GridViewHolder(tile)
        val drive = sampleExchangeResource("HW11 (FMS Share)", isAvailable = true)
            .copy(name = "sys500", iconId = "ico-05-001")
        rowHolder.bind(drive, null)
        gridHolder.bind(drive, null)
        assertEquals("sys500", tile.tvResourceName.text.toString())
        assertEquals("HW11, Online", tile.tvFileCount.text.toString())
        assertEquals(View.VISIBLE, tile.tvFileCount.visibility)
        assertEquals("", tile.tvMediaTypes.text.toString())
        assertEquals(View.VISIBLE, tile.tvMediaTypes.visibility)
        assertNull(tile.tvMediaTypes.contentDescription)
        assertFalse(tile.ivResourceTypeIcon.drawable is LayerDrawable)
        // Every VectorDrawable instance copies its constant state, so the source resource is what can be compared.
        val driveIcon = ResourceAdapter.exchangeIconRes(drive)
        assertEquals(driveIcon, shadowOf(row.ivResourceTypeIcon.drawable).createdFromResId)
        assertEquals(driveIcon, shadowOf(tile.ivResourceTypeIcon.drawable).createdFromResId)

        val secondDrive = drive.copy(
            id = SECOND_DRIVE_ID,
            name = "DEV",
            iconId = "ico-05-002",
            fileCount = COUNTED_DRIVE_FILES,
            lastSyncDate = SAMPLE_SYNC_TIMESTAMP,
            isAvailable = false,
        )
        gridHolder.bind(secondDrive, null)
        assertEquals("DEV", tile.tvResourceName.text.toString())
        assertEquals("HW11, Offline", tile.tvFileCount.text.toString())
        assertEquals("", tile.tvMediaTypes.text.toString())
        assertEquals(driveIcon, shadowOf(tile.ivResourceTypeIcon.drawable).createdFromResId)

        val withdrawnDrive = secondDrive.copy(isAvailable = true, isExchangeWithdrawn = true)
        gridHolder.bind(withdrawnDrive, null)
        assertEquals("HW11 - folder no longer shared", tile.tvFileCount.text.toString())

        val ordinary = drive.copy(
            exchangeAccount = null,
            exchangeResourceId = null,
            exchangeDeviceName = null,
            fileCount = ORDINARY_FILE_COUNT,
            lastSyncDate = SAMPLE_SYNC_TIMESTAMP,
        )
        gridHolder.bind(ordinary, null)
        assertEquals(
            ResourceAdapter.formatListFileCount(themed, ordinary).toString(),
            tile.tvFileCount.text.toString(),
        )
        assertTrue(tile.tvMediaTypes.text.isNotEmpty())
        assertTrue(tile.ivResourceTypeIcon.drawable is LayerDrawable)
    }

    @Test
    fun `drive subtitle keeps custom names and gives withdrawal priority over online status`() {
        val drive = sampleExchangeResource("Studio (Office)", isAvailable = false)
        assertEquals("Studio (Office), Offline", ResourceAdapter.exchangeDriveSubtitle(context, drive))
        val withdrawn = drive.copy(isAvailable = true, isExchangeWithdrawn = true)
        assertEquals(
            "Studio (Office) - folder no longer shared",
            ResourceAdapter.exchangeDriveSubtitle(context, withdrawn),
        )
        val unnamed = drive.copy(exchangeDeviceName = " ")
        assertEquals("Another device, Offline", ResourceAdapter.exchangeDriveSubtitle(context, unnamed))
    }

    private fun sampleExchangeResource(deviceName: String?, isAvailable: Boolean) = MediaResource(
        id = 1L,
        name = "C",
        path = "sftp://192.168.1.110:61422/C",
        type = ResourceType.SFTP,
        fileCount = 0,
        lastSyncDate = null,
        isAvailable = isAvailable,
        exchangeAccount = "srv:8443/u",
        exchangeResourceId = "res-c",
        exchangeDeviceName = deviceName,
    )

    private fun declaredLocales(): List<String> {
        val doc = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(File("src/main/res/xml/locales_config.xml"))
        val nodes = doc.getElementsByTagName("locale")
        return (0 until nodes.length).map { index ->
            nodes.item(index).attributes.getNamedItem("android:name").nodeValue
        }
    }

    private fun valuesDirFor(locale: String): String = when (locale) {
        "en" -> "values"
        "zh-Hans" -> "values-b+zh+Hans"
        else -> "values-$locale"
    }

    private fun parseStrings(file: File): Map<String, String> {
        assertTrue("missing ${file.path}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { index ->
            val node = nodes.item(index)
            node.attributes.getNamedItem("name").nodeValue to unescape(node.textContent)
        }
    }

    private fun unescape(raw: String): String = ESCAPE_PATTERN.replace(raw) { match ->
        if (match.groupValues[1] == "n") "\n" else match.groupValues[1]
    }

    private fun formatSample(key: String, template: String): String = when {
        key in DATE_KEYS -> String.format(Locale.ROOT, template, SAMPLE_DATE, SAMPLE_TIME)
        key in TIME_KEYS -> String.format(Locale.ROOT, template, SAMPLE_TIME)
        key in NAMED_REMOTE_KEYS -> String.format(Locale.ROOT, template, SAMPLE_COMPUTER)
        key in APP_LABEL_KEYS -> String.format(Locale.ROOT, template, SAMPLE_APP_LABEL)
        else -> template
    }

    private fun countOccurrences(haystack: String, needle: String): Int {
        val lower = haystack.lowercase(Locale.ROOT)
        val target = needle.lowercase(Locale.ROOT)
        var count = 0
        var idx = lower.indexOf(target)
        while (idx >= 0) {
            count++
            idx = lower.indexOf(target, idx + target.length)
        }
        return count
    }

    private companion object {
        const val EXPECTED_LOCALE_COUNT = 13
        const val CALL_SITE_WINDOW_LINES = 3
        const val EXCHANGE_XML = "strings_exchange.xml"
        const val EXTERNAL_CONTROL_XML = "strings_external_control.xml"
        const val SAMPLE_TIME = "00:43"
        const val SAMPLE_DATE = "2026-12-20"
        const val SAMPLE_COMPUTER = "SZAMEDIA"
        const val SAMPLE_APP_LABEL = "StreamsPlayer"
        const val SECOND_DRIVE_ID = 2L
        const val COUNTED_DRIVE_FILES = 42
        const val ORDINARY_FILE_COUNT = 6
        const val SAMPLE_SYNC_TIMESTAMP = 1_000L
        val ESCAPE_PATTERN = Regex("""\\(.)""")
        val FORBIDDEN_PUNCTUATION = listOf("...", "\u2026", "\u2014", "\u2013")

        val TIME_KEYS = setOf(
            "exchange_devices_offline_seen_today",
            "exchange_devices_offline_seen_yesterday",
            "exchange_devices_offline_seen_date",
            "exchange_devices_seen_today",
            "exchange_devices_seen_yesterday",
            "exchange_devices_seen_date",
        )
        val DATE_KEYS = setOf(
            "exchange_devices_offline_seen_date",
            "exchange_devices_seen_date",
        )
        val NAMED_REMOTE_KEYS = setOf(
            "exchange_remote_drive_reachable_named",
            "exchange_remote_drive_unreachable_named",
        )
        val APP_LABEL_KEYS = setOf("link_local_handover_action")
        val REQUIRED_KEYS = TIME_KEYS + NAMED_REMOTE_KEYS + APP_LABEL_KEYS + setOf(
            "exchange_remote_drive_reachable",
            "exchange_remote_drive_unreachable",
            "link_local_handover_title",
        )
        val FORBIDDEN_ASSEMBLED_PHRASES = listOf(
            "не в сети с был",
            "в сети с был",
            "в сети: был",
            "не в мережі з був",
            "у мережі з був",
            "в мережі: був",
            "offline since last seen",
            "last seen: last seen",
            "last seen last seen",
        )
        val WHOLE_SENTENCE_KEYS = TIME_KEYS.toList()
        val DUPLICATE_STEMS = listOf(
            "в сети",
            "у мережі",
            "seen",
            "offline",
            "gesehen",
            "visto",
            "آخر ظهور",
            "শেষ দেখা গেছে",
            "在线",
            "ऑफ़लाइन",
            "आखिरी बार",
        )
    }
}
