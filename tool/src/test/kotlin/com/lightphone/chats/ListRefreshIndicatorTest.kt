package com.lightphone.chats

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ListRefreshIndicatorTest {

    @Test
    fun `idle long-poll does not show indicator`() {
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = false,
                listFetchActive = false,
                connectionState = "syncing",
                loggedIn = true,
                hasRooms = true,
                loading = false,
            ),
        )
    }

    @Test
    fun `connecting with cached rooms and no active work does not show indicator`() {
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = false,
                listFetchActive = false,
                connectionState = "connecting",
                loggedIn = true,
                hasRooms = true,
                loading = false,
            ),
        )
    }

    @Test
    fun `offline with no active work does not show indicator`() {
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = false,
                listFetchActive = false,
                connectionState = "offline",
                loggedIn = true,
                hasRooms = true,
                loading = false,
            ),
        )
    }

    @Test
    fun `real repository list refresh shows indicator`() {
        assertTrue(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = true,
                listFetchActive = false,
                connectionState = "syncing",
                loggedIn = true,
                hasRooms = true,
                loading = false,
            ),
        )
    }

    @Test
    fun `quiet viewmodel list fetch shows indicator`() {
        assertTrue(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = false,
                listFetchActive = true,
                connectionState = "syncing",
                loggedIn = true,
                hasRooms = true,
                loading = false,
            ),
        )
    }

    @Test
    fun `snapshot-seeded list shows indicator during initial fetch`() {
        assertTrue(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = false,
                listFetchActive = true,
                connectionState = "connecting",
                loggedIn = null,
                hasRooms = true,
                loading = true,
            ),
        )
    }

    @Test
    fun `indicator clears after refresh work ends`() {
        assertTrue(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = true,
                listFetchActive = true,
                connectionState = "syncing",
                loggedIn = true,
                hasRooms = true,
                loading = false,
            ),
        )
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = false,
                listFetchActive = false,
                connectionState = "syncing",
                loggedIn = true,
                hasRooms = true,
                loading = false,
            ),
        )
    }

    @Test
    fun `logged out never shows indicator`() {
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = true,
                listFetchActive = true,
                connectionState = "logged_out",
                loggedIn = false,
                hasRooms = true,
                loading = false,
            ),
        )
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = true,
                listFetchActive = false,
                connectionState = "offline",
                loggedIn = false,
                hasRooms = true,
                loading = false,
            ),
        )
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = true,
                listFetchActive = true,
                connectionState = "logged_out",
                loggedIn = null,
                hasRooms = true,
                loading = false,
            ),
        )
    }

    @Test
    fun `empty cold restore hides indicator so loading placeholder is not duplicated`() {
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = true,
                listFetchActive = true,
                connectionState = "syncing",
                loggedIn = true,
                hasRooms = false,
                loading = true,
            ),
        )
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = true,
                listFetchActive = false,
                connectionState = "connecting",
                loggedIn = true,
                hasRooms = false,
                loading = false,
            ),
        )
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = true,
                listFetchActive = true,
                connectionState = null,
                loggedIn = null,
                hasRooms = false,
                loading = false,
            ),
        )
    }

    @Test
    fun `empty settled logged-in account shows indicator only during active refresh`() {
        assertTrue(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = true,
                listFetchActive = false,
                connectionState = "syncing",
                loggedIn = true,
                hasRooms = false,
                loading = false,
            ),
        )
        assertFalse(
            ListRefreshIndicator.isRefreshing(
                roomListRefreshing = false,
                listFetchActive = false,
                connectionState = "syncing",
                loggedIn = true,
                hasRooms = false,
                loading = false,
            ),
        )
    }

    @Test
    fun `typing-only sync delta is not list-relevant`() {
        assertFalse(
            ListRefreshIndicator.hasListRelevantSyncChanges(
                hasTimelineEvents = false,
                hasStateEvents = false,
                hasAccountDataEvents = false,
                hasReceiptEvents = false,
                unreadCountChanged = false,
            ),
        )
    }

    @Test
    fun `each list-relevant sync delta category returns true`() {
        assertTrue(
            ListRefreshIndicator.hasListRelevantSyncChanges(
                hasTimelineEvents = true,
                hasStateEvents = false,
                hasAccountDataEvents = false,
                hasReceiptEvents = false,
                unreadCountChanged = false,
            ),
        )
        assertTrue(
            ListRefreshIndicator.hasListRelevantSyncChanges(
                hasTimelineEvents = false,
                hasStateEvents = true,
                hasAccountDataEvents = false,
                hasReceiptEvents = false,
                unreadCountChanged = false,
            ),
        )
        assertTrue(
            ListRefreshIndicator.hasListRelevantSyncChanges(
                hasTimelineEvents = false,
                hasStateEvents = false,
                hasAccountDataEvents = true,
                hasReceiptEvents = false,
                unreadCountChanged = false,
            ),
        )
        assertTrue(
            ListRefreshIndicator.hasListRelevantSyncChanges(
                hasTimelineEvents = false,
                hasStateEvents = false,
                hasAccountDataEvents = false,
                hasReceiptEvents = true,
                unreadCountChanged = false,
            ),
        )
        assertTrue(
            ListRefreshIndicator.hasListRelevantSyncChanges(
                hasTimelineEvents = false,
                hasStateEvents = false,
                hasAccountDataEvents = false,
                hasReceiptEvents = false,
                unreadCountChanged = true,
            ),
        )
    }

    @Test
    fun `hideDelayMs respects minimum visible time and trailing hide delay`() {
        assertEquals(ListRefreshIndicator.MIN_VISIBLE_MS, ListRefreshIndicator.hideDelayMs(0L))
        assertEquals(ListRefreshIndicator.MIN_VISIBLE_MS, ListRefreshIndicator.hideDelayMs(-50L))
        assertEquals(250L, ListRefreshIndicator.hideDelayMs(100L))
        assertEquals(ListRefreshIndicator.HIDE_DELAY_MS, ListRefreshIndicator.hideDelayMs(500L))
    }

    @Test
    fun `tracker handles overlapping tokens, reset, and exceptions cleanly`() {
        val tracker = RoomListRefreshTracker()
        assertFalse(tracker.refreshing.value)

        val t1 = tracker.begin()
        val t2 = tracker.begin()
        assertTrue(tracker.refreshing.value)

        tracker.end(t1)
        assertTrue(tracker.refreshing.value)
        tracker.end(t1) // duplicate end is a no-op
        assertTrue(tracker.refreshing.value)

        tracker.end(t2)
        assertFalse(tracker.refreshing.value)

        val t3 = tracker.begin()
        assertTrue(tracker.refreshing.value)
        tracker.reset()
        assertFalse(tracker.refreshing.value)
        tracker.end(t3) // stale end after reset does not break state
        assertFalse(tracker.refreshing.value)

        val result = tracker.track {
            assertTrue(tracker.refreshing.value)
            "ok"
        }
        assertEquals("ok", result)
        assertFalse(tracker.refreshing.value)

        assertFailsWith<IllegalStateException> {
            tracker.track {
                assertTrue(tracker.refreshing.value)
                throw IllegalStateException("boom")
            }
        }
        assertFalse(tracker.refreshing.value)
    }
}
