package com.sza.fastmediasorter.core.di

import com.sza.fastmediasorter.core.notification.DeviceQuestionNotifier
import com.sza.fastmediasorter.data.remotecontrol.DeviceQuestionStore
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionPresenter
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceAskCancelRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceAskRemoteVerb
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/** `device ask` and `device ask-cancel` of REMOTE-CONTROL rule 30, beside the verbs of [RemoteControlModule]. */
@Module
@InstallIn(SingletonComponent::class)
abstract class DeviceQuestionModule {
    @Binds
    abstract fun bindDeviceQuestionPresenter(impl: DeviceQuestionNotifier): DeviceQuestionPresenter

    @Binds
    abstract fun bindDeviceQuestionRepository(impl: DeviceQuestionStore): DeviceQuestionRepository

    @Binds
    @IntoSet
    abstract fun bindDeviceAskVerb(verb: DeviceAskRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceAskCancelVerb(verb: DeviceAskCancelRemoteVerb): RemoteVerbHandler
}
