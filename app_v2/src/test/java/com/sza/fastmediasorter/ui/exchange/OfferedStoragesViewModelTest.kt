package com.sza.fastmediasorter.ui.exchange

import android.content.SharedPreferences
import com.sza.core.exchange.offered.DeviceStorage
import com.sza.core.exchange.offered.OfferedEntry
import com.sza.core.exchange.offered.OfferedMutation
import com.sza.fastmediasorter.data.remote.sftp.server.OfferedStorageEnumerator
import com.sza.fastmediasorter.data.remote.sftp.server.OfferedStorageManager
import com.sza.fastmediasorter.data.remote.sftp.server.SftpPathConfinement
import com.sza.fastmediasorter.data.remote.sftp.server.StoragePermissionRequirement
import com.sza.fastmediasorter.data.repository.settings.OfferedStorageStateStore
import com.sza.fastmediasorter.domain.usecase.exchange.ManageOfferedStoragesUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * JVM unit tests for [OfferedStoragesViewModel] covering P10a UI state mapping (Untouched, Custom,
 * NewDriveOffer, Empty, Reset), pre-link Add all drives, local action dispatch, invalid roots,
 * flavor unavailability, and `WINDOW.md` 0.29 section 3 stable element IDs.
 */
class OfferedStoragesViewModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `untouched state lists granted storages with 1-based ids and no custom actions`() {
        val internal = temp.newFolder("internal")
        val sdCard = temp.newFolder("sdcard")
        val storages = mutableListOf(
            DeviceStorage("primary", internal.absolutePath, "Internal"),
            DeviceStorage("sd-1", sdCard.absolutePath, "SD Card"),
        )
        val viewModel = createViewModel(storages)
        val state = viewModel.uiState.value

        assertTrue(state.isAvailable)
        assertFalse(state.isCustom)
        assertFalse(state.isEmpty)
        assertFalse(state.showAddAllDrives)
        assertTrue(state.pendingOffers.isEmpty())
        assertEquals(listOf(1, 2), state.rows.map { it.oneBasedIndex })
        assertEquals(listOf("Internal", "SD Card"), state.rows.map { it.entry.name })
    }

    @Test
    fun `custom edits surface newly attached drive offer without auto-adding and reset restores untouched`() {
        val internal = temp.newFolder("internal")
        val sdCard = temp.newFolder("sdcard")
        val usb = temp.newFolder("usb")
        val extra = temp.newFolder("extra")
        val storages = mutableListOf(
            DeviceStorage("primary", internal.absolutePath, "Internal"),
            DeviceStorage("sd-1", sdCard.absolutePath, "SD Card"),
        )
        val viewModel = createViewModel(storages)

        assertEquals(OfferedMutation.APPLIED, viewModel.setEntryReadOnly("storage-sd-1", true))
        assertEquals(OfferedMutation.APPLIED, viewModel.renameEntry("storage-primary", "Phone"))
        assertEquals(OfferedMutation.APPLIED, viewModel.addFolder(extra.absolutePath, "Camera"))
        assertTrue(viewModel.uiState.value.isCustom)
        assertTrue(viewModel.uiState.value.rows.first { it.entry.id == "storage-sd-1" }.entry.readOnly)

        storages += DeviceStorage("usb-1", usb.absolutePath, "USB Drive")
        viewModel.onStoragesMayHaveChanged()

        val afterAttach = viewModel.uiState.value
        assertEquals(listOf("Phone", "SD Card", "Camera"), afterAttach.rows.map { it.entry.name })
        assertEquals(listOf("usb-1"), afterAttach.pendingOffers.map { it.id })
        assertTrue(afterAttach.showAddAllDrives)

        assertEquals(OfferedMutation.APPLIED, viewModel.showAllStorages())
        val afterReset = viewModel.uiState.value
        assertFalse(afterReset.isCustom)
        assertTrue(afterReset.pendingOffers.isEmpty())
        assertFalse(afterReset.showAddAllDrives)
        assertEquals(listOf("Internal", "SD Card", "USB Drive"), afterReset.rows.map { it.entry.name })
    }

    @Test
    fun `removing every entry reaches empty state and reindexes rows after partial removal`() {
        val internal = temp.newFolder("internal")
        val sdCard = temp.newFolder("sdcard")
        val storages = mutableListOf(
            DeviceStorage("primary", internal.absolutePath, "Internal"),
            DeviceStorage("sd-1", sdCard.absolutePath, "SD Card"),
        )
        val viewModel = createViewModel(storages)

        assertEquals(OfferedMutation.APPLIED, viewModel.removeEntry("storage-primary"))
        val afterFirstRemoval = viewModel.uiState.value
        assertFalse(afterFirstRemoval.isEmpty)
        assertEquals(listOf(1), afterFirstRemoval.rows.map { it.oneBasedIndex })
        assertEquals(listOf("SD Card"), afterFirstRemoval.rows.map { it.entry.name })
        assertEquals(listOf("primary"), afterFirstRemoval.pendingOffers.map { it.id })

        assertEquals(OfferedMutation.APPLIED, viewModel.removeEntry("storage-sd-1"))
        val emptyState = viewModel.uiState.value
        assertTrue(emptyState.isEmpty)
        assertTrue(emptyState.rows.isEmpty())
        assertTrue(emptyState.showAddAllDrives)
    }

    @Test
    fun `pre-link share exposes add-all-drives and preserves existing readOnly entry`() {
        val internal = temp.newFolder("internal")
        val sdCard = temp.newFolder("sdcard")
        val storages = mutableListOf(
            DeviceStorage("primary", internal.absolutePath, "Internal"),
            DeviceStorage("sd-1", sdCard.absolutePath, "SD Card"),
        )
        val manager = createManager(storages)
        val safUri = "content://com.android.externalstorage.documents/tree/primary%3APhotos"
        manager.seedPreLinkEntriesIfNeeded(
            listOf(OfferedEntry(id = "prelink-1", path = safUri, name = "Photos", readOnly = true)),
        )
        val viewModel = OfferedStoragesViewModel(ManageOfferedStoragesUseCase(manager), isServerAvailable = { true })

        val before = viewModel.uiState.value
        assertTrue(before.isCustom)
        assertTrue(before.hasPreLinkShare)
        assertTrue(before.showAddAllDrives)
        assertEquals(listOf("primary", "sd-1"), before.pendingOffers.map { it.id })

        assertEquals(OfferedMutation.APPLIED, viewModel.addAllStorages())
        val after = viewModel.uiState.value
        assertEquals(3, after.rows.size)
        assertTrue(after.rows.first { it.entry.path == safUri }.entry.readOnly)
        assertFalse(after.showAddAllDrives)
        assertTrue(after.pendingOffers.isEmpty())
    }

    @Test
    fun `excluded root and unavailable flavor refuse mutations cleanly`() {
        val internal = temp.newFolder("internal")
        val appPrivate = temp.newFolder("app_private")
        val storages = mutableListOf(DeviceStorage("primary", internal.absolutePath, "Internal"))
        val viewModel = createViewModel(storages, excludedRoots = listOf(appPrivate))
        assertEquals(OfferedMutation.INVALID, viewModel.addFolder(appPrivate.absolutePath, "Secret"))

        val unavailableVm = createViewModel(storages, available = false)
        assertFalse(unavailableVm.uiState.value.isAvailable)
        assertTrue(unavailableVm.uiState.value.rows.isEmpty())
        assertEquals(OfferedMutation.INVALID, unavailableVm.addStorage(storages.single()))
    }

    @Test
    fun `stable element ids match WINDOW contract section 3`() {
        assertEquals("offered-screen", OfferedStorageElementIds.SCREEN)
        assertEquals("offered-list", OfferedStorageElementIds.LIST)
        assertEquals("offered-add-drive", OfferedStorageElementIds.ADD_DRIVE)
        assertEquals("offered-add-folder", OfferedStorageElementIds.ADD_FOLDER)
        assertEquals("offered-add-all-drives", OfferedStorageElementIds.ADD_ALL_DRIVES)
        assertEquals("offered-show-all-storages", OfferedStorageElementIds.SHOW_ALL_STORAGES)
        assertEquals("offered-new-drive-offer", OfferedStorageElementIds.NEW_DRIVE_OFFER)
        assertEquals("offered-empty", OfferedStorageElementIds.EMPTY)
        assertEquals("offered-entry.1", OfferedStorageElementIds.entry(1))
        assertEquals("offered-entry.2.read-only", OfferedStorageElementIds.readOnly(2))
        assertEquals("offered-entry.2.rename", OfferedStorageElementIds.rename(2))
        assertEquals("offered-entry.2.remove", OfferedStorageElementIds.remove(2))
    }

    private fun createViewModel(
        storages: MutableList<DeviceStorage>,
        excludedRoots: List<File> = emptyList(),
        available: Boolean = true,
    ): OfferedStoragesViewModel = OfferedStoragesViewModel(
        manageOfferedStoragesUseCase = ManageOfferedStoragesUseCase(createManager(storages, excludedRoots)),
        isServerAvailable = { available },
    )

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
