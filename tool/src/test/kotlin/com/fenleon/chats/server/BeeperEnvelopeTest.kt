package com.fenleon.chats.server

import de.connect2x.trixnity.core.model.events.m.RelatesTo
import de.connect2x.trixnity.core.model.events.m.room.RoomMessageEventContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BeeperEnvelopeTest {

    private fun raw(json: String) = Json.parseToJsonElement(json).jsonObject

    /** The shape on the LP3: WhatsApp voice note from a disappearing chat. */
    private val floeAudio = """
        {"body":"","com.beeper.disappearing_timer":{},
         "file":{"floe_header":"AAAAABAAAAAAIBEA","floe_key":"igAFh5gtEMIC","url":"mxc://example.org/voice","v":"com.beeper.floe.v1"},
         "filename":"Voice message.ogg","info":{"duration":11000,"mimetype":"audio/ogg; codecs=opus","size":28621},
         "m.mentions":{},"msgtype":"m.audio",
         "org.matrix.msc1767.audio":{"duration":11000},"org.matrix.msc3245.voice":{}}
    """.trimIndent()

    /** Same wrapper, but the bridge omitted `msgtype` (13 such events, all webp). */
    private val floeImageWithoutMsgtype = """
        {"body":"","com.beeper.disappearing_timer":{},
         "file":{"floe_header":"AAAAABAAAAAAIBEA","floe_key":"igAFh5gtEMIC","url":"mxc://example.org/photo","v":"com.beeper.floe.v1"},
         "info":{"h":178,"mimetype":"image/webp","size":39098,"w":190},"m.mentions":{}}
    """.trimIndent()

    private val v2Image = """
        {"body":"cat.jpg",
         "file":{"hashes":{"sha256":"Yb1ZnFrVyRHQYKz4MIRyJG9vFIrjdCrBGCXR9wBmlLo"},
                 "iv":"AAAAAAAAAAAAAAAAAAAAAA","key":{"alg":"A256CTR","ext":true,"k":"igAFh5gtEMIC","key_ops":["encrypt","decrypt"],"kty":"oct"},
                 "url":"mxc://example.org/cat","v":"v2"},
         "info":{"h":640,"mimetype":"image/jpeg","size":22104,"w":479},"msgtype":"m.image"}
    """.trimIndent()

    private val deliveryStatus = """
        {"status":"SUCCESS","delivered_to_users":["@whatsapp_123:example.org"],"reason":"ok"}
    """.trimIndent()

    /** A Beeper FLOE photo caption edit: m.replace envelope wrapping the new image. */
    private val floeImageEdit = """
        {"body":"I'm so mad",
         "file":{"floe_header":"AAAAABAAAAAAIBEA","floe_key":"igAFh5gtEMIC","url":"mxc://example.org/photo","v":"com.beeper.floe.v1"},
         "filename":"image.jpg",
         "m.new_content":{"body":"I'm so mad",
           "file":{"floe_header":"AAAAABAAAAAAIBEA","floe_key":"igAFh5gtEMIC","url":"mxc://example.org/photo","v":"com.beeper.floe.v1"},
           "filename":"image.jpg","info":{"mimetype":"image/jpeg"},"msgtype":"m.image",
           "m.relates_to":{"event_id":"${'$'}target","rel_type":"m.replace"}},
         "m.relates_to":{"event_id":"${'$'}target","rel_type":"m.replace"},
         "msgtype":"m.image"}
    """.trimIndent()

    @Test
    fun `floe audio classifies as a voice note with its duration`() {
        val message = assertNotNull(BeeperEnvelope.messageOf(raw(floeAudio))) as RoomMessageEventContent.FileBased.Audio
        assertEquals("Voice message.ogg", message.fileName)
        assertEquals(11000L, message.info?.duration)
        assertEquals("mxc://example.org/voice", message.url)
        assertNull(message.file)

        val floe = assertNotNull(BeeperEnvelope.floeOf(raw(floeAudio)))
        assertEquals("mxc://example.org/voice", floe.url)
        assertEquals("igAFh5gtEMIC", floe.key)
    }

    @Test
    fun `msgtype-less floe photo classifies as an image from its mimetype`() {
        val message = assertNotNull(BeeperEnvelope.messageOf(raw(floeImageWithoutMsgtype)))
        assertTrue(message is RoomMessageEventContent.FileBased.Image)
        assertEquals("mxc://example.org/photo", message.url)
        assertNotNull(BeeperEnvelope.floeOf(raw(floeImageWithoutMsgtype)))
    }

    @Test
    fun `v2 encrypted file keeps its EncryptedFile`() {
        val message = assertNotNull(BeeperEnvelope.messageOf(raw(v2Image))) as RoomMessageEventContent.FileBased.Image
        assertNotNull(message.file)
        assertNull(BeeperEnvelope.floeOf(raw(v2Image)))
    }

    @Test
    fun `a real delivery status is not a message`() {
        assertNull(BeeperEnvelope.messageOf(raw(deliveryStatus)))
        assertNull(BeeperEnvelope.floeOf(raw(deliveryStatus)))
    }

    @Test
    fun `floe media edit keeps its m_replace relation`() {
        val message = assertNotNull(BeeperEnvelope.messageOf(raw(floeImageEdit)))
        val replace = message.relatesTo as? RelatesTo.Replace
        assertNotNull(replace)
        assertEquals("\$target", replace.eventId.full)
        assertEquals("mxc://example.org/photo", (message as RoomMessageEventContent.FileBased).url)
        assertNotNull(BeeperEnvelope.floeOf(raw(floeImageEdit)))
    }
}
