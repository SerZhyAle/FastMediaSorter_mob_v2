package com.sza.fastmediasorter.ui.exchange

/**
 * Stable element IDs for "My devices" and "Link a device" (`WINDOW.md` 0.29 section 3 & 4a).
 * An ID never contains device names, accounts, addresses, or localized text.
 */
object MyDevicesElementIds {
    const val MY_DEVICES = "my-devices"
    const val ADD = "my-devices-add"
    const val EMPTY = "my-devices-empty"
    const val UPGRADE_OFFER = "my-devices-upgrade-offer"
    const val DROPPED_OUT = "my-devices-dropped-out"
    const val RELINK = "my-devices-relink"
    const val UPDATE_DEVICE = "my-devices-update-device"
    const val SERVER_UPDATE = "my-devices-server-update"
    const val LOG = "my-devices-log"
    const val OFFERED_SCREEN = "offered-screen"
    const val REMOVE_TITLE = "my-devices-remove-title"
    const val REMOVE_BODY = "my-devices-remove-body"
    const val REMOVE = "my-devices-remove"
    const val REMOVED_DONE = "my-devices-removed-done"

    fun device(oneBasedIndex: Int): String = "my-device.$oneBasedIndex"
    fun openFiles(oneBasedIndex: Int): String = "my-device.$oneBasedIndex.open-files"
    fun control(oneBasedIndex: Int): String = "my-device.$oneBasedIndex.control"
    fun remove(oneBasedIndex: Int): String = "my-device.$oneBasedIndex.remove"
}

/** Stable element IDs for the single-act link screen (`WINDOW.md` 0.29 section 3 & 4a). */
object LinkDeviceElementIds {
    const val SCREEN = "link-screen"
    const val OPT_IN_NOTE = "link-opt-in-note"
    const val QR = "link-qr"
    const val FILE_SAVE = "link-file-save"
    const val FILE_OPEN = "link-file-open"
    const val SAS_PROMPT = "link-sas-prompt"
    const val SAS_CODE = "link-sas-code"
    const val CONFIRM = "link-confirm"
}

/** Stable element IDs for the single Advanced Settings `Access mode` selector (`WINDOW.md` 0.29 section 3 & 4a). */
object AccessModeElementIds {
    const val ACCESS_MODE = "access-mode"
    const val PERSONAL = "access-mode.personal"
    const val STRICT = "access-mode.strict"
    const val NOTE = "access-mode-note"
}
