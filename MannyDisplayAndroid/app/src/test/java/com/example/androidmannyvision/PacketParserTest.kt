package com.example.androidmannyvision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketParserTest {

    @Test
    fun parsesSinglePacket() {
        val payload = byteArrayOf(1, 2, 3)
        val wire = PacketParser.buildPacket(1, 0x02, payload)
        val p = PacketParser()
        val list = p.append(wire)
        assertEquals(1, list.size)
        assertEquals(1, list[0].version)
        assertEquals(0x02, list[0].type)
        assertTrue(list[0].payload.contentEquals(payload))
    }

    @Test
    fun parsesTwoPacketsBackToBack() {
        val a = PacketParser.buildPacket(1, 0x01, byteArrayOf(0x10))
        val b = PacketParser.buildPacket(1, 0x02, byteArrayOf(0x20, 0x21))
        val p = PacketParser()
        val list = p.append(a + b)
        assertEquals(2, list.size)
        assertEquals(0x01, list[0].type)
        assertEquals(0x02, list[1].type)
    }

    @Test
    fun incrementalAppend() {
        val wire = PacketParser.buildPacket(1, 0x03, byteArrayOf(0, 0, 4, 0, 0, 0, 2, 0))
        val p = PacketParser()
        assertTrue(p.append(wire.copyOfRange(0, 4)).isEmpty())
        assertTrue(p.append(wire.copyOfRange(4, 7)).isEmpty())
        val rest = p.append(wire.copyOfRange(7, wire.size))
        assertEquals(1, rest.size)
        assertEquals(0x03, rest[0].type)
    }

    @Test
    fun skipsGarbageBeforeMagic() {
        val inner = PacketParser.buildPacket(1, 0x11, ByteArray(0))
        val garbage = byteArrayOf(0x00, 0x11, 0x22)
        val p = PacketParser()
        val list = p.append(garbage + inner)
        assertEquals(1, list.size)
        assertEquals(0x11, list[0].type)
    }

    @Test
    fun emptyPayload() {
        val wire = PacketParser.buildPacket(1, 0x12, ByteArray(0))
        val list = PacketParser().append(wire)
        assertEquals(1, list.size)
        assertEquals(0, list[0].payload.size)
    }
}
