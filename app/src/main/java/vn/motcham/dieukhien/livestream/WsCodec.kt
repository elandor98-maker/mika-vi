package vn.motcham.dieukhien.livestream

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * WebSocket RFC 6455 tối thiểu, tự viết, không thư viện ngoài.
 * Chỉ đủ cho server xem trực tiếp: bắt tay, khung binary/text/ping/pong/close.
 *
 * An toàn phía nhận: bắt buộc client mask (đúng RFC), trần kích thước
 * payload, từ chối RSV bits và opcode lạ — client hỏng/độc không làm
 * server cấp phát bộ nhớ vô hạn hay treo luồng đọc.
 */
object WsCodec {

    const val OP_CONTINUATION = 0x0
    const val OP_TEXT = 0x1
    const val OP_BINARY = 0x2
    const val OP_CLOSE = 0x8
    const val OP_PING = 0x9
    const val OP_PONG = 0xA

    class ProtocolException(val closeCode: Int, message: String) : Exception(message)

    class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    fun acceptKey(clientKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((clientKey.trim() + GUID).toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(digest)
    }

    /** Ghi một khung server -> client (không mask). Caller tự khóa luồng ghi. */
    fun writeFrame(out: OutputStream, opcode: Int, payload: ByteArray, offset: Int = 0, length: Int = payload.size) {
        val header = ByteArrayOutputStream(10)
        header.write(0x80 or opcode) // FIN=1, không phân mảnh phía server
        when {
            length < 126 -> header.write(length)
            length <= 0xFFFF -> {
                header.write(126)
                header.write((length ushr 8) and 0xFF)
                header.write(length and 0xFF)
            }
            else -> {
                header.write(127)
                var shift = 56
                while (shift >= 0) {
                    header.write(((length.toLong() ushr shift) and 0xFF).toInt())
                    shift -= 8
                }
            }
        }
        out.write(header.toByteArray())
        out.write(payload, offset, length)
        out.flush()
    }

    /**
     * Đọc một khung client -> server. Ném EOFException khi client đóng,
     * ProtocolException khi vi phạm RFC (caller gửi close rồi ngắt).
     */
    fun readFrame(input: InputStream, maxPayloadBytes: Int): Frame {
        val b0 = readByte(input)
        val b1 = readByte(input)
        val fin = (b0 and 0x80) != 0
        val rsv = b0 and 0x70
        val opcode = b0 and 0x0F
        if (rsv != 0) throw ProtocolException(1002, "RSV bits set")
        if (opcode !in intArrayOf(OP_CONTINUATION, OP_TEXT, OP_BINARY, OP_CLOSE, OP_PING, OP_PONG)) {
            throw ProtocolException(1002, "unknown opcode $opcode")
        }
        val masked = (b1 and 0x80) != 0
        if (!masked) throw ProtocolException(1002, "client frame not masked")
        var length = (b1 and 0x7F).toLong()
        when (length) {
            126L -> length = ((readByte(input) shl 8) or readByte(input)).toLong()
            127L -> {
                length = 0
                repeat(8) { length = (length shl 8) or readByte(input).toLong() }
                if (length < 0) throw ProtocolException(1002, "negative length")
            }
        }
        val isControl = opcode >= 0x8
        if (isControl && (!fin || length > 125)) {
            throw ProtocolException(1002, "bad control frame")
        }
        if (length > maxPayloadBytes) {
            throw ProtocolException(1009, "payload too large: $length")
        }
        val maskKey = ByteArray(4)
        readFully(input, maskKey)
        val payload = ByteArray(length.toInt())
        readFully(input, payload)
        for (i in payload.indices) {
            payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
        }
        return Frame(fin, opcode, payload)
    }

    private fun readByte(input: InputStream): Int {
        val v = input.read()
        if (v < 0) throw EOFException("ws closed")
        return v
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val n = input.read(buffer, offset, buffer.size - offset)
            if (n < 0) throw EOFException("ws closed mid-frame")
            offset += n
        }
    }
}
