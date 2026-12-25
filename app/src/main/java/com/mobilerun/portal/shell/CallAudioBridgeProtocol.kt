package com.mobilerun.portal.shell

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Framed binary wire protocol shared between the `uid 2000` [PortalCallAudioEngine]
 * and the app-process `/pa/call/ws` handler over authenticated `127.0.0.1` loopback TCP.
 *
 * Handshake (ASCII lines):
 *   Client -> Engine: `AUTH <bridgeToken>\n`
 *   Engine -> Client: `OK\n` (otherwise socket closes immediately)
 *
 * Framed binary stream after handshake:
 *   `[1 byte frameType][4 bytes big-endian length][length bytes payload]`
 */
object CallAudioBridgeProtocol {
    const val SAMPLE_RATE_HZ = 16_000
    const val CHANNELS = 1
    const val BITS_PER_SAMPLE = 16
    const val FRAME_MS = 20
    const val FRAME_BYTES = 640 // 16000 * 2 * 20 / 1000

    const val FRAME_PCM: Byte = 0x01
    const val FRAME_CLEAR: Byte = 0x02
    const val FRAME_PING: Byte = 0x03
    const val FRAME_PONG: Byte = 0x04

    const val MAX_FRAME_BYTES = 65_536

    data class Frame(val type: Byte, val payload: ByteArray)

    fun readLineAscii(input: InputStream, maxLength: Int = 512): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            if (sb.length >= maxLength) {
                throw IOException("Bridge handshake line exceeded $maxLength bytes")
            }
            sb.append(b.toChar())
        }
    }

    fun writeLineAscii(output: OutputStream, line: String) {
        output.write((line + "\n").toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    fun writeFrame(output: DataOutputStream, type: Byte, payload: ByteArray = EMPTY_BYTES) {
        require(payload.size <= MAX_FRAME_BYTES) { "Frame payload too large: ${payload.size}" }
        output.writeByte(type.toInt())
        output.writeInt(payload.size)
        if (payload.isNotEmpty()) {
            output.write(payload)
        }
        output.flush()
    }

    fun readFrame(input: DataInputStream): Frame? {
        val typeByte = try {
            input.readByte()
        } catch (_: EOFException) {
            return null
        }
        val length = input.readInt()
        if (length < 0 || length > MAX_FRAME_BYTES) {
            throw IOException("Invalid bridge frame length: $length")
        }
        val payload = if (length == 0) {
            EMPTY_BYTES
        } else {
            ByteArray(length).also { input.readFully(it) }
        }
        return Frame(typeByte, payload)
    }

    private val EMPTY_BYTES = ByteArray(0)
}
