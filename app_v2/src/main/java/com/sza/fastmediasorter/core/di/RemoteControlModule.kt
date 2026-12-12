package com.sza.fastmediasorter.core.di

import com.sza.fastmediasorter.core.notification.RemoteCommandConsentNotifier
import com.sza.fastmediasorter.data.remotecontrol.DriveCommandTrustStore
import com.sza.fastmediasorter.data.remotecontrol.DriveCommandTrustStoreImpl
import com.sza.fastmediasorter.data.remotecontrol.RemoteControlRepositoryImpl
import com.sza.fastmediasorter.data.remotecontrol.RemoteSentCommandStore
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConsentPrompter
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSentCommandRepository
import com.sza.fastmediasorter.domain.remotecontrol.verbs.CommandsRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceBrightnessRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceDndRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceFlashlightRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceKeepAwakeRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceMediaControlRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceNotifyRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DevicePowerCancelRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceRingRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceScreenshotRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceStatusRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceVolumeGetRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.DeviceVolumeSetRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ExchangeStatusRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.PlaybackNextRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.PlaybackPlayPauseRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.PlaybackPreviousRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.PlaybackStartRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.PlaybackStopRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.QuitRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ResourceListRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ScheduleAddRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ScheduleHistoryRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ScheduleListRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ScheduleRemoveRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ScheduleRunRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ShareAddRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ShareListRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.ShareRemoveRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.StatusRemoteVerb
import com.sza.fastmediasorter.domain.remotecontrol.verbs.VersionRemoteVerb
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import javax.inject.Singleton

/** Flavor source sets contribute their own verbs into the same set; an empty contribution is legal. */
@Module
@InstallIn(SingletonComponent::class)
abstract class RemoteControlModule {
    @Binds
    @Singleton
    abstract fun bindRemoteControlRepository(impl: RemoteControlRepositoryImpl): RemoteControlRepository

    @Binds
    abstract fun bindRemoteConsentPrompter(impl: RemoteCommandConsentNotifier): RemoteConsentPrompter

    @Binds
    @Singleton
    abstract fun bindRemoteSentCommandRepository(impl: RemoteSentCommandStore): RemoteSentCommandRepository

    @Binds
    @Singleton
    abstract fun bindDriveCommandTrustStore(impl: DriveCommandTrustStoreImpl): DriveCommandTrustStore

    @Multibinds
    abstract fun remoteVerbHandlers(): Set<RemoteVerbHandler>

    @Binds
    @IntoSet
    abstract fun bindCommandsVerb(verb: CommandsRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindVersionVerb(verb: VersionRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindStatusVerb(verb: StatusRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindQuitVerb(verb: QuitRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindPlaybackStopVerb(verb: PlaybackStopRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindPlaybackPlayPauseVerb(verb: PlaybackPlayPauseRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindPlaybackNextVerb(verb: PlaybackNextRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindPlaybackPreviousVerb(verb: PlaybackPreviousRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindPlaybackStartVerb(verb: PlaybackStartRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceStatusVerb(verb: DeviceStatusRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceVolumeGetVerb(verb: DeviceVolumeGetRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceVolumeSetVerb(verb: DeviceVolumeSetRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceMediaControlVerb(verb: DeviceMediaControlRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceKeepAwakeVerb(verb: DeviceKeepAwakeRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceBrightnessVerb(verb: DeviceBrightnessRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceDndVerb(verb: DeviceDndRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceFlashlightVerb(verb: DeviceFlashlightRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceRingVerb(verb: DeviceRingRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceNotifyVerb(verb: DeviceNotifyRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDevicePowerCancelVerb(verb: DevicePowerCancelRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindDeviceScreenshotVerb(verb: DeviceScreenshotRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindExchangeStatusVerb(verb: ExchangeStatusRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindResourceListVerb(verb: ResourceListRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindShareListVerb(verb: ShareListRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindShareAddVerb(verb: ShareAddRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindShareRemoveVerb(verb: ShareRemoveRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindScheduleListVerb(verb: ScheduleListRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindScheduleHistoryVerb(verb: ScheduleHistoryRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindScheduleRunVerb(verb: ScheduleRunRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindScheduleAddVerb(verb: ScheduleAddRemoteVerb): RemoteVerbHandler

    @Binds
    @IntoSet
    abstract fun bindScheduleRemoveVerb(verb: ScheduleRemoveRemoteVerb): RemoteVerbHandler
}
