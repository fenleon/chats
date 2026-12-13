package com.fenleon.chats.screens

import com.fenleon.chats.ChatsMethods
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ThreadPhotoBatchTest {

    private fun msg(
        id: String,
        ts: Long,
        type: String = "image",
        sender: String = "@a",
        mine: Boolean = false,
    ) = ChatsMethods.GetMessages.Message(
        id = id,
        sender = sender,
        senderName = "A",
        body = "[Photo]",
        timestampMs = ts,
        isMine = mine,
        contentType = type,
    )

    @Test
    fun `consecutive same-sender photos collapse into one batch row`() {
        val rows = buildThreadRows(listOf(msg("p1", 100), msg("p2", 200)))
        assertEquals(1, rows.size)
        assertEquals(listOf("p1", "p2"), rows[0].photos.map { it.id })
        assertEquals("p2", rows[0].message.id)
        assertTrue(rows[0].showTime)
    }

    @Test
    fun `a text message between photos splits the batch`() {
        val rows = buildThreadRows(
            listOf(msg("p1", 100), msg("t1", 150, type = "text"), msg("p2", 200)),
        )
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.photos.isEmpty() })
    }

    @Test
    fun `different senders do not batch`() {
        val rows = buildThreadRows(
            listOf(msg("p1", 100, sender = "@a"), msg("p2", 200, sender = "@b")),
        )
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.photos.isEmpty() })
    }

    @Test
    fun `photos over the batch window apart do not batch`() {
        val rows = buildThreadRows(
            listOf(msg("p1", 100), msg("p2", 100 + 3 * 60 * 1000L)),
        )
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.photos.isEmpty() })
    }

    @Test
    fun `a slow multi-select send stays one batch`() {
        val rows = buildThreadRows(
            listOf(msg("p1", 100), msg("p2", 100 + 61 * 1000L)),
        )
        assertEquals(1, rows.size)
        assertEquals(2, rows[0].photos.size)
    }

    @Test
    fun `five photos form one batch of five`() {
        val rows = buildThreadRows((1..5).map { msg("p$it", it * 100L) })
        assertEquals(1, rows.size)
        assertEquals(5, rows[0].photos.size)
        assertEquals("p5", rows[0].message.id)
    }
}
