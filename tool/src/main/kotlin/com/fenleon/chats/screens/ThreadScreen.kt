package com.fenleon.chats.screens

import com.fenleon.chats.ChatsMethods
import android.graphics.BitmapFactory
import android.text.format.DateUtils
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.fenleon.chats.ChatClient
import com.fenleon.chats.ChatSettings
import com.fenleon.chats.MediaLoader
import com.fenleon.chats.MissingImageTapAction
import com.fenleon.chats.Snapshots
import com.fenleon.chats.TypingIndicator
import com.fenleon.chats.contactIdentifier
import com.fenleon.chats.dayOf
import com.fenleon.chats.formatMessageTime
import com.fenleon.chats.formattedMessage
import com.fenleon.chats.isLocalMessageId
import com.fenleon.chats.localTransactionId
import com.fenleon.chats.resolveMissingImageTapAction
import com.fenleon.chats.server.MatrixRepository
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightFullscreenModal
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Newest image messages whose bytes start downloading on page arrival. */
private const val MEDIA_PREFETCH_COUNT = 4

/** Decoded pixels retained separately from encoded media. */
internal class DecodedBitmap(val bitmap: ImageBitmap, val fromFlipbook: Boolean)

/** Parser for the companion's video-flipbook container ("FLIP" magic — see
 *  MatrixRepository.videoFlipbook): animated WhatsApp GIFs arrive as silent
 *  short mp4 loops. Two container versions —
 *  v0: "FLIP", 0, frame count, ms/frame, then 4-byte length + JPEG per frame
 *  (the legacy extracted-frames pack);
 *  v1: "FLIP", 1, 4-byte thumbnail length, thumbnail JPEG, then the RAW mp4 —
 *  the tool decodes it on demand ([Mp4GifDecoder]; no frame cap, no
 *  extract-time ANR, one-frame memory).
 *  Plain JPEGs / raw gifs parse null — callers fall back to BitmapFactory. */
internal sealed interface Flipbook {
    /** v0: every frame already extracted; the viewer cycles [frames]. */
    data class Frames(val frames: List<ImageBitmap>, val frameMs: Int) : Flipbook

    /** v1: the raw silent-mp4 loop; the viewer decodes frames on demand. */
    class Mp4(val payload: ByteArray) : Flipbook
}

internal object chatsFlipbook {
    private fun version(bytes: ByteArray): Int? {
        if (bytes.size < 5) return null
        if (bytes[0] != 'F'.code.toByte() || bytes[1] != 'L'.code.toByte() ||
            bytes[2] != 'I'.code.toByte() || bytes[3] != 'P'.code.toByte()
        ) return null
        val v = bytes[4].toInt() and 0xFF
        return if (v in 0..1) v else null
    }

    /** All frames / the mp4 payload — the fullscreen viewer animates these. */
    fun parse(bytes: ByteArray): Flipbook? = when (version(bytes)) {
        0 -> {
            val frameMs = readInt(bytes, 6)
            if (frameMs <= 0) null else {
                val count = bytes[5].toInt() and 0xFF
                val frames = ArrayList<ImageBitmap>(count)
                var pos = 10
                var ok = true
                repeat(count) {
                    if (pos + 4 > bytes.size) { ok = false; return@repeat }
                    val len = readInt(bytes, pos)
                    pos += 4
                    if (len <= 0 || pos + len > bytes.size) { ok = false; return@repeat }
                    BitmapFactory.decodeByteArray(bytes, pos, len)
                        ?.asImageBitmap()?.let { frames.add(it) }
                    pos += len
                }
                if (ok && frames.size >= 2) Flipbook.Frames(frames, frameMs) else null
            }
        }
        1 -> {
            // v1 header: magic 0-3, version 4, thumbnail length 5-8, thumb 9…,
            // mp4 payload after the thumbnail.
            if (bytes.size < 9) return null
            val thumbLen = readInt(bytes, 5)
            val start = 9 + thumbLen
            if (thumbLen <= 0 || start >= bytes.size) null
            else Flipbook.Mp4(bytes.copyOfRange(start, bytes.size))
        }
        else -> null
    }

    /** Frame 0 only — the thread row's static still (skips the rest).
     *  Flagged `fromFlipbook = true` so callers can treat these as gifs. */
    fun firstFrame(bytes: ByteArray): DecodedBitmap? = when (version(bytes)) {
        0 -> {
            val len = readInt(bytes, 10)
            if (len in 1..bytes.size - 14)
                BitmapFactory.decodeByteArray(bytes, 14, len)
                    ?.asImageBitmap()?.let { DecodedBitmap(it, true) }
            else null
        }
        1 -> {
            val thumbLen = readInt(bytes, 5)
            if (thumbLen in 1..bytes.size - 9)
                BitmapFactory.decodeByteArray(bytes, 9, thumbLen)
                    ?.asImageBitmap()?.let { DecodedBitmap(it, true) }
            else null
        }
        else -> null
    }

    private fun readInt(b: ByteArray, off: Int) =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)
}

/**
 * Resend-attempt counter per message id: "not delivered. tap to
 * resend" caps at [MAX_RESEND_ATTEMPTS] — each tap sends the body as a NEW
 * message, so an endless loop would spam duplicates. The count propagates to
 * the resend's new row (the chain shares one number), so tapping the original
 * OR its resends consumes the same budget. In-memory per process run: a fresh
 * app start resets the counter (the rows offer resend again — acceptable; the
 * cap is about duplicate spam within a session).
 */
internal class ResendChainState {
    private val attempts = MutableStateFlow<Map<String, Int>>(emptyMap())

    fun observe() = attempts

    fun clear() { attempts.value = emptyMap() }

    fun attemptsFor(messageId: String): Int = attempts.value[messageId] ?: 0

    /** Records one resend: [messageId]'s chain increments and [newRowId] joins it. */
    fun recordResend(messageId: String, newRowId: String) {
        val n = attemptsFor(messageId) + 1
        attempts.value = attempts.value + (messageId to n) + (newRowId to n)
    }
}

class ThreadViewModel(
    private val room: ChatsMethods.GetRooms.Room,
) : LightViewModel<Unit>() {

    internal val caches = threadCaches()
    private val retainedThread = caches.threads.get(room.id)
    private val resendChainState = caches.resends

    /**
     * Oldest-first page of messages; older pages are prepended by [loadOlder].
     * A bounded snapshot seeds reopens; active pagination remains view-model-owned.
     */
    val messages = MutableStateFlow(
        retainedThread?.messages.orEmpty().let { if (it.hasStalePlaceholder()) emptyList() else it }
    )

    /**
     * Seeds [messages] from the disk snapshot (process-restart reopen: the
     * in-process retained thread already seeded the constructor). Called
     * synchronously from createViewModel — the first frame paints the last
     * known page and the fetch refreshes it through the normal merge. Empty
     * when no snapshot exists: the grace/loading state covers the fetch.
     */
    fun seedThreadFromSnapshot() {
        if (messages.value.isNotEmpty()) return
        val seeded = Snapshots.seedThread(room.id)
        if (seeded.isNotEmpty() && !seeded.hasStalePlaceholder()) messages.value = seeded
    }

    /**
     * A saved page can predate the store's heal. A placeholder row in it means
     * the store has since rewritten rows this page never saw — LP3 2026-12-12:
     * a repaired photo stayed "[Encrypted message]" (its row ~30 messages out
     * of place) while the store held the image row. The store is the
     * renderer, so a stale page is not painted at all; the newest-page serve
     * (and scroll pagination) repaints it from the store.
     */
    private fun List<ChatsMethods.GetMessages.Message>.hasStalePlaceholder(): Boolean =
        any { it.body == STUCK_DECRYPT_BODY }

    val loading = MutableStateFlow(true)
    val loadingMore = MutableStateFlow(false)
    val hasMore = MutableStateFlow(false)
    /**
     * The newest page served EMPTY off a warm store that may still be filling
     * ([ChatsMethods.GetMessages.Response.pendingSeed]): the thread
     * keeps "Loading messages…" instead of "No messages yet." until a
     * page-revision bump delivers rows or the one-shot backstop retry
     * ([pendingSeedRetryFired]) lands. Cleared on any non-empty merge.
     */
    val pendingSeed = MutableStateFlow(false)
    /** True until the newest page has been shown scrolled to the bottom. */
    val jumpToBottom = MutableStateFlow(true)
    /** Newest row id the pin logic has already seen. A changed id while the
     *  reader sits at the bottom (savedScrollIndex == 0) re-pins the view —
     *  photo/voice-note sends land via the poll with no navigation event to
     *  scroll (the composer's optimistic echo gets its scroll elsewhere),
     *  so the new row stayed below the fold (LP3 feedback 2026-09-25). */
    private var pinnedNewestId: String? = null
    /** A voice note was just sent: scroll the row in even if the reader isn't
     *  parked at the bottom. Consumed by the first newest-row change. */
    private var pinToNewestOnNextMessage = false

    fun scrollToNewestWhenPosted() {
        pinToNewestOnNextMessage = true
        loadNewest(quiet = true)
    }

    /** Whether this device is E2EE-verified (false = encrypted rooms can't decrypt yet). */
    val e2eeVerified = MutableStateFlow<Boolean?>(null)
    /** Whether the room needs decryption (set from the first getMessages response). */
    val roomEncrypted = MutableStateFlow(false)

    /** Whether the user may post here (Matrix power levels); false hides the
     *  composer bar and REPLY (read-only / announcement rooms). */
    val canSend = MutableStateFlow(true)

    /**
     * Mute state for the contact panel: starts from the room
     * list's value and updates locally on toggle — the list re-fetch keeps the
     * server copy in sync, this keeps the panel honest within the session.
     */
    val muted = MutableStateFlow(room.muted)

    /** Toggles [muted] locally and persists it server-side (notifications only). */
    fun toggleMuted() =
        viewModelScope.toggleAndPersist(muted, { room.id }, ChatClient::setRoomMuted)

    /**
     * Pin state for the contact panel: starts from the room
     * list's value and updates locally on toggle — same honest-within-session
     * pattern as [muted].
     */
    val pinned = MutableStateFlow(room.pinned)

    /** Toggles [pinned] locally and persists it server-side (m.favourite tag). */
    fun togglePinned() =
        viewModelScope.toggleAndPersist(pinned, { room.id }, ChatClient::setRoomPinned)

    /**
     * Archive state for the contact panel: starts from the room
     * list's value and updates locally on toggle — same honest-within-session
     * pattern as [muted]. Archived rooms hide from the main list and go
     * silent, reachable only via search VIEW ALL.
     */
    val archived = MutableStateFlow(room.archived)

    /** Toggles [archived] locally and persists it server-side (Beeper inbox.done). */
    fun toggleArchived() =
        viewModelScope.toggleAndPersist(archived, { room.id }, ChatClient::setRoomArchived)

    /**
     * Keeps the contact panel honest with OTHER devices: collects the repository's roomFlags flow for this room
     * (NO-SEAM — replaces the flags-revision wait + refetch),
     * updating [muted]/[pinned]/[archived] live (items 1/5). Runs while the
     * thread — and the contact panel over it — is on screen (started on
     * [onScreenShow], NOT stopped on [onScreenHide]); stops when the app
     * backgrounds and dies with the ViewModel on back-navigation.
     */
    private var flagSyncJob: Job? = null

    fun startFlagSync() {
        if (flagSyncJob?.isActive == true) return
        flagSyncJob = viewModelScope.launch {
            MatrixRepository.roomFlags
                .map { it[room.id] }
                .distinctUntilChanged()
                .collect { flags ->
                    if (flags != null) {
                        muted.value = flags.muted
                        pinned.value = flags.pinned
                        archived.value = flags.archived
                    }
                }
        }
    }

    fun stopFlagSync() {
        flagSyncJob?.cancel()
        flagSyncJob = null
    }

    private val mediaLoader = MediaLoader(caches.media, viewModelScope, caches::isCurrent) { eventId, allowMobileData ->
        ChatClient.getMessageMedia(room.id, eventId, allowMobileData)
    }

    suspend fun loadMedia(eventId: String, allowMobileData: Boolean): ByteArray? =
        mediaLoader.load(eventId, allowMobileData)

    /**
     * Event id of the voice note playing in the companion. Fed by
     * the poll's `audioPlayingEventId` and the local PlayVoiceNote response,
     * so the audio row shows its playing state without extra RPCs.
     */
    val playingEventId = MutableStateFlow<String?>(null)

    /**
     * Playback position (ms) + the elapsedRealtime it was sampled at, from the
     * poll's `audioPositionMs` — the row interpolates between polls so the
     * counter runs smoothly.
     */
    val playingPositionMs = MutableStateFlow<Long?>(null)
    val playingPositionAtMs = MutableStateFlow(0L)

    /**
     * True until the poll anchors the counter after a play/resume tap: the
     * label holds the seeded position (pause point / 0:00) instead of running
     * on wall clock, which ran AHEAD of the companion while it spun the player
     * up, then snapped back on the next poll — the "timer goes back" jump.
     * Cleared when the poll reports a live position.
     */
    val counterPending = MutableStateFlow(true)

    /**
     * Event id + position of a voice note PAUSED in the companion. The paused row keeps showing the pause point instead of the
     * full length, and resume starts from it — no 00:00 flash, no bounce back
     * up when the next poll lands. The server holds the real pause state;
     * this is the tool's display mirror.
     */
    val pausedEventId = MutableStateFlow<String?>(null)
    val pausedPositionMs = MutableStateFlow<Long?>(null)

    /**
     * (eventId, message) of a voice-note playback that failed to fetch/play —
     * the row shows the error briefly instead of a silent no-op. Cleared after a few seconds.
     */
    val voiceError = MutableStateFlow<Pair<String, String>?>(null)

    /**
     * Phase B reactions. Per-event overlay over the served
     * reaction tags — reaction key → true = own reaction added, false =
     * suppressed — so the tag appears/disappears instantly instead of waiting
     * on the 3 s poll. Entries drop once a served page reflects the action; a
     * failed RPC reverts (removed) and surfaces [reactionError], the
     * voice-error pattern. The overlay dies with the ViewModel (the thread).
     */
    private val reactionOverlays = MutableStateFlow<Map<String, Map<String, Boolean>>>(emptyMap())

    /** (eventId, message) of a failed reaction toggle — cleared after a few seconds. */
    val reactionError = MutableStateFlow<Pair<String, String>?>(null)

    /**
     * Phase C message overlays, same pattern as the reaction
     * overlays: per-event optimistic edits (eventId → new body) and unsends
     * (eventId set → tombstone), applied after the page maps in so the row
     * reacts instantly instead of waiting on the 3 s poll. Entries drop once
     * a served page reflects the action; unsend failures revert and surface
     * [reactionError] (edit failures keep the composer open instead — the
     * text survives for a retry). Process-wide: the page cache
     * can serve a pre-echo page after the ViewModel died (exit + re-enter),
     * which reverted the row to its unedited body until the rebuild landed —
     * the overlays now survive the round-trip in the current cache session.
     */
    private val editOverlays get() = caches.edits
    private val unsentOverlays get() = caches.unsent

    /**
     * Optimistic rows from a send, waiting for their sync echo (feedback
     * pass). The poll replaces them with the real events as they land.
     */
    private val pendingMessages = mutableListOf<ChatsMethods.GetMessages.Message>()

    /**
     * Thread scroll position, saved continuously by the screen and restored on
     * show — returning from the fullscreen photo viewer must land where the
     * photo was, not the newest messages. Persisted
     * in the bounded reopening snapshot so a full re-open of the thread also
     * lands where the user left off.
     */
    private var savedScrollIndex = retainedThread?.scroll?.first ?: 0
    private var savedScrollOffset = retainedThread?.scroll?.second ?: 0
    private var scrollToRestore: Pair<Int, Int>? = null
    /** Newest event id already marked read — dedup for the poll's re-mark. */
    private var lastMarkedId: String? = null

    fun saveScroll(index: Int, offset: Int) {
        savedScrollIndex = index
        savedScrollOffset = offset
    }

    /** The position to restore on show (consume-once), or null when at the newest. */
    fun takeScrollToRestore(): Pair<Int, Int>? =
        scrollToRestore.also { scrollToRestore = null }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        // Open-only sync driver (see ChatListScreen): resume re-fires this.
        ChatClient.startSync()
        // While this room is on screen the companion suppresses its
        // new-message notifications.
        viewModelScope.launch { ChatClient.setActiveRoom(room.id) }
        // Returning from the fullscreen photo viewer restores the scroll
        // position instead of bouncing to the newest; a fresh open jumps to
        // the newest as before.
        val restore = if (savedScrollIndex > 0 || savedScrollOffset > 0) {
            savedScrollIndex to savedScrollOffset
        } else null
        if (restore != null) {
            scrollToRestore = restore
            jumpToBottom.value = false
        }
        // Messages load first — don't gate them behind the e2ee check (that
        // only drives the decryption notice).
        loadNewest(restoreScroll = restore != null)
        viewModelScope.launch {
            e2eeVerified.value = ChatClient.e2eeState()?.verified
        }
        startPolling()
        startFlagSync()
    }

    private fun retainThread() {
        if (caches.isCurrent()) {
            caches.threads.save(room.id, messages.value, savedScrollIndex to savedScrollOffset)
            // Hide/pause is where a process death would strike; refresh the
            // disk snapshot with the live rows (content-deduped inside).
            Snapshots.saveThread(MatrixRepository.lastLoginUserId, room.id, messages.value)
        }
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        super.onScreenHide(screen)
        retainThread()
        // Message polling stops when covered (e.g. the contact panel), but the
        // flag sync deliberately keeps running — the panel needs Beeper-side
        // pin/mute/archive changes live.
        stopPolling()
    }

    override fun onAppPause() {
        super.onAppPause()
        ChatClient.stopSync()
        retainThread()
        // The tool is no longer visible (standby/another app); messages in
        // this room may notify again.
        viewModelScope.launch { ChatClient.setActiveRoom(null) }
        stopPolling()
        stopFlagSync()
    }

    /**
     * Newest-page updates while the thread stays visible, driven by the
     * repository (NO-SEAM — the page-revision long-poll is gone):
     * every server-side page bump (new/edited/unsent events, receipt patches,
     * pending echoes) emits [MatrixRepository.pageChanges] and the collector
     * re-reads the served page in-process. No binder serialization, no poll
     * delay — the merge is the same quiet [loadNewest] path the poll used.
     * A playing voice note keeps a tick: its position advances without any
     * page change, and only a fetch reads it back.
     */
    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            launch {
                // Fast-paint race (PLAN thread-store follow-up 7): a cold
                // open's background seed can bump the revision before this
                // collector subscribes — a signal emitted with no subscriber
                // is gone, so replay can't recover it. Catch up on the
                // revision counter instead: any bump newer than the page we
                // hold re-serves it.
                if (MatrixRepository.messagePageRevision(room.id) != servedRevision) {
                    loadNewest(quiet = true)
                }
                MatrixRepository.pageChanges.collect { roomId ->
                    if (roomId == room.id) {
                        loadNewest(quiet = true)
                        // A bump can also mean scrolled-back rows healed in
                        // the store (decrypt recheck / deep repair) — older
                        // pages aren't re-served by [loadNewest], so stale
                        // "[Encrypted message]" paint must be re-fetched.
                        refreshStaleOlderPages()
                    }
                }
            }
            launch {
                // One-shot backstop for the pending-seed empty page: a FAILED
                // background seed bumps nothing (the cold open's seed failure
                // path), so the collector above would wait forever. If the
                // spinner state is still up after one retry window, fire ONE
                // quiet loadNewest — the flag keeps it from looping. The
                // pendingSeed flag itself stays up through the retry fetch
                // (loadNewest clears it once the retry lands): clearing it
                // here would render "No messages yet." for the retry's
                // in-flight window — blank beats a lie.
                delay(PENDING_SEED_RETRY_MS)
                if (pendingSeed.value && messages.value.isEmpty() && !pendingSeedRetryFired) {
                    pendingSeedRetryFired = true
                    loadNewest(quiet = true)
                }
            }
            launch {
                while (true) {
                    playingEventId.first { it != null } // wait for playback to start
                    while (playingEventId.value != null) {
                        delay(THREAD_POLL_MS)
                        loadNewest(quiet = true)
                    }
                    // The fetch that cleared playingEventId already synced the
                    // ended state; loop back to waiting.
                }
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    fun loadNewest(quiet: Boolean = false, restoreScroll: Boolean = false) {
        // Serialize: rapid sends + the 3 s poll can otherwise interleave
        // read-modify-write merges on [messages] — a cluster showed rows
        // duplicating and jumping until every send had echoed. A newer call supersedes an in-flight one.
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            // Capture before the fetch: a bump landing between here and the
            // served page means the page predates the bump — the subscribe
            // catch-up (startPolling) must still see a delta.
            val revBefore = MatrixRepository.messagePageRevision(room.id)
            if (!quiet) loading.value = true
            var loaded: List<ChatsMethods.GetMessages.Message>
            try {
                val page = ChatClient.getMessages(room.id, null, PAGE_SIZE)
                servedRevision = revBefore
                // Reaction overlay: drop entries the served page now
                // reflects, then ride the rest on top — the heart (dis)appears
                // instantly after a toggle instead of waiting on this poll.
                var fetched = page?.messages.orEmpty()
                dropReflectedOverlays(fetched)
                fetched = applyReactionOverlays(fetched)
                loaded = fetched
                // Pending-seed spinner state: only while the served page is
                // empty AND the server says the warm store may still be
                // filling (and the one-shot backstop hasn't already fired).
                pendingSeed.value = page?.pendingSeed == true && loaded.isEmpty() && !pendingSeedRetryFired
                roomEncrypted.value = page?.encrypted ?: false
                page?.let { canSend.value = it.canSend }
                playingEventId.value = page?.audioPlayingEventId
                if (page?.audioPositionMs != null) {
                    playingPositionMs.value = page.audioPositionMs
                    playingPositionAtMs.value = android.os.SystemClock.elapsedRealtime()
                    counterPending.value = false
                }
                // Merge, don't replace: the fresh newest page updates the tail while
                // older pages the user scrolled into (via [loadOlder]) stay put. A
                // full replace every poll shrank the list back to the newest page
                // and yanked the scroll down (and made top rows flicker in/out).
                if (loaded.isNotEmpty() || messages.value.isEmpty()) {
                    // Message overlays (edits/unsends) ride on AFTER the merge,
                    // so rows in older paged history get them too.
                    messages.value = applyMessageOverlays(
                        mergeWithPending(mergeNewestPage(loaded, messages.value)),
                    )
                    applyHasMore(page?.hasMore ?: false)
                    // While the visible list is still only newest pages, the
                    // paging cursor is the newest page's own walk position (the
                    // chain-deepest event it read) — never the visible first
                    // row, which the serve path's timestamp sort can leave
                    // mid-chain. Once an older page has been prepended,
                    // [loadOlder] owns the cursor and a refresh must not drag it
                    // back up into the newest window.
                    if (!pagedOlder) olderCursor = page?.nextBeforeEventId
                }
                // Pin-on-new-row: a message landing while the reader is at the
                // bottom keeps the view there. Old pages prepended by
                // [loadOlder] never change the newest id, so scroll-back is
                // untouched.
                val newestId = messages.value.lastOrNull()?.id
                if (newestId != null && newestId != pinnedNewestId) {
                    if (savedScrollIndex == 0 || pinToNewestOnNextMessage) {
                        jumpToBottom.value = true
                    }
                    pinToNewestOnNextMessage = false
                }
                pinnedNewestId = newestId
                // A successful non-empty serve updates the disk snapshot
                // (content-deduped inside — a quiet open rewrites nothing), so
                // the room's last-known page paints instantly after a process
                // death.
                if (loaded.isNotEmpty()) {
                    Snapshots.saveThread(MatrixRepository.lastLoginUserId, room.id, messages.value)
                }
            } finally {
                // A binder exception mid-fetch must not leave the thread stuck on
                // "Loading messages…" — the flag always clears.
                if (!quiet) loading.value = false
            }
            if (!quiet) {
                // The mark is NOT gated on [restoreScroll]: a scroll-restoring
                // re-open has already seen the newest row (the user scrolled up
                // FROM it), and the 09-06 poll-tick deletion left this open-time
                // mark as the only read trigger — gating it here kept every
                // re-opened long thread unread forever, its notification up
                // (LP3 2026-09-21). Only the jump-to-newest is restore-gated.
                if (!restoreScroll) jumpToBottom.value = true
                // Opening the thread marks it read up to the newest event; the
                // room list's unread count drops on its next refresh. Optimistic
                // "local-…" rows are skipped — a receipt at a fake id never
                // confirms and leaves the badge logic flapping.
                val markEventId = loaded.lastOrNull {
                    !it.id.startsWith(LOCAL_ROW_PREFIX)
                }?.id ?: room.lastEventId
                android.util.Log.i("ThreadScreen", "open mark: loaded=${loaded.size} markEventId=$markEventId restore=$restoreScroll")
                markEventId?.let { ChatClient.markRead(room.id, it) }
                lastMarkedId = markEventId
            }
            // The quiet poll re-marks when the newest message changes: the
            // open-time mark covers the page served at open, and a message
            // arriving later (or the page catching up to the store's real
            // newest) would otherwise leave the room list's unread asterisk
            // up. Deduped via [lastMarkedId] — no RPC on ticks where nothing
            // changed. Local rows skipped (see above).
            if (quiet) {
                val newestId = loaded.lastOrNull {
                    !it.id.startsWith(LOCAL_ROW_PREFIX)
                }?.id
                if (newestId != null && newestId != lastMarkedId) {
                    lastMarkedId = newestId
                    ChatClient.markRead(room.id, newestId)
                }
            }
        }
    }

    /**
     * Replaces the newest-page tail of [current] with the fresh [page] (both
     * oldest-first). Everything before the fresh page's oldest message is older
     * history the user scrolled into — it is kept; a fresh copy of a message
     * wins over a stale one in the old tail.
     */
    private fun mergeNewestPage(
        page: List<ChatsMethods.GetMessages.Message>,
        current: List<ChatsMethods.GetMessages.Message>,
    ): List<ChatsMethods.GetMessages.Message> {
        if (current.isEmpty()) return page
        if (page.isEmpty()) return current
        val freshIds = page.mapTo(HashSet()) { it.id }
        val olderPrefix = current.takeWhile { it.id != page.first().id }
        return olderPrefix.filterNot { it.id in freshIds } + page
    }

    /**
     * Merges a freshly loaded newest page with the optimistic rows that
     * haven't echoed yet. A real event replaces its optimistic row by id; a
     * "local-…" row (no event id known at send time) is dropped when a real
     * message with the same body and a close timestamp appears.
     * The result is deduped by id, then confirmed rows are time-sorted while
     * still-pending rows stay newest in send order, so a cluster of sends
     * stays in order while the echoes land one poll at a time — without it,
     * an echo arriving out of order (or a fast-page → full-page transition
     * leaving a stale optimistic copy at the oldest end) visibly shuffled and
     * duplicated the rows until every send had echoed.
     */
    private fun mergeWithPending(loaded: List<ChatsMethods.GetMessages.Message>):
        List<ChatsMethods.GetMessages.Message> {
        if (pendingMessages.isEmpty()) return loaded
        val realIds = loaded.mapTo(HashSet()) { it.id }
        val result = loaded.toMutableList()
        val iterator = pendingMessages.iterator()
        while (iterator.hasNext()) {
            val pending = iterator.next()
            if (pending.id in realIds) {
                iterator.remove() // the server's injected row already represents it
                continue
            }
            val echoed = loaded.any {
                it.isMine && it.body == pending.body &&
                    kotlin.math.abs(it.timestampMs - pending.timestampMs) < OPTIMISTIC_MATCH_WINDOW_MS
            }
            if (echoed) {
                iterator.remove()
            } else {
                // Still newest; stays at the end. Drop any duplicate copies the
                // page merge left behind first (fast-page → full-page swap).
                result.removeAll { it.id == pending.id }
                result += pending
            }
        }
        // Pending rows (still in [pendingMessages]) keep their send order and
        // stay newest: their timestamps are device-clock, while the confirmed
        // echoes carry server-clock stamps — mixing them sorted the first
        // message of a burst below its own echoes.
        // "local-…" rows are always pending; a fast-acked optimistic row with
        // a real event id is too, until the served page replaces it. The
        // confirmed sort is stable, so equal timestamps keep their order.
        val distinct = result.distinctBy { it.id }
        val (pending, confirmed) = distinct.partition { it in pendingMessages }
        return confirmed.sortedBy { it.timestampMs } + pending
    }

    /** Inserts the just-sent message immediately (optimistic echo). */
    fun addOptimistic(message: ChatsMethods.GetMessages.Message) {
        pendingMessages += message
        messages.value = messages.value + message
    }

    /**
     * Toggles playback of a voice note in the companion. The local
     * state flips immediately so the row reacts; the response and the poll's
     * `audioPlayingEventId` keep it accurate as playback finishes. A fetch or
     * playback failure surfaces on the row instead of a silent no-op.
     */
    fun playVoiceNote(eventId: String) {
        val toggling = playingEventId.value == eventId
        val resuming = !toggling && pausedEventId.value == eventId
        when {
            // Tap the playing row → PAUSE: hold the interpolated position so
            // the row shows the pause point while paused, not the full length.
            toggling -> {
                pausedEventId.value = eventId
                // While the counter is unanchored (player still spinning up),
                // the frozen seed IS the position — extrapolating over a
                // player that hasn't started would run the estimate ahead.
                pausedPositionMs.value = if (counterPending.value) {
                    playingPositionMs.value ?: 0L
                } else {
                    (playingPositionMs.value ?: 0L) +
                        (android.os.SystemClock.elapsedRealtime() - playingPositionAtMs.value)
                }
                playingEventId.value = null
            }
            // Tap the paused row → RESUME from the pause point: seed the
            // counter there instead of 00:00, so it neither flashes nor
            // bounces when the next poll reports the real position. The
            // counter stays FROZEN at the seed until the poll anchors it —
            // counting on wall clock before the companion's player is up runs
            // ahead, and the poll then jumps the label BACK.
            resuming -> {
                val resumeFrom = pausedPositionMs.value
                pausedEventId.value = null
                pausedPositionMs.value = null
                playingPositionMs.value = resumeFrom
                playingPositionAtMs.value = android.os.SystemClock.elapsedRealtime()
                counterPending.value = true
                playingEventId.value = eventId
            }
            // A NEW note starts at 0:00 — the position state still holds the
            // previous note's last polled value, which otherwise showed a
            // stale "random" position for a beat until the first poll landed
            // and snapped it to 0. Frozen at 0:00 until
            // the poll anchors, like resume.
            else -> {
                pausedEventId.value = null
                pausedPositionMs.value = null
                playingPositionMs.value = 0L
                playingPositionAtMs.value = android.os.SystemClock.elapsedRealtime()
                counterPending.value = true
                playingEventId.value = eventId
            }
        }
        viewModelScope.launch {
            val (playing, error) = ChatClient.playVoiceNote(room.id, eventId)
            playingEventId.value = if (playing) eventId else null
            if (!playing && error != null) {
                showRowError(voiceError, eventId, error)
            }
        }
    }

    /**
     * Re-sends a locally-failed message (tap on the "failed to send" row): the
     * companion clears the outbox error for the row's "local-…" txn id and
     * Trixnity re-sends it; the poll replaces the row with the echo when it
     * lands, or the label stays if the retry can't succeed.
     */
    fun retrySend(message: ChatsMethods.GetMessages.Message) {
        val txnId = localTransactionId(message.id) ?: return
        viewModelScope.launch {
            ChatClient.retrySend(room.id, txnId)
        }
    }

    /**
     * Discards a locally pending or failed outbox send (`local-<txnId>`):
     * removes it from local thread state and cancels the Trixnity outbox entry.
     */
    fun discardLocalMessage(message: ChatsMethods.GetMessages.Message) {
        val txnId = localTransactionId(message.id) ?: return
        pendingMessages.removeAll { it.id == message.id }
        messages.value = messages.value.filterNot { it.id == message.id }
        viewModelScope.launch {
            ChatClient.cancelSend(room.id, txnId)
        }
    }

    /**
     * Double-tap like: Beeper semantics — double-tap
     * REPLACES the user's current reaction with the ❤️ (not add alongside,
     * it); a second double-tap removes it. Own rows
     * never react (nothing to like back — restraint).
     */
    fun toggleLike(message: ChatsMethods.GetMessages.Message) {
        if (message.isMine || message.id.startsWith(LOCAL_ROW_PREFIX)) return
        if (LIKE_KEY in effectiveOwnKeys(message)) removeReaction(message)
        else setReaction(message, LIKE_KEY)
    }

    /**
     * Toggles the signed-in user's [key] reaction on a RECEIVED message
     * (Phase B — the context window's emoji grid): send when
     * absent, unsend when present. The optimistic overlay flips the tag
     * immediately (the 3 s poll is too slow); a failed RPC reverts it and
     * shows the quiet row error (the voice-note error pattern). Own rows
     * never react.
     */
    fun toggleReaction(message: ChatsMethods.GetMessages.Message, key: String) {
        if (message.isMine || message.id.startsWith(LOCAL_ROW_PREFIX)) return
        // The toggle must see its own optimistic overlay: a quick re-tap before
        // the poll catches up reads the overlay's target state, not the stale
        // served page.
        val overlayKeys = reactionOverlays.value[message.id]
        val ownPresent = if (overlayKeys != null && key in overlayKeys) {
            overlayKeys.getValue(key)
        } else {
            OWN_REACTION_TAG_PREFIX + key in message.reactions
        }
        val adding = !ownPresent
        reactionOverlays.value = reactionOverlays.value +
            (message.id to ((reactionOverlays.value[message.id] ?: emptyMap()) + (key to adding)))
        // The tag flips this frame, not on the next poll tick or when the
        // re-fetch lands — re-render with the overlay applied right away.
        messages.value = applyReactionOverlays(messages.value)
        loadNewest(quiet = true)
        viewModelScope.launch {
            val ok = if (adding) {
                ChatClient.sendReaction(room.id, message.id, key)
            } else {
                ChatClient.unsendReaction(room.id, message.id, key)
            }
            if (!ok) {
                revertReactionOverlay(message.id, key)
                showRowError(reactionError, message.id, "reaction failed")
            }
        }
    }

    /**
     * Surfaces the quiet row error tag on [slot] and clears it after the
     * dismiss delay — unless a newer error replaced it first.
     */
    private suspend fun showRowError(
        slot: MutableStateFlow<Pair<String, String>?>,
        eventId: String,
        text: String,
    ) {
        slot.value = eventId to text
        delay(VOICE_ERROR_DISMISS_MS)
        if (slot.value?.first == eventId) slot.value = null
    }

    /** Rolls back one key's optimistic overlay entry after a failed RPC. */
    private fun revertReactionOverlay(eventId: String, key: String) {
        val keys = reactionOverlays.value[eventId] ?: return
        val remaining = keys - key
        reactionOverlays.value =
            if (remaining.isEmpty()) reactionOverlays.value - eventId
            else reactionOverlays.value + (eventId to remaining)
    }

    /**
     * Sets the signed-in user's sole reaction on a RECEIVED message to [key]
     * (Phase B — the context window's LIKE MESSAGE / REACT /
     * EDIT REACTION rows, one own reaction at a time, replace semantics):
     * unsends any existing own reaction(s) and sends [key]. Optimistic
     * overlay for both directions; only a failed SEND rolls the new key back
     * and surfaces the quiet row error — a failed unsend is best-effort (the
     * new reaction wins display-side, so it must not fail the change). When
     * the send fails after the unsend succeeded, the reaction is lost
     * server-side — the error tag says so implicitly and the user can re-react.
     */
    fun setReaction(message: ChatsMethods.GetMessages.Message, key: String) {
        if (message.isMine || message.id.startsWith(LOCAL_ROW_PREFIX)) return
        val own = effectiveOwnKeys(message)
        if (own == listOf(key)) return // already this exact reaction
        val updates = own.associateWith { false } + (key to true)
        reactionOverlays.value = reactionOverlays.value +
            (message.id to ((reactionOverlays.value[message.id] ?: emptyMap()) + updates))
        messages.value = applyReactionOverlays(messages.value)
        loadNewest(quiet = true)
        viewModelScope.launch {
            // Unsend best-effort: a miss (old reaction beyond the head window,
            // or a transient failure) must NOT fail the whole change — the new
            // reaction is what the display keeps (per-sender newest-wins), and
            // the bridge replaces remotely anyway (reaction_count=1).
            for (old in own) {
                ChatClient.unsendReaction(room.id, message.id, old)
            }
            val ok = ChatClient.sendReaction(room.id, message.id, key)
            if (!ok) {
                // Only the new key reverts — the old keys' removal entries
                // self-heal when a served page reflects them.
                revertReactionOverlay(message.id, key)
                showRowError(reactionError, message.id, "reaction failed")
            }
        }
    }

    /**
     * Unsends the user's own reaction(s) on a RECEIVED message (the context
     * window's REMOVE REACTION row). Optimistic overlay, revert + quiet row
     * error on failure — the [toggleReaction] pattern.
     */
    fun removeReaction(message: ChatsMethods.GetMessages.Message) {
        if (message.isMine || message.id.startsWith(LOCAL_ROW_PREFIX)) return
        val own = effectiveOwnKeys(message)
        if (own.isEmpty()) return
        reactionOverlays.value = reactionOverlays.value +
            (message.id to ((reactionOverlays.value[message.id] ?: emptyMap()) + own.associateWith { false }))
        messages.value = applyReactionOverlays(messages.value)
        loadNewest(quiet = true)
        viewModelScope.launch {
            var ok = true
            for (old in own) {
                ok = ChatClient.unsendReaction(room.id, message.id, old) && ok
            }
            if (!ok) {
                own.forEach { revertReactionOverlay(message.id, it) }
                showRowError(reactionError, message.id, "reaction failed")
            }
        }
    }

    /**
     * The user's current reaction keys on [message]: the served tags plus the
     * optimistic overlay — a reaction just tapped (or just removed) that the
     * poll hasn't reflected yet still counts, so a second toggle acts on the
     * real state instead of the stale page (the [toggleReaction] overlay read,
     * generalized for the replace semantics of [toggleLike]/[setReaction]).
     */
    private fun effectiveOwnKeys(message: ChatsMethods.GetMessages.Message): List<String> {
        val keys = ownReactionKeys(message).toMutableList()
        reactionOverlays.value[message.id]?.forEach { (key, added) ->
            if (added) {
                if (key !in keys) keys.add(key)
            } else {
                keys.remove(key)
            }
        }
        return keys
    }

    /**
     * Applies a completed edit optimistically: the row
     * shows the new body at once, the "edited" tag arrives with the echo. The
     * overlay drops when a served page carries the edited body
     * ([dropReflectedOverlays]). An edit RPC that fails never reaches here —
     * the composer stays open with the text, which IS the revert.
     */
    fun applyEditEcho(eventId: String, body: String) {
        if (body.isBlank() || eventId.startsWith(LOCAL_ROW_PREFIX)) return
        editOverlays.value = editOverlays.value + (eventId to body)
    }

    /**
     * Unsends an own message (Phase C — the context window's
     * UNSEND row, behind the confirm panel): the row becomes the
     * tombstone instantly via the overlay; a failed RPC reverts it and
     * surfaces the quiet row error (the reaction pattern). The overlay drops
     * once a served page shows the row redacted.
     */
    fun unsendMessage(message: ChatsMethods.GetMessages.Message) {
        if (!message.isMine || message.id.startsWith(LOCAL_ROW_PREFIX)) return
        unsentOverlays.value = unsentOverlays.value + message.id
        // An unsend supersedes any pending edit overlay on the same row.
        editOverlays.value = editOverlays.value - message.id
        loadNewest(quiet = true)
        viewModelScope.launch {
            val ok = ChatClient.unsendMessage(room.id, message.id)
            if (!ok) {
                unsentOverlays.value = unsentOverlays.value - message.id
                showRowError(reactionError, message.id, "unsend failed")
            }
        }
    }

    /**
     * Applies the reaction overlay to a fetched newest page (after the fetch,
     * before the merge — the overlay holds until the served page reflects the
     * action, which [dropReflectedOverlays] handles first).
     */
    private fun applyReactionOverlays(
        page: List<ChatsMethods.GetMessages.Message>,
    ): List<ChatsMethods.GetMessages.Message> {
        val overlays = reactionOverlays.value
        if (overlays.isEmpty()) return page
        return page.map { m ->
            val keys = overlays[m.id] ?: return@map m
            var reactions = m.reactions
            keys.forEach { (key, added) ->
                val tag = OWN_REACTION_TAG_PREFIX + key
                reactions = if (added) {
                    if (tag in reactions) reactions else reactions + tag
                } else {
                    reactions - tag
                }
            }
            if (reactions != m.reactions) m.copy(reactions = reactions) else m
        }
    }

    /**
     * Applies the Phase C message overlays (after the merge, so rows in older
     * paged history get them too): an edit's overlay swaps the row's body;
     * an unsend's overlay turns the row into the "redacted" tombstone —
     * keeping the row visible until the served rebuild replaces it, which
     * also holds the context panel's target stable.
     */
    private fun applyMessageOverlays(
        page: List<ChatsMethods.GetMessages.Message>,
    ): List<ChatsMethods.GetMessages.Message> {
        val edits = editOverlays.value
        val unsent = unsentOverlays.value
        if (edits.isEmpty() && unsent.isEmpty()) return page
        return page.map { m ->
            var row = m
            // The edit overlay also stamps the "edited" tag — the body swap
            // alone made the tag wait for the echo (LP3 feedback 2026-09-03).
            edits[row.id]?.let { body -> row = row.copy(body = body, edited = true) }
            if (row.id in unsent) {
                row = row.copy(
                    contentType = "redacted",
                    body = "[Message unsent]",
                    reactions = emptyList(),
                    sendStatus = null,
                    read = false,
                    caption = null,
                    durationMs = null,
                    forwarded = false,
                    edited = false,
                )
            }
            row
        }
    }

    /** Drops overlay entries a fetched page now reflects (the poll caught up
     *  with the RPC; the overlay only bridges the gap). Covers the reaction,
     *  edit, and unsend overlays (Phase A/C). */
    private fun dropReflectedOverlays(
        page: List<ChatsMethods.GetMessages.Message>,
    ) {
        reactionOverlays.value = reactionOverlays.value.mapNotNull { (eventId, keys) ->
            val served = page.firstOrNull { it.id == eventId } ?: return@mapNotNull eventId to keys
            val remaining = keys.filterNot { (key, added) ->
                val tag = OWN_REACTION_TAG_PREFIX + key
                if (added) tag in served.reactions else tag !in served.reactions
            }
            if (remaining.isEmpty()) null else eventId to remaining
        }.toMap()
        // Edits: the served row now carries the overlaid body (or was unsent —
        // a redacted row never matches a body).
        editOverlays.value = editOverlays.value.filterNot { (eventId, body) ->
            page.any { it.id == eventId && (it.body == body || it.contentType == "redacted") }
        }
        // Unsends: the served row is the tombstone (same id).
        unsentOverlays.value = unsentOverlays.value.filterNot { eventId ->
            page.any { it.id == eventId && it.contentType == "redacted" }
        }.toSet()
    }

    /**
     * Re-sends a bridge-reported delivery failure as a NEW message (tap on a
     * "not delivered. tap to resend" row): the event already left
     * the device, so there's no txn to retry — the same body goes out through
     * the normal send path (like the composer) and the poll swaps in the echo.
     * Capped at [MAX_RESEND_ATTEMPTS] per chain — each resend is a new
     * message, so an endless loop would spam duplicates.
     */
    fun resendAsNew(message: ChatsMethods.GetMessages.Message) {
        if (message.body.isBlank()) return
        if (resendChainState.attemptsFor(message.id) >= MAX_RESEND_ATTEMPTS) return
        viewModelScope.launch {
            val response = ChatClient.sendMessage(room.id, message.body) ?: return@launch
            resendChainState.recordResend(message.id, response.eventId ?: "local-${response.transactionId}")
            addOptimistic(
                ChatsMethods.GetMessages.Message(
                    id = response.eventId ?: "local-${response.transactionId}",
                    sender = "",
                    senderName = "",
                    body = message.body,
                    timestampMs = System.currentTimeMillis(),
                    isMine = true,
                ),
            )
            loadNewest(quiet = true)
        }
    }

    /** Fetches an image message's display bytes if they aren't cached yet. */
    fun ensureMedia(eventId: String, allowMobileData: Boolean) {
        // IO: the server side downloads + decodes media inline (video frame
        // extraction via MediaMetadataRetriever is seconds of blocking work) —
        // on the default Main dispatcher this ANRs the app (LP3, 2026-09-19).
        viewModelScope.launch(Dispatchers.IO) {
            mediaLoader.load(eventId, allowMobileData)
        }
    }

    /**
     * The timeline-chain position the last older-page fetch stopped at — the
     * cursor the companion hands back with each page
     * ([ChatsMethods.GetMessages.Response.nextBeforeEventId]).
     *
     * Deriving the cursor from the visible list instead
     * (`messages.value.firstOrNull()`) breaks in bridged rooms: the companion
     * serves a page sorted by timestamp, so its first row is the
     * smallest-timestamp row rather than the chain-deepest one, and in a room
     * whose bridge re-imported messages out of order the walk from that row
     * re-served rows already on screen — `distinctBy` dropped them all, nothing
     * was prepended, `messages.value.first()` never moved, and the same cursor
     * was refetched on every scroll (LP3 feedback 2026-09-12: "no older
     * messages are loading").
     */
    private var olderCursor: String? = null

    /**
     * Cursors of every older page fetched this session (fetch order, newest
     * page first) — the positions [refreshStaleOlderPages] re-reads when the
     * store healed rows the screen already rendered as placeholders.
     */
    private val olderPageCursors = ArrayDeque<String>()

    /**
     * Cursored rows re-fetched while stale "[Encrypted message]" paint is on
     * screen. Scroll-into-history fetches land rows as undecrypted
     * placeholders and the recheck heals the store seconds later — but older
     * pages aren't re-served by the newest-page poll, so the healed bodies
     * never reached the screen (LP3 2026-09-21: 2022 rows stuck as blocks
     * after the store had fully healed). Re-reads each fetched page
     * (one indexed SELECT apiece) until the placeholder bodies are gone or
     * the retry budget runs out; the bump collector re-arms it.
     */
    private var staleRefetchJob: Job? = null

    private fun refreshStaleOlderPages() {
        if (!pagedOlder || olderPageCursors.isEmpty()) return
        if (!messages.value.any { it.body == STUCK_DECRYPT_BODY }) return
        if (staleRefetchJob?.isActive == true) return
        staleRefetchJob = viewModelScope.launch {
            try {
                var tries = 0
                while (tries < 12 && messages.value.any { it.body == STUCK_DECRYPT_BODY }) {
                    // Snapshot: loadOlder appends to the deque from sibling
                    // coroutines while this loop suspends on fetches — the
                    // live deque fails fast (CME crash, LP3 2026-09-21).
                    val cursors = olderPageCursors.toList()
                    for (cursor in cursors) {
                        val page = ChatClient.getMessages(room.id, cursor, OLDER_PAGE_SIZE) ?: continue
                        val older = page.messages
                        if (older.isEmpty()) continue
                        // Fresh page rows ride FIRST — distinctBy drops the
                        // stale copies their ids replace.
                        val merged = (older + messages.value).distinctBy { it.id }
                        dropReflectedOverlays(merged)
                        messages.value = applyMessageOverlays(applyReactionOverlays(merged))
                    }
                    if (messages.value.none { it.body == STUCK_DECRYPT_BODY }) break
                    delay(5_000) // give the store's heal pass a beat
                    tries++
                }
            } finally {
                staleRefetchJob = null
            }
        }
    }

    /**
     * Cursors an older-page fetch proved dead (0 events + hasMore=false) —
     * e.g. a bridge batch token that is no chain event id. The newest-page
     * poll re-arms [hasMore] from the newest page on every tick; without the
     * latch it re-armed a dead cursor forever and every tick refetched it,
     * recomputing the full chain each time (LP3 2026-09-21). Per cursor id:
     * a page that later gains deeper history serves under a new cursor and
     * is unaffected.
     */
    private val deadCursors = HashSet<String>()

    /** [hasMore] as the fetch reported it, minus the dead-cursor latch. */
    private fun applyHasMore(raw: Boolean) {
        val cursor = olderCursor
        hasMore.value = raw && (cursor == null || cursor !in deadCursors)
    }

    /**
     * Whether an older page has already been prepended. From that point on only
     * [loadOlder] writes the cursor — a newest-page refresh must not drag it
     * back up into the newest window.
     */
    private var pagedOlder = false

    /** Prepends the page of messages older than the oldest one currently shown. */
    fun loadOlder() {
        // Fall back to the visible oldest row only when the companion hasn't
        // reported a cursor yet (a page the loop never advanced through).
        val cursor = olderCursor ?: messages.value.firstOrNull()?.id ?: return
        // An optimistic "local-…" row is not a real event — paging from it
        // returns nothing and would dead-end pagination (feedback 2026-08-15).
        if (cursor.startsWith(LOCAL_ROW_PREFIX)) return
        if (loadingMore.value || !hasMore.value) return
        viewModelScope.launch {
            loadingMore.value = true
            try {
                val page = ChatClient.getMessages(room.id, cursor, OLDER_PAGE_SIZE)
                page?.nextBeforeEventId?.let { olderCursor = it }
                val older = page?.messages.orEmpty()
                // 0 events + hasMore=false from this cursor: latch it dead so
                // the newest-page poll can't re-arm [hasMore] for it (the
                // dead-cursor churn loop).
                if (older.isEmpty() && page?.hasMore == false) deadCursors.add(cursor)
                if (older.isNotEmpty()) {
                    // distinctBy guards the page boundary: if the timeline changed
                    // between calls, the cursor event can appear at both edges.
                    // No sort here — pagination cursors and merge boundaries are
                    // position-based, and in rooms with non-monotonic timestamps
                    // (re-import batches) a ts-sort moved the oldest row off the
                    // chain edge, dead-ending older-page fetches.
                    // Overlays ride on the merged list too — a reaction tapped
                    // on a row that only exists in paged history must flip the
                    // tag here, not only on the newest page.
                    val merged = (older + messages.value).distinctBy { it.id }
                    dropReflectedOverlays(merged)
                    messages.value = applyMessageOverlays(applyReactionOverlays(merged))
                    pagedOlder = true
                }
                applyHasMore(page?.hasMore ?: hasMore.value)
                if (older.isNotEmpty()) olderPageCursors.addLast(cursor)
                // Scroll-into-unfetched-history lands undecrypted placeholders
                // that the recheck heals seconds later — arm the stale-paint
                // refetch for this session's pages right away.
                refreshStaleOlderPages()
            } finally {
                // A binder failure must not wedge pagination.
                loadingMore.value = false
            }
        }
    }

    private var pollJob: Job? = null
    /** Coalescing guard for [loadNewest] — one in-flight fetch/merge at a time. */
    private var loadJob: Job? = null

    /**
     * The page revision ([MatrixRepository.messagePageRevision]) the displayed
     * newest page was fetched against — captured BEFORE the fetch, so a bump
     * landing mid-fetch still reads as "newer than what I hold".
     */
    private var servedRevision = 0L

    /** One-shot guard for the pending-seed backstop retry (startPolling) —
     *  once fired, empty pending-seed pages fall back to "No messages yet."
     *  instead of re-arming the spinner. */
    private var pendingSeedRetryFired = false

    private companion object {
        /** Newest-page size (matches the server's THREAD_PAGE_SIZE). */
        const val PAGE_SIZE = 20
        /** The store's undecrypted-placeholder body (ThreadRowLogic's
         *  ENCRYPTED_PLACEHOLDER_BODY — :app has no import path to it); the
         *  marker [refreshStaleOlderPages] re-fetches against. */
        const val STUCK_DECRYPT_BODY = "[Encrypted message]"
        /**
         * Older-page size. Store-served pages are one indexed SELECT (the
         * thread-store rework), and with the 250-event top-up walk bigger
         * pages make scroll-back catch-up continuous instead of a 6-row
         * trickle per load (PLAN follow-up 2, 2026-09-19).
         */
        const val OLDER_PAGE_SIZE = 30
        /** Poll cadence while a voice note plays: its position advances
         *  without any page change, and only a poll reads it back. */
        const val THREAD_POLL_MS = 1_500L
        /** How close (ms) a real echo's timestamp must be to a "local-…" row. */
        const val OPTIMISTIC_MATCH_WINDOW_MS = 5 * 60 * 1000L
        /** How long a failed voice-note play error stays on the row. */
        const val VOICE_ERROR_DISMISS_MS = 3_000L
        /** Wait before the one-shot backstop retry for a pending-seed empty
         *  page (a failed background seed bumps nothing). */
        const val PENDING_SEED_RETRY_MS = 5_000L
    }
}

/** Load the next older page when the topmost visible message is within this many of the end. */
private const val OLDER_LOAD_THRESHOLD = 3

/** Optimistic rows (not yet echoed by sync) carry this id prefix. */
private const val LOCAL_ROW_PREFIX = "local-"

/** The double-tap like: the reaction key (Phase A, 2026-09-03). */
private const val LIKE_KEY = "❤️"

/**
 * How the server tags the user's own reactions — the overlay strings must
 * match the served format exactly ("You reacted $key").
 */
private const val OWN_REACTION_TAG_PREFIX = "You reacted "

/**
 * The signed-in user's own reaction keys on [message], read from the served
 * tags (which already carry the optimistic overlay). Ceiling: the server's
 * collapseReactionTags can fold the own tag into an "X and others
 * reacted …" merge, where this misses it — the same ceiling as the Phase A
 * toggle.
 */
private fun ownReactionKeys(message: ChatsMethods.GetMessages.Message): List<String> =
    message.reactions
        .filter { it.startsWith(OWN_REACTION_TAG_PREFIX) }
        .map { it.removePrefix(OWN_REACTION_TAG_PREFIX) }

/**
 * Max tap-to-resend attempts per message chain: each resend is a
 * NEW message, so past this the row shows a static "failed to deliver" instead
 * of offering another duplicate.
 */
private const val MAX_RESEND_ATTEMPTS = 2

/**
 * Failed messages older than this show a static "failed to deliver" — a stale
 * bridge FAIL isn't worth another duplicate send.
 */
private const val RESEND_MAX_AGE_MS = 4L * 60 * 60 * 1000

class ThreadScreen(
    private val sealedActivity: SealedLightActivity,
    private val room: ChatsMethods.GetRooms.Room,
) : LightScreen<Unit, ThreadViewModel>(sealedActivity) {

    override val viewModelClass: Class<ThreadViewModel>
        get() = ThreadViewModel::class.java

    override fun createViewModel(): ThreadViewModel =
        ThreadViewModel(room).also {
            Snapshots.init(lightContext.filesDir)
            it.seedThreadFromSnapshot()
            ChatClient.attachVoiceAudio(
                com.thelightphone.sdk.audio.DefaultLightAudio(sealedActivity),
            )
        }

    @Composable
    override fun Content() {
        val messages by viewModel.messages.collectAsState()
        val loading by viewModel.loading.collectAsState()
        val pendingSeed by viewModel.pendingSeed.collectAsState()
        val canSend by viewModel.canSend.collectAsState()
        val jumpToBottom by viewModel.jumpToBottom.collectAsState()
        val e2eeVerified by viewModel.e2eeVerified.collectAsState()
        val roomEncrypted by viewModel.roomEncrypted.collectAsState()
        val playingEventId by viewModel.playingEventId.collectAsState()
        val playingPositionMs by viewModel.playingPositionMs.collectAsState()
        val playingPositionAtMs by viewModel.playingPositionAtMs.collectAsState()
        val counterPending by viewModel.counterPending.collectAsState()
        val pausedEventId by viewModel.pausedEventId.collectAsState()
        val pausedPositionMs by viewModel.pausedPositionMs.collectAsState()
        val voiceError by viewModel.voiceError.collectAsState()
        val reactionError by viewModel.reactionError.collectAsState()
        // The "Loading messages…" placeholder only earns its pixels when the
        // serve is genuinely slow: a warm-store read paints in well under
        // this window, and flashing the text for it reads as jank. Quick
        // opens render silent; slow ones (cold room, store filling) still
        // get the indicator after the grace period.
        var showLoadingText by remember { mutableStateOf(false) }
        val waitingForFirstPage = messages.isEmpty() && (loading || pendingSeed)
        LaunchedEffect(waitingForFirstPage) {
            if (waitingForFirstPage) {
                delay(LOADING_TEXT_GRACE_MS)
                showLoadingText = true
            } else {
                showLoadingText = false
            }
        }
        // Context window: the long-pressed message
        // (null = the panel is hidden). Own rows (EDIT / UNSEND) park their
        // target here for the confirm panel.
        var contextMessage by remember { mutableStateOf<ChatsMethods.GetMessages.Message?>(null) }
        var unsendConfirm by remember { mutableStateOf<ChatsMethods.GetMessages.Message?>(null) }
        // COPY confirmation flash (feedback 2026-09-09) — fullscreen "copied".
        var copyFlash by remember { mutableStateOf(false) }
        // The panel's target resolved against the freshest polled snapshot (so
        // own-reaction detection never runs on a stale page) — declared here,
        // before the list, because the in-list dismiss scrim gates on it.
        val contextTarget = contextMessage?.let { ctx ->
            messages.lastOrNull { it.id == ctx.id }
        }?.takeIf { it.contentType != "redacted" }
        val muted by viewModel.muted.collectAsState()
        val typingNames by remember(room.id) {
            MatrixRepository.typingUsers
                .map { it[room.id].orEmpty() }
                .distinctUntilChanged()
        }.collectAsState(initial = MatrixRepository.typingUsers.value[room.id].orEmpty())
        val typingLabel = remember(room.isDirect, typingNames) {
            TypingIndicator.formatLabel(isDirect = room.isDirect, typerNames = typingNames)
        }
        val showReadStatus by ChatSettings.showReadStatus.collectAsState()
        val downloadOverMobile by ChatSettings.downloadOverMobile.collectAsState()
        val showTypingIndicator by ChatSettings.showTypingIndicator.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()
        // Row-state bundles collected once here instead of a 10-parameter
        // wall on [MessageRow]: the image fetch state, and the raw voice-note
        // playback state (the per-row id comparisons happen in [MessageRow]).
        val media = MediaState(viewModel.caches, downloadOverMobile, viewModel::loadMedia)
        val voice = VoiceState(
            playingEventId, playingPositionMs, playingPositionAtMs, counterPending,
            pausedEventId, pausedPositionMs, voiceError, viewModel::playVoiceNote,
        )
        // Restore the saved position at FIRST composition (the initial-params
        // overload): returning from the fullscreen photo viewer otherwise
        // created the list at the bottom and the post-composition scroll
        // landed a frame late, flashing the newest messages first. takeScrollToRestore is consume-once, so the restore
        // effect below no-ops on this path; a fresh open (0,0) keeps the
        // jump-to-bottom behavior.
        val initialRestore = viewModel.takeScrollToRestore()
        val listState = rememberLazyListState(
            initialFirstVisibleItemIndex = initialRestore?.first ?: 0,
            initialFirstVisibleItemScrollOffset = initialRestore?.second ?: 0,
        )

        // Load the persisted read-status toggle once (idempotent).
        LaunchedEffect(Unit) { ChatSettings.load(lightContext) }

        // Prioritised media: the newest image messages' bytes start downloading
        // the moment the page lands, so visible rows render as soon as their
        // bytes arrive (instead of only when each row composes and fetches).
        LaunchedEffect(messages) {
            messages.asReversed()
                .filter { it.contentType == "image" || it.contentType == "video" }
                .take(MEDIA_PREFETCH_COUNT)
                .forEach { viewModel.ensureMedia(it.id, downloadOverMobile) }
        }

        // An empty page in an encrypted room means the stored events couldn't
        // be decrypted — unverified device, or a fresh login whose key requests
        // haven't landed. Say so instead of lying about being empty.
        val needsDecryptionNotice = roomEncrypted && messages.isEmpty()

        // Status tag under our newest send: "seen" under the
        // newest outgoing message the other party actually read (m.read
        // receipt or Beeper READ status), "delivered" under our newest send
        // carrying a real DELIVERED status (bridge SUCCESS +
        // delivered_to_users — MatrixRepository maps it; no synthetic
        // "delivered" off a stopped SENDING spinner). The tag tracks the LATEST message: delivered
        // there, flipped to "seen" once the read position reaches it. When
        // the read position is still behind the newest send, delivered wins —
        // the seen-behind position marker only survives as the
        // fallback when there's no delivery evidence (plain Matrix rooms).
        // The list is oldest-first, so the last match is the newest.
        // Placement rules: the contact's reply being the thread's newest
        // drops both tags — a reply itself says "read everything" — except
        // "seen" stays when the read position is behind our newest send
        // (marks how far they got). No evidence → no tag. Groups get no tag
        // at all (the isDirect gate at the call site).
        val statusTag = remember(messages) { statusTagFor(messages) }

        // Infinite scroll + scroll-bar metrics, polled rather than
        // snapshotFlow-driven: in this Compose version reads of
        // LazyListState.layoutInfo don't invalidate snapshotFlow/derivedStateOf
        // on every scroll, so a snapshotFlow trigger
        // never fired — the list sat at its top with older messages one page
        // away and "older messages don't load". The poll reads the real layout
        // info each tick; the loadOlder condition is index-exact (the topmost
        // visible index vs the total), so rows prepended above the viewport
        // don't re-trigger it.
        val heightSampler = remember { HeightSampler() }
        var scrollMetrics by remember { mutableStateOf(listState.threadListMetrics(heightSampler)) }
        LaunchedEffect(listState) {
            while (true) {
                val info = listState.layoutInfo
                val topIndex = info.visibleItemsInfo.maxOfOrNull { it.index } ?: -1
                val total = info.totalItemsCount
                // A short page (few renderable rows — e.g. a bridged room whose
                // newest window is mostly ghost-filtered events) can't scroll,
                // so a scroll-position trigger never fires and older messages
                // dead-end. When every item is already visible, load regardless
                // of scroll position; loadOlder's own guards (loadingMore /
                // hasMore) keep this from looping, and each prepend eventually
                // makes the list scrollable.
                val allVisible = info.visibleItemsInfo.size >= total
                if (total > 0 && (topIndex >= total - OLDER_LOAD_THRESHOLD || allVisible)) {
                    viewModel.loadOlder()
                }
                scrollMetrics = listState.threadListMetrics(heightSampler)
                delay(if (listState.isScrollInProgress) 50L else 300L)
            }
        }

        LightTheme(colors = themeColors) {
            Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        // Pop with a Unit result so the caller's navigateTo
                        // callback fires — a thread opened via search then
                        // closes the search on back, landing on the main list.
                        // Callers without a callback
                        // are no-ops.
                        onClick = { goBack(Unit) },
                        contentDescription = "Back to chats",
                    ),
                    // Tapping the room name opens the contact overlay
                    // in a 1:1 it's the other party's
                    // identifier (their Matrix ID localpart = the bridge UID:
                    // a phone number on WhatsApp, a username on Instagram).
                    center = LightTopBarCenter.Text(
                        room.name,
                        onClick = { openContact() },
                    ),
                    rightButton = null,
                )
                if (showTypingIndicator && typingLabel != null) {
                    TypingIndicatorBar(typingLabel)
                }
                Box(modifier = Modifier.weight(1f)) {
                    when {
                        // Serve still in flight (loading or pending-seed): the
                        // grace window paints nothing; past the grace the
                        // loading text shows. "No messages yet." must never
                        // render here — the serve can still land rows or retry.
                        messages.isEmpty() && (loading || pendingSeed) && showLoadingText -> StatusText("Loading messages…")
                        // Grace window: no placeholder at all (blank beats a
                        // false "No messages yet." flash while the fetch runs).
                        messages.isEmpty() && (loading || pendingSeed) -> {}
                        // An encrypted room whose content can't be decrypted
                        // returns an empty page — say why instead of "No
                        // messages yet." (the text differs: unverified device
                        // vs. verified device still waiting for keys).
                        needsDecryptionNotice && messages.isEmpty() -> StatusText(
                            if (e2eeVerified == false) DECRYPTION_NOTICE else DECRYPTION_NOTICE_KEYS_PENDING
                        )
                        // Genuinely settled empty: the serve completed (and the
                        // pending-seed backstop, if it ran, landed) with no
                        // rows, and no snapshot seed existed to paint instead.
                        messages.isEmpty() -> StatusText("No messages yet.")
                        else -> Column(modifier = Modifier.fillMaxSize()) {
                            if (needsDecryptionNotice) DecryptionNotice(
                                if (e2eeVerified == false) DECRYPTION_NOTICE else DECRYPTION_NOTICE_KEYS_PENDING
                            )
                            // Messages grouped by time gap / sender / day (the
                            // day tag lives on the group-start timestamp —
                            // the centered day dividers
                            // were removed); display order is newest-first
                            // because reverseLayout puts index 0 at the bottom.
                            val rows = remember(messages) { buildThreadRows(messages) }
                            Box(modifier = Modifier.fillMaxSize()) {
                                LazyColumn(
                                    state = listState,
                                    reverseLayout = true,
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    items(rows, key = { it.key }) { row ->
                                        MessageRow(
                                            row.message,
                                            // In a 1:1 the other person's name is
                                            // redundant — the thread is the
                                            // conversation with them. In groups,
                                            // the name shows at the start of each
                                            // sender's group (same rows that carry
                                            // the timestamp).
                                            showSender = !room.isDirect && row.showTime,
                                            showTime = row.showTime,
                                            photos = row.photos,
                                            statusTag = statusTag
                                                ?.takeIf { row.message.id == it.first && room.isDirect }
                                                // Show read status only gates "seen" —
                                                // "delivered" shows regardless (2026-09-06).
                                                ?.takeIf { it.second != "seen" || showReadStatus }
                                                ?.second,
                                            media = media,
                                            voice = voice,
                                            reactionError = reactionError,
                                            onRetrySend = viewModel::retrySend,
                                            onResendAsNew = viewModel::resendAsNew,
                                            onToggleLike = viewModel::toggleLike,
                                            onOpenContext = { contextMessage = it },
                                            onOpenPhotos = { batch, index ->
                                                // A batch opens as one vertical strip
                                                // at the tapped thumbnail; a single
                                                // image is a one-page strip.
                                                navigateTo(screenFactory = {
                                                    FullscreenImageScreen(
                                                        it, room.id,
                                                        pages = batch.map { photo ->
                                                            PhotoViewerPage(
                                                                eventId = photo.id,
                                                                bytes = media.caches.media[photo.id],
                                                                video = photo.contentType == "video",
                                                            )
                                                        },
                                                        startIndex = index,
                                                    )
                                                })
                                            },
                                        )
                                    }
                                }
                                // Thread rows vary in height, so the SDK's
                                // uniform-height LightLazyScrollView can't drive the
                                // thumb — ThreadScrollBar estimates from the real
                                // lazy layout (same rail + thumb look as the SDK
                                // bar). The metrics loop above feeds it.
                                if (scrollMetrics.overflows) {
                                    val scope = rememberCoroutineScope()
                                    ThreadScrollBar(
                                        contentScrollOffsetPx = scrollMetrics.displayScrollPx,
                                        maxContentScrollOffsetPx = scrollMetrics.maxScrollPx,
                                        onScrollTo = { targetPx ->
                                            val m = scrollMetrics
                                            if (m.maxScrollPx > 0f && m.avgItemHeightPx > 0f) {
                                                // targetPx is in flipped (display)
                                                // space — convert back to list space.
                                                val target = (m.maxScrollPx - targetPx)
                                                    .coerceIn(0f, m.maxScrollPx)
                                                val itemCount = listState.layoutInfo.totalItemsCount
                                                if (itemCount > 0) {
                                                    val index = (target / m.avgItemHeightPx)
                                                        .toInt().coerceIn(0, itemCount - 1)
                                                    val offset = (target - index * m.avgItemHeightPx)
                                                        .roundToInt()
                                                    scope.launch { listState.scrollToItem(index, offset) }
                                                }
                                            }
                                        },
                                        modifier = Modifier
                                            .align(Alignment.CenterEnd)
                                            .fillMaxHeight(),
                                    )
                                }
                            }
                        }
                    }
                    // A tap on the free area between the top bar and the panel
                    // dismisses it — an invisible
                    // scrim over that band only (last child of this Box, drawn
                    // over the rows): top-padded clear of the top bar (back +
                    // room name stay tappable) and ending at the panel's top
                    // edge, so taps on the panel itself never dismiss.
                    if (contextTarget != null) {
                        // Tap-away dismiss buzzes like every other panel
                        // dismissal, gated by the
                        // same LocalHapticsEnabled the rows read.
                        val scrimBuzz = rememberHapticBuzz()
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .fillMaxHeight(0.5f)
                                .padding(top = 3f.gridUnitsAsDp())
                                .pointerInput(Unit) {
                                    detectTapGestures(onTap = {
                                        scrimBuzz()
                                        contextMessage = null
                                    })
                                },
                        )
                    }
                }
                // Read-only / announcement rooms: the user can't post here, so
                // the composer bar stays hidden (only reactions remain).
                if (canSend) {
                    LightBottomBar(
                        modifier = Modifier.navigationBarsPadding(),
                        items = listOf(
                            // Record a voice note — bottom left, like the built-in
                            // Messages app's layout (dev carried the same slot).
                            LightBarButton.LightIcon(
                                icon = LightIcons.MICROPHONE,
                                onClick = {
                                    navigateTo(screenFactory = { RecordVoiceNoteScreen(it, room.id) }) { sent ->
                                        if (sent) viewModel.scrollToNewestWhenPosted()
                                    }
                                },
                                contentDescription = "Record voice note",
                            ),
                            // Attach a photo — bottom middle, between voice note and compose.
                            LightBarButton.LightIcon(
                                icon = LightIcons.ADD,
                                onClick = {
                                    navigateTo(screenFactory = { PickPhotoScreen(it, room.id) })
                                },
                                contentDescription = "Attach photo",
                            ),
                            LightBarButton.LightIcon(
                                icon = LightIcons.COMPOSE_MESSAGE,
                                onClick = { openComposer() },
                                contentDescription = "New message",
                            ),
                        ),
                    )
                }
            }
            // Context window: the long-pressed message's
            // panel over the bottom half — received rows get LIKE MESSAGE /
            // REACT (+ EDIT/REMOVE REACTION once a reaction exists); own rows
            // get EDIT / UNSEND (gated per row by
            // the bridge caps). Actions act on the freshest polled snapshot
            // so own-reaction detection never runs on a stale page.
            ContextWindowOverlay(
                message = contextTarget,
                ownReaction = contextTarget?.let(::ownReactionKeys)?.firstOrNull(),
                onLike = { contextTarget?.let { viewModel.setReaction(it, LIKE_KEY) } },
                onReact = { key -> contextTarget?.let { viewModel.setReaction(it, key) } },
                onRemoveReaction = { contextTarget?.let { viewModel.removeReaction(it) } },
                onEdit = { contextTarget?.let { openComposer(edit = it) } },
                onUnsend = { contextTarget?.let { unsendConfirm = it } },
                onDiscard = { contextTarget?.let { viewModel.discardLocalMessage(it) } },
                onReply = { contextTarget?.let { openComposer(reply = it) } },
                onCopy = { copyFlash = true },
                onDismiss = { contextMessage = null },
                canReply = canSend,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
            }
            // Unsend confirmation: one accidental
            // long-press must not nuke a message — the same fullscreen-panel
            // grammar as the photo viewer's save confirm.
            unsendConfirm?.let { target ->
                UnsendConfirmPanel(
                    target = target,
                    onConfirm = {
                        viewModel.unsendMessage(target)
                        unsendConfirm = null
                    },
                    onDismiss = { unsendConfirm = null },
                )
            }
            // COPY confirmation: the fullscreen "copied" flash (was wired to
            // the state but never mounted here, so the feed showed nothing).
            CopyFlashOverlay(visible = copyFlash, onDismiss = { copyFlash = false })

        }

        // Show the newest messages on open (and after sending); not on older
        // pages, which arrive while the user is reading further up. Returning
        // from the fullscreen photo viewer restores the position at first
        // composition (the list state's initial params above) — the
        // takeScrollToRestore here is the consume-once guard, so that path
        // never re-scrolls or jumps to the bottom; the jumpToBottom key keeps the effect re-firing when
        // the flag flips after the load.
        LaunchedEffect(jumpToBottom, messages.size) {
            if (messages.isEmpty()) return@LaunchedEffect
            viewModel.takeScrollToRestore()?.let { (index, offset) ->
                listState.scrollToItem(index, offset)
                return@LaunchedEffect
            }
            if (jumpToBottom) {
                // A new row can land in the same frame as this jump: the list
                // anchors on the old row by key, leaving the inserted newest
                // row (index 0) just below the fold. Re-assert after layout
                // until the bottom actually holds.
                var tries = 0
                do {
                    listState.scrollToItem(0) // index 0 = the bottom in reverseLayout
                    withFrameNanos { }
                    tries++
                } while (
                    (listState.firstVisibleItemIndex != 0 ||
                        listState.firstVisibleItemScrollOffset != 0) && tries < 5
                )
                viewModel.saveScroll(0, 0)
                viewModel.jumpToBottom.value = false
            }
        }

        // Save the thread's scroll position continuously (the ViewModel holds
        // it across the photo-viewer navigation; see takeScrollToRestore).
        // The small delay skips the fresh composition's pre-scroll snapshot —
        // index 0 before the jump/restore scroll lands.
        LaunchedEffect(listState) {
            delay(100)
            snapshotFlow {
                listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
            }.distinctUntilChanged().collect { (index, offset) ->
                viewModel.saveScroll(index, offset)
            }
        }
    }

    private fun openComposer(
        edit: ChatsMethods.GetMessages.Message? = null,
        reply: ChatsMethods.GetMessages.Message? = null,
    ) {
        navigateTo(screenFactory = { ComposerScreen(it, room.id, room.name, edit, reply) }) { result ->
            if (result != null) {
                if (edit == null) {
                    // The message went out — drop the restored draft so the
                    // next open starts clean (feedback 2026-08-22).
                    composerDrafts.remove(room.id)
                    // Show the sent message immediately (optimistic echo); the
                    // poll replaces the row with the real event once sync lands.
                    // A reply carries its target's excerpt context so the row
                    // renders its header from the first frame (the sync echo
                    // re-resolves sender/excerpt server-side).
                    viewModel.addOptimistic(
                        ChatsMethods.GetMessages.Message(
                            id = result.id,
                            sender = "",
                            senderName = "",
                            body = result.body,
                            timestampMs = result.timestampMs,
                            isMine = true,
                            replyToId = reply?.id,
                            replyToSender = reply?.senderName?.takeIf { it.isNotBlank() },
                            replyToExcerpt = reply?.let { replyExcerptOf(it.body) },
                        ),
                    )
                } else {
                    // Edit: the row shows the new body instantly via
                    // the overlay; the poll's served page drops it once the
                    // edit echo lands.
                    viewModel.applyEditEcho(result.id, result.body)
                }
                viewModel.loadNewest(quiet = true)
            }
        }
    }

    /**
     * The contact overlay: the identifier line is the
     * bridge UID when it IS the number/username — see [contactIdentifier].
     */
    private fun openContact() {
        navigateTo(screenFactory = {
            ContactScreen(
                it,
                room.id,
                room.name,
                room.network,
                community = room.community,
                contactIdentifier(room.contactId, room.name, room.contactPhone),
                room.contactPhone,
                muted = viewModel.muted,
                onToggleMute = viewModel::toggleMuted,
                pinned = viewModel.pinned,
                onTogglePin = viewModel::togglePinned,
                archived = viewModel.archived,
                onToggleArchive = viewModel::toggleArchived,
            )
        })
    }
}

private const val DECRYPTION_NOTICE =
    "Encrypted — verify this device to read messages (Settings → Account → Verify Device)"

/** Verified device, but the megolm sessions for this room's history haven't
 *  arrived (fresh login without a key backup): the events are stored, the keys
 *  are pending from the account's other devices. */
private const val DECRYPTION_NOTICE_KEYS_PENDING =
    "Encrypted — history can't be read yet, keys from your other devices are pending (Settings → Account → Verify Device)"

/**
 * The unsend confirmation. LP3: the
 * question reads big, the message previews under it (3 lines, ellipsized), the
 * destructive action sits alone in the bottom bar, and back (<, top left)
 * cancels — the composer's navigation grammar, not a modal.
 */
@Composable
private fun UnsendConfirmPanel(
    target: ChatsMethods.GetMessages.Message,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LightThemeTokens.colors.background),
    ) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(
                icon = LightIcons.BACK,
                onClick = onDismiss,
                contentDescription = "Back",
            ),
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 2f.gridUnitsAsDp()),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                LightText(
                    text = "Are you sure you want to unsend this message?",
                    variant = LightTextVariant.Subheading,
                    align = TextAlign.Center,
                )
                LightText(
                    text = target.body.ifBlank { "[Message]" },
                    variant = LightTextVariant.Paragraph,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    align = TextAlign.Center,
                    modifier = Modifier.padding(top = 1f.gridUnitsAsDp()),
                )
            }
        }
        LightBottomBar(
            modifier = Modifier.navigationBarsPadding(),
            items = listOf(
                LightBarButton.Text(
                    text = "CONFIRM",
                    onClick = onConfirm,
                ),
            ),
        )
    }
}

@Composable
private fun DecryptionNotice(text: String) {
    LightText(
        text = text,
        variant = LightTextVariant.Detail,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 12.dp),
    )
}

@Composable
private fun TypingIndicatorBar(text: String) {
    LightText(
        text = text,
        variant = LightTextVariant.Superfine,
        align = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 0.5f.gridUnitsAsDp()),
    )
}

/** One row of the thread: a message. [showTime]: whether this
 *  message starts a group (a new day, a different sender, or a gap of
 *  [GROUP_WINDOW_MS] from the previous message) — the only messages that
 *  carry a timestamp. The timestamp itself carries the day tag
 *  ("Yesterday", weekday, "Aug 12") when the message isn't from today
 */
internal data class ThreadRow(
    val message: ChatsMethods.GetMessages.Message,
    val showTime: Boolean,
    /** Non-empty only for a collapsed multi-photo batch (oldest-first). */
    val photos: List<ChatsMethods.GetMessages.Message> = emptyList(),
) {
    val key: String get() = message.id
}

/**
 * Messages in display order (newest first — the LazyColumn is reverseLayout,
 * so index 0 sits at the bottom). Consecutive same-sender messages within
 * [GROUP_WINDOW_MS] form a group that shows its timestamp only on the first
 * message; each new day also starts a group, and that first message's
 * timestamp carries the day tag ("Yesterday", the weekday, or "Aug 12" —
 * never "Today").
 */
/**
 * Delivery tag under the newest own message ("sent" → "delivered" → "seen"),
 * or null. "sent" holds from the homeserver ack through the sync echo until
 * real delivery/read evidence lands, so the tag never blinks out between
 * sent and delivered (LP3 feedback 2026-12-16).
 */
internal fun statusTagFor(messages: List<ChatsMethods.GetMessages.Message>): Pair<String, String>? {
    val newestRead = messages.lastOrNull { it.isMine && (it.read || it.sendStatus == "READ") }
    val newestMine = messages.lastOrNull { it.isMine }
    val replyIsNewest = messages.lastOrNull()?.isMine == false
    val seen = if (newestRead != null && newestRead.id == newestMine?.id && replyIsNewest) null
        else newestRead?.id?.let { it to "seen" }
    val delivered = newestMine
        ?.takeIf { it.sendStatus == "DELIVERED" && !replyIsNewest }
        ?.let { it.id to "delivered" }
    val sent = newestMine
        ?.takeIf {
            !replyIsNewest &&
                !it.id.startsWith(LOCAL_ROW_PREFIX) &&
                it.sendStatus?.startsWith("FAIL_") != true &&
                it.sendStatus != "DELIVERED" &&
                it.sendStatus != "READ"
        }
        ?.let { it.id to "sent" }
    return if (newestRead?.id == newestMine?.id) seen ?: delivered else delivered ?: sent ?: seen
}

internal fun buildThreadRows(messages: List<ChatsMethods.GetMessages.Message>): List<ThreadRow> {
    val rows = mutableListOf<ThreadRow>()
    var prevDay: LocalDate? = null
    var prevMessage: ChatsMethods.GetMessages.Message? = null
    for (message in messages) { // oldest-first, as the view model stores them
        if (message.timestampMs <= 0) {
        rows += ThreadRow(message, showTime = true)
            continue
        }
        val day = dayOf(message.timestampMs)
        val newDay = prevDay != null && day != prevDay
        val showTime = newDay || prevMessage == null ||
            prevMessage.sender != message.sender ||
            message.timestampMs - prevMessage.timestampMs >= GROUP_WINDOW_MS
        rows += ThreadRow(message, showTime)
        prevMessage = message
        prevDay = day
    }
    // Collapse consecutive same-sender photos into one grid row (2+ = a batch).
    // The row keeps the batch's first timestamp and the newest message's
    // metadata (caption/status), with the whole batch for the thumbnails.
    val collapsed = mutableListOf<ThreadRow>()
    var i = 0
    while (i < rows.size) {
        val first = rows[i]
        if (first.message.contentType == "image") {
            var j = i + 1
            while (
                j < rows.size &&
                rows[j].message.contentType == "image" &&
                rows[j].message.sender == first.message.sender &&
                rows[j].message.timestampMs > 0 &&
                rows[j - 1].message.timestampMs > 0 &&
                rows[j].message.timestampMs - rows[j - 1].message.timestampMs < PHOTO_BATCH_WINDOW_MS
            ) {
                j++
            }
            if (j - i >= 2) {
                val batch = rows.subList(i, j)
                collapsed += ThreadRow(
                    message = batch.last().message,
                    showTime = first.showTime,
                    photos = batch.map { it.message },
                )
                i = j
                continue
            }
        }
        collapsed += first
        i++
    }
    return collapsed.asReversed()
}

/** Consecutive same-sender messages closer than this share one timestamp. */
private const val GROUP_WINDOW_MS = 15 * 60 * 1000L

/** Consecutive same-sender photos closer than this form one grid batch.
 *  Shorter than the timestamp group: multi-select sends sequentially, so a
 *  batch spreads over seconds to a couple of minutes, while separate
 *  sends minutes apart stay separate rows. */
private const val PHOTO_BATCH_WINDOW_MS = 2 * 60 * 1000L
/** Grace before the "Loading messages…" placeholder shows — a warm-store
 *  serve paints faster than this; showing the text for it is a flash.
 *  Shared with the list's restore-text grace (same window, same rationale). */
internal const val LOADING_TEXT_GRACE_MS = 300L

/** One-line excerpt of a reply target's body for an optimistic row's header
 *  (the sync echo re-resolves it server-side): the first non-empty line,
 *  capped with an ellipsis. */
internal fun replyExcerptOf(body: String): String? =
    body.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { if (it.length > 80) it.take(79) + "…" else it }

/** Hard display cap for a quoted reply excerpt: keeps the whole
 *  `reply to "…" ` line (prefix + closing quote included) inside one
 *  Superfine line on the LP3. ponytail: char-count heuristic, not measured —
 *  bump down if the closing quote ever clips. */
internal const val REPLY_EXCERPT_DISPLAY_MAX = 32

/** `reply to "first 32 chars…"` — capped so the closing quote always shows. */
internal fun cappedReplyExcerpt(excerpt: String): String =
    if (excerpt.length >= REPLY_EXCERPT_DISPLAY_MAX) {
        excerpt.take(REPLY_EXCERPT_DISPLAY_MAX - 1) + "…"
    } else {
        excerpt
    }

/**
 * Outgoing message body: left-aligned text in a block sized to the WIDEST
 * line (measured without a width cap, then clipped to the message column's
 * max width), so the block hugs the text instead of the full column — a long
 * unbreakable word (a URL, an email address) no longer collapses the block to
 * the width of the short line before it. The block never exceeds the column cap, so no line spans
 * edge to edge. The body arrives already rendered
 * ([formattedMessage] — the markdown markup rides on the spans, and the
 * measurement below sees the FINAL string, markup applied).
 */
@Composable
private fun OutgoingBodyText(
    body: AnnotatedString,
    maxWidthPx: Int,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val style = LightThemeTokens.typography.paragraph.scaledForScreenHeight()
    val widthDp = remember(body, maxWidthPx, density, style) {
        val layout = textMeasurer.measure(
            text = body,
            style = style,
            // No width cap: the widest natural line sizes the block (capped
            // below at the column max). Measuring with the cap would break the
            // first line before an overlong word and size the block to that
            // shortened line.
            constraints = Constraints(),
        )
        var widestPx = 0f
        for (i in 0 until layout.lineCount) {
            widestPx = maxOf(widestPx, layout.getLineRight(i))
        }
        // Round UP: the box must be at least as wide as a line's last word —
        // a sub-pixel shortfall flips the wrap and drops the word to line 2,
        // leaving the gap on the top line.
        val w = minOf(ceil(widestPx), maxWidthPx.toFloat())
        with(density) { w.toFloat().toDp() }
    }
    Text(
        text = body,
        style = style,
        color = LightThemeTokens.colors.content,
        modifier = modifier
            .padding(top = 1.dp)
            .width(widthDp),
    )
}

/** Incoming message body: LightText for plain rows, the rendered
 *  [formattedMessage] spans (same paragraph typography/color) for rows whose
 *  event carried a formatted variant (and Basic Markdown is on). */
@Composable
private fun IncomingBodyText(
    message: ChatsMethods.GetMessages.Message,
    modifier: Modifier = Modifier,
) {
    // Basic Markdown off (Features): the plain body renders, no spans
    // (feedback 2026-09-22).
    val showMarkdown by ChatSettings.showMarkdown.collectAsState()
    val html = message.formattedHtml.takeIf { showMarkdown }
    if (html == null) {
        LightText(
            text = message.body,
            variant = LightTextVariant.Paragraph,
            modifier = modifier,
        )
    } else {
        Text(
            text = formattedMessage(
                html,
                message.body,
            ),
            style = LightThemeTokens.typography.paragraph.scaledForScreenHeight(),
            color = LightThemeTokens.colors.content,
            modifier = modifier,
        )
    }
}

/** Visible rows own their bytes; shared caches only retain bounded reopening data. */
private data class MediaState(
    val caches: ThreadCaches,
    val allowMobile: Boolean,
    val load: suspend (String, Boolean) -> ByteArray?,
)

/** Voice-note row state shared by every row: the raw playback state from the
 *  view model (see [AudioMessageContent]). Collected once in
 *  [ThreadScreen.Content]; the per-row comparisons (message.id vs the
 *  playing/paused event id, the per-row error) happen in [MessageRow]. */
private data class VoiceState(
    val playingEventId: String?,
    val playingPositionMs: Long?,
    val playingPositionAtMs: Long,
    val counterPending: Boolean,
    val pausedEventId: String?,
    val pausedPositionMs: Long?,
    val error: Pair<String, String>?,
    val onPlayVoiceNote: (String) -> Unit,
)

@Composable
private fun MessageRow(
    message: ChatsMethods.GetMessages.Message,
    showSender: Boolean,
    showTime: Boolean,
    photos: List<ChatsMethods.GetMessages.Message>,
    statusTag: String?,
    media: MediaState,
    voice: VoiceState,
    reactionError: Pair<String, String>?,
    onRetrySend: (ChatsMethods.GetMessages.Message) -> Unit,
    onResendAsNew: (ChatsMethods.GetMessages.Message) -> Unit,
    onToggleLike: (ChatsMethods.GetMessages.Message) -> Unit,
    onOpenContext: (ChatsMethods.GetMessages.Message) -> Unit,
    onOpenPhotos: (List<ChatsMethods.GetMessages.Message>, Int) -> Unit,
) {
    // Features toggles (feedback 2026-09-22): reaction tags/double-tap like,
    // and markdown body rendering.
    val showReactions by ChatSettings.showReactions.collectAsState()
    val showMarkdown by ChatSettings.showMarkdown.collectAsState()
    // A buffer keeps message text off the far screen edge. Outgoing
    // messages sit on the right and incoming on the left — the built-in Phone
    // app's layout — each capped at ~7/8 of the row width so long text never
    // spans edge to edge.
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            // A little extra air between senders: the group-start rows (which
            // carry the timestamp + name) get more top padding; same-sender
            // grouped rows stay tight.
            .padding(
                // Outgoing text gets a wider right buffer so it stays clear of
                // the thread scrollbar (feedback 2026-08-17).
                start = 1.5f.gridUnitsAsDp(),
                end = if (message.isMine) 2.5f.gridUnitsAsDp() else 1.5f.gridUnitsAsDp(),
                top = if (showTime) 8.dp else 3.dp,
                bottom = if (showTime) 8.dp else 3.dp,
            ),
    ) {
        // Bridge system messages (m.notice: "Turned off disappearing
        // messages", timer-set notices, …) are a quiet centered small line —
        // not a normal message from the contact. Solid white,
        // like the timestamps/labels: hierarchy from size, not dimming.
        if (message.contentType == "notice") {
            LightText(
                text = message.body,
                variant = LightTextVariant.Superfine,
                align = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            return@BoxWithConstraints
        }
        // Tombstones: the message was unsent (redacted).
        // Rendered like a normal text row — same size and sender alignment,
        // "[Message unsent]" body, no reactions/status/gestures (the event is
        // gone for everyone). The old centered Superfine placeholder read as
        // transient and out of place. The gesture
        // gate below requires contentType == "text", so tombstones stay inert.
        // The outgoing body's column cap (0.875 × the row content width):
        // outgoing text is measured against it so the block never spans the
        // full row; the block width itself comes from
        // [OutgoingBodyText] (the widest line, capped here).
        val bodyMaxWidthPx = with(LocalDensity.current) {
            (maxWidth * MESSAGE_WIDTH_FRACTION).toPx().roundToInt()
        }
        val inFlight = isLocalMessageId(message.id)
        val failed = message.sendStatus?.startsWith("FAIL_") == true
        // Locally-failed rows (the outbox recorded a send error, txn still
        // pending) are tappable — tap re-sends the same transaction
        // Bridge-reported FAIL_* text rows (real event id, no
        // txn to retry) re-send the same body as a NEW message instead
        // Non-text bridge failures stay a plain marker.
        val retryable = failed && message.sendStatus == "FAIL_LOCAL_SEND" && inFlight
        val retryableNew = failed && !inFlight && message.contentType == "text" && message.body.isNotBlank()
        // Resend budget per message chain: after
        // [MAX_RESEND_ATTEMPTS] — or once the message is older than
        // [RESEND_MAX_AGE_MS] — the row turns static "failed to deliver":
        // no more duplicate sends.
        val resendAttempts by media.caches.resends.observe().collectAsState()
        val resendExhausted = retryableNew && (
            (resendAttempts[message.id] ?: 0) >= MAX_RESEND_ATTEMPTS ||
                System.currentTimeMillis() - message.timestampMs >= RESEND_MAX_AGE_MS
            )
        Column(
            modifier = Modifier
                .fillMaxWidth(MESSAGE_WIDTH_FRACTION)
                .align(if (message.isMine) Alignment.CenterEnd else Alignment.CenterStart)
                // Local pending/failed rows: long-press opens DISCARD, and a
                // locally-failed row also resends on tap. Bridge-failed sent
                // text rows resend as a new message on tap.
                .then(
                    when {
                        inFlight -> {
                            val gestureMessage by rememberUpdatedState(message)
                            val isRetryable by rememberUpdatedState(retryable)
                            val buzz = rememberHapticBuzz()
                            Modifier.pointerInput(message.id) {
                                detectTapGestures(
                                    onTap = {
                                        if (isRetryable) {
                                            buzz()
                                            onRetrySend(gestureMessage)
                                        }
                                    },
                                    onLongPress = {
                                        buzz()
                                        onOpenContext(gestureMessage)
                                    },
                                )
                            }
                        }
                        retryableNew && !resendExhausted -> Modifier.lightClickable(onClick = { onResendAsNew(message) })
                        else -> Modifier
                    },
                )
                // Double-tap a received TEXT row to like/
                // unlike it; long-press opens the context
                // window over the bottom half; OWN text
                // rows open it too (EDIT / UNSEND), when the
                // bridge caps still allow either. `combinedClickable`/
                // `lightClickable` can't do double-tap. Media rows carry their
                // own gestures inside their content composables (image tap =
                // viewer, voice-note tap = play, long-press = context window)
                // — the text gate stays text-
                // only; failed / in-flight rows keep their retry tap.
                .then(
                    if (!failed && !inFlight && message.contentType == "text" &&
                        (!message.isMine || message.canEdit || message.canUnsend)
                    ) {
                        // pointerInput's block survives recomposition when the
                        // key (the stable event id) doesn't change — without
                        // rememberUpdatedState the callbacks captured the
                        // first-composed row snapshot, so a toggle computed
                        // against stale reactions re-SENT the like every time.
                        val gestureMessage by rememberUpdatedState(message)
                        // The double-tap like dies with the Reactions toggle;
                        // rememberUpdatedState keeps the gesture block (keyed by
                        // the stable event id) reading the live flag.
                        val reactionsEnabled by rememberUpdatedState(showReactions)
                        // (the Phone tool's native
                        // half-panel grammar): NO vibration on finger-down —
                        // the haptic fires on actual gestures. A
                        // like double-tap buzzes on BOTH taps, so every clean
                        // tap buzzes (the same feel as the chat list's
                        // lightClickable) and the second tap inside the system
                        // double-tap window toggles the like. Compose's
                        // onDoubleTap swallows the first tap's haptic — hence
                        // the manual count. detectTapGestures reports taps only
                        // on a clean up (no movement past the touch slop), so
                        // scrolling never buzzes, same as the list. Gated by
                        // the same LocalHapticsEnabled the SDK's lightClickable
                        // reads; the SDK's context-based haptic helper is
                        // plugin-banned in tool code, so this goes through
                        // Compose's haptic API instead (see [rememberHapticBuzz]).
                        val buzz = rememberHapticBuzz()
                        Modifier
                            .pointerInput(message.id) {
                                val doubleTapMs = viewConfiguration.doubleTapTimeoutMillis
                                var lastTapMs = 0L
                                detectTapGestures(
                                    // The like guards isMine itself (own rows never
                                    // react) — one gesture block serves both sides.
                                    onTap = {
                                        buzz()
                                        val now = System.currentTimeMillis()
                                        if (now - lastTapMs < doubleTapMs) {
                                            lastTapMs = 0L
                                            if (reactionsEnabled) onToggleLike(gestureMessage)
                                        } else {
                                            lastTapMs = now
                                        }
                                    },
                                    onLongPress = {
                                        buzz()
                                        onOpenContext(gestureMessage)
                                    },
                                )
                            }
                    } else {
                        Modifier
                    },
                ),
            horizontalAlignment = if (message.isMine) Alignment.End else Alignment.Start,
        ) {
            if (showSender && !message.isMine && message.senderName.isNotBlank()) {
                LightText(
                    text = message.senderName,
                    variant = LightTextVariant.Detail,
                )
            }
            // Only the first message of a group carries the time —
            // consecutive same-sender messages within 15 minutes are combined
            // visually, while the sender/alignment stays on every message.
            // An IN-FLIGHT row shows "SENDING" even inside a group — the group
            // would otherwise hide the slot entirely, and the just-sent
            // message must still be visibly pending.
            // When the server confirms it, the served page swaps in the real
            // row: grouped → it merges under the shared timestamp; otherwise
            // it carries its own. A failed send shows its time, not SENDING.
            // Bridged call notice ("Incoming call. Use the … app to answer.",
            // lowercased to "incoming call" on the row — LP3 feedback
            // 2026-09-25). Timestamp stays above; the glyph+text line gets
            // extra air below it (feedback: the default 1 dp line gap read
            // as cramped under the glyph).
            val incomingCallNotice = !message.isMine && message.body.startsWith("Incoming call")
            if (showTime || (inFlight && !failed)) {
                LightText(
                    text = if (inFlight && !failed) {
                        "SENDING"
                    } else {
                        formatMessageTime(message.timestampMs)
                    },
                    variant = LightTextVariant.Superfine,
                    // Solid white — timestamps read like the rest of the
                    // message, not dimmed (feedback 2026-08-21).
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
            // A forwarded message carries a small "forwarded" tag — the
            // bridge's WhatsApp forward marker, lifted out of the body by the
            // companion and served as this flag. Every forwarded row shares
            // one grammar, incoming or own: the ↷ glyph sits beside the
            // content on the row's outer side — leading it on incoming rows
            // (the phone icon on an incoming call), trailing it on own rows —
            // centred vertically on it, and the lowercase
            // "forwarded" word sits under the whole block — same spot as the
            // other tags. Tight, lowercase, consistent with the other tags.
            // Media rows open the context window on long-press — received rows always (LIKE/REACT),
            // own rows only while the bridge still allows an unsend
            // (canEdit never applies to media; otherwise no panel at all).
            val contextGesture = if (!message.isMine || inFlight || message.canUnsend) {
                { onOpenContext(message) }
            } else null
            val imageRetrySend: (() -> Unit)? = if (retryable) {
                { onRetrySend(message) }
            } else null
            if (message.contentType == "image") {
                ForwardedMediaRow(message, caption = message.caption) {
                    if (photos.size > 1) {
                        PhotoBatchContent(
                            photos = photos,
                            media = media,
                            onOpen = onOpenPhotos,
                            onOpenContext = onOpenContext,
                            onRetrySend = onRetrySend,
                        )
                    } else {
                        ImageMessageContent(
                            message, media,
                            onOpenImage = { onOpenPhotos(listOf(message), 0) },
                            contextGesture, imageRetrySend,
                        )
                    }
                }
            } else if (message.contentType == "video") {
                ForwardedMediaRow(message, caption = message.caption) {
                    ImageMessageContent(
                        message, media,
                        onOpenImage = { onOpenPhotos(listOf(message), 0) },
                        contextGesture, imageRetrySend,
                    )
                }
            } else if (message.contentType == "audio") {
                ForwardedMediaRow(message, caption = message.caption) {
                    AudioMessageContent(
                        message = message,
                        playing = message.id == voice.playingEventId,
                        playingPositionMs = voice.playingPositionMs,
                        playingPositionAtMs = voice.playingPositionAtMs,
                        counterPending = voice.counterPending,
                        paused = message.id == voice.pausedEventId,
                        pausedPositionMs = voice.pausedPositionMs,
                        error = voice.error?.takeIf { it.first == message.id }?.second,
                        onTogglePlay = { voice.onPlayVoiceNote(message.id) },
                        onOpenContext = contextGesture,
                    )
                }
            } else {
                // Reply excerpt header: one line quoting the original —
                // `reply to "Message from the…"` — above the body, flush with
                // the text edge (no indent — feedback 2026-09-22). No name
                // prefix (feedback
                // 2026-09-12): the quote alone identifies the target; the
                // composer's reply toptag shows the quote alone, where the
                // "reply to" prefix is redundant under the "Replying To" title.
                // Data only, no tap (calm design; the excerpt suffices). Text
                // rows only; media rows skip it. Blank (target unresolved — a
                // pending echo carries the id only) renders nothing.
                message.replyToId?.takeIf { message.contentType == "text" }?.let {
                    val excerpt = message.replyToExcerpt?.takeIf { it.isNotBlank() }
                    val header = excerpt?.let { "reply to \"${cappedReplyExcerpt(it)}\"" }.orEmpty()
                    if (header.isNotBlank()) {
                        LightText(
                            text = header,
                            variant = LightTextVariant.Superfine,
                            maxLines = 1,
                            modifier = Modifier.padding(top = 1.dp),
                        )
                    }
                }
                if (message.forwarded) {
                    // Forwarded text — incoming and own share the grammar: the
                    // ↷ glyph leads the body on incoming rows, trails it on
                    // own rows (centred vertically on it —
                    // [ForwardedArrowGlyph]: Paragraph
                    // scaled ~2.1x about a low pivot keeps the ink centered on
                    // the body's line box), the lowercase "forwarded" word
                    // under the whole block.
                    Column(
                        modifier = Modifier.padding(top = 1.dp),
                        // The tag tracks the block's own edge — right on own
                        // rows, left on incoming (feedback 2026-09-08).
                        horizontalAlignment = if (message.isMine) Alignment.End else Alignment.Start,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Side follows the row's direction grammar (the
                            // phone icon on an incoming call): incoming rows
                            // lead with the glyph, own rows trail it — the
                            // same 0.5 buffer either way.
                            if (!message.isMine) {
                                ForwardedArrowGlyph(
                                    modifier = Modifier.padding(end = 0.5f.gridUnitsAsDp()),
                                )
                            }
                            if (message.isMine) {
                                // Outgoing: block sized to the first line so
                                // the top line's last word touches the right
                                // edge (see [OutgoingBodyText]). weight keeps
                                // the trailing glyph alive on multi-line rows —
                                // unweighted, the body measured across the full
                                // row width and squeezed the glyph to nothing.
                                OutgoingBodyText(
                                    formattedMessage(
                                        if (showMarkdown) message.formattedHtml ?: "" else "",
                                        message.body,
                                    ),
                                    bodyMaxWidthPx,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                            } else {
                                IncomingBodyText(message)
                            }
                            if (message.isMine) {
                                ForwardedArrowGlyph(
                                    modifier = Modifier.padding(start = 0.5f.gridUnitsAsDp()),
                                )
                            }
                        }
                        LightText(
                            text = "forwarded",
                            variant = LightTextVariant.Superfine,
                            modifier = Modifier.padding(top = 1.dp),
                        )
                    }
                } else if (message.isMine) {
                    // Outgoing: block sized to the first line so the top line's
                    // last word always touches the right edge (see
                    // [OutgoingBodyText]).
                    OutgoingBodyText(
                        formattedMessage(
                            if (showMarkdown) message.formattedHtml ?: "" else "",
                            message.body,
                        ),
                        bodyMaxWidthPx,
                    )
                } else if (incomingCallNotice) {
                    // Two lines like every row — timestamp above, glyph+text
                    // below — with extra air between them (LP3 feedback
                    // 2026-09-25: the 1 dp line gap was too tight).
                    Row(
                        modifier = Modifier.padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LightIcon(
                            icon = LightIcons.CALL,
                            size = 1.5f,
                            contentDescription = null, // the text carries it
                        )
                        LightText(
                            text = "incoming call",
                            variant = LightTextVariant.Paragraph,
                            modifier = Modifier.padding(start = 0.75f.gridUnitsAsDp()),
                        )
                    }
                } else {
                    IncomingBodyText(
                        message,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
                // A video row carries its caption under the "[Video]" marker —
                // the marker keeps the media context, the caption the content.
                message.caption?.let { caption ->
                    LightText(
                        text = caption,
                        variant = LightTextVariant.Paragraph,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
            // An edited message shows a quiet "edited" tag under the body
            // and it shares one line
            // with the delivery/status tag ("edited · delivered"), same
            // grammar as the reactions separator; either alone renders as
            // before.
            listOfNotNull(
                "edited".takeIf { message.edited },
                statusTag,
            ).joinToString(" · ")
                .takeIf { it.isNotEmpty() }
                ?.let { footer ->
                    LightText(
                        text = footer,
                        variant = LightTextVariant.Superfine,
                        // Solid white like the timestamps (feedback 2026-08-21).
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            // Reactions, as a quiet tag under the message (same
            // grammar as the "not delivered" marker). Each entry reads
            // "Name reacted ❤️" (or "You reacted …" for own) — hidden with
            // the Reactions toggle (Features, feedback 2026-09-22).
            if (showReactions && message.reactions.isNotEmpty()) {
                LightText(
                    text = message.reactions.joinToString(" · "),
                    variant = LightTextVariant.Superfine,
                    // Solid white like the timestamps/delivery labels
                    // (feedback 2026-08-21).
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
            // A reaction toggle that failed server-side reverted the
            // optimistic tag — the quiet row error says so (same grammar as the
            // voice-note error).
            reactionError?.takeIf { it.first == message.id }?.let { error ->
                LightText(
                    text = error.second,
                    variant = LightTextVariant.Superfine,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
            // Beeper reports failed deliveries with a com.beeper.message_send_status
            // event — a quiet label beats a silent stall. The
            // thread poll surfaces it within seconds, no new send needed. It
            // shows on any message, old or new.
            if (message.isMine && failed) {
                LightText(
                    // A locally-failed row re-sends the same transaction when
                    // tapped; a bridge-reported text failure re-sends the body
                    // as a new message; non-text bridge failures have no resend
                    // path. A chain past [MAX_RESEND_ATTEMPTS]
                    // turns static "failed to deliver".
                    text = when {
                        retryable -> "failed to send. tap to resend"
                        retryableNew && !resendExhausted -> "not delivered. tap to resend"
                        retryableNew -> "failed to deliver"
                        else -> "not delivered"
                    },
                    variant = LightTextVariant.Superfine,
                    // Solid white like the timestamps — the delivery labels
                    // read like the rest of the message, not dimmed.
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }
    }
}

/** The ↷ forward glyph beside media/text content: Paragraph variant scaled
 *  ~2.1x (≈ the Subtitle ink size) about a pivot 0.72 down the line box —
 *  the ↷ falls back to Noto Sans Symbols, whose run sits low in the
 *  Paragraph line box; the pivot keeps the ink centered and the equal
 *  padding re-absorbs the scaled ink. */
@Composable
private fun ForwardedArrowGlyph(modifier: Modifier = Modifier) {
    LightText(
        text = "\u21B7",
        variant = LightTextVariant.Paragraph,
        modifier = Modifier
            .graphicsLayer {
                scaleX = 2.1f
                scaleY = 2.1f
                transformOrigin = TransformOrigin(0.5f, 0.72f)
            }
            .padding(2.5.dp)
            .then(modifier),
    )
}

/** Forwarded MEDIA rows: the ↷ glyph sits beside the media on the row's
 *  outer side — leading it on incoming rows, trailing it on own rows (spaced
 *  off it — it used to hug the photo). The caption rides in the media's own
 *  column, so it lines up with the photo/video edge (own rows: the right
 *  edge) and clears the glyph's slot by the same 0.5-gu gap as the media —
 *  it previously hung on the block's outer edge, flush under the ↷ (LP3
 *  feedback 2026-09-12). The small "forwarded" word sits under the whole
 *  block. */
@Composable
private fun ForwardedMediaRow(
    message: ChatsMethods.GetMessages.Message,
    caption: String?,
    content: @Composable () -> Unit,
) {
    if (!message.forwarded) {
        content()
        caption?.let {
            LightText(
                text = it,
                variant = LightTextVariant.Paragraph,
                modifier = Modifier.padding(top = 1.dp),
            )
        }
        return
    }
    Column(
        modifier = Modifier.padding(top = 1.dp),
        // The tag tracks the block's own edge — right on own rows, left on
        // incoming (feedback 2026-09-08).
        horizontalAlignment = if (message.isMine) Alignment.End else Alignment.Start,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Incoming rows lead with the glyph, own rows trail it — the
            // same 0.5 buffer either way (matches the forwarded text
            // grammar and the phone icon on an incoming call).
            if (!message.isMine) {
                ForwardedArrowGlyph(
                    modifier = Modifier.padding(end = 0.5f.gridUnitsAsDp()),
                )
            }
            // The media's own column: content then caption, both aligned to
            // the media edge (feedback 2026-09-12 — the caption used to sit
            // in the outer block column, flush under the glyph).
            Column(
                horizontalAlignment = if (message.isMine) Alignment.End else Alignment.Start,
            ) {
                content()
                // The server strips the "↷ Forwarded" header out of the
                // caption, so a captionless forward's caption is empty —
                // dropped here.
                caption?.takeIf { it.isNotBlank() }?.let {
                    LightText(
                        text = it,
                        variant = LightTextVariant.Paragraph,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
            if (message.isMine) {
                ForwardedArrowGlyph(
                    modifier = Modifier.padding(start = 0.5f.gridUnitsAsDp()),
                )
            }
        }
        LightText(
            text = "forwarded",
            variant = LightTextVariant.Superfine,
            modifier = Modifier.padding(top = 1.dp),
        )
    }
}

/** An image message row: fetches the display JPEG once, then renders it.
 *  Tapping the thumbnail opens the fullscreen viewer. */
@Composable
private fun ImageMessageContent(
    message: ChatsMethods.GetMessages.Message,
    media: MediaState,
    onOpenImage: (() -> Unit)?,
    onOpenContext: (() -> Unit)?,
    onRetrySend: (() -> Unit)? = null,
) {
    // The toggle is part of the key: flipping "Mobile data downloads" (or
    // moving off cellular) re-attempts rows that were skipped as Wi-Fi-only.
    var loadedBytes by remember(media.caches, message.id) {
        mutableStateOf(media.caches.media[message.id])
    }
    LaunchedEffect(media.caches, message.id, media.allowMobile) {
        if (loadedBytes == null) loadedBytes = media.load(message.id, media.allowMobile)
    }
    val bytes = loadedBytes
    // Decode off the main thread: the in-composition decode blocked the UI
    // thread's first paint for every visible photo.
    // The text fallback below renders until the bitmap lands. Seeded from the
    // process-wide [ThreadCaches.bitmaps]: returning from the fullscreen viewer
    // re-enters this composition, and re-decoding started from a null frame
    // (a "[Photo]" flash before the image popped back in).
    var bitmap by remember(media.caches, message.id) {
        mutableStateOf(media.caches.bitmaps[message.id])
    }
    LaunchedEffect(media.caches, message.id, bytes) {
        if (bytes != null && bitmap == null) {
            bitmap = withContext(Dispatchers.Default) {
                // Flipbook containers (WhatsApp GIFs) render their first
                // frame here; plain JPEGs/gifs decode whole. The flag drives
                // the row's [Video] tag (gifs don't carry it).
                chatsFlipbook.firstFrame(bytes)
                    ?: BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?.asImageBitmap()?.let { DecodedBitmap(it, false) }
            }?.also { if (media.caches.isCurrent()) media.caches.bitmaps.put(message.id, it) }
        }
    }
    val decoded = bitmap
    val image = decoded?.bitmap
    // Gesture callbacks stay fresh across recompositions (the text rows'
    // rememberUpdatedState lesson): the pointerInput keys below never change,
    // so without this the captured lambdas kept the first-composed snapshot.
    val currentOnOpenImage by rememberUpdatedState(onOpenImage)
    val currentOnOpenContext by rememberUpdatedState(onOpenContext)
    val currentOnRetrySend by rememberUpdatedState(onRetrySend)
    val buzz = rememberHapticBuzz()
    // Only the decoded bitmap drives the placeholder: a scroll-away can evict
    // the byte cache while the bitmap cache still holds the image, and keying
    // on bytes too made the photo flash back to grey and re-decode.
    if (image == null) {
        // Placeholder while loading, on media fetch failure, or for a local
        // pending/failed photo. Locally failed photos resend on tap instead of
        // swallowing the gesture with a media refetch; non-local rows with
        // missing bytes still retry fetching media; long-press opens the
        // context menu (DISCARD on local rows).
        val tapAction = resolveMissingImageTapAction(
            messageId = message.id,
            sendStatus = message.sendStatus,
            hasBytes = bytes != null,
        )
        val bodyModifier = if (tapAction != MissingImageTapAction.None || onOpenContext != null) {
            Modifier.pointerInput(message.id, tapAction) {
                detectTapGestures(
                    onTap = {
                        when (tapAction) {
                            MissingImageTapAction.ResendLocal -> {
                                buzz()
                                currentOnRetrySend?.invoke()
                            }
                            MissingImageTapAction.RefetchMedia -> {
                                // Open the viewer straight away; it fetches the
                                // bytes itself and shows "loading" meanwhile (LP3
                                // feedback 2026-12-16: an unloaded photo could
                                // not be opened from the feed).
                                buzz()
                                currentOnOpenImage?.invoke()
                            }
                            MissingImageTapAction.None -> Unit
                        }
                    },
                    onLongPress = {
                        currentOnOpenContext?.let { open ->
                            buzz()
                            open()
                        }
                    },
                )
            }
        } else {
            Modifier
        }
        if (message.contentType == "image") {
            // The picker's light/dark grey checker — no "[Photo]" text.
            PhotoPlaceholder(
                dark = true,
                modifier = bodyModifier
                    .padding(top = 1.dp)
                    .size(9f.gridUnitsAsDp()),
            )
        } else {
            LightText(
                text = message.body,
                variant = LightTextVariant.Paragraph,
                modifier = bodyModifier.padding(top = 1.dp),
            )
        }
        return
    }
    Image(
        bitmap = image,
        contentDescription = message.body,
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .then(
                // Videos size to the bitmap's own aspect (capped 240 dp) — a
                // fixed-width box letterboxed the content and read as
                // centred; wrap-content hugs the sender's edge like photos.
                // Photos keep the intrinsic-size + height-cap rule.
                if (message.contentType == "video") {
                    val ratio = image.width.toFloat() / image.height.coerceAtLeast(1)
                    if (ratio >= 1f) Modifier.width(240.dp).height(MAX_IMAGE_HEIGHT_DP / ratio)
                    else Modifier.width((MAX_IMAGE_HEIGHT_DP * ratio)).height(MAX_IMAGE_HEIGHT_DP)
                } else Modifier.heightIn(max = MAX_IMAGE_HEIGHT_DP)
            )
            .padding(top = 1.dp)
            // Tap opens the viewer; long-press opens the context window — the old lightClickable tap-only target
            // can't carry the long-press. The haptic fires on the trigger, not
            // on finger-down (the Phone tool's half-panel grammar).
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        buzz()
                        currentOnOpenImage?.invoke()
                    },
                    // A long-press consumes the gesture — no viewer open.
                    onLongPress = {
                        buzz()
                        currentOnOpenContext?.invoke()
                    },
                )
            },
    )
    // Video rows carry a "[Video]" tag under the content — same grammar as
    // the caption rows — except flipbook rows (WhatsApp GIFs): they're gifs,
    // not videos. Tap opens the viewer (the flipbook animates there).
    if (message.contentType == "video" && decoded?.fromFlipbook != true) {
        LightText(
            text = "[Video]",
            variant = LightTextVariant.Paragraph,
            modifier = Modifier.padding(top = 1.dp),
        )
    }
}

/**
 * A multi-photo batch (2+ consecutive same-sender images): square thumbnails
 * at the photo picker's tile size (screen width / 3).
 *  2 → side by side;
 *  3 → the first two, with +1 over the second;
 *  4 → 2×2;
 *  5+ → 2×2 with +N over the last cell.
 * Tapping a tile opens the viewer strip at that photo; long-press opens the
 * context window for that specific photo.
 */
@Composable
private fun PhotoBatchContent(
    photos: List<ChatsMethods.GetMessages.Message>,
    media: MediaState,
    onOpen: (List<ChatsMethods.GetMessages.Message>, Int) -> Unit,
    onOpenContext: (ChatsMethods.GetMessages.Message) -> Unit,
    onRetrySend: (ChatsMethods.GetMessages.Message) -> Unit,
) {
    val tile = 9f.gridUnitsAsDp()
    val gap = 0.5f.gridUnitsAsDp()
    val shown = if (photos.size == 3) 2 else photos.size.coerceAtMost(4)
    val extra = photos.size - shown
    Column(
        modifier = Modifier.padding(top = 1.dp),
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        var index = 0
        while (index < shown) {
            val count = minOf(2, shown - index)
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                repeat(count) { step ->
                    val i = index + step
                    val photo = photos[i]
                    val context = if (
                        !photo.isMine || isLocalMessageId(photo.id) || photo.canUnsend
                    ) {
                        { onOpenContext(photo) }
                    } else {
                        null
                    }
                    PhotoBatchCell(
                        message = photo,
                        media = media,
                        tile = tile,
                        // The picker's flat-grey checker across the grid.
                        darkTile = ((i / 2) + (i % 2)) % 2 == 0,
                        badge = if (extra > 0 && i == shown - 1) extra else null,
                        onTap = { onOpen(photos, i) },
                        onRetrySend = { onRetrySend(photo) },
                        onLongPress = context,
                    )
                }
            }
            index += count
        }
    }
}

/** One square tile of a [PhotoBatchContent] grid. */
@Composable
private fun PhotoBatchCell(
    message: ChatsMethods.GetMessages.Message,
    media: MediaState,
    tile: Dp,
    /** Solid dark grey when true, light grey otherwise (the picker's grid). */
    darkTile: Boolean,
    /** "+N" overlay in the bottom corner; null = no overlay. */
    badge: Int?,
    onTap: () -> Unit,
    onRetrySend: () -> Unit,
    onLongPress: (() -> Unit)?,
) {
    var loadedBytes by remember(media.caches, message.id) {
        mutableStateOf(media.caches.media[message.id])
    }
    LaunchedEffect(media.caches, message.id, media.allowMobile) {
        if (loadedBytes == null) loadedBytes = media.load(message.id, media.allowMobile)
    }
    val bytes = loadedBytes
    var decoded by remember(media.caches, message.id) {
        mutableStateOf(media.caches.bitmaps[message.id])
    }
    LaunchedEffect(media.caches, message.id, bytes) {
        if (bytes != null && decoded == null) {
            decoded = withContext(Dispatchers.Default) {
                chatsFlipbook.firstFrame(bytes)
                    ?: BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?.asImageBitmap()?.let { DecodedBitmap(it, false) }
            }?.also { if (media.caches.isCurrent()) media.caches.bitmaps.put(message.id, it) }
        }
    }
    val bitmap = decoded?.bitmap
    val tapAction = resolveMissingImageTapAction(
        messageId = message.id,
        sendStatus = message.sendStatus,
        hasBytes = bytes != null,
    )
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnRetrySend by rememberUpdatedState(onRetrySend)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val buzz = rememberHapticBuzz()
    Box(
        modifier = Modifier
            .size(tile)
            .pointerInput(message.id, tapAction, bytes != null) {
                detectTapGestures(
                    onTap = {
                        when (tapAction) {
                            MissingImageTapAction.ResendLocal -> {
                                buzz()
                                currentOnRetrySend()
                            }
                            MissingImageTapAction.RefetchMedia -> {
                                // Open the viewer; it fetches the bytes and
                                // shows "loading" until they land.
                                buzz()
                                currentOnTap()
                            }
                            MissingImageTapAction.None -> {
                                buzz()
                                currentOnTap()
                            }
                        }
                    },
                    onLongPress = {
                        currentOnLongPress?.let { open ->
                            buzz()
                            open()
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = message.body,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            PhotoPlaceholder(dark = darkTile, modifier = Modifier.fillMaxSize())
        }
        badge?.let { count ->
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(3f.gridUnitsAsDp())
                    // "Black overlay square" (requested) — the theme background
                    // is black on the LP3; content stays white.
                    .background(LightThemeTokens.colors.background),
                contentAlignment = Alignment.Center,
            ) {
                LightText(
                    text = "+$count",
                    variant = LightTextVariant.Detail,
                    color = LightThemeTokens.colors.content,
                )
            }
        }
    }
}

/** The picker's flat loading grey (#8C8C8C light / #4A4A4A dark) — the feed's
 *  photo placeholder until the image decodes (no "[Photo]" text). */
@Composable
private fun PhotoPlaceholder(dark: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.background(
            if (dark) Color(0xFF4A4A4A) else Color(0xFF8C8C8C),
        ),
    )
}

/** A voice-note row: a play/pause icon + label, tapped to toggle playback in
 *  the companion. The playing row shows its state via the poll's
 *  `audioPlayingEventId`, so the highlight survives message-list refreshes.
 *  A fetch/playback failure ([error]) shows briefly under the label instead of
 *  a silent no-op. */
@Composable
private fun AudioMessageContent(
    message: ChatsMethods.GetMessages.Message,
    playing: Boolean,
    playingPositionMs: Long?,
    playingPositionAtMs: Long,
    counterPending: Boolean,
    paused: Boolean,
    pausedPositionMs: Long?,
    error: String?,
    onTogglePlay: () -> Unit,
    /** Non-null: long-press opens the context window (LP3 feedback
     *  2026-09-03) — the old lightClickable played on any press length. */
    onOpenContext: (() -> Unit)?,
) {
    // While playing, refresh the interpolated position counter every second:
    // the position polls arrive every few seconds, and the label interpolates
    // between them.
    var nowMs by remember { mutableStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(playing) {
        while (playing) {
            delay(1000)
            nowMs = android.os.SystemClock.elapsedRealtime()
        }
    }
    val durationMs = message.durationMs
    val label = when {
        playing -> {
            val base = playingPositionMs ?: 0L
            // Unanchored (player spinning up after a tap): hold the seeded
            // position — the pause point on resume, 0:00 on a new note — until
            // the poll confirms the companion's real position. Counting on
            // wall clock here ran ahead of the companion and the next poll
            // jumped the label BACK.
            val pos = if (counterPending) base else base + (nowMs - playingPositionAtMs)
            // Just the running position while playing (the row already showed
            // its length when idle).
            formatDuration(durationMs?.let { pos.coerceAtMost(it) } ?: pos)
        }
        // Paused: the persistent pause point, not the full length (feedback
        // 2026-08-27).
        paused && pausedPositionMs != null -> formatDuration(pausedPositionMs)
        durationMs != null -> formatDuration(durationMs)
        else -> message.body
    }
    val currentOnTogglePlay by rememberUpdatedState(onTogglePlay)
    val currentOnOpenContext by rememberUpdatedState(onOpenContext)
    val buzz = rememberHapticBuzz()
    Row(
        modifier = Modifier
            // Tap toggles playback; long-press opens the context window — detectTapGestures consumes the long-press
            // so it never falls through to a play. The haptic fires on the
            // trigger, not on finger-down (the Phone tool's half-panel
            // grammar).
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        // The play/pause toggle buzzes like every other row
                        // (it was the only tap in the tool with no haptic —
                        // LP3 feedback 2026-10-09).
                        buzz()
                        currentOnTogglePlay()
                    },
                    onLongPress = {
                        buzz()
                        currentOnOpenContext?.invoke()
                    },
                )
            }
            .padding(top = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LightIcon(
            icon = if (playing) LightIcons.PAUSE else LightIcons.PLAY,
            size = 0.9f,
            contentDescription = if (playing) "Stop voice note" else "Play voice note",
        )
        LightText(
            text = label,
            variant = LightTextVariant.Paragraph,
            // Solid white while playing — the ticking position reads like
            // the rest of the message (feedback 2026-08-27).
            modifier = Modifier.padding(start = 1f.gridUnitsAsDp()),
        )
    }
    // A failed fetch/play is a quiet one-line "couldn't play" under the row,
    // not a silent no-op (feedback 2026-08-19).
    if (error != null) {
        LightText(
            text = "Couldn't play — $error",
            variant = LightTextVariant.Superfine,
            modifier = Modifier.padding(top = 1.dp),
        )
    }
}

/** m:ss for a voice-note length/position. */
private fun formatDuration(ms: Long): String =
    DateUtils.formatElapsedTime((ms / 1000).coerceAtLeast(0))

/** Cap for the message block — long text never spans the full row width.
 *  The far-side buffer (the empty band on the message's outer side) is half
 *  of what it was: 25 % → 12.5 %. Incoming text fills
 *  this width; outgoing text is measured against it and blocks can be
 *  narrower — sized to the first line so the top line touches the right. */
private const val MESSAGE_WIDTH_FRACTION = 0.875f

/** Tallest an image row grows; tall photos letterbox inside. */
private val MAX_IMAGE_HEIGHT_DP = 240.dp

@Composable
private fun StatusText(text: String) {
    LightText(
        text = text,
        variant = LightTextVariant.Copy,
        modifier = Modifier.padding(horizontal = 2f.gridUnitsAsDp(), vertical = 24.dp),
    )
}
