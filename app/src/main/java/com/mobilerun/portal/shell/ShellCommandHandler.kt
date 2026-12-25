package com.mobilerun.portal.shell

import org.json.JSONObject

/**
 * Modular command handler registered in [PortalShellServerMain].
 *
 * M3 (or any future shell capability such as `call_*` call-audio engine) can plug directly into
 * [ShellCommandRegistry] by implementing this interface and registering in
 * [PortalShellServerMain.createRegistry] without touching the server loop or auth layer.
 */
interface ShellCommandHandler {
    /** Capability identifier advertised in `ping` / `/pa/shell/status` (e.g. `"virtual_display"`, `"call_audio"`). */
    val capability: String

    /** Command `op` names handled by this module (e.g. `setOf("vd_open", "vd_status", ...)`). */
    val supportedOps: Set<String>

    /** Handle one authenticated JSON command and return a response containing at least `"ok": true|false`. */
    fun handle(op: String, request: JSONObject): JSONObject

    /** Optional status section merged into `ping` responses (e.g. `"virtualDisplay" to statusJson`). */
    fun statusContribution(): Pair<String, Any>? = null

    /** Release any active child processes, sockets, or audio resources on server exit/shutdown. */
    fun shutdown() {}
}

/**
 * Thread-safe dispatcher mapping command `op` strings to registered [ShellCommandHandler] modules.
 */
class ShellCommandRegistry {
    private val handlersByOp = LinkedHashMap<String, ShellCommandHandler>()
    private val handlers = ArrayList<ShellCommandHandler>()

    @Synchronized
    fun register(handler: ShellCommandHandler): ShellCommandRegistry {
        require(handler.capability.isNotBlank()) { "handler capability must not be blank" }
        require(handler.supportedOps.isNotEmpty()) { "handler ${handler.capability} must declare at least one op" }
        for (op in handler.supportedOps) {
            require(op !in RESERVED_CORE_OPS) { "op '$op' is reserved by core shell server" }
            require(!handlersByOp.containsKey(op)) { "duplicate shell op registration: '$op'" }
        }
        handlers.add(handler)
        for (op in handler.supportedOps) {
            handlersByOp[op] = handler
        }
        return this
    }

    @Synchronized
    fun capabilities(): List<String> =
        listOf(CORE_CAPABILITY) + handlers.map { it.capability }.distinct()

    @Synchronized
    fun supportedOps(): Set<String> = RESERVED_CORE_OPS + handlersByOp.keys

    fun dispatch(op: String, request: JSONObject): JSONObject? {
        val handler = synchronized(this) { handlersByOp[op] } ?: return null
        return handler.handle(op, request)
    }

    fun collectStatus(): Map<String, Any> {
        val snapshot = synchronized(this) { handlers.toList() }
        val result = LinkedHashMap<String, Any>()
        for (handler in snapshot) {
            runCatching { handler.statusContribution() }
                .getOrNull()
                ?.let { (key, value) -> result[key] = value }
        }
        return result
    }

    fun shutdownAll() {
        val snapshot = synchronized(this) { handlers.toList() }
        for (handler in snapshot) {
            runCatching { handler.shutdown() }
        }
    }

    companion object {
        const val CORE_CAPABILITY = "core"
        val RESERVED_CORE_OPS = setOf("ping", "exit")
    }
}
