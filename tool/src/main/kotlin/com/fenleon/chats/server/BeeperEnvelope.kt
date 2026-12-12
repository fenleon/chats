package com.fenleon.chats.server

import de.connect2x.trixnity.core.model.events.EventContent
import de.connect2x.trixnity.core.model.events.UnknownEventContent
import de.connect2x.trixnity.core.model.events.m.room.RoomMessageEventContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Beeper's WhatsApp bridge ships media from disappearing-message chats as a
 * `com.beeper.message_send_status` event whose content IS the real `m.*`
 * content (msgtype, body, info, file, `com.beeper.disappearing_timer`) —
 * not a delivery status. Trixnity types it [UnknownEventContent]; without
 * unwrapping, [MatrixRepository.messageFrom] classifies it as an empty text
 * message and the row is dropped (LP3 2026-12-12: 97 rowless events, 15 rooms).
 *
 * The `file` object is FLOE-encrypted (MSC4571) in almost every case, which
 * Trixnity's [de.connect2x.trixnity.core.model.events.m.room.EncryptedFile]
 * cannot parse (it requires v2's `key`/`iv`/`hashes`). So the decode retries
 * with `file` removed and its url lifted to the top-level `url`: enough to
 * classify the row, while [floeOf] carries the key + header the fetch path
 * needs ([FloeDecrypt]).
 */
object BeeperEnvelope {

    private val json = Json { ignoreUnknownKeys = true }

    /** The wrapped content of a send-status event that carries a message, or
     *  null for a real delivery status (which has neither msgtype nor file). */
    fun rawOf(content: EventContent?): JsonObject? {
        val unknown = content as? UnknownEventContent ?: return null
        if (unknown.eventType != ThreadRowLogic.SEND_STATUS_EVENT_TYPE) return null
        val raw = unknown.raw
        return raw.takeIf { it["msgtype"] != null || it["file"] != null }
    }

    /** The wrapped message, or null when the envelope holds no renderable
     *  message content. */
    fun messageOf(raw: JsonObject): RoomMessageEventContent? {
        decode(raw)?.let { return it }
        // FLOE file: Trixnity's EncryptedFile parser rejects it. Classify from
        // a copy without the file; its url still feeds the row's label and the
        // FLOE fetch.
        val file = raw["file"] as? JsonObject ?: return null
        val url = file["url"]?.jsonPrimitive?.contentOrNull ?: return null
        val withMsgtype = withMsgtype(raw) ?: return null
        return decode(
            JsonObject(
                withMsgtype.filterKeys { it != "file" } + ("url" to JsonPrimitive(url)),
            ),
        )
    }

    /** The FLOE key + header of a wrapped attachment; null for a plain v2
     *  encrypted file (which Trixnity decrypts itself) or no file at all. */
    fun floeOf(raw: JsonObject?): FloeFile? {
        val file = raw?.get("file") as? JsonObject ?: return null
        val url = file["url"]?.jsonPrimitive?.contentOrNull ?: return null
        val key = file["floe_key"]?.jsonPrimitive?.contentOrNull ?: return null
        val header = file["floe_header"]?.jsonPrimitive?.contentOrNull ?: return null
        return FloeFile(url, key, header)
    }

    data class FloeFile(val url: String, val key: String, val header: String)

    private fun decode(obj: JsonObject): RoomMessageEventContent? =
        runCatching { json.decodeFromJsonElement(RoomMessageEventContent.serializer(), obj) }.getOrNull()

    /** Some disappearing-chat photos arrive without `msgtype` at all (13 on the
     *  LP3, all image/webp) — derive it from `info.mimetype`. */
    private fun withMsgtype(raw: JsonObject): JsonObject? {
        if (raw["msgtype"] != null) return raw
        val mime = (raw["info"] as? JsonObject)?.get("mimetype")?.jsonPrimitive?.contentOrNull ?: return null
        val msgtype = when {
            mime.startsWith("image/", ignoreCase = true) -> "m.image"
            mime.startsWith("video/", ignoreCase = true) -> "m.video"
            mime.startsWith("audio/", ignoreCase = true) -> "m.audio"
            else -> "m.file"
        }
        return JsonObject(raw + ("msgtype" to JsonPrimitive(msgtype)))
    }
}
