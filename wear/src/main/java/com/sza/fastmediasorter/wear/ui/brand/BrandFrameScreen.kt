package com.sza.fastmediasorter.wear.ui.brand

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import coil.compose.AsyncImage
import com.sza.fastmediasorter.wear.R
import com.sza.ui.wear.backdrop.BrandFrameDefaults
import com.sza.ui.wear.backdrop.BrandFrameScreen as KitBrandFrameScreen

/**
 * Thin host adapter supplying localized wordmark, slogan and Coil adaptive launcher icon rendering
 * to `com.sza.ui:wear-kit-backdrop`.
 */
@Composable
fun BrandFrameScreen(onTimeout: () -> Unit) {
    KitBrandFrameScreen(
        wordmark = stringResource(R.string.wear_brand_wordmark),
        slogan = stringResource(R.string.wear_brand_slogan),
        onTimeout = onTimeout
    ) {
        // AsyncImage decodes the <adaptive-icon> through the platform drawable, applying the device mask.
        AsyncImage(
            model = R.mipmap.ic_launcher,
            contentDescription = null,
            modifier = Modifier.size(BrandFrameDefaults.LogoSize)
        )
    }
}
