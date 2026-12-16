package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.domain.translation.NoOpTranslationModelStore
import com.sza.fastmediasorter.domain.translation.TranslationModelPrewarmer
import com.sza.fastmediasorter.domain.translation.TranslationModelStore
import com.sza.fastmediasorter.ui.player.helpers.NoOpTextTranslationFacadeFactory
import com.sza.fastmediasorter.ui.player.helpers.NoOpTranslationModelPrewarmer
import com.sza.fastmediasorter.ui.player.helpers.TextTranslationFacadeFactory
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Headset flavors (vr, xr) cannot legally run ML Kit Translation (LicensedDeviceClass.MLKIT_TRANSLATION_ALLOWED),
 * so they omit ML Kit dependencies and bind the no-op translation seam instead.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class TranslationFlavorModule {

    @Binds
    @Singleton
    abstract fun bindTextTranslationFacadeFactory(
        impl: NoOpTextTranslationFacadeFactory
    ): TextTranslationFacadeFactory

    @Binds
    @Singleton
    abstract fun bindTranslationModelPrewarmer(
        impl: NoOpTranslationModelPrewarmer
    ): TranslationModelPrewarmer

    @Binds
    @Singleton
    abstract fun bindTranslationModelStore(
        impl: NoOpTranslationModelStore
    ): TranslationModelStore
}
