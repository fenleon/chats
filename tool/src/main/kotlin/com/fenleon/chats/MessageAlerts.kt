package com.fenleon.chats

import android.annotation.SuppressLint
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.fenleon.chats.server.MatrixRepository
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/*
 * Message alerts: while the tool is closed a periodic job restores the
 * session, runs ONE sync round (the long-poll stays open-only), and rings when
 * a chat that may alert got a message newer than the last ring. The
 * notification carries no content — fixed title, empty text — and LightOS's
 * asterisk marks the tool while it is up. Opening any Messages screen clears it.
 *
 * Ported from zachmueller/light-chats (MessageAlerts.kt, 2026-12-10), adapted
 * to the Rung-1 single-module tool: no companion RPC, the repository is
 * in-process and the tool-open state is the repository's sync arm.
 */

private const val TAG = "MessageAlerts"

/** The notification's only text: never message content (see the file comment). */
private const val ALERT_TITLE = "Messages"

const val CHECK_JOB_KEY = "check-messages"

/** "Check for messages every": how often the background job looks for new messages. */
enum class MessageCheckInterval(val minutes: Int, val label: String) {
    // Declaration order is the picker's row order: Off first.
    Off(0, "Off"),
    FifteenMinutes(15, "15 minutes"),
    ThirtyMinutes(30, "30 minutes"),
    OneHour(60, "1 hour");

    /** The job's repeat interval, or null when Off. */
    val duration: Duration? get() = if (minutes > 0) minutes.minutes else null

    companion object {
        val DEFAULT = Off
        fun fromStorage(minutes: Int?) = entries.firstOrNull { it.minutes == minutes } ?: DEFAULT
    }
}

/**
 * What the alert check remembers between runs. [watermark]: messages at or before it never ring
 * (moved on each ring, and to "now" whenever Messages is left: what came in while it was open was
 * seen). [rung]: rooms that rang since Messages was last left, with the newest-message time they
 * rang for, so a future-stamped (bridge clock) message can't ring every check, and so the
 * asterisk can be cleared once they've all been read elsewhere.
 */
internal data class AlertState(val watermark: Long, val rung: Map<String, Long>)

internal data class AlertDecision(val ring: Boolean, val clearAsterisk: Boolean, val next: AlertState)

/**
 * One check's outcome. [candidates] are the rooms that may alert with a newest message after the
 * watermark (room id to newest-message time). [stillUnread] is which of [AlertState.rung] still
 * have unread messages.
 */
internal fun decideAlert(
    state: AlertState,
    candidates: Map<String, Long>,
    stillUnread: Set<String>,
    now: Long,
): AlertDecision {
    val fresh = candidates.filter { (room, ts) -> ts > state.watermark && state.rung[room] != ts }
    val keptRung = state.rung.filterKeys { it in stillUnread }
    if (fresh.isNotEmpty()) {
        // capped at now: a future-stamped message must not hold back every later ring
        val newest = fresh.values.max().coerceAtMost(now)
        return AlertDecision(
            ring = true,
            clearAsterisk = false,
            next = AlertState(maxOf(state.watermark, newest), keptRung + fresh),
        )
    }
    // everything that rang has been read (on another device): nothing left to go look at
    val clear = state.rung.isNotEmpty() && keptRung.isEmpty()
    return AlertDecision(ring = false, clearAsterisk = clear, next = state.copy(rung = keptRung))
}

internal fun encodeRung(rung: Map<String, Long>): String =
    rung.entries.joinToString("\n") { (room, ts) -> "$room\t$ts" }

internal fun decodeRung(raw: String?): Map<String, Long> =
    raw.orEmpty().lineSequence().mapNotNull { line ->
        val room = line.substringBefore('\t', "")
        val ts = line.substringAfter('\t', "").toLongOrNull()
        if (room.isEmpty() || ts == null) null else room to ts
    }.toMap()

/** The alert check's settings and state, in the tool's DataStore. */
class MessageAlertStore(private val dataStore: DataStore<Preferences>) {

    val interval: Flow<MessageCheckInterval> =
        dataStore.data.map { MessageCheckInterval.fromStorage(it[INTERVAL]) }

    suspend fun setInterval(value: MessageCheckInterval) {
        dataStore.edit { it[INTERVAL] = value.minutes }
    }

    internal suspend fun state(): AlertState? {
        val prefs = dataStore.data.first()
        val watermark = prefs[WATERMARK] ?: return null
        return AlertState(watermark, decodeRung(prefs[RUNG]))
    }

    internal suspend fun setState(state: AlertState) {
        dataStore.edit {
            it[WATERMARK] = state.watermark
            it[RUNG] = encodeRung(state.rung)
        }
    }

    private companion object {
        val INTERVAL = intPreferencesKey("chats.message_check_minutes")
        val WATERMARK = longPreferencesKey("chats.alerts.last_ring_ts")
        val RUNG = stringPreferencesKey("chats.alerts.rung_rooms")
    }
}

/**
 * The chosen interval, process-wide. Screens are rebuilt when the picker
 * pops (a new view model re-reads the store before the write lands and shows
 * the old value) — the flow has to outlive the screen, like [ChatSettings].
 */
object MessageCheckSetting {
    val interval = MutableStateFlow(MessageCheckInterval.DEFAULT)

    private var loaded = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Seeds from the store once per process (idempotent). */
    fun load(context: SealedLightContext) {
        if (loaded) return
        loaded = true
        scope.launch {
            interval.value = MessageAlertStore(context.dataStore).interval.first()
        }
    }

    /** Publishes immediately, then persists and (re)schedules off the UI thread. */
    fun set(context: SealedLightContext, value: MessageCheckInterval) {
        interval.value = value
        scope.launch {
            MessageAlertStore(context.dataStore).setInterval(value)
            scheduleMessageCheck(context, value)
        }
    }
}

/** (Re)registers the check job at [interval], or cancels it when Off. */
fun scheduleMessageCheck(context: SealedLightContext, interval: MessageCheckInterval) {
    val duration = interval.duration
    runCatching {
        if (duration == null) LightWork.cancel(context, CHECK_JOB_KEY)
        else LightWork.enqueuePeriodic(context, CHECK_JOB_KEY, duration)
    }.onFailure { Log.w(TAG, "couldn't schedule the message check", it) }
}

/** Clears the asterisk (the tool is open, or nothing is left to look at). */
fun clearMessageAlert(context: SealedLightContext) {
    runCatching { context.notifications.cancel() }.onFailure { Log.w(TAG, "couldn't clear the notification", it) }
}

// the job and the screens' open hook run in one process: one state change at a time
private val alertLock = Mutex()

/**
 * The periodic message check: restore the session, run one sync round, then ring (sound +
 * asterisk) if a chat that may alert got a message newer than the last ring. Never arms the
 * long-poll ([MatrixRepository.startSync]): sync stays open-only.
 */
@LightJob(CHECK_JOB_KEY)
val checkMessagesJob: LightJobHandler = { ctx, _ ->
    val store = MessageAlertStore(ctx.dataStore)
    when {
        store.interval.first() == MessageCheckInterval.Off ->
            LightJobResult.Success(emptyMap(), null, "off")
        MatrixRepository.isToolOpen ->
            LightJobResult.Success(emptyMap(), null, "on screen")
        else -> {
            if (!MatrixRepository.isInitialized) MatrixRepository.init(ctx)
            if (MatrixRepository.ensureClient() == null) {
                LightJobResult.Success(emptyMap(), null, "signed out")
            } else {
                val round = MatrixRepository.backgroundCheckRound()
                if (round.isFailure) {
                    Log.w(TAG, "check round failed: ${round.exceptionOrNull()?.message}")
                    LightJobResult.Retry
                } else {
                    val outcome = alertLock.withLock { deliver(ctx, store) }
                    Log.d(TAG, "check job: $outcome")
                    LightJobResult.Success(emptyMap(), null, outcome)
                }
            }
        }
    }
}

private suspend fun deliver(ctx: SealedLightContext, store: MessageAlertStore): String {
    val now = System.currentTimeMillis()
    // first run: start from now, so the existing backlog never rings
    val state = store.state()
    if (state == null) {
        store.setState(AlertState(now, emptyMap()))
        return "first run"
    }
    val candidates = MatrixRepository.alertCandidates(state.watermark)
    val stillUnread = MatrixRepository.stillUnread(state.rung.keys)
    val decision = decideAlert(state, candidates, stillUnread, now)
    // opened while this check ran: the open tool owns the asterisk (and moves the watermark on leaving)
    if (MatrixRepository.isToolOpen) return "opened meanwhile"
    store.setState(decision.next)
    return when {
        decision.ring -> if (ring(ctx)) "rang" else "couldn't ring"
        decision.clearAsterisk -> {
            clearMessageAlert(ctx)
            "cleared (read elsewhere)"
        }
        else -> "nothing new"
    }
}

// POST_NOTIFICATIONS is declared in lighttool.toml; without the grant Android drops the post,
// so the check stays silent rather than failing the job.
@SuppressLint("MissingPermission")
private fun ring(ctx: SealedLightContext): Boolean {
    if (!runCatching { ctx.notifications.canPostNotifications() }.getOrDefault(false)) {
        Log.d(TAG, "ring skipped: notifications not enabled")
        return false
    }
    return runCatching { ctx.notifications.post(ALERT_TITLE, "") }
        .onFailure { Log.w(TAG, "couldn't ring", it) }
        .isSuccess
}
