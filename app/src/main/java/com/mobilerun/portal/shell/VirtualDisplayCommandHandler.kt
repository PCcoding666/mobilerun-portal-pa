package com.mobilerun.portal.shell

import org.json.JSONObject

/**
 * [ShellCommandHandler] bridging `vd_*` control commands to [LocalVirtualDisplayManager].
 */
class VirtualDisplayCommandHandler(
    private val manager: LocalVirtualDisplayManager,
) : ShellCommandHandler {
    override val capability: String = CAPABILITY

    override val supportedOps: Set<String> = SUPPORTED_OPS

    override fun handle(op: String, request: JSONObject): JSONObject {
        return when (op) {
            OP_OPEN -> {
                val width = if (request.has("width") && !request.isNull("width")) {
                    VirtualDisplayParsers.strictInt(request, "width")
                        ?: return invalidParam("width must be an integer")
                } else {
                    LocalVirtualDisplayManager.DEFAULT_WIDTH
                }
                val height = if (request.has("height") && !request.isNull("height")) {
                    VirtualDisplayParsers.strictInt(request, "height")
                        ?: return invalidParam("height must be an integer")
                } else {
                    LocalVirtualDisplayManager.DEFAULT_HEIGHT
                }
                val dpi = if (request.has("dpi") && !request.isNull("dpi")) {
                    VirtualDisplayParsers.strictInt(request, "dpi")
                        ?: return invalidParam("dpi must be an integer")
                } else {
                    LocalVirtualDisplayManager.DEFAULT_DPI
                }
                val maxSize = if (request.has("maxSize") && !request.isNull("maxSize")) {
                    VirtualDisplayParsers.strictInt(request, "maxSize")
                        ?: return invalidParam("maxSize must be an integer")
                } else {
                    null
                }
                manager.open(width = width, height = height, dpi = dpi, maxSize = maxSize)
            }
            OP_STATUS -> manager.status()
            OP_LAUNCH_APP -> manager.launchApp(request.optString("packageName", ""))
            OP_INPUT -> manager.input(request)
            OP_SCREENSHOT -> manager.screenshot()
            OP_HANDOVER -> manager.handover(request.optString("packageName", ""))
            OP_CLOSE -> manager.close()
            else -> JSONObject().put("ok", false).put("error", "unknown_op")
        }
    }

    override fun statusContribution(): Pair<String, Any> = "virtualDisplay" to manager.status()

    override fun shutdown() {
        manager.close()
    }

    private fun invalidParam(message: String): JSONObject =
        JSONObject()
            .put("ok", false)
            .put("error", "invalid_params")
            .put("message", message)

    companion object {
        const val CAPABILITY = "virtual_display"
        const val OP_OPEN = "vd_open"
        const val OP_STATUS = "vd_status"
        const val OP_LAUNCH_APP = "vd_launch_app"
        const val OP_INPUT = "vd_input"
        const val OP_SCREENSHOT = "vd_screenshot"
        const val OP_HANDOVER = "vd_handover"
        const val OP_CLOSE = "vd_close"

        val SUPPORTED_OPS = setOf(
            OP_OPEN,
            OP_STATUS,
            OP_LAUNCH_APP,
            OP_INPUT,
            OP_SCREENSHOT,
            OP_HANDOVER,
            OP_CLOSE,
        )
    }
}
