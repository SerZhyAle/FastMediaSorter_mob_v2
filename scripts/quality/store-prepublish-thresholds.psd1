<#
  store-prepublish-thresholds.psd1 (S3364)

  The single home of every store pre-publication threshold the S3364 checks read.
  The check scripts import this file instead of hardcoding the numbers, so a store
  policy change is a data edit here, not a code edit.

  Every entry has a companion line in SourceNotes naming the store page the value
  was read from and the date that page was verified live. The canonical source of
  all of them is the S3363 digest:
  PLAN/S3363_store-prepublish-testing-requirements/research/01__store-prepublish-tools-and-requirements.md
  (public mirror: docs/STORE_PREPUBLISH_TOOLS_AND_REQUIREMENTS.md).

  Update a value only together with its SourceNotes line - a threshold without a
  dated source is a hardcoded number that rots silently.

  Consumed by: assert-wear-phone-identity-parity.ps1, assert-wear-64bit-abi.ps1,
  assert-meta-packaging-limits.ps1.
#>

@{
    # Google Play, Wear OS: apps must target API 35+ from 2026-08-31.
    WearTargetApi          = 35

    # Google Play, Wear OS: 64-bit support becomes mandatory on this date.
    Wear64BitDeadline      = '2026-09-15'

    # Meta VRC packaging: APK size must stay below 1 GB (1073741824 bytes).
    MetaMaxApkBytes        = 1073741824

    # Meta VRC packaging: OBB expansion size must stay below 4 GB (4294967296 bytes).
    MetaMaxObbBytes        = 4294967296

    # Meta VRC packaging: 64-bit native binaries required - the ABI that must be present.
    MetaRequiredAbi        = 'arm64-v8a'

    # Meta VRC packaging: minimum APK signature scheme the store accepts.
    MetaMinSignatureScheme = 'v2'

    # Meta VRC packaging: a Quest target needs the v1 signature beside v2, not v2 alone.
    MetaCompanionSignatureScheme = 'v1'

    # Meta release manifest, 2D panel app (S0555 owner ruling 2026-09-30): SDK bands.
    MetaMinSdkLow          = 29
    MetaMinSdkHigh         = 34
    MetaTargetSdkLow       = 34
    MetaTargetSdkHigh      = 34

    # Meta release manifest: the com.oculus.supportedDevices value the listing declares.
    MetaSupportedDevices   = 'quest2|questpro|quest3|quest3s'

    # Permissions whose presence as uses-permission fails the upload, bare names as Meta prints them.
    MetaProhibitedPermissions = @(
        'ACCEPT_HANDOVER', 'ACCESS_BACKGROUND_LOCATION', 'ACCESS_CHECKIN_PROPERTIES', 'ACCESS_LOCATION_EXTRA_COMMANDS',
        'ACCESS_NOTIFICATION_POLICY', 'ACCOUNT_MANAGER', 'ACTIVITY_RECOGNITION', 'ADD_VOICEMAIL',
        'ANSWER_PHONE_CALLS', 'BIND_ACCESSIBILITY_SERVICE', 'BIND_APPWIDGET', 'BIND_AUTOFILL_SERVICE',
        'BIND_CALL_REDIRECTION_SERVICE', 'BIND_CARRIER_MESSAGING_CLIENT_SERVICE', 'BIND_CARRIER_MESSAGING_SERVICE', 'BIND_CARRIER_SERVICES',
        'BIND_CHOOSER_TARGET_SERVICE', 'BIND_CONDITION_PROVIDER_SERVICE', 'BIND_CONTROLS', 'BIND_DEVICE_ADMIN',
        'BIND_DREAM_SERVICE', 'BIND_INCALL_SERVICE', 'BIND_INPUT_METHOD', 'BIND_MIDI_DEVICE_SERVICE',
        'BIND_NFC_SERVICE', 'BIND_NOTIFICATION_LISTENER_SERVICE', 'BIND_PRINT_SERVICE', 'BIND_QUICK_ACCESS_WALLET_SERVICE',
        'BIND_QUICK_SETTINGS_TILE', 'BIND_REMOTEVIEWS', 'BIND_SCREENING_SERVICE', 'BIND_TELECOM_CONNECTION_SERVICE',
        'BIND_TEXT_SERVICE', 'BIND_TV_INPUT', 'BIND_VISUAL_VOICEMAIL_SERVICE', 'BIND_VOICE_INTERACTION',
        'BIND_VR_LISTENER_SERVICE', 'BIND_WALLPAPER', 'BLUETOOTH_PRIVILEGED', 'BODY_SENSORS',
        'BROADCAST_PACKAGE_REMOVED', 'BROADCAST_SMS', 'BROADCAST_WAP_PUSH', 'CALL_PHONE',
        'CALL_PRIVILEGED', 'CAPTURE_AUDIO_OUTPUT', 'CHANGE_COMPONENT_ENABLED_STATE', 'CHANGE_CONFIGURATION',
        'CLEAR_APP_CACHE', 'CONTROL_LOCATION_UPDATES', 'DELETE_CACHE_FILES', 'DELETE_PACKAGES',
        'DIAGNOSTIC', 'DUMP', 'FACTORY_TEST', 'GET_ACCOUNTS',
        'GET_ACCOUNTS_PRIVILEGED', 'INSTALL_LOCATION_PROVIDER', 'INSTALL_PACKAGES', 'INSTANT_APP_FOREGROUND_SERVICE',
        'LOADER_USAGE_STATS', 'LOCATION_HARDWARE', 'MANAGE_DOCUMENTS', 'MANAGE_MEDIA',
        'MANAGE_ONGOING_CALLS', 'MASTER_CLEAR', 'MEDIA_CONTENT_CONTROL', 'MODIFY_PHONE_STATE',
        'MOUNT_FORMAT_FILESYSTEMS', 'MOUNT_UNMOUNT_FILESYSTEMS', 'PACKAGE_USAGE_STATS', 'PROCESS_OUTGOING_CALLS',
        'QUERY_ALL_PACKAGES', 'READ_CALENDAR', 'READ_CALL_LOG', 'READ_CONTACTS',
        'READ_INPUT_STATE', 'READ_LOGS', 'READ_PHONE_NUMBERS', 'READ_PHONE_STATE',
        'READ_PRECISE_PHONE_STATE', 'READ_SMS', 'READ_VOICEMAIL', 'REBOOT',
        'RECEIVE_MMS', 'RECEIVE_SMS', 'RECEIVE_WAP_PUSH', 'REQUEST_DELETE_PACKAGES',
        'REQUEST_INSTALL_PACKAGES', 'SEND_RESPOND_VIA_MESSAGE', 'SEND_SMS', 'SET_ALWAYS_FINISH',
        'SET_ANIMATION_SCALE', 'SET_DEBUG_APP', 'SET_PROCESS_LIMIT', 'SET_TIME',
        'SET_TIME_ZONE', 'SIGNAL_PERSISTENT_PROCESSES', 'SMS_FINANCIAL_TRANSACTIONS', 'START_FOREGROUND_SERVICES_FROM_BACKGROUND',
        'START_VIEW_PERMISSION_USAGE', 'STATUS_BAR', 'SYSTEM_ALERT_WINDOW', 'UNINSTALL_SHORTCUT',
        'UPDATE_DEVICE_STATS', 'USB_CAMERA', 'USE_ICC_AUTH_WITH_DEVICE_IDENTIFIER', 'USE_SIP',
        'UWB_RANGING', 'WRITE_APN_SETTINGS', 'WRITE_CALENDAR', 'WRITE_CALL_LOG',
        'WRITE_CONTACTS', 'WRITE_GSERVICES', 'WRITE_SECURE_SETTINGS', 'WRITE_SETTINGS',
        'WRITE_VOICEMAIL'
    )

    # Refused by Meta's uploader although its page does not list them.
    MetaUploaderRefusedPermissions = @('EXPAND_STATUS_BAR')

    SourceNotes = @{
        WearTargetApi          = 'Wear target API 35+ from 2026-08-31 - Wear OS quality page https://developer.android.com/docs/quality-guidelines/wear-app-quality (page 2026-08-06) and Play target API policy https://support.google.com/googleplay/android-developer/answer/11926878 [Verified 2026-09-21]'
        Wear64BitDeadline      = 'Wear OS 64-bit support mandatory from 2026-09-15 - Wear OS quality page https://developer.android.com/docs/quality-guidelines/wear-app-quality (page 2026-08-06) [Verified 2026-09-21]'
        MetaMaxApkBytes        = 'APK below 1 GB - Meta VRC master page https://developers.meta.com/horizon/resources/publish-quest-req (page 2026-08-19) [Verified 2026-09-21]'
        MetaMaxObbBytes        = 'OBB below 4 GB - Meta VRC master page https://developers.meta.com/horizon/resources/publish-quest-req (page 2026-08-19) [Verified 2026-09-21]'
        MetaRequiredAbi        = '64-bit binaries required - Meta VRC master page https://developers.meta.com/horizon/resources/publish-quest-req (page 2026-08-19) [Verified 2026-09-21]'
        MetaMinSignatureScheme = 'APK signature scheme v2 - Meta VRC master page https://developers.meta.com/horizon/resources/publish-quest-req (page 2026-08-19) [Verified 2026-09-21]'
        MetaCompanionSignatureScheme = 'Quest target signs v2 and v1 - publish-mobile-app-signing per-device table, quoted in PLAN/S0555_publish-vr-app-meta-store/research/02__meta-requirements-refresh-2026-09.md section 3 [Verified 2026-09-10]'
        MetaMinSdkLow          = '2D panel app minSdk 29-34 - https://developers.meta.com/horizon/resources/publish-mobile-manifest/ (page 2026-08-31) [Verified 2026-09-30]'
        MetaMinSdkHigh         = '2D panel app minSdk 29-34 - https://developers.meta.com/horizon/resources/publish-mobile-manifest/ (page 2026-08-31) [Verified 2026-09-30]'
        MetaTargetSdkLow       = 'Only a 2D-only app may target above 34 and this app has an immersive mode - https://developers.meta.com/horizon/resources/publish-mobile-manifest/ (page 2026-11-30) [Verified 2026-12-13]'
        MetaTargetSdkHigh      = 'Only a 2D-only app may target above 34 and this app has an immersive mode - https://developers.meta.com/horizon/resources/publish-mobile-manifest/ (page 2026-11-30) [Verified 2026-12-13]'
        MetaProhibitedPermissions = 'Upload fails when one is requested - https://developers.meta.com/horizon/resources/permissions-prohibited/ (page 2025-04-30, 117 names) [Verified 2026-12-13]'
        MetaUploaderRefusedPermissions = 'Refused by ovr-platform-util 208 on 2026-10-01 [Verified 2026-10-01]'
        MetaSupportedDevices   = 'Owner ruling 2026-07-07 (all four models); token spelling from https://developers.meta.com/horizon/resources/publish-mobile-manifest/ (page 2026-08-31) [Verified 2026-09-30]'
    }
}
