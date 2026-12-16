package com.fenleon.chats.server

import de.connect2x.trixnity.client.store.RoomOutboxMessage
import kotlin.test.Test
import kotlin.test.assertEquals

class RetryableOutboxErrorTest {

    @Test
    fun `offline and unknown failures are retried, terminal errors are not`() {
        assertEquals(
            true,
            retryableOutboxError(RoomOutboxMessage.SendError.Unknown(null, "offline")),
        )
        assertEquals(false, retryableOutboxError(RoomOutboxMessage.SendError.MediaTooLarge))
        assertEquals(
            false,
            retryableOutboxError(RoomOutboxMessage.SendError.EncryptionError("x")),
        )
        assertEquals(false, retryableOutboxError(null))
    }
}
