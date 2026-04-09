package com.example.androidmannyvision

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Parses MDSP wire frames per instructions.md.
 * Payload length is **big-endian** (network byte order).
 */
class PacketParser {

    private val buffer = ByteArrayOutputStream()

    fun append(data: ByteArray, offset: Int = 0, length: Int = data.size): List<MdspPacket> {
        require(offset >= 0 && length >= 0 && offset + length <= data.size)
        buffer.write(data, offset, length)
        return drain()
    }

    fun reset() {
        buffer.reset()
    }

    private fun drain(): List<MdspPacket> {
        val raw = buffer.toByteArray()
        buffer.reset()

        val out = mutableListOf<MdspPacket>()
        var i = 0
        while (i < raw.size) {
            val magicIdx = indexOfMagic(raw, i)
            if (magicIdx < 0) {
                // incomplete magic — keep tail for next append
                buffer.write(raw, i, raw.size - i)
                break
            }
            val headerEnd = magicIdx + HEADER_SIZE
            if (headerEnd > raw.size) {
                buffer.write(raw, magicIdx, raw.size - magicIdx)
                break
            }
            val version = raw[magicIdx + 4].toInt() and 0xFF
            val type = raw[magicIdx + 5].toInt() and 0xFF
            val payloadLen = readBe32(raw, magicIdx + 6)
            if (payloadLen < 0 || payloadLen > MAX_PAYLOAD) {
                // resync: skip one byte after magic start and continue
                i = magicIdx + 1
                continue
            }
            val packetEnd = headerEnd + payloadLen
            if (packetEnd > raw.size) {
                buffer.write(raw, magicIdx, raw.size - magicIdx)
                break
            }
            val payload = raw.copyOfRange(headerEnd, packetEnd)
            out += MdspPacket(version, type, payload)
            i = packetEnd
        }
        return out
    }

    companion object {
        const val HEADER_SIZE = 10
        const val MAX_PAYLOAD = 16 * 1024 * 1024

        private val MAGIC = byteArrayOf(0x4D, 0x44, 0x53, 0x50) // "MDSP"

        fun indexOfMagic(raw: ByteArray, from: Int): Int {
            for (j in from..raw.size - MAGIC.size) {
                if (raw[j] == MAGIC[0] &&
                    raw[j + 1] == MAGIC[1] &&
                    raw[j + 2] == MAGIC[2] &&
                    raw[j + 3] == MAGIC[3]
                ) {
                    return j
                }
            }
            return -1
        }

        fun readBe32(raw: ByteArray, offset: Int): Int {
            return ((raw[offset].toInt() and 0xFF) shl 24) or
                ((raw[offset + 1].toInt() and 0xFF) shl 16) or
                ((raw[offset + 2].toInt() and 0xFF) shl 8) or
                (raw[offset + 3].toInt() and 0xFF)
        }

        /**
         * Build a wire packet (big-endian length). Use for pong replies.
         */
        fun buildPacket(version: Int, type: Int, payload: ByteArray = ByteArray(0)): ByteArray {
            require(version in 0..255 && type in 0..255)
            require(payload.size <= MAX_PAYLOAD)
            val bb = ByteBuffer.allocate(HEADER_SIZE + payload.size)
            bb.put(MAGIC)
            bb.put(version.toByte())
            bb.put(type.toByte())
            bb.putInt(payload.size)
            bb.put(payload)
            return bb.array()
        }
    }
}

data class MdspPacket(
    val version: Int,
    val type: Int,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as MdspPacket
        return version == other.version && type == other.type && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + type
        result = 31 * result + payload.contentHashCode()
        return result
    }
}
