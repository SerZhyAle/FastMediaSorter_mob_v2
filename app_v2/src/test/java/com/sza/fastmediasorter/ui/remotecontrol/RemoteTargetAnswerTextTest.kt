package com.sza.fastmediasorter.ui.remotecontrol

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteTargetAnswerText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteTargetAnswerTextTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun `unavailable Windows target includes Windows sign-in hint`() {
        val hint = context.getString(R.string.external_control_unavailable_windows_signin)
        val text = RemoteTargetAnswerText.text(
            context = context,
            outcome = RemoteSendOutcome.ServerRefused("unavailable"),
            targetProduct = "fms-windows",
        )
        assertTrue("expected Windows sign-in hint in '$text'", text.contains(hint))
    }

    @Test
    fun `unavailable Android target omits Windows sign-in hint`() {
        val hint = context.getString(R.string.external_control_unavailable_windows_signin)
        val text = RemoteTargetAnswerText.text(
            context = context,
            outcome = RemoteSendOutcome.ServerRefused("unavailable"),
            targetProduct = "fms-android",
        )
        assertFalse("unexpected Windows sign-in hint for Android in '$text'", text.contains(hint))
    }
}
