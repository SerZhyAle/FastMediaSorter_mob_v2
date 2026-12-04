package com.sza.fastmediasorter.widget

import android.content.Context
import android.graphics.drawable.Icon
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.sza.fastmediasorter.R

/**
 * A glyph for a home-widget image slot that also shows pictures (album art, a stream's favicon).
 *
 * The slot cannot carry a view tint - it would repaint the picture - and the glyph's own theme tint
 * resolves against the launcher's theme, not ours, so a light theme would leave a dark glyph on the
 * dark widget plate. The colour is therefore put on the icon itself, resolved in our process.
 */
object WidgetPlateGlyph {

    fun icon(context: Context, @DrawableRes glyphRes: Int): Icon {
        return Icon.createWithResource(context, glyphRes)
            .setTint(ContextCompat.getColor(context, R.color.white))
    }
}
