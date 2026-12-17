package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.domain.launcher.LauncherGadgetVisual
import com.sza.fastmediasorter.domain.launcher.LauncherGadgetVisualProvider
import com.sza.fastmediasorter.domain.launcher.LauncherModeContract
import com.sza.fastmediasorter.launcher.LauncherModeContractImpl
import com.sza.fastmediasorter.ui.launcher.gadget.LauncherGadgetRegistry
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * S0404: flavors mounting `src/launcherEnabled/java` (standard / noLegal) ship the home surface,
 * so the capability reports available and resolves the HOME-filter component.
 */
@Module
@InstallIn(SingletonComponent::class)
object LauncherModeModule {

    @Provides
    @Singleton
    fun provideLauncherModeContract(): LauncherModeContract = LauncherModeContractImpl()

    @Provides
    @Singleton
    fun provideLauncherGadgetVisualProvider(
        registry: LauncherGadgetRegistry,
    ): LauncherGadgetVisualProvider = LauncherGadgetVisualProvider { key ->
        registry.byKey(key)?.let { gadget ->
            LauncherGadgetVisual(
                labelRes = gadget.labelRes,
                iconRes = gadget.iconRes,
                iconTintable = gadget.iconTintable,
            )
        }
    }
}
