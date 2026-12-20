package com.mobilerun.portal.service

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** Private protocol over the existing authenticated Portal connection. */
internal object LiveState {
    const val PATH = "/pa/live-state"
    private val route = Regex("""/pa/live-state\?display=([1-9]\d{0,8})""")
    fun display(path: String): Int? = route.matchEntire(path)?.groupValues?.get(1)?.toIntOrNull()

    fun encode(json: String): ByteArray {
        val buffer = ByteArrayOutputStream()
        GZIPOutputStream(buffer, 16384).use { it.write(json.toByteArray(Charsets.UTF_8)) }
        return buffer.toByteArray()
    }
}
