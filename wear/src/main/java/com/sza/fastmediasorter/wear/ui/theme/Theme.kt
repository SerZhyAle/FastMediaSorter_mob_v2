package com.sza.fastmediasorter.wear.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import com.sza.fastmediasorter.wear.domain.model.WearColorScheme

/** Thin adapter delegating watch theme setup to `com.sza.ui:wear-kit-core`. */
@Composable
fun WearAppTheme(
    scheme: WearColorScheme = WearColorScheme.DEFAULT,
    content: @Composable () -> Unit
) {
    com.sza.ui.wear.WearAppTheme(
        scheme = scheme.toKitColorScheme(),
        content = content
    )
}

/** Reads the app's own tones. Shaped like `MaterialTheme` so a call site reads the same way. */
object WearAppTheme {

    val colors: WearAppColors
        @Composable
        @ReadOnlyComposable
        get() = com.sza.ui.wear.WearAppTheme.colors
}
