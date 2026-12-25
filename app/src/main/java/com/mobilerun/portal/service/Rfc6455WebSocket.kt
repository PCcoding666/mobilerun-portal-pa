package com.mobilerun.portal.service

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal, self-contained RFC 6455 WebSocket server connection layered cleanly on top of
 * [SocketServer]'s existing port 8080 TCP socket.
 */
class Rfc6455WebSocketConnection(
    private val input: InputStream,
    private val output: OutputStream,
    private val maxMessageBytes: Int = MAX_MESSAGE_BYTES,
) {
    sealed class Message {
        data class Text(val text: String) : Message()
        data class Binary(val bytes: ByteArray) : Message()
        data class Close(val code: Int, val reason: String) : Message()
    }

    private val writeLock = Any()
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.get()

    fun sendText(text: String) {
        sendFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    fun sendBinary(data: ByteArray) {
        sendFrame(OPCODE_BINARY, data)
    }

    fun sendPong(payload: ByteArray = EMPTY_BYTES) {
        sendFrame(OPCODE_PONG, payload)
    }

    fun sendClose(code: Int = 1000, reason: String = "") {
        if (!closed.compareAndSet(false, true)) return
        val reasonBytes = reason.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = ((code ushr 8) and 0xFF).toByte()
        payload[1] = (code and 0xFF).toByte()
        System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
        runCatching { writeFrameLocked(OPCODE_CLOSE, payload) }
    }

    /**
     * Reads the next complete WebSocket message (reassembling fragmented frames and answering
     * Ping frames automatically). Returns `null` on clean EOF.
     */
    fun readMessage(): Message? {
        var fragmentedOpcode: Int? = null
        var fragmentBuffer: ByteArrayOutputStream? = null

        while (true) {
            val b0 = input.read()
            if (b0 < 0) return null
            val b1 = input.read()
            if (b1 < 0) return null

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var payloadLen = (b1 and 0x7F).toLong()

            when (payloadLen) {
                126L -> {
                    val hi = readByteOrEof()
                    val lo = readByteOrEof()
                    payloadLen = ((hi shl 8) or lo).toLong()
                }
                127L -> {
                    var len = 0L
                    for (i in 0 until 8) {
                        len = (len shl 8) or readByteOrEof().toLong()
                    }
                    payloadLen = len
                }
            }

            if (payloadLen < 0 || payloadLen > maxMessageBytes) {
                sendClose(1009, "Message too big")
                throw IOException("WebSocket frame too large: $payloadLen")
            }

            val maskKey = if (masked) {
                ByteArray(4).also { readFully(it) }
            } else {
                null
            }

            val payload = ByteArray(payloadLen.toInt())
            if (payload.isNotEmpty()) {
                readFully(payload)
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                    }
                }
            }

            when (opcode) {
                OPCODE_PING -> {
                    sendPong(payload)
                    continue
                }
                OPCODE_PONG -> {
                    continue
                }
                OPCODE_CLOSE -> {
                    val code = if (payload.size >= 2) {
                        ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                    } else {
                        1000
                    }
                    val reason = if (payload.size > 2) {
                        String(payload, 2, payload.size - 2, Charsets.UTF_8)
                    } else {
                        ""
                    }
                    sendClose(code, "")
                    return Message.Close(code, reason)
                }
                OPCODE_TEXT, OPCODE_BINARY -> {
                    if (fin && fragmentedOpcode == null) {
                        return if (opcode == OPCODE_TEXT) {
                            Message.Text(String(payload, Charsets.UTF_8))
                        } else {
                            Message.Binary(payload)
                        }
                    }
                    if (fragmentedOpcode != null) {
                        throw IOException("Unexpected new data frame while fragmented message in progress")
                    }
                    fragmentedOpcode = opcode
                    fragmentBuffer = ByteArrayOutputStream(payload.size).apply { write(payload) }
                }
                OPCODE_CONTINUATION -> {
                    val activeOp = fragmentedOpcode
                        ?: throw IOException("Unexpected continuation frame")
                    val buf = fragmentBuffer!!
                    if (buf.size() + payload.size > maxMessageBytes) {
                        sendClose(1009, "Message too big")
                        throw IOException("Fragmented WebSocket message exceeded $maxMessageBytes bytes")
                    }
                    buf.write(payload)
                    if (fin) {
                        val combined = buf.toByteArray()
                        fragmentedOpcode = null
                        fragmentBuffer = null
                        return if (activeOp == OPCODE_TEXT) {
                            Message.Text(String(combined, Charsets.UTF_8))
                        } else {
                            Message.Binary(combined)
                        }
                    }
                }
                else -> {
                    sendClose(1002, "Unsupported opcode")
                    throw IOException("Unsupported WebSocket opcode: $opcode")
                }
            }
        }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        if (closed.get()) return
        synchronized(writeLock) {
            if (closed.get()) return
            writeFrameLocked(opcode, payload)
        }
    }

    private fun writeFrameLocked(opcode: Int, payload: ByteArray) {
        val len = payload.size
        val header = ByteArrayOutputStream(10)
        header.write(0x80 or (opcode and 0x0F))
        when {
            len <= 125 -> header.write(len)
            len <= 65_535 -> {
                header.write(126)
                header.write((len ushr 8) and 0xFF)
                header.write(len and 0xFF)
            }
            else -> {
                header.write(127)
                val lenLong = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    header.write(((lenLong ushr shift) and 0xFF).toInt())
                }
            }
        }
        output.write(header.toByteArray())
        if (payload.isNotEmpty()) {
            output.write(payload)
        }
        output.flush()
    }

    private fun readByteOrEof(): Int {
        val b = input.read()
        if (b < 0) throw EOFException("Unexpected EOF in WebSocket frame")
        return b
    }

    private fun readFully(target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val n = input.read(target, offset, target.size - offset)
            if (n < 0) throw EOFException("Unexpected EOF while reading WebSocket payload")
            offset += n
        }
    }

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val OPCODE_CONTINUATION = 0x0
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_BINARY = 0x2
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA
        const val MAX_MESSAGE_BYTES = 262_144
        private val EMPTY_BYTES = ByteArray(0)

        fun computeAcceptKey(secWebSocketKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((secWebSocketKey.trim() + WS_GUID).toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }

        fun writeHandshakeResponse(output: OutputStream, secWebSocketKey: String) {
            val acceptKey = computeAcceptKey(secWebSocketKey)
            val response = "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $acceptKey\r\n" +
                "\r\n"
            output.write(response.toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }
}
