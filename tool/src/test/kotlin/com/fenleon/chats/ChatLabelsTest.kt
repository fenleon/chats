package com.fenleon.chats

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatLabelsTest {

    @Test
    fun `first run seeds the default label`() {
        assertEquals(listOf(ChatLabels.DEFAULT_LABEL), decodeLabels(null))
    }

    @Test
    fun `a deleted-all store stays empty on the next load`() {
        assertTrue(decodeLabels("").isEmpty())
        assertTrue(decodeLabels("\n\n").isEmpty())
    }

    @Test
    fun `labels keep their order`() {
        assertEquals(listOf("Favourites", "Work"), decodeLabels("Favourites\nWork"))
    }

    @Test
    fun `assignments decode and malformed lines drop`() {
        val parsed = decodeAssignments("!a:localhost\tWork\nbroken\n!b:localhost\tFavourites")
        assertEquals(mapOf("!a:localhost" to "Work", "!b:localhost" to "Favourites"), parsed)
    }
}
