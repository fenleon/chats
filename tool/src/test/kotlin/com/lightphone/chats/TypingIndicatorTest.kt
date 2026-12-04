package com.lightphone.chats

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TypingIndicatorTest {

    @Test
    fun `own user is removed from typer ids`() {
        val result = TypingIndicator.otherTypers(
            typerIds = setOf("@me:example.org", "@alice:example.org"),
            ownUserId = "@me:example.org",
        )
        assertEquals(setOf("@alice:example.org"), result)
    }

    @Test
    fun `only own user typing yields empty set`() {
        val result = TypingIndicator.otherTypers(
            typerIds = setOf("@me:example.org"),
            ownUserId = "@me:example.org",
        )
        assertEquals(emptySet(), result)
    }

    @Test
    fun `direct room with one other typer formats as typing ellipsis`() {
        assertEquals(
            "typing\u2026",
            TypingIndicator.formatLabel(isDirect = true, typerNames = listOf("Alice")),
        )
    }

    @Test
    fun `group room with one typer formats with name`() {
        assertEquals(
            "Alice typing\u2026",
            TypingIndicator.formatLabel(isDirect = false, typerNames = listOf("Alice")),
        )
    }

    @Test
    fun `group room with two typers sorts names stably`() {
        assertEquals(
            "Alice and Bob typing\u2026",
            TypingIndicator.formatLabel(isDirect = false, typerNames = listOf("Bob", "Alice")),
        )
    }

    @Test
    fun `group room with three typers sorts names and counts remaining others`() {
        assertEquals(
            "Alice and 2 others typing\u2026",
            TypingIndicator.formatLabel(
                isDirect = false,
                typerNames = listOf("Charlie", "Bob", "Alice"),
            ),
        )
    }

    @Test
    fun `group room sorting is case-insensitive and stable`() {
        assertEquals(
            "alice and Bob typing\u2026",
            TypingIndicator.formatLabel(isDirect = false, typerNames = listOf("Bob", "alice")),
        )
    }

    @Test
    fun `empty typer list returns null for direct and group rooms`() {
        assertNull(TypingIndicator.formatLabel(isDirect = true, typerNames = emptyList()))
        assertNull(TypingIndicator.formatLabel(isDirect = false, typerNames = emptyList()))
    }

    @Test
    fun `blank names are ignored`() {
        assertNull(TypingIndicator.formatLabel(isDirect = false, typerNames = listOf("", "   ")))
    }
}
