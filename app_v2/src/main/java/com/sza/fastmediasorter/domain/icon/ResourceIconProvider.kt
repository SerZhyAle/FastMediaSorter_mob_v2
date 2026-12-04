package com.sza.fastmediasorter.domain.icon

import android.graphics.drawable.Drawable
import androidx.annotation.DrawableRes
import com.sza.fastmediasorter.domain.model.MediaResource

/**
 * A resource's final icon together with the identity of the picture it shows.
 *
 * [key] must change if and only if [drawable] would render differently. Drawable inherits identity
 * equality, so anything that compares two icons - StateFlow conflation, DiffUtil, a manual
 * last-bound guard - has to compare this key instead of the drawable itself.
 */
data class ResourceIcon(val drawable: Drawable, val key: String)

/**
 * S1289: how a caller outside the UI layer obtains the composed logo of a resource.
 *
 * The composing itself lives in the UI layer, which the domain layer must not import. This role is
 * the seam: the domain declares what it needs, the UI implements it over its own composer.
 */
interface ResourceIconProvider {

    fun iconFor(resource: MediaResource): ResourceIcon

    /**
     * S5038: the theme glyph alone, without the connection badge [iconFor] layers over it, for a caller that
     * loads the drawable itself (the app-launch panel draws the same glyph as the desktop for a virtual resource).
     */
    @DrawableRes
    fun themeIconResFor(resource: MediaResource): Int
}
