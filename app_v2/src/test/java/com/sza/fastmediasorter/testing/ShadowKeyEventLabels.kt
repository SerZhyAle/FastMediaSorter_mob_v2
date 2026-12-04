package com.sza.fastmediasorter.testing

import android.view.KeyEvent
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.lang.reflect.Modifier

/**
 * Answers the native `KeyEvent.nativeKeyCodeToString` that Robolectric 4.16.1 leaves unimplemented, so
 * `KeyEvent.keyCodeToString(62)` gives `KEYCODE_SPACE` as on a device instead of the bare `62`; production
 * code stays unchanged, as with [ShadowAtomicFile]. The names are the platform's own `KEYCODE_*` constants,
 * which is what the device's label table holds. Wired per test with `@Config(shadows = [..])`.
 *
 * A class with a public constructor, not an `object`: Robolectric builds one shadow instance per shadowed
 * `KeyEvent`, although only the static method below is used.
 */
@Suppress("UtilityClassWithPublicConstructor")
@Implements(KeyEvent::class)
class ShadowKeyEventLabels {

    companion object {
        private const val PREFIX = "KEYCODE_"

        private val names: Map<Int, String> by lazy {
            KeyEvent::class.java.fields
                .filter { Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType }
                .filter { it.name.startsWith(PREFIX) }
                .associate { it.getInt(null) to it.name.removePrefix(PREFIX) }
        }

        // Robolectric matches the private static native by name and parameter types.
        @JvmStatic
        @Implementation
        fun nativeKeyCodeToString(keyCode: Int): String? = names[keyCode]
    }
}
