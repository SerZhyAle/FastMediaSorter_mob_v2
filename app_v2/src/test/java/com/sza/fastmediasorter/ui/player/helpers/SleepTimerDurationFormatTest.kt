package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

/** The badge and the dialog share this text: units come from resources, a whole hour shows no minutes. */
class SleepTimerDurationFormatTest {

    private val context = mockk<Context>().also {
        every { it.getString(any<Int>(), *anyVararg()) } answers {
            val name = when (firstArg<Int>()) {
                R.string.sleep_timer_minutes -> "min"
                R.string.sleep_timer_hours_only -> "h"
                R.string.sleep_timer_hours -> "h+min"
                else -> "unexpected"
            }
            val formatArgs = invocation.args.drop(1)
                .flatMap { arg -> if (arg is Array<*>) arg.toList() else listOf(arg) }
            "$name:${formatArgs.joinToString(",")}"
        }
    }

    @Test
    fun `every offered duration drops the empty part`() {
        val texts = SleepTimerManager.SLEEP_TIMER_OPTIONS.map { SleepTimerManager.formatDuration(context, it) }

        assertEquals(listOf("min:15", "min:30", "min:45", "h:1", "h+min:1,30", "h:2"), texts)
    }

    @Test
    fun `a countdown keeps both parts between whole hours and minutes below one`() {
        assertEquals("h+min:1,59", SleepTimerManager.formatDuration(context, 119))
        assertEquals("min:59", SleepTimerManager.formatDuration(context, 59))
        assertEquals("min:0", SleepTimerManager.formatDuration(context, 0))
    }
}
