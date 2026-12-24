package com.syncplay.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerOutboxTest {

    private fun bytes(n: Int) = ByteArray(n)

    @Test
    fun `ordinary messages go ahead of file data, each in order`() {
        val box = PeerOutbox(maxShareBytes = 1_000)
        box.addShare(bytes(1)); box.addShare(bytes(2))
        box.addControl(bytes(3)); box.addControl(bytes(4))
        assertEquals(listOf(3, 4, 1, 2), List(4) { box.next()!!.bytes.size })
        assertNull(box.next())
    }

    @Test
    fun `file data counts as backlog until written`() {
        val box = PeerOutbox(maxShareBytes = 1_000)
        box.addShare(bytes(10))
        val item = box.next()!!
        assertEquals(10L, box.shareBytes)
        box.written(item)
        assertEquals(0L, box.shareBytes)
    }

    @Test
    fun `file data is dropped past the limit, ordinary messages are not`() {
        val box = PeerOutbox(maxShareBytes = 100)
        repeat(50) { box.addShare(bytes(10)) }
        assertEquals(110L, box.shareBytes)
        assertTrue(box.addControl(bytes(10)))
    }

    @Test
    fun `a peer far behind on ordinary messages is given up on`() {
        val box = PeerOutbox(maxShareBytes = 100, maxControlBytes = 25)
        assertTrue(box.addControl(bytes(10)))
        assertTrue(box.addControl(bytes(10)))
        assertFalse(box.addControl(bytes(10)))
    }
}
