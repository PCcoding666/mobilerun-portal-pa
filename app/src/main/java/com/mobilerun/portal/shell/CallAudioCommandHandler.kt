package com.mobilerun.portal.shell

import org.json.JSONObject

/**
 * [ShellCommandHandler] registered on the unified `uid 2000` [PortalShellServerMain] process
 * alongside [VirtualDisplayCommandHandler] (zero second shell daemon).
 */
class CallAudioCommandHandler(
    private val engine: PortalCallAudioEngine,
) : ShellCommandHandler {
    override val capability: String = CAPABILITY

    override val supportedOps: Set<String> = SUPPORTED_OPS

    override fun handle(op: String, request: JSONObject): JSONObject = when (op) {
        OP_START -> engine.start()
        OP_STOP -> engine.stop()
        OP_STATUS -> engine.status()
        else -> JSONObject().put("ok", false).put("error", "unknown_op").put("op", op)
    }

    override fun statusContribution(): Pair<String, Any> = "callAudio" to engine.status()

    override fun shutdown() {
        engine.stop()
    }

    companion object {
        const val CAPABILITY = "call_audio"
        const val OP_START = "call_audio_start"
        const val OP_STOP = "call_audio_stop"
        const val OP_STATUS = "call_audio_status"

        val SUPPORTED_OPS = setOf(
            OP_START,
            OP_STOP,
            OP_STATUS,
        )
    }
}
