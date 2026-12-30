package com.fenleon.chats

import com.fenleon.chats.server.ChatsClipboard
import com.fenleon.chats.server.MatrixRepository
import com.fenleon.chats.Snapshots
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.shared.getOrNull
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import com.fenleon.chats.screens.clearThreadCaches

/**
 * The app-side API over [MatrixRepository]. Chats is single-APK/single-process
 * (2026-08-19), so the UI calls the repository directly — no binder round
 * trip, no serialized dispatch (NO-SEAM, 2026-09-07).
 */
object ChatClient {

    private val bootstrapOnce = AtomicBoolean(false)

    /**
     * One-shot tool bootstrap, called from the @InitialScreen's createViewModel
     * with the screen's [SealedLightContext] — the job the former
     * ServerBootstrapProvider did in its ContentProvider.onCreate (Rung-1
     * fold, 2026-10): binds the clipboard and initializes MatrixRepository
     * (session restore + the network-loss recovery observer). Idempotent —
     * the list screen is recreated on back navigation, the process is not.
     */
    fun bootstrap(slc: SealedLightContext) {
        if (!bootstrapOnce.compareAndSet(false, true)) return
        ChatsClipboard.bind(slc)
        MatrixRepository.init(slc)
    }

    /** Starts the open-only sync loop (the tool resumed — ChatsEntryPoint.onToolResumed).
     *  Idempotent; respects the Settings → Sync toggle. */
    fun startSync() {
        runCatching { MatrixRepository.startSync() }
    }

    /** Ends sync while the tool is backgrounded (ChatsEntryPoint.onToolPaused). */
    fun stopSync() {
        runCatching { MatrixRepository.stopSync() }
    }

    suspend fun setAccount(
        homeserver: String,
        user: String,
        passwordOrToken: String,
        tokenLogin: Boolean = false,
    ): ChatsMethods.SetAccount.Response? =
        runCatching {
            MatrixRepository.loginAsUnit(homeserver, user, passwordOrToken, tokenLogin).getOrThrow()
            clearThreadCaches()
            Snapshots.clearAll()
            ChatsMethods.SetAccount.Response(
                userId = MatrixRepository.lastLoginUserId ?: "",
                deviceId = MatrixRepository.lastLoginDeviceId ?: "",
                needsVerification = MatrixRepository.lastLoginNeedsVerification,
            )
        }.getOrNull()

    /** Beeper login, step 1: emails a 6-digit code to [email]. @return null on success, else the error message. */
    suspend fun beeperRequestCode(email: String): String? =
        MatrixRepository.beeperRequestCode(email).exceptionOrNull()?.message

    /**
     * Beeper login, step 2: completes the login with the emailed [code]. The
     * response carries [ChatsMethods.SetBeeperAccount.Response.needsVerification].
     * @return the response on success, else the error message.
     */
    suspend fun beeperLogin(email: String, code: String): Result<ChatsMethods.SetBeeperAccount.Response> =
        MatrixRepository.beeperLoginAsUnit(email, code).mapCatching { _ ->
            clearThreadCaches()
            Snapshots.clearAll()
            ChatsMethods.SetBeeperAccount.Response(
                userId = MatrixRepository.lastLoginUserId ?: "",
                deviceId = MatrixRepository.lastLoginDeviceId ?: "",
                needsVerification = MatrixRepository.lastLoginNeedsVerification,
            )
        }

    suspend fun accountState(): ChatsMethods.GetAccountState.Response? =
        runCatching { MatrixRepository.accountState() }.getOrNull()

    suspend fun logout() {
        try {
            runCatching { MatrixRepository.logout() }
        } finally {
            clearThreadCaches()
            Snapshots.clearAll()
        }
    }

    suspend fun getRooms(): List<ChatsMethods.GetRooms.Room> =
        MatrixRepository.getRooms()

    /**
     * A page of messages, oldest first; [beforeEventId] pages further back.
     * The response carries [ChatsMethods.GetMessages.Response.hasMore],
     * which the thread uses instead of page-size heuristics (a page of mostly
     * state events would otherwise end pagination early).
     */
    suspend fun getMessages(
        roomId: String,
        beforeEventId: String? = null,
        limit: Int = 30,
    ): ChatsMethods.GetMessages.Response? =
        runCatching {
            val page = MatrixRepository.getMessages(roomId, beforeEventId, limit)
            ChatsMethods.GetMessages.Response(
                messages = page.messages,
                hasMore = page.hasMore,
                encrypted = page.encrypted,
                nextBeforeEventId = page.nextBeforeEventId,
                pendingSeed = page.pendingSeed,
                audioPlayingEventId = MatrixRepository.audioPlayingEventId(),
                audioPositionMs = MatrixRepository.audioPositionMs(),
                canSend = MatrixRepository.canSendMessage(roomId),
            )
        }.onFailure {
            // A cancelled collector (screen hidden, superseded load) must not
            // read as a served empty page — rethrow before the catch-all.
            if (it is CancellationException) throw it
        }.getOrNull()

    /**
     * Sends [body] to [roomId]. The response carries the outbox transaction id
     * plus the timeline event id once the homeserver acked (null until then) —
     * the thread uses it for an optimistic row the sync echo replaces.
     */
    suspend fun sendMessage(
        roomId: String,
        body: String,
        replyToEventId: String? = null,
    ): ChatsMethods.SendMessage.Response? =
        runCatching { MatrixRepository.sendMessage(roomId, body, replyToEventId) }.getOrNull()

    /**
     * Re-sends a locally-failed message: the repository clears the outbox error
     * on [transactionId] (the txn of the "local-…" row) and Trixnity re-sends
     * the same transaction — idempotent, no duplicate if it already landed.
     */
    suspend fun retrySend(roomId: String, transactionId: String) {
        runCatching { MatrixRepository.retrySend(roomId, transactionId) }
    }

    /**
     * Cancels and discards a pending/failed local outbox send ([transactionId]
     * is the "local-…" row's id without the prefix).
     */
    suspend fun cancelSend(roomId: String, transactionId: String): Boolean =
        runCatching { MatrixRepository.cancelSend(roomId, transactionId) }.getOrDefault(false)

    /**
     * Sends a reaction (an m.reaction annotation; [key] = the emoji) on a
     * message (Phase A, 2026-09-03). False when the repository rejected it.
     */
    suspend fun sendReaction(roomId: String, eventId: String, key: String): Boolean =
        runCatching { MatrixRepository.sendReaction(roomId, eventId, key) }.isSuccess

    /** Unsends (redacts) the signed-in user's reaction with [key] on [eventId]. */
    suspend fun unsendReaction(roomId: String, eventId: String, key: String): Boolean =
        runCatching { MatrixRepository.unsendReaction(roomId, eventId, key) }.getOrDefault(false)

    /**
     * Edits an own text message (Phase C, 2026-09-03). Returns null on
     * success, the failure message otherwise (the composer displays it — a
     * rejected edit must not read as an eternal "sending", LP3 2026-09-04).
     */
    suspend fun editMessage(roomId: String, eventId: String, newBody: String): String? {
        val failure = runCatching { MatrixRepository.editMessage(roomId, eventId, newBody) }
            .exceptionOrNull() ?: return null
        return failure.message ?: "edit failed"
    }

    /** Unsends (redacts) an own message — removed for everyone the bridge can
     *  reach (Phase C, 2026-09-03). False when the repository rejected it. */
    suspend fun unsendMessage(roomId: String, eventId: String): Boolean =
        runCatching { MatrixRepository.unsendMessage(roomId, eventId) }.isSuccess

    suspend fun markRead(roomId: String, eventId: String) {
        runCatching { MatrixRepository.markRead(roomId, eventId) }
    }

    suspend fun setTyping(roomId: String, active: Boolean) {
        runCatching { MatrixRepository.setTyping(roomId, active) }
    }

    /** Mutes/unmutes [roomId]'s notifications (contact panel, 2026-08-23). */
    suspend fun setRoomMuted(roomId: String, muted: Boolean) {
        runCatching { MatrixRepository.setRoomMuted(roomId, muted) }
    }

    /** Pins/unpins [roomId] (m.favourite tag, synced; contact panel, 2026-08-28). */
    suspend fun setRoomPinned(roomId: String, pinned: Boolean) {
        runCatching { MatrixRepository.setRoomPinned(roomId, pinned) }
    }

    /** Archives/unarchives [roomId] (Beeper inbox.done, synced; contact panel, 2026-08-28). */
    suspend fun setRoomArchived(roomId: String, archived: Boolean) {
        runCatching { MatrixRepository.setRoomArchived(roomId, archived) }
    }

    /** Tells the repository which room is on screen (null = list/settings/background). */
    suspend fun setActiveRoom(roomId: String?) {
        runCatching { MatrixRepository.setActiveRoom(roomId) }
    }

    suspend fun connectionState(): ChatsMethods.GetConnectionState.Response? =
        runCatching { MatrixRepository.connectionState() }.getOrNull()

    /** Background-delivery health for the Account screen's status line. */
    suspend fun deliveryHealth(): MatrixRepository.DeliveryHealth? =
        runCatching { MatrixRepository.deliveryHealth() }.getOrNull()

    suspend fun e2eeState(): ChatsMethods.GetE2eeState.Response? =
        runCatching { MatrixRepository.e2eeState() }.getOrNull()

    suspend fun startDeviceVerification(): ChatsMethods.StartDeviceVerification.Response? =
        MatrixRepository.startDeviceVerification().fold(
            onSuccess = { ChatsMethods.StartDeviceVerification.Response(started = true) },
            onFailure = {
                ChatsMethods.StartDeviceVerification.Response(started = false, error = it.message)
            },
        )

    suspend fun verificationState(): ChatsMethods.GetVerificationState.Response? =
        runCatching { MatrixRepository.verificationState() }.getOrNull()

    suspend fun verifyAction(action: String): String? =
        MatrixRepository.verifyAction(action).fold(
            onSuccess = { null },
            onFailure = { it.message ?: "verification failed" },
        )

    /** Non-interactive verification with the account's recovery key. @return null on success, else the error. */
    suspend fun recoverWithKey(recoveryKey: String): String? =
        MatrixRepository.recoverWithKey(recoveryKey).fold(
            onSuccess = { null },
            onFailure = { it.message ?: "recovery failed" },
        )

    /**
     * Display-ready JPEG bytes for an image message, or null when unavailable.
     * [allowMobileData] false + a cellular connection = the download is
     * skipped (Settings → Mobile data downloads).
     */
    suspend fun getMessageMedia(
        roomId: String,
        eventId: String,
        allowMobileData: Boolean,
    ): ByteArray? =
        try {
            MatrixRepository.getMessageMedia(roomId, eventId, allowMobileData)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MatrixRepository", "getMessageMedia: $eventId threw ${e::class.simpleName}: ${e.message}")
            null
        }

    /** Hands the shared voice-note player the screen's SDK audio factory
     *  (idempotent — the repository keeps one player per process). */
    fun attachVoiceAudio(audio: com.thelightphone.sdk.audio.LightAudio) {
        runCatching { MatrixRepository.attachVoiceAudio(audio) }
    }

    /**
     * Toggles voice-note playback: plays [eventId], or stops
     * it if it is already the one playing. @return (nowPlaying, error) — the
     * row surfaces a fetch/playback failure instead of a silent
     * no-op (feedback 2026-08-19).
     */
    suspend fun playVoiceNote(roomId: String, eventId: String): Pair<Boolean, String?> =
        runCatching { MatrixRepository.playVoiceNote(roomId, eventId) }
            .getOrElse { false to (it.message ?: "playback failed") }

    /**
     * Long-poll wait for the status revision (Phase C, 2026-09-06): the
     * repository bumps it wherever a connection-state or verification-state
     * fact commits. The Account/Verification/Settings screens refetch their
     * status on movement instead of polling. (The list/thread/screens' room
     * and page loops died with the NO-SEAM flows — this is the one wait left.)
     */
    suspend fun waitForStatusChange(lastSeen: Long, timeoutMs: Long = 25_000): Long =
        try {
            MatrixRepository.waitForChange("status", null, lastSeen, timeoutMs)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Rethrow: swallowing it here (runCatching) would turn the
            // screens' while(true) poll loops into infinite undispatched
            // spins on a cancelled coroutine (withTimeoutOrNull completes
            // immediately on a cancelled job) — an instant ANR on screen
            // hide. Found live 2026-10-09.
            throw e
        } catch (e: Exception) {
            lastSeen
        }

    /** Copies [text] to the Android clipboard (context window COPY row). */
    fun copyToClipboard(text: String) {
        runCatching { ChatsClipboard.setText(text) }
    }

    /** The clipboard's text, or null when it holds no readable text. */
    fun clipboardText(): String? =
        runCatching { ChatsClipboard.getText() }.getOrNull()?.takeIf { it.isNotBlank() }

    /** True when [roomId] is a LINE bridge room (room-state check). */
    suspend fun isLineRoom(roomId: String): Boolean =
        runCatching { MatrixRepository.isLineRoom(roomId) }.getOrDefault(false)

    /** Uploads a recorded voice note (ogg/opus or, for LINE, m4a/AAC) to [roomId]. */
    suspend fun sendVoiceNote(
        roomId: String,
        file: java.io.File,
        durationMs: Long? = null,
        waveform: List<Int>? = null,
    ): Boolean = runCatching {
        MatrixRepository.sendVoiceNote(roomId, file, durationMs, waveform)
    }.getOrDefault(false)

    /** Uploads and sends a compressed photo to [roomId]. */
    suspend fun sendPhoto(roomId: String, payload: MatrixRepository.PhotoPayload): Boolean =
        runCatching { MatrixRepository.sendPhoto(roomId, payload) }.getOrDefault(false)

    /** Kicks one immediate sync round (Manual Sync Now). */
    fun syncNow() = MatrixRepository.syncNow()
}
