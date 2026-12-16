package com.fenleon.chats.screens

import com.fenleon.chats.ChatsMethods
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StatusTagTest {

    private fun msg(
        id: String,
        mine: Boolean = true,
        status: String? = null,
        read: Boolean = false,
    ) = ChatsMethods.GetMessages.Message(
        id = id,
        sender = if (mine) "@me" else "@a",
        senderName = "A",
        body = "hi",
        timestampMs = 100,
        isMine = mine,
        sendStatus = status,
        read = read,
    )

    @Test
    fun `sent holds across the ack-to-echo handoff until delivered`() {
        assertEquals("m1" to "sent", statusTagFor(listOf(msg("m1", status = "SENT_PENDING_ECHO"))))
        assertEquals("m1" to "sent", statusTagFor(listOf(msg("m1"))))
        assertEquals("m1" to "delivered", statusTagFor(listOf(msg("m1", status = "DELIVERED"))))
    }

    @Test
    fun `failed and still-local rows carry no sent tag`() {
        assertNull(statusTagFor(listOf(msg("m1", status = "FAIL_LOCAL_SEND"))))
        assertNull(statusTagFor(listOf(msg("local-1"))))
    }

    @Test
    fun `a newer incoming reply drops the tag`() {
        assertNull(statusTagFor(listOf(msg("m1"), msg("r1", mine = false))))
    }
}
