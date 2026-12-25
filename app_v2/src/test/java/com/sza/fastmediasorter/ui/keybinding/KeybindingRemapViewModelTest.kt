package com.sza.fastmediasorter.ui.keybinding

import android.view.KeyEvent
import androidx.fragment.app.Fragment
import com.sza.fastmediasorter.core.xr.VrMediaSectionContract
import com.sza.fastmediasorter.data.input.InputBindingRepository
import com.sza.fastmediasorter.domain.input.BindingSource
import com.sza.fastmediasorter.domain.input.CommandGroup
import com.sza.fastmediasorter.domain.input.InputBinding
import com.sza.fastmediasorter.domain.input.InputTrigger
import com.sza.fastmediasorter.domain.input.usecase.DetectConflictsUseCase
import com.sza.fastmediasorter.domain.input.usecase.ResetAllUseCase
import com.sza.fastmediasorter.domain.input.usecase.ResetBindingUseCase
import com.sza.fastmediasorter.domain.input.usecase.ResetGroupUseCase
import com.sza.fastmediasorter.domain.input.usecase.SetBindingUseCase
import com.sza.fastmediasorter.ui.keybinding.helpers.KeybindingRowLabelFormatter
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeybindingRemapViewModelTest {

    private val app = RuntimeEnvironment.getApplication()
    private val formatter = KeybindingRowLabelFormatter(app)

    private val sampleBindings = listOf(
        InputBinding("playback.pause_play", InputTrigger.Key(KeyEvent.KEYCODE_SPACE, 0), BindingSource.DEFAULT),
        InputBinding(
            "playback.pause_play",
            InputTrigger.GamepadButton(KeyEvent.KEYCODE_BUTTON_A),
            BindingSource.DEFAULT
        ),
        InputBinding("playback.pause_play", InputTrigger.VrEvent(0), BindingSource.DEFAULT),
        InputBinding("navigation.seek_micro_forward", InputTrigger.VrEvent(20), BindingSource.DEFAULT),
        InputBinding("vr.recenter", InputTrigger.VrEvent(10), BindingSource.DEFAULT),
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `non-VR build strips VR triggers from shared rows and hides VR-only commands`() {
        val viewModel = buildViewModel(vrAvailable = false, bindings = sampleBindings)
        val rowsById = viewModel.state.value.rows.associateBy { it.commandId }

        val pausePlay = rowsById["playback.pause_play"]
        assertNotNull(pausePlay)
        assertEquals(setOf("keyboard", "gamepad"), pausePlay!!.bindings.keys)
        assertNull(rowsById["navigation.seek_micro_forward"])
        assertNull(rowsById["vr.recenter"])
    }

    @Test
    fun `non-VR build excludes VR triggers from conflicts and search results`() {
        val conflicting = sampleBindings + InputBinding(
            "navigation.next_file",
            InputTrigger.VrEvent(0),
            BindingSource.DEFAULT,
        )
        val viewModel = buildViewModel(vrAvailable = false, bindings = conflicting)

        assertFalse(viewModel.state.value.bindings.any { it.trigger == InputTrigger.VrEvent(0) })

        viewModel.onFilterChanged("vr")
        assertTrue(viewModel.state.value.rows.none { it.commandId == "playback.pause_play" })
    }

    @Test
    fun `VR-capable build on a phone hides VR-only commands`() {
        val viewModel = buildViewModel(vrAvailable = true, bindings = sampleBindings)

        assertTrue(viewModel.state.value.rows.none { it.commandId == "vr.recenter" })
    }

    @Test
    fun `only groups holding an override are reported as overridden`() {
        val overridden = sampleBindings + InputBinding(
            "navigation.next_file",
            InputTrigger.Key(KeyEvent.KEYCODE_N, 0),
            BindingSource.OVERRIDE,
        )
        val viewModel = buildViewModel(vrAvailable = false, bindings = overridden)

        assertEquals(setOf(CommandGroup.of("navigation.next_file")), viewModel.state.value.overriddenGroups)
    }

    @Test
    fun `VR-capable build preserves VR triggers and VR_ONLY rows`() {
        shadowOf(app.packageManager).setSystemFeature("android.hardware.vr.headtracking", true)
        val viewModel = buildViewModel(vrAvailable = true, bindings = sampleBindings)
        val rowsById = viewModel.state.value.rows.associateBy { it.commandId }

        val pausePlay = rowsById["playback.pause_play"]
        assertNotNull(pausePlay)
        assertEquals(listOf(InputTrigger.VrEvent(0)), pausePlay!!.bindings["vr"])
        assertNotNull(rowsById["navigation.seek_micro_forward"])
        assertNotNull(rowsById["vr.recenter"])
    }

    private fun buildViewModel(
        vrAvailable: Boolean,
        bindings: List<InputBinding>,
    ): KeybindingRemapViewModel {
        val repo = mockk<InputBindingRepository>()
        every { repo.observeResolvedBindings() } returns flowOf(bindings)
        val vrSection = object : VrMediaSectionContract {
            override val isAvailable: Boolean = vrAvailable
            override fun createFragment(): Fragment? = null
        }
        return KeybindingRemapViewModel(
            appContext = app,
            repo = repo,
            setBinding = mockk<SetBindingUseCase>(relaxed = true),
            resetBinding = mockk<ResetBindingUseCase>(relaxed = true),
            resetGroup = mockk<ResetGroupUseCase>(relaxed = true),
            resetAll = mockk<ResetAllUseCase>(relaxed = true),
            detectConflicts = DetectConflictsUseCase(),
            formatter = formatter,
            vrMediaSection = vrSection,
        )
    }
}
