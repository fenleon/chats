package com.fenleon.chats

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MessageAlertsTest {

    private val now = 1_000_000L

    @Test
    fun `a message after the watermark rings and moves it`() {
        val state = AlertState(watermark = now - 10_000, rung = emptyMap())
        val decision = decideAlert(state, mapOf("!a" to now - 5_000), emptySet(), now)
        assertTrue(decision.ring)
        assertEquals(now - 5_000, decision.next.watermark)
        assertEquals(mapOf("!a" to now - 5_000), decision.next.rung)
    }

    @Test
    fun `the same message does not ring twice`() {
        val ringTs = now - 5_000
        val state = AlertState(watermark = ringTs, rung = mapOf("!a" to ringTs))
        val decision = decideAlert(state, mapOf("!a" to ringTs), setOf("!a"), now)
        assertFalse(decision.ring)
        assertFalse(decision.clearAsterisk)
        assertEquals(mapOf("!a" to ringTs), decision.next.rung)
    }

    @Test
    fun `nothing left unread clears the asterisk`() {
        val state = AlertState(watermark = now - 5_000, rung = mapOf("!a" to now - 5_000))
        val decision = decideAlert(state, emptyMap(), emptySet(), now)
        assertFalse(decision.ring)
        assertTrue(decision.clearAsterisk)
        assertTrue(decision.next.rung.isEmpty())
    }

    @Test
    fun `a room still unread keeps the asterisk and stays on the rung`() {
        val ringTs = now - 5_000
        val state = AlertState(watermark = ringTs, rung = mapOf("!a" to ringTs))
        val decision = decideAlert(state, emptyMap(), setOf("!a"), now)
        assertFalse(decision.ring)
        assertFalse(decision.clearAsterisk)
        assertEquals(mapOf("!a" to ringTs), decision.next.rung)
    }

    @Test
    fun `a future-stamped message is capped at now`() {
        val state = AlertState(watermark = now - 10_000, rung = emptyMap())
        val decision = decideAlert(state, mapOf("!a" to now + 60_000), emptySet(), now)
        assertTrue(decision.ring)
        assertEquals(now, decision.next.watermark)
    }

    @Test
    fun `the rung survives as text`() {
        val rung = mapOf("!a" to 1_234L, "!b" to 5_678L)
        assertEquals(rung, decodeRung(encodeRung(rung)))
        assertTrue(decodeRung(null).isEmpty())
        assertNull(decodeRung("garbage").entries.firstOrNull())
    }

    @Test
    fun `the picker lists always on first and off has no interval`() {
        assertEquals(MessageCheckInterval.AlwaysOn, MessageCheckInterval.entries.first())
        assertEquals(
            listOf("Always on", "15 minutes", "30 minutes", "1 hour", "Off"),
            MessageCheckInterval.entries.map { it.label },
        )
        assertEquals(MessageCheckInterval.AlwaysOn, MessageCheckInterval.DEFAULT)
        assertNull(MessageCheckInterval.Off.duration)
        assertNull(MessageCheckInterval.AlwaysOn.duration)
        assertEquals(15, MessageCheckInterval.fromStorage(15).minutes)
        assertEquals(MessageCheckInterval.Off, MessageCheckInterval.fromStorage(0))
        assertEquals(MessageCheckInterval.AlwaysOn, MessageCheckInterval.fromStorage(-1))
        assertEquals(MessageCheckInterval.AlwaysOn, MessageCheckInterval.fromStorage(null))
    }
}
