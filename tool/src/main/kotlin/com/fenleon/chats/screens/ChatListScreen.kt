package com.fenleon.chats.screens

import android.Manifest
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.fenleon.chats.ChatsMethods
import com.fenleon.chats.MessageAlertStore
import com.fenleon.chats.MessageCheckInterval
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.fenleon.chats.ChatClient
import com.fenleon.chats.ChatLabels
import com.fenleon.chats.ChatSettings
import com.fenleon.chats.ListRefreshIndicator
import com.fenleon.chats.scheduleMessageCheck
import com.fenleon.chats.RoomListRefreshTracker
import com.fenleon.chats.Snapshots
import com.fenleon.chats.contactIdentifier
import com.fenleon.chats.formatRelativeTimestamp
import com.fenleon.chats.server.MatrixRepository
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.shared.LightResult
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightLazyScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first

/** Grow the list slice when the last visible row is within this many of the end. */
private const val REVEAL_THRESHOLD = 4

/** "Can't reach server" shows only after offline persists this long —
 *  transient reconnects and restore-time flips never reach it. */
private const val OFFLINE_BANNER_DEBOUNCE_MS = 5_000L

/** The only cold-restore placeholder — the initial "loading…" stays for the
 *  whole restore; the old second "Downloading your chat history…" state that
 *  replaced it mid-restore read as two loadings (LP3 feedback 2026-09-25). */
private const val LOADING_TEXT = "loading…"

class ChatListViewModel : LightViewModel<Unit>() {

    val rooms = MutableStateFlow<List<ChatsMethods.GetRooms.Room>>(emptyList())
    val loading = MutableStateFlow(true)
    private val fetchTracker = RoomListRefreshTracker()
    /** True while [refresh] (show-time or quiet roomList-triggered) is actively executing. */
    val fetching: kotlinx.coroutines.flow.StateFlow<Boolean> = fetchTracker.refreshing
    val account = MutableStateFlow<ChatsMethods.GetAccountState.Response?>(null)
    val connection = MutableStateFlow<ChatsMethods.GetConnectionState.Response?>(null)
    /**
     * How many rooms the list currently shows. Starts small (the user only ever
     * reads the newest few) and grows as the list is scrolled to the bottom.
     */
    val visibleCount = MutableStateFlow(INITIAL_VISIBLE_COUNT)
    /**
     * Room to open after a notification tap (set from the screen's
     * notifyWillShow, which reads the launch-intent extra); consumed by the
     * view model once the room is loaded.
     */
    val openRoom = MutableStateFlow<ChatsMethods.GetRooms.Room?>(null)
    private var pendingRoomId: String? = null
    /** Selected bridged-network label (Phase 7); null = all networks. */
    val networkFilter = MutableStateFlow<String?>(null)
    /** Selected custom label (Networks → labels); null = no label filter. */
    val labelFilter = MutableStateFlow<String?>(null)

    /**
     * Contact-panel state for the long-press entry: long-pressing
     * a room row opens the same contact panel as the thread's name, seeded from
     * the row's flags (the repository's fresher roomFlags value wins) and kept
     * live by the roomFlags flow collector while the panel is open, so a
     * Beeper-side toggle reaches it (same pattern as ThreadViewModel's flag sync).
     */
    val panelMuted = MutableStateFlow(false)
    val panelPinned = MutableStateFlow(false)
    val panelArchived = MutableStateFlow(false)
    private var panelRoomId: String? = null

    init {
        // Panel flags ride the repository's roomFlags flow (NO-SEAM, replaces
        // the per-panel revision-wait job): keyed on [panelRoomId], so an open
        // panel tracks exactly its room and a closed one (null) idles.
        viewModelScope.launch {
            MatrixRepository.roomFlags.collect { flags ->
                val id = panelRoomId ?: return@collect
                flags[id]?.let { f ->
                    panelMuted.value = f.muted
                    panelPinned.value = f.pinned
                    panelArchived.value = f.archived
                }
            }
        }
    }

    /** Seeds the panel from the row (the flow's fresher value wins). */
    fun openContactPanel(room: ChatsMethods.GetRooms.Room) {
        panelRoomId = room.id
        MatrixRepository.roomFlags.value[room.id]?.let { f ->
            panelMuted.value = f.muted
            panelPinned.value = f.pinned
            panelArchived.value = f.archived
        } ?: run {
            panelMuted.value = room.muted
            panelPinned.value = room.pinned
            panelArchived.value = room.archived
        }
    }

    /** Closing the panel (X pops back to the list) idles the collector. */
    fun closeContactPanel() {
        panelRoomId = null
    }

    fun togglePanelMuted() =
        viewModelScope.toggleAndPersist(panelMuted, { panelRoomId }, ChatClient::setRoomMuted)

    fun togglePanelPinned() =
        viewModelScope.toggleAndPersist(panelPinned, { panelRoomId }, ChatClient::setRoomPinned)

    fun togglePanelArchived() =
        viewModelScope.toggleAndPersist(panelArchived, { panelRoomId }, ChatClient::setRoomArchived)

    /**
     * Room-list scroll position, persisted across navigation so a thread exit
     * returns the list to where it was instead of the top. The screen saves it continuously and the list re-creates its
     * LazyListState seeded from it on show.
     */
    var savedScrollIndex = 0
    var savedScrollOffset = 0

    fun saveScroll(index: Int, offset: Int) {
        savedScrollIndex = index
        savedScrollOffset = offset
    }

    private var refreshJob: Job? = null
    private var pollJob: Job? = null

    /**
     * True while [rooms] holds the disk-snapshot seed (replaced by the first
     * settled fetch result). A quiet refresh racing the restore can serve an
     * empty page while the cold room cache warms — dropping the painted
     * snapshot rows for it would flash the list empty, so empty results only
     * replace painted rooms once the account is settled (logged out / expired).
     */
    private var showingSnapshotRooms = false

    /**
     * Called once from createViewModel, before the first frame: seeds [rooms]
     * from the last-known disk snapshot so cold start paints the previous
     * list immediately. The snapshot is account-tagged; [refresh] reconciles
     * the tag against the live account at its first account state.
     */
    fun seedRoomsFromSnapshot(filesDir: java.io.File) {
        Snapshots.init(filesDir)
        val seeded = Snapshots.seedRooms()
        if (seeded.isNotEmpty()) {
            rooms.value = seeded
            showingSnapshotRooms = true
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        // Open-only sync driver: every activity resume re-fires the shown
        // screen's onScreenShow, so start here; the pause hook stops it.
        ChatClient.startSync()
        screen.takeLaunchExtra("chats.notifyRoomId")?.let { pendingRoomId = it }
        maybeOpenPendingRoom()
        // No thread is on screen here; let the companion notify again.
        viewModelScope.launch { ChatClient.setActiveRoom(null) }
        // The list only renders a slice (reveal-on-scroll); a restored position
        // past the slice must widen it first or LazyColumn clamps to the end.
        if (savedScrollIndex >= visibleCount.value) {
            visibleCount.value = savedScrollIndex + REVEAL_STEP
        }
        refresh()
        startPolling()
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        super.onScreenHide(screen)
        stopPolling()
    }

    override fun onAppPause() {
        super.onAppPause()
        ChatClient.stopSync()
        stopPolling()
    }

    /**
     * Live list + connection updates while the screen is visible. The
     * repository's flows drive them directly (NO-SEAM — the
     * revision long-poll over the binder is gone): a room-list publish
     * refetches the list (the [refresh] fetch shape is unchanged), a
     * connection-state change refreshes the offline banner.
     */
    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            var seeded = false
            launch {
                MatrixRepository.roomList.collect {
                    // The collection-start snapshot is skipped: the show-time
                    // refresh() (with its cold-start retries) owns the first
                    // fetch; every publish after it refetches quietly.
                    if (seeded) refresh(quiet = true) else seeded = true
                }
            }
            launch {
                MatrixRepository.connectionState.collect {
                    connection.value = MatrixRepository.connectionState()
                }
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    /** A notification tap hands us a room id; open its thread once the room loads. */
    private fun maybeOpenPendingRoom() {
        val id = pendingRoomId ?: return
        val room = rooms.value.firstOrNull { it.id == id } ?: return
        pendingRoomId = null
        openRoom.value = room
    }

    fun refresh(quiet: Boolean = false) {
        // A new refresh supersedes an in-flight one (show + poll can overlap).
        refreshJob?.cancel()
        val fetchToken = fetchTracker.begin()
        refreshJob = viewModelScope.launch {
            if (!quiet) loading.value = true
            try {
                var account = ChatClient.accountState()
                var result = ChatClient.getRooms()
                var connection = ChatClient.connectionState()
                // A cold start can bind before the companion's service is ready (or
                // before it has restored a stored session), so the first calls fail
                // (null account / empty rooms / logged-out-while-restoring). Retry
                // until the account answers, rooms arrive, or it's a genuine
                // logged-out account (no stored session) — don't flash a wrong
                // empty state while the session is still restoring.
                repeat(REFRESH_RETRIES) {
                    // Settled = really logged in with rooms, or a genuine
                    // logged-out account (no stored session). Anything else (null
                    // account, logged-out-while-restoring, or logged-in but the
                    // cold room cache hasn't warmed — the first getRooms can return
                    // empty) keeps refetching.
                    val settled = isSettled(account, result, connection)
                    if (settled) return@repeat
                    delay(REFRESH_RETRY_DELAY_MS)
                    account = ChatClient.accountState()
                    connection = ChatClient.connectionState()
                    if (account?.loggedIn == true) result = ChatClient.getRooms()
                }
                this@ChatListViewModel.account.value = account
                // Snapshot/account reconciliation: the snapshot is tagged with
                // the account it was saved under. A mismatch means the process
                // died between an account switch and the snapshot clear — the
                // painted rows belong to a different account; drop them now
                // that the live identity is known.
                val seededUser = Snapshots.seededRoomsUserId
                if (showingSnapshotRooms && seededUser != null &&
                    account?.userId != null && account.userId != seededUser
                ) {
                    showingSnapshotRooms = false
                    rooms.value = emptyList()
                    Snapshots.clearAll()
                }
                if (result.isNotEmpty()) {
                    rooms.value = result
                    showingSnapshotRooms = false
                    // Persist the last-known list (content-deduped inside):
                    // the next cold start paints it before the first fetch.
                    Snapshots.saveRooms(account?.userId, result)
                } else if (!showingSnapshotRooms || account?.loggedIn != true) {
                    // Keep the painted snapshot rows over an empty result while
                    // the account is still settling (see [showingSnapshotRooms]).
                    rooms.value = result
                }
                maybeOpenPendingRoom()
            } finally {
                // A binder exception mid-fetch must not leave the list stuck on
                // "Loading…" (same guard as the thread, feedback 2026-08-19).
                if (!quiet) loading.value = false
            }
        }.also { job ->
            job.invokeOnCompletion { fetchTracker.end(fetchToken) }
        }
    }

    /** Settled = really logged in with rooms, or a genuine logged-out account
     *  (no stored session). Anything else (null account,
     *  logged-out-while-restoring, or logged-in but the cold room cache hasn't
     *  warmed — the first getRooms can return empty) keeps refetching. */
    private fun isSettled(
        account: ChatsMethods.GetAccountState.Response?,
        rooms: List<ChatsMethods.GetRooms.Room>,
        connection: ChatsMethods.GetConnectionState.Response?,
    ): Boolean = account != null && (
        (account.loggedIn == true && rooms.isNotEmpty()) ||
            (account.userId == null && rooms.isEmpty()) ||
            // An expired session is a settled state, not a transient
            // restore — don't keep refetching for 10s.
            (account.loggedIn == false && account.userId != null && connection?.state == "offline")
        )

    /** Grows the visible slice as the user scrolls toward the list's end. */
    fun showMore() {
        visibleCount.value = (visibleCount.value + REVEAL_STEP)
            .coerceAtMost(rooms.value.size.coerceAtLeast(INITIAL_VISIBLE_COUNT))
    }

    private companion object {
        // Wide enough to outlast a cold session restore (1284 Beeper rooms),
        // which can take several seconds after a fresh boot/reinstall.
        const val REFRESH_RETRIES = 10
        const val REFRESH_RETRY_DELAY_MS = 1_000L
        const val INITIAL_VISIBLE_COUNT = 20
        const val REVEAL_STEP = 20
    }
}

@InitialScreen
class ChatListScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, ChatListViewModel>(sealedActivity) {

    override val viewModelClass: Class<ChatListViewModel>
        get() = ChatListViewModel::class.java

    override fun createViewModel(): ChatListViewModel =
        ChatListViewModel().also {
            // One-shot bootstrap (the former ServerBootstrapProvider's job):
            // clipboard bind + MatrixRepository.init — idempotent, the screen
            // is recreated on back navigation, the process is not.
            ChatClient.bootstrap(lightContext)
            it.seedRoomsFromSnapshot(lightContext.filesDir)
        }

    @Composable
    override fun Content() {
        val rooms by viewModel.rooms.collectAsState()
        val loading by viewModel.loading.collectAsState()
        val listFetching by viewModel.fetching.collectAsState()
        val roomListRefreshing by MatrixRepository.roomListRefreshing.collectAsState()
        val account by viewModel.account.collectAsState()
        val connection by viewModel.connection.collectAsState()
        val visibleCount by viewModel.visibleCount.collectAsState()
        val pendingRoom by viewModel.openRoom.collectAsState()
        val networkFilter by viewModel.networkFilter.collectAsState()
        val labelFilter by viewModel.labelFilter.collectAsState()
        val labels by ChatLabels.labels.collectAsState()
        val labelAssignments by ChatLabels.assignments.collectAsState()
        val showLabels by ChatSettings.showLabels.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()
        // Labels off (Settings → Features) drop the active label filter.
        val effectiveLabelFilter = labelFilter.takeIf { showLabels }
        // Custom labels are tool-local (DataStore); load once per screen.
        LaunchedEffect(Unit) {
            ChatSettings.load(lightContext)
            ChatLabels.load(lightContext)
        }
        // A deleted/renamed label must not leave the list stuck on a filter
        // with no rooms — fall back to All.
        LaunchedEffect(labels, effectiveLabelFilter) {
            if (effectiveLabelFilter != null && effectiveLabelFilter !in labels) {
                viewModel.labelFilter.value = null
            }
        }
        LaunchedEffect(showLabels) {
            if (!showLabels) viewModel.labelFilter.value = null
        }
        // Re-arm the background sync mode on every tool start: Always on
        // starts the foreground service (and asks for the notification grant
        // if missing), timed modes re-register the periodic check job.
        val notificationPermission = rememberPermissionRequestLauncher(Manifest.permission.POST_NOTIFICATIONS)
        LaunchedEffect(Unit) {
            val interval = MessageAlertStore(lightContext.dataStore).interval.first()
            scheduleMessageCheck(lightContext, interval)
            if (interval != MessageCheckInterval.Off &&
                !lightContext.notifications.canPostNotifications()
            ) {
                notificationPermission?.launch()
            }
        }
        // The saved position seeds the list state directly. The ViewModel keeps the position across
        // navigation (the composition is disposed on navigate), so a fresh
        // composition picks it up with no flash.
        val listState = rememberLazyListState(
            initialFirstVisibleItemIndex = viewModel.savedScrollIndex,
            initialFirstVisibleItemScrollOffset = viewModel.savedScrollOffset,
        )

        // Filters: the network selector narrows the list; the full
        // room set stays in the ViewModel. Archived rooms hide unless
        // pinned (pinned wins); pinned rooms sort to the top —
        // stable, so server recency holds within the pinned group.
        // Rooms with no stampable message (ts 0: bridge integration
        // rooms, notice/state-only rooms the resolver parked) hide
        // like Beeper's inbox — they carry no chat content, only
        // Contacts/Search still list them.
        // A custom-label filter narrows to the rooms assigned that label;
        // otherwise the network filter applies (null = all).
        val filteredRooms = remember(rooms, networkFilter, effectiveLabelFilter, labelAssignments) {
            rooms.filter { room ->
                val matchesFilter = if (effectiveLabelFilter != null) {
                    labelAssignments[room.id] == effectiveLabelFilter
                } else {
                    networkFilter == null || room.network == networkFilter
                }
                matchesFilter &&
                    !(room.archived && !room.pinned) && // archived hidden unless pinned wins
                    !(!room.pinned && room.lastTimestampMs == 0L)
            }.sortedByDescending { it.pinned } // stable — server recency holds within groups
        }
        // Network labels for the Networks panel, from the rooms the companion
        // tagged (Beeper account spaces only — group chats are excluded
        // server-side).
        val networks = remember(rooms) {
            rooms.mapNotNull { it.network }.distinct().sorted()
        }

        // A notification tap lands here; open the pending room's thread.
        LaunchedEffect(pendingRoom) {
            val room = pendingRoom ?: return@LaunchedEffect
            viewModel.openRoom.value = null
            openThread(room)
        }

        // Reveal more rooms when the user scrolls near the end of the current
        // slice — the list grows instead of showing all 1284 at once.
        LaunchedEffect(listState, visibleCount) {
            snapshotFlow {
                listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            }.distinctUntilChanged().collect { lastVisible ->
                if (lastVisible >= visibleCount - REVEAL_THRESHOLD) {
                    viewModel.showMore()
                }
            }
        }

        // Switching the filter (network or label selection) returns the
        // list to the top — the user expects the newest conversations, not a
        // stale scroll position from the previous filter. Guarded so it fires
        // only on an actual filter CHANGE: the screen fully re-composes on
        // every thread return, and an ungated effect would yank the list to
        // the top each time. The guard remembers the filter
        // that last triggered the reset; a fresh composition re-initializes
        // it to the current filter, so a plain return is a no-op.
        val activeFilter = effectiveLabelFilter to networkFilter
        var filterAtLastReset by remember { mutableStateOf(activeFilter) }
        LaunchedEffect(activeFilter) {
            if (activeFilter != filterAtLastReset) {
                filterAtLastReset = activeFilter
                listState.requestScrollToItem(0)
            }
        }

        // Save the list's scroll position continuously (the ViewModel holds it
        // across navigation; the list state seeds from it on the next show).
        // The small delay skips the fresh composition's initial snapshot.
        LaunchedEffect(listState) {
            delay(100)
            snapshotFlow {
                listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
            }.distinctUntilChanged().collect { (index, offset) ->
                viewModel.saveScroll(index, offset)
            }
        }

        // The cold-restore "loading…" text only earns its pixels when the
        // restore is genuinely slow — a fast restore paints rooms within the
        // grace window, and flashing a second, differently-styled loading
        // state right after the system splash reads as jank. Slow restores
        // (large bridged accounts) still get the indicator.
        var showRestoreText by remember { mutableStateOf(false) }
        val coldRestoring = loading && rooms.isEmpty()
        LaunchedEffect(coldRestoring) {
            if (coldRestoring) {
                delay(LOADING_TEXT_GRACE_MS)
                showRestoreText = true
            } else {
                showRestoreText = false
            }
        }

        // A new-message bump reorders the list; when the user
        // was at (or within a row of) the top, keep the newest conversation
        // pinned at index 0 — LazyColumn anchors by key, so the room that slid
        // down stays in view and the bumped room hides just above the
        // viewport without this.
        LaunchedEffect(filteredRooms.firstOrNull()?.id) {
            if (listState.firstVisibleItemIndex <= 1) {
                listState.requestScrollToItem(0)
            }
        }

        // Offline: the list still shows cached rooms, with a status line on top
        // ("Can't reach server"); an expired session points at Settings instead.
        // A "Can't reach server" banner during the cold restore (no first sync
        // pass yet) is a lie — the first attempt hasn't even failed — so it
        // stays quiet until the restore has settled. Session-expired is a
        // settled fact and shows immediately. Transient offline blips
        // (reconnect handshakes, a cold start whose snapshot-painted list
        // voids the old empty-list gate) only earn the banner after
        // [OFFLINE_BANNER_DEBOUNCE_MS] of CONTINUOUS offline — every flip out
        // of offline (or detail change) restarts the wait.
        var offlineStable by remember { mutableStateOf(false) }
        val offlineNow = connection?.state == "offline" &&
            connection?.detail?.startsWith("session expired") != true
        LaunchedEffect(offlineNow, connection?.detail) {
            if (offlineNow) {
                delay(OFFLINE_BANNER_DEBOUNCE_MS)
                offlineStable = true
            } else {
                offlineStable = false
            }
        }
        val offlineText = connection?.takeIf { it.state == "offline" }?.let { state ->
            if (state.detail?.startsWith("session expired") == true) {
                "Session expired — sign in again"
            } else if (loading && rooms.isEmpty()) {
                null
            } else if (!offlineStable) {
                null
            } else {
                "Can't reach server"
            }
        }

        val rawRefreshing = ListRefreshIndicator.isRefreshing(
            roomListRefreshing = roomListRefreshing,
            listFetchActive = listFetching,
            connectionState = connection?.state,
            loggedIn = account?.loggedIn,
            hasRooms = rooms.isNotEmpty(),
            loading = loading,
        )
        val loggedOut = account?.loggedIn == false || connection?.state == "logged_out"
        var showRefreshing by remember { mutableStateOf(false) }
        var refreshingShownAtMs by remember { mutableStateOf(0L) }
        LaunchedEffect(rawRefreshing, loggedOut) {
            if (loggedOut) {
                showRefreshing = false
            } else if (rawRefreshing) {
                if (!showRefreshing) {
                    delay(ListRefreshIndicator.SHOW_DELAY_MS)
                    refreshingShownAtMs = android.os.SystemClock.elapsedRealtime()
                    showRefreshing = true
                }
            } else if (showRefreshing) {
                val shownForMs = android.os.SystemClock.elapsedRealtime() - refreshingShownAtMs
                delay(ListRefreshIndicator.hideDelayMs(shownForMs))
                showRefreshing = false
            }
        }

        LightTheme(colors = themeColors) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(LightThemeTokens.colors.background),
                ) {
                // With a network filter active the list gets a
                // context top bar naming the network ("WhatsApp"); on "All"
                // it stays a bare list home (the 2-gu bar). A filtered list is
                // a standard top-bar screen — the top bar REPLACES the 2-gu
                // bar, so the header height matches every other titled screen.
                // The null left/right slots render as
                // spacers, so the title stays centered.
                val activeAccount = effectiveLabelFilter ?: networkFilter
                if (activeAccount != null) {
                    LightTopBar(
                        // Refreshing replaces the title rather than stacking
                        // under it. A custom label's title opens its rename
                        // editor (only labels rename; networks don't).
                        center = LightTopBarCenter.Text(
                            text = if (showRefreshing) {
                                ListRefreshIndicator.LABEL
                            } else {
                                activeAccount
                            },
                            onClick = effectiveLabelFilter
                                ?.takeUnless { showRefreshing }
                                ?.let { label ->
                                    {
                                        editText(title = "Rename label", text = label) { result ->
                                            val name = (result as? LightTextEditResult.Submitted)
                                                ?.text?.trim().orEmpty()
                                            if (name.isNotEmpty()) {
                                                val stored =
                                                    ChatLabels.rename(lightContext, label, name)
                                                if (stored != null) {
                                                    viewModel.labelFilter.value = stored
                                                }
                                            }
                                        }
                                    }
                                },
                        ),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2f.gridUnitsAsDp()),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (showRefreshing) {
                            LightText(
                                text = ListRefreshIndicator.LABEL,
                                // Same size as a filtered feed's title (the
                                // top bar's Fine).
                                variant = LightTextVariant.Fine,
                                align = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Box(modifier = Modifier.weight(1f)) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        offlineText?.let { OfflineBanner(it) }
                        Box(modifier = Modifier.weight(1f)) {
                            val connecting = connection?.state == "connecting"
                            when {
                                // Grace window: the restore hasn't exceeded the
                                // placeholder delay yet — paint nothing rather
                                // than flash a second loading style (or a false
                                // "No account"/"No conversations") right under
                                // the system splash.
                                loading && rooms.isEmpty() && !showRestoreText -> {}
                                // First login / restored session: the initial sync
                                // pulls the whole account (all rooms + history) and
                                // can take minutes on a large bridged account —
                                // say so instead of a blank "Loading…", and never
                                // flash "No conversations" while it's still running
                                // (the retry budget can exhaust before rooms land).
                                loading && rooms.isEmpty() && showRestoreText -> StatusText(LOADING_TEXT)
                                filteredRooms.isNotEmpty() -> LightLazyScrollView(
                                    // Rows are ~70dp; a uniform estimate keeps the lazy
                                    // scrollbar sane (the SDK computes it per-item).
                                    uniformItemHeightGridUnits = 4.5f,
                                    listState = listState,
                                ) {
                                    items(filteredRooms.take(visibleCount), key = { it.id }) { room ->
                                        RoomRow(
                                            room = room,
                                            onOpen = { openThread(room) },
                                            onLongPress = { openContact(room) },
                                        )
                                    }
                                }
                                // No account / logged out (rooms empty): sign-in hint,
                                // or the initial "connecting" state on a logged-in
                                // account whose rooms haven't landed yet. Otherwise
                                // (logged in, rooms empty or all filtered out) the
                                // calm "No conversations", or the label hint when a
                                // custom label is the active filter.
                                account?.loggedIn != true -> StatusText(
                                    if (connection?.state == "offline") {
                                        "Sign in again — open Settings."
                                    } else {
                                        "No account. Open Settings to sign in with Beeper or a Matrix homeserver."
                                    },
                                )
                                connecting -> StatusText(LOADING_TEXT)
                                effectiveLabelFilter != null -> StatusText(
                                    "Add contacts by labeling them in their contact panel",
                                )
                                else -> StatusText("No conversations")
                            }
                        }
                    }
                }
                LightBottomBar(
                    modifier = Modifier.navigationBarsPadding(),
                    items = listOf(
                        LightBarButton.LightIcon(
                            icon = LightIcons.SETTINGS,
                            onClick = { openSettings() },
                            contentDescription = "Settings",
                        ),
                        // The bottom-middle slot is the contacts list entry
                        // point (2026-08-29); search moved into that panel.
                        LightBarButton.LightIcon(
                            icon = LightIcons.CONTACTS,
                            onClick = { openContacts() },
                            contentDescription = "Contacts",
                        ),
                        // The network filter lives behind the
                        // bottom-right menu (3-dash) which opens the Networks
                        // panel; the active network shows in the context top bar.
                        LightBarButton.LightIcon(
                            icon = LightIcons.LIST,
                            onClick = {
                                navigateTo(
                                    screenFactory = {
                                        AccountsScreen(
                                            it,
                                            networks,
                                            selectedNetwork = networkFilter,
                                            selectedLabel = effectiveLabelFilter,
                                        )
                                    },
                                ) { choice ->
                                    viewModel.networkFilter.value =
                                        if (choice != null && !choice.custom) choice.label else null
                                    viewModel.labelFilter.value =
                                        if (choice != null && choice.custom) choice.label else null
                                }
                            },
                            contentDescription = "Networks",
                        ),
                    ),
                )
                }
            }
        }
    }

    private fun openThread(room: ChatsMethods.GetRooms.Room) {
        navigateTo(screenFactory = { ThreadScreen(it, room) })
    }

    /**
     * The contact overlay from the room list: long-pressing a row
     * opens the same contact panel as the thread's top-bar name, seeded from
     * the row's flags and polling the companion while open; the X pops back to
     * the list.
     */
    private fun openContact(room: ChatsMethods.GetRooms.Room) {
        viewModel.openContactPanel(room)
        navigateTo(screenFactory = {
            ContactScreen(
                it,
                room.id,
                room.name,
                room.network,
                community = room.community,
                contactIdentifier(room.contactId, room.name, room.contactPhone),
                room.contactPhone,
                muted = viewModel.panelMuted,
                onToggleMute = viewModel::togglePanelMuted,
                pinned = viewModel.panelPinned,
                onTogglePin = viewModel::togglePanelPinned,
                archived = viewModel.panelArchived,
                onToggleArchive = viewModel::togglePanelArchived,
            )
        }) { viewModel.closeContactPanel() }
    }

    private fun openContacts() {
        // The starting point carries in: opened from All the
        // panel shows every contact; from a filtered list only that network's.
        // The list's current census seeds the panel's first frame — no empty
        // flash while the first GetRooms round-trips.
        navigateTo(
            screenFactory = { ContactsScreen(it, viewModel.networkFilter.value, viewModel.rooms.value) },
        )
    }

    private fun openSettings() {
        navigateTo(screenFactory = { SettingsScreen(it) })
    }
}

@Composable
private fun RoomRow(
    room: ChatsMethods.GetRooms.Room,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
) {
    val currentOnOpen by rememberUpdatedState(onOpen)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val buzz = rememberHapticBuzz()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // Long-press opens the contact panel. Trigger-only
            // haptics: the buzz fires when the
            // gesture actually completes — on a genuine tap into the room
            // (finger-up inside the row; a scroll drag never reaches onTap)
            // and when the long-press opens the panel — never on finger-down,
            // so scrolling the list stays silent.
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        buzz()
                        currentOnOpen()
                    },
                    onLongPress = {
                        buzz()
                        currentOnLongPress()
                    },
                )
            }
            // Left matches the Phone tool's recents rows: 0.5-gu margin, then the unread star's 1-gu slot.
            // The room name lands at 2.75 gu — flush with the bottom-left
            // bottom-bar icon's left edge (the SDK centers the 2-gu icon in
            // a 3.5-gu touch box, so the icon sits at 2 + 0.75 gu). The
            // right leaves the time clear of the scrollbar. 12dp vertical
            // padding fits exactly 6 rows on the panel.
            .padding(start = 0.5f.gridUnitsAsDp(), end = 0.5f.gridUnitsAsDp(), top = 12.dp, bottom = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            // Centered: the right-side time lines up with the room name's
            // vertical center (feedback 2026-08-17: was top-aligned to the name).
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The unread marker is a large asterisk in the row's leading
            // buffer: 0.5-gu margin, the star's 1-gu slot, then a 0.25-gu gap
            // to the room name at 1.75 gu — the asterisk lands visually
            // centered between the left edge and the name. The slot stays even without a star so names never
            // shift.
            Box(modifier = Modifier.width(1f.gridUnitsAsDp())) {
                if (room.unreadCount > 0) {
                    LightText(
                        text = "*",
                        variant = LightTextVariant.Heading,
                    )
                }
            }
            Box(modifier = Modifier.width(0.25f.gridUnitsAsDp()))
            // The room name fills the row's leading width (one line, like the
            // built-in titles — no wrapping).
            Box(modifier = Modifier.weight(1f)) {
                LightText(
                    text = room.name,
                    // Native Messages list names are ~80 px ink — the Heading
                    // variant (feedback 2026-08-17).
                    variant = LightTextVariant.Heading,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // The latest-message time sits at the row's right, on the name
            // line like the built-in list, with the short hand format.
            // Solid white, same as everything else.
            // Pinned rows drop the latest-message time — and so does the
            // Timestamps toggle (Features, feedback 2026-09-22).
            if (!room.pinned && ChatSettings.showTimestamps.collectAsState().value) {
                LightText(
                    text = formatRelativeTimestamp(room.lastTimestampMs),
                    variant = LightTextVariant.Fine,
                )
            }
        }
    }
}

@Composable
private fun OfflineBanner(text: String) {
    LightText(
        text = text,
        variant = LightTextVariant.Detail,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 10.dp),
    )
}

@Composable
private fun StatusText(text: String) {
    // Centered like the LP3's own loading state:
    // the "Loading…" used to sit top-left. Bottom padding biases the center
    // slightly upward — optical centering.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 4f.gridUnitsAsDp()),
        contentAlignment = Alignment.Center,
    ) {
        LightText(
            text = text,
            // One size up from Copy (feedback 2026-09-06).
            variant = LightTextVariant.Heading,
            align = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 2f.gridUnitsAsDp()),
        )
    }
}
