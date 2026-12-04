package com.lightphone.chats

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Pure visibility decision, sync-delta filter, and timing constants for the ChatListScreen refresh indicator. */
object ListRefreshIndicator {

    /** Label shown while conversation-list refresh work is active. */
    const val LABEL = "refreshing\u2026"

    /** Ignore sub-100ms work bursts so fast cache hits do not flicker. */
    const val SHOW_DELAY_MS = 100L

    /** Keep the indicator visible at least this long once shown. */
    const val MIN_VISIBLE_MS = 350L

    /** Short trailing delay after work ends to bridge back-to-back sync updates. */
    const val HIDE_DELAY_MS = 150L

    /**
     * Returns true when real conversation-list refresh work is active and should be shown on
     * ChatListScreen.
     *
     * Idle long-poll waits (`connectionState == "syncing"` with no active refresh work), long
     * reconnect waits (`connectionState == "connecting"` while cached rooms show and no list
     * rebuild/fetch is running), logged-out state, and empty cold-restore placeholders
     * (`hasRooms == false` while `loading` or `connectionState` is `"connecting"` / `null`)
     * return false.
     */
    fun isRefreshing(
        roomListRefreshing: Boolean,
        listFetchActive: Boolean,
        connectionState: String?,
        loggedIn: Boolean?,
        hasRooms: Boolean,
        loading: Boolean,
    ): Boolean {
        if (loggedIn == false || connectionState == "logged_out") return false
        if (!hasRooms && (loading || connectionState == "connecting" || connectionState == null)) {
            return false
        }
        return roomListRefreshing || listFetchActive
    }

    /**
     * Returns true when a joined room's sync delta contains changes that can affect the
     * conversation list, excluding typing-only ephemeral updates.
     */
    fun hasListRelevantSyncChanges(
        hasTimelineEvents: Boolean,
        hasStateEvents: Boolean,
        hasAccountDataEvents: Boolean,
        hasReceiptEvents: Boolean,
        unreadCountChanged: Boolean,
    ): Boolean =
        hasTimelineEvents ||
            hasStateEvents ||
            hasAccountDataEvents ||
            hasReceiptEvents ||
            unreadCountChanged

    /** Delay before hiding the indicator after active refresh work finishes. */
    fun hideDelayMs(shownForMs: Long): Long =
        maxOf(HIDE_DELAY_MS, MIN_VISIBLE_MS - shownForMs.coerceAtLeast(0L))
}

/**
 * Tracks overlapping list-refresh work units using unique tokens so concurrent operations
 * keep [refreshing] true until all finish and [reset] cannot underflow.
 */
class RoomListRefreshTracker {
    private val activeTokens = HashSet<Any>()
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    fun begin(): Any {
        val token = Any()
        synchronized(activeTokens) {
            activeTokens.add(token)
            _refreshing.value = true
        }
        return token
    }

    fun end(token: Any) {
        synchronized(activeTokens) {
            activeTokens.remove(token)
            _refreshing.value = activeTokens.isNotEmpty()
        }
    }

    fun reset() {
        synchronized(activeTokens) {
            activeTokens.clear()
            _refreshing.value = false
        }
    }

    inline fun <T> track(block: () -> T): T {
        val token = begin()
        return try {
            block()
        } finally {
            end(token)
        }
    }
}
