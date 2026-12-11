package com.sza.fastmediasorter.domain.input

data class InputBinding(
    val commandId: String,
    val trigger: InputTrigger,
    val source: BindingSource
)

enum class BindingSource { DEFAULT, OVERRIDE }

enum class InputSurface {
    PLAYER,
    BROWSER,
    DIALOG,
    VR;

    companion object {
        /**
         * Surface a commandId belongs to, inferred from its namespace prefix. Dispatch and the remap conflict
         * check both use it: commands of different surfaces may share a trigger, commands of one surface may not.
         */
        fun of(commandId: String): InputSurface = when {
            commandId.startsWith("browser.") -> BROWSER
            commandId.startsWith("vr.") -> VR
            else -> PLAYER
        }
    }
}
