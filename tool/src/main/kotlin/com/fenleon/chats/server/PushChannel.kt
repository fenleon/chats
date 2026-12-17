package com.fenleon.chats.server

import android.util.Log
import com.thelightphone.sdk.SealedLightContext
import de.connect2x.trixnity.clientserverapi.model.push.PusherData
import de.connect2x.trixnity.clientserverapi.model.push.SetPushers
import de.connect2x.trixnity.client.MatrixClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Push-based wake-up for background sync: registers a Matrix HTTP pusher whose
 * `data.url` is ntfy.sh's Matrix push gateway and holds an SSE subscription to
 * a per-install ntfy topic. Each notification wakes one sync round so messages
 * land without waiting for the long-poll. Payloads carry no message content or
 * keys — push is a wake-up signal only.
 */
object PushChannel {

    private const val TAG = "PushChannel"
    private const val APP_ID = "com.fenleon.chats"
    private const val KEY_SSE_URL = "push_sse_url"
    private const val KEY_NOTIFY_URL = "push_notify_url"
    private const val KEY_PUSHKEY = "push_key"
    private const val KEY_LAST_MSG_ID = "push_last_msg_id"
    private const val RECONNECT_BASE_MS = 5_000L
    private const val RECONNECT_MAX_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var job: Job? = null
    @Volatile private var currentCall: Call? = null
    @Volatile var isConnected: Boolean = false
        private set
    @Volatile private var pushkey: String? = null
    @Volatile private var lastMessageId: String? = null
    @Volatile private var lightContext: SealedLightContext? = null
    @Volatile private var startedFor: MatrixClient? = null

    @Synchronized
    fun start(ctx: SealedLightContext, c: MatrixClient) {
        var sseUrl = MatrixRepository.pushPref(ctx, KEY_SSE_URL)
        var notifyUrl = MatrixRepository.pushPref(ctx, KEY_NOTIFY_URL)
        var key = MatrixRepository.pushPref(ctx, KEY_PUSHKEY)
        if (sseUrl == null || notifyUrl == null || key == null) {
            val topic = "chats-" + java.util.UUID.randomUUID().toString().replace("-", "")
            key = "https://ntfy.sh/$topic"
            sseUrl = "https://ntfy.sh/$topic/json"
            notifyUrl = "https://ntfy.sh/_matrix/push/v1/notify"
            MatrixRepository.setPushPref(ctx, KEY_SSE_URL, sseUrl)
            MatrixRepository.setPushPref(ctx, KEY_NOTIFY_URL, notifyUrl)
            MatrixRepository.setPushPref(ctx, KEY_PUSHKEY, key)
            Log.i(TAG, "auto-provisioned ntfy channel")
        }
        if (job?.isActive == true && startedFor === c) return
        stop()
        startedFor = c
        lastMessageId = MatrixRepository.pushPref(ctx, KEY_LAST_MSG_ID)
        lightContext = ctx
        pushkey = key
        job = scope.launch {
            register(c, notifyUrl)
            connect(sseUrl)
        }
    }

    fun stop() {
        currentCall?.cancel()
        currentCall = null
        job?.cancel()
        job = null
        isConnected = false
        startedFor = null
    }

    suspend fun unregister(ctx: SealedLightContext, c: MatrixClient) {
        val key = MatrixRepository.pushPref(ctx, KEY_PUSHKEY) ?: return
        runCatching {
            c.api.push.setPushers(SetPushers.Request.Remove(APP_ID, key)).getOrThrow()
        }.onSuccess { Log.i(TAG, "pusher removed from account") }
            .onFailure { Log.w(TAG, "pusher removal failed: ${it.message}") }
    }

    private suspend fun register(c: MatrixClient, notifyUrl: String) {
        val data = PusherData(
            format = "event_id_only",
            url = notifyUrl,
            customFields = buildJsonObject {},
        )
        val set = SetPushers.Request.Set(
            appId = APP_ID,
            pushkey = pushkey!!,
            kind = "http",
            appDisplayName = "Messages",
            deviceDisplayName = "LP3",
            lang = "en",
            data = data,
            append = false,
            profileTag = "",
        )
        runCatching { c.api.push.setPushers(set).getOrThrow() }
            .onSuccess { Log.i(TAG, "pusher registered") }
            .onFailure { Log.w(TAG, "pusher registration failed: ${it.message}") }
    }

    private suspend fun CoroutineScope.connect(sseUrl: String) {
        val client = OkHttpClient.Builder()
            .readTimeout(90, TimeUnit.SECONDS)
            .build()
        var delayMs = RECONNECT_BASE_MS
        while (isActive) {
            val url = resumeUrl(sseUrl)
            val call = client.newCall(Request.Builder().url(url).build())
            currentCall = call
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("SSE HTTP ${resp.code}")
                    isConnected = true
                    delayMs = RECONNECT_BASE_MS
                    val source = resp.body?.source() ?: throw IOException("SSE empty body")
                    while (isActive) {
                        val line = source.readUtf8Line() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isEmpty()) continue
                        val payload =
                            if (trimmed.startsWith("data: ")) trimmed.removePrefix("data: ").trim()
                            else trimmed
                        if (payload.startsWith("{")) onNotification(payload)
                    }
                }
            } catch (e: Exception) {
                if (isActive) Log.w(TAG, "SSE stream dropped: ${e.message}")
            }
            isConnected = false
            currentCall = null
            if (!isActive) break
            delay(delayMs)
            delayMs = (delayMs * 2).coerceAtMost(RECONNECT_MAX_MS)
        }
    }

    private fun resumeUrl(sseUrl: String): String {
        if (!sseUrl.endsWith("/json")) return sseUrl
        val since = lastMessageId ?: "all"
        return if (sseUrl.contains("?")) "$sseUrl&since=$since" else "$sseUrl?since=$since"
    }

    private suspend fun onNotification(json: String) {
        val outer = runCatching { Json { ignoreUnknownKeys = true }.parseToJsonElement(json).jsonObject }
            .getOrNull() ?: return
        if (outer["event"]?.jsonPrimitive?.contentOrNull == "message") {
            outer["id"]?.jsonPrimitive?.contentOrNull?.let { id ->
                if (id != lastMessageId) {
                    lastMessageId = id
                    lightContext?.let { MatrixRepository.setPushPref(it, KEY_LAST_MSG_ID, id) }
                }
            }
        }
        if (outer["event"]?.jsonPrimitive?.contentOrNull in setOf("open", "keepalive")) return
        val notifJson = outer["notification"]?.toString()
            ?: outer["message"]?.jsonPrimitive?.contentOrNull
            ?: json
        val notif = runCatching { Json.parseToJsonElement(notifJson).jsonObject }.getOrNull() ?: return
        val n = notif["notification"]?.jsonObject ?: notif
        val eventId = n["event_id"]?.jsonPrimitive?.contentOrNull
        val roomId = n["room_id"]?.jsonPrimitive?.contentOrNull
        Log.i(
            TAG,
            if (eventId != null || roomId != null) "push received: message -> waking sync"
            else "push received: counts -> waking sync",
        )
        MatrixRepository.onPushDelivered(
            countsOnly = eventId == null && roomId == null,
            eventId = eventId,
            roomId = roomId,
        )
    }
}
