package com.batoh.core.data.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackpackDataAckTest {
    /** The firmware's 11 B ACK: declared length 5, checksum over the first 9 bytes. */
    private fun ack(index: Int, status: Int): ByteArray {
        val head = byteArrayOf(0x54, 0, 0, 5) + BackpackFrame.int32(index) + status.toByte()
        val sum = BackpackFrame.checksum16(head)
        return head + (sum shr 8).toByte() + sum.toByte()
    }

    @Test fun indexIsBigEndianAndStatusUnsigned() {
        assertEquals(0 to 1, BackpackFrame.parseDataAck(ack(0, 1)))
        assertEquals(0x01020384 to 0xFF, BackpackFrame.parseDataAck(ack(0x01020384, 0xFF)))
    }

    @Test fun corruptTruncatedAndOtherFramesAreIgnored() {
        val good = ack(3, 1)
        assertNull(BackpackFrame.parseDataAck(good.copyOf().also { it[7] = 4 }))
        assertNull(BackpackFrame.parseDataAck(good.copyOf(10)))
        assertNull(BackpackFrame.parseDataAck(BackpackFrame.build(0x06, byteArrayOf(0, 0, 0, 0, 1))))
        assertNull(BackpackFrame.parseDataAck(BackpackFrame.end()))
    }
}
