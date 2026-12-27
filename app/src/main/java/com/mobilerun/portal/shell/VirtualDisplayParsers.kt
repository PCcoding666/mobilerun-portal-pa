package com.mobilerun.portal.shell

import org.json.JSONObject

/**
 * Pure-JVM parsers and strict input validators for the `uid 2000` local virtual display manager.
 * Mirrors the battle-tested rules in `personal-agent/scripts/mobile/virtual_display.py`.
 */
object VirtualDisplayParsers {
    private val NEW_DISPLAY_REGEX = Regex("""New display: \S+ \(id=(\d+)\)""")
    private val SCRCPY_SURFACE_REGEX = Regex(
        """^Display (\d+) \(Virtual display\): displayName="scrcpy"""",
        RegexOption.MULTILINE,
    )
    private val ROOT_TASK_REGEX = Regex("""^\s*RootTask id=(\d+)\b.*\bdisplayId=(-?\d+)""")
    private val PACKAGE_NAME_REGEX = Regex("""^[A-Za-z0-9_.]+$""")
    private val COMPONENT_NAME_REGEX = Regex("""^[A-Za-z0-9_.]+/[A-Za-z0-9_.\$]+$""")

    private const val MIN_WIDTH = 320
    private const val MAX_WIDTH = 2560
    private const val MIN_HEIGHT = 480
    private const val MAX_HEIGHT = 4096
    private const val MIN_DPI = 120
    private const val MAX_DPI = 640
    private const val MIN_MAX_SIZE = 320
    private const val MAX_MAX_SIZE = 4096
    private const val MAX_COORD = 10_000
    private const val MIN_SWIPE_MS = 1
    private const val MAX_SWIPE_MS = 10_000
    private const val MAX_KEYCODE = 1_000

    fun parseNewDisplayId(logText: String?): Int? {
        if (logText.isNullOrEmpty()) return null
        val id = NEW_DISPLAY_REGEX.find(logText)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return id.takeIf { it >= 1 }
    }

    /**
     * Parses the unique SurfaceFlinger display ID (`screencap -p -d <surfaceId>`) for `"scrcpy"`.
     * Returns an unsigned 64-bit decimal string (since Android 16 SurfaceFlinger virtual display
     * IDs frequently set bit 63, e.g. `11529215049000078481`, overflowing signed 64-bit [Long]).
     * Returns null when 0 or >1 scrcpy virtual displays exist to avoid capturing the wrong surface.
     */
    fun parseScrcpySurfaceId(dumpsysOutput: String?): String? {
        if (dumpsysOutput.isNullOrEmpty()) return null
        val matches = SCRCPY_SURFACE_REGEX.findAll(dumpsysOutput).toList()
        if (matches.size != 1) return null
        val raw = matches[0].groupValues[1]
        return raw.takeIf { it.toULongOrNull() != null }
    }

    /**
     * Extracts `RootTask id` entries currently hosted on [displayId] that contain tasks belonging
     * to [packageName], from `am stack list` output.
     */
    fun parseRootTasks(stackList: String?, displayId: Int, packageName: String): List<Int> {
        if (stackList.isNullOrEmpty() || !isValidPackageName(packageName)) return emptyList()
        val taskRegex = Regex("""^\s*taskId=\d+: ${Regex.escape(packageName)}/""")
        val found = ArrayList<Int>()
        var currentRootTask: Int? = null
        for (line in stackList.lineSequence()) {
            val rootMatch = ROOT_TASK_REGEX.find(line)
            if (rootMatch != null) {
                val rootId = rootMatch.groupValues[1].toIntOrNull()
                val lineDisplayId = rootMatch.groupValues[2].toIntOrNull()
                currentRootTask = if (rootId != null && lineDisplayId == displayId) rootId else null
            } else if (currentRootTask != null && taskRegex.containsMatchIn(line)) {
                if (currentRootTask !in found) found.add(currentRootTask)
            }
        }
        return found
    }

    fun parseResolvedComponent(output: String?): String? {
        if (output.isNullOrBlank()) return null
        val candidate = output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .lastOrNull() ?: return null
        return candidate.takeIf { COMPONENT_NAME_REGEX.matches(it) }
    }

    data class ScrcpyAssetMeta(val version: String, val sha256: String)

    fun parseScrcpyVersionMeta(text: String?): ScrcpyAssetMeta? {
        if (text.isNullOrBlank()) return null
        var version: String? = null
        var sha256: String? = null
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val idx = line.indexOf('=')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            when (key) {
                "version" -> version = value
                "sha256" -> sha256 = value.lowercase()
            }
        }
        if (version.isNullOrBlank() || sha256.isNullOrBlank()) return null
        if (!version.matches(Regex("""^\d+(?:\.\d+)+$"""))) return null
        if (!sha256.matches(Regex("""^[0-9a-f]{64}$"""))) return null
        return ScrcpyAssetMeta(version = version, sha256 = sha256)
    }

    fun isValidPackageName(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty() || packageName.length > 255) return false
        if (packageName.startsWith('.') || packageName.endsWith('.') || packageName.contains("..")) return false
        return PACKAGE_NAME_REGEX.matches(packageName)
    }

    fun isValidDisplayConfig(width: Int, height: Int, dpi: Int, maxSize: Int? = null): Boolean {
        if (width !in MIN_WIDTH..MAX_WIDTH || width % 2 != 0) return false
        if (height !in MIN_HEIGHT..MAX_HEIGHT || height % 2 != 0) return false
        if (dpi !in MIN_DPI..MAX_DPI) return false
        if (maxSize != null && (maxSize !in MIN_MAX_SIZE..MAX_MAX_SIZE || maxSize % 2 != 0)) return false
        return true
    }

    fun isValidCoordinate(value: Int): Boolean = value in 0..MAX_COORD

    fun isValidSwipeDuration(durationMs: Int): Boolean = durationMs in MIN_SWIPE_MS..MAX_SWIPE_MS

    fun isValidKeyCode(keyCode: Int): Boolean = keyCode in 0..MAX_KEYCODE

    fun hasPngMagic(bytes: ByteArray?): Boolean =
        bytes != null &&
            bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()

    /**
     * Reads a strict integer value from [json], rejecting booleans, strings, floats, and missing keys.
     */
    fun strictInt(json: JSONObject, key: String): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        return when (val raw = json.get(key)) {
            is Int -> raw
            is Long -> raw.toInt().takeIf { it.toLong() == raw }
            else -> null
        }
    }
}
