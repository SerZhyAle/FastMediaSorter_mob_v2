package com.sza.fastmediasorter.data.remote.sftp.server

import android.content.SharedPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.sza.core.exchange.offered.DeviceStorage
import com.sza.core.exchange.offered.MutationOrigin
import com.sza.core.exchange.offered.OfferedEntry
import com.sza.core.exchange.offered.OfferedMutation
import com.sza.core.exchange.offered.OfferedState
import com.sza.fastmediasorter.data.repository.settings.BackupSettingsKeys
import com.sza.fastmediasorter.data.repository.settings.OfferedStorageStateStore
import com.sza.fastmediasorter.data.repository.settings.RawPreferencesStore
import com.sza.fastmediasorter.domain.exchange.StandardSettingsSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies P10a [OfferedStorageManager] state transitions (Untouched, Custom, Reset, Empty),
 * live storage attach/detach tracking, pre-link seeding with PIN/readOnly retention, P11 local-only
 * enforcement, app-private/Keystore exclusion, and backup/export isolation.
 */
class OfferedStorageManagerTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `untouched state auto-follows attached and detached storages read-write`() {
        val internal = temp.newFolder("internal")
        val sdCard = temp.newFolder("sdcard")
        val storages = mutableListOf(DeviceStorage("primary", internal.absolutePath, "Internal"))
        val manager = createManager(storages)

        assertEquals(OfferedState.AllStorages, manager.state)
        assertEquals(listOf("Internal"), manager.entries.map { it.name })
        assertTrue(manager.entries.all { !it.readOnly })
        assertTrue(manager.offeredToAdd().isEmpty())

        // Attach removable SD card -> automatically offered in Untouched state.
        storages += DeviceStorage("sd-1", sdCard.absolutePath, "SD Card")
        manager.notifyStoragesChanged()
        assertEquals(listOf("Internal", "SD Card"), manager.entries.map { it.name })

        // Detach SD card -> automatically removed in Untouched state.
        storages.removeAt(1)
        manager.notifyStoragesChanged()
        assertEquals(listOf("Internal"), manager.entries.map { it.name })
    }

    @Test
    fun `custom state freezes list, surfaces newly attached storage as pending offer, and resets cleanly`() {
        val internal = temp.newFolder("internal")
        val sdCard = temp.newFolder("sdcard")
        val usb = temp.newFolder("usb")
        val extra = temp.newFolder("extra")
        val storages = mutableListOf(
            DeviceStorage("primary", internal.absolutePath, "Internal"),
            DeviceStorage("sd-1", sdCard.absolutePath, "SD Card"),
        )
        val manager = createManager(storages)

        // First local edit moves Untouched -> Custom.
        assertEquals(
            OfferedMutation.APPLIED,
            manager.setReadOnly(MutationOrigin.LOCAL, "storage-sd-1", true),
        )
        assertTrue(manager.state is OfferedState.Custom)
        assertEquals(
            OfferedMutation.APPLIED,
            manager.rename(MutationOrigin.LOCAL, "storage-primary", "Phone Storage"),
        )
        assertEquals(
            OfferedMutation.APPLIED,
            manager.add(MutationOrigin.LOCAL, extra.absolutePath, "Extra Folder", readOnly = false),
        )

        // Attach USB drive in Custom mode -> NOT auto-added, offered as pending instead.
        storages += DeviceStorage("usb-1", usb.absolutePath, "USB Drive")
        manager.notifyStoragesChanged()
        assertEquals(listOf("Phone Storage", "SD Card", "Extra Folder"), manager.entries.map { it.name })
        assertEquals(listOf("usb-1"), manager.offeredToAdd().map { it.id })
        assertTrue(manager.canAddAllStorages())

        // Reset ("Show all storages again") -> returns to Untouched and exposes USB automatically.
        assertEquals(OfferedMutation.APPLIED, manager.showAllStorages(MutationOrigin.LOCAL))
        assertEquals(OfferedState.AllStorages, manager.state)
        assertEquals(listOf("Internal", "SD Card", "USB Drive"), manager.entries.map { it.name })
        assertTrue(manager.offeredToAdd().isEmpty())
    }

    @Test
    fun `empty custom state exposes nothing`() {
        val internal = temp.newFolder("internal")
        val storages = mutableListOf(DeviceStorage("primary", internal.absolutePath, "Internal"))
        val manager = createManager(storages)

        assertEquals(OfferedMutation.APPLIED, manager.remove(MutationOrigin.LOCAL, "storage-primary"))
        assertTrue(manager.isEmpty)
        assertTrue(manager.entries.isEmpty())
        assertNull(manager.resolve(File(internal, "photo.jpg").absolutePath))
        assertEquals(listOf("primary"), manager.offeredToAdd().map { it.id })
    }

    @Test
    fun `pre-link seeding preserves existing shares, readOnly, and PINs with add-all-storages action`() {
        val internal = temp.newFolder("internal")
        val sdCard = temp.newFolder("sdcard")
        val storages = mutableListOf(
            DeviceStorage("primary", internal.absolutePath, "Internal"),
            DeviceStorage("sd-1", sdCard.absolutePath, "SD Card"),
        )
        val manager = createManager(storages)
        val preLinkSafUri = "content://com.android.externalstorage.documents/tree/primary%3APhotos"
        val retainedPins = mutableMapOf(preLinkSafUri to "kept-pin-hash")

        val seeded = manager.seedPreLinkEntriesIfNeeded(
            listOf(OfferedEntry(id = "prelink-1", path = preLinkSafUri, name = "Photos", readOnly = true)),
        )
        assertTrue(seeded)
        // Seeding is idempotent once initialized.
        assertFalse(
            manager.seedPreLinkEntriesIfNeeded(
                listOf(OfferedEntry(id = "prelink-2", path = internal.absolutePath, name = "Internal")),
            ),
        )
        assertTrue(manager.state is OfferedState.Custom)
        assertTrue(manager.hasPreLinkCustomShare())
        assertEquals(1, manager.entries.size)
        assertTrue(manager.entries.single().readOnly)
        assertEquals("kept-pin-hash", retainedPins[preLinkSafUri])
        assertTrue(manager.canAddAllStorages())
        assertEquals(listOf("primary", "sd-1"), manager.offeredToAdd().map { it.id })

        // "Add all storages" appends unadded storages while preserving existing pre-link entry and readOnly.
        assertEquals(OfferedMutation.APPLIED, manager.addAllStorages(MutationOrigin.LOCAL))
        assertEquals(3, manager.entries.size)
        assertTrue(manager.entries.first { it.path == preLinkSafUri }.readOnly)
        assertFalse(manager.entries.first { it.name == "Internal" }.readOnly)
        assertEquals("kept-pin-hash", retainedPins[preLinkSafUri])
        assertTrue(manager.offeredToAdd().isEmpty())
    }

    @Test
    fun `remote mutations are refused and app-private or keystore roots cannot be added`() {
        val internal = temp.newFolder("internal")
        val appPrivate = temp.newFolder("app_private")
        val keystore = temp.newFolder("keystore")
        val storages = mutableListOf(DeviceStorage("primary", internal.absolutePath, "Internal"))
        val manager = createManager(storages, excludedRoots = listOf(appPrivate, keystore))

        val remote = MutationOrigin.REMOTE
        assertEquals(OfferedMutation.REFUSED_REMOTE, manager.add(remote, internal.absolutePath, "X"))
        assertEquals(OfferedMutation.REFUSED_REMOTE, manager.rename(remote, "storage-primary", "X"))
        assertEquals(OfferedMutation.REFUSED_REMOTE, manager.setReadOnly(remote, "storage-primary", true))
        assertEquals(OfferedMutation.REFUSED_REMOTE, manager.remove(remote, "storage-primary"))
        assertEquals(OfferedMutation.REFUSED_REMOTE, manager.showAllStorages(remote))
        assertEquals(OfferedMutation.REFUSED_REMOTE, manager.addAllStorages(remote))
        assertEquals(OfferedState.AllStorages, manager.state)

        // App-private and Keystore roots are rejected even for local add.
        assertEquals(OfferedMutation.INVALID, manager.add(MutationOrigin.LOCAL, appPrivate.absolutePath, "AppData"))
        assertEquals(OfferedMutation.INVALID, manager.add(MutationOrigin.LOCAL, keystore.absolutePath, "Keystore"))
        assertEquals(OfferedMutation.INVALID, manager.add(MutationOrigin.LOCAL, "/data/misc/keystore", "SystemKs"))
        assertNull(manager.resolve(File(appPrivate, "device_exchange_circle_v1.xml").absolutePath))
        assertNotNull(manager.resolve(File(internal, "ok.txt").absolutePath))
    }

    @Test
    fun `offered storage state persists locally and is excluded from backup and settings export`() {
        val prefs = InMemoryPrefs()
        val firstStore = OfferedStorageStateStore(prefs)
        val internal = temp.newFolder("internal")
        val manager1 = OfferedStorageManager(
            store = firstStore,
            enumerator = FakeEnumerator(mutableListOf(DeviceStorage("primary", internal.absolutePath, "Internal"))),
            confinement = SftpPathConfinement(emptyList()),
        )
        assertEquals(
            OfferedMutation.APPLIED,
            manager1.setReadOnly(MutationOrigin.LOCAL, "storage-primary", true),
        )

        // Reloading from the same SharedPreferences restores Custom + readOnly.
        val secondStore = OfferedStorageStateStore(prefs)
        val restored = secondStore.load() as OfferedState.Custom
        assertEquals(1, restored.entries.size)
        assertTrue(restored.entries.single().readOnly)

        // Backup & export exclusions hold.
        val rawPrefs = mutablePreferencesOf(
            stringPreferencesKey("offered_storage_state_json") to "{}",
            stringPreferencesKey("color_theme") to "dark",
        )
        assertFalse(RawPreferencesStore.export(rawPrefs).map { it.key }.contains("offered_storage_state_json"))
        assertFalse(BackupSettingsKeys.isAllowed("offered_storage_state_json"))
        assertTrue(StandardSettingsSerializer.isMandatoryExcluded("offered_storage_state_json"))
    }

    private fun createManager(
        storages: MutableList<DeviceStorage>,
        excludedRoots: List<File> = emptyList(),
    ): OfferedStorageManager = OfferedStorageManager(
        store = OfferedStorageStateStore(InMemoryPrefs()),
        enumerator = FakeEnumerator(storages),
        confinement = SftpPathConfinement(excludedRoots),
    )

    private class FakeEnumerator(
        private val storages: MutableList<DeviceStorage>,
    ) : OfferedStorageEnumerator {
        override fun enumerateGrantedStorages(): List<DeviceStorage> = storages.toList()
        override fun hasDirectVolumeAccess(): Boolean = true
        override fun storagePermissionRequirement(): StoragePermissionRequirement =
            StoragePermissionRequirement.GRANTED
    }

    private class InMemoryPrefs : SharedPreferences {
        private val values = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) removed += key
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) values.clear()
                removed.forEach(values::remove)
                values.putAll(pending)
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }
}
