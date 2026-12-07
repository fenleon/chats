package com.lightphone.chats.server

import de.connect2x.trixnity.client.MatrixClientAuthProviderDataSerializerMappings
import de.connect2x.trixnity.client.default
import de.connect2x.trixnity.clientserverapi.client.ClassicMatrixClientAuthProviderData
import io.ktor.http.Url
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SealedAuthProviderDataTest {
    /** Reversible stand-in for the Keystore cipher; either direction can be made to fail. */
    private class FakeCipher : TokenCipher {
        var failEncrypt = false
        var failDecrypt = false

        override fun encrypt(plaintext: String): String {
            if (failEncrypt) error("keystore unavailable")
            return "sealed:" + plaintext.reversed()
        }

        override fun decrypt(stored: String): String {
            if (failDecrypt || !stored.startsWith("sealed:")) error("bad tag")
            return stored.removePrefix("sealed:").reversed()
        }
    }

    private val cipher = FakeCipher()
    private val serializer = SealedClassicAuthSerializer(cipher)
    private val json = authProviderDataJson

    private val session = ClassicMatrixClientAuthProviderData(
        baseUrl = Url("https://matrix.beeper.com"),
        accessToken = "syt_access_123",
        accessTokenExpiresInMs = null,
        refreshToken = null,
    )

    /** Exactly what builds before sealing stored: Trixnity's own serializer. */
    private fun legacyJson(data: ClassicMatrixClientAuthProviderData) =
        json.encodeToString(ClassicMatrixClientAuthProviderData.serializer(), data)

    @Test
    fun `sealed session round-trips and never holds a plaintext token`() {
        val withRefresh = session.copy(refreshToken = "syr_refresh_456", accessTokenExpiresInMs = 300_000)

        val stored = json.encodeToString(serializer, withRefresh)

        assertFalse("syt_access_123" in stored)
        assertFalse("syr_refresh_456" in stored)
        assertFalse(SealedClassicAuthSerializer.isPlaintext(stored))
        assertEquals(withRefresh, json.decodeFromString(serializer, stored))
    }

    @Test
    fun `no refresh token stays null`() {
        val stored = json.encodeToString(serializer, session)

        assertFalse("sealedRefreshToken" in stored)
        assertNull(json.decodeFromString(serializer, stored).refreshToken)
    }

    @Test
    fun `a plaintext session from an older build still reads`() {
        val legacy = legacyJson(session.copy(refreshToken = "syr_refresh_456"))

        assertTrue(SealedClassicAuthSerializer.isPlaintext(legacy))
        assertEquals(session.copy(refreshToken = "syr_refresh_456"), json.decodeFromString(serializer, legacy))
    }

    @Test
    fun `re-writing a plaintext session seals it`() {
        val legacy = legacyJson(session)

        val resealed = json.encodeToString(serializer, json.decodeFromString(serializer, legacy))

        assertFalse("syt_access_123" in resealed)
        assertFalse(SealedClassicAuthSerializer.isPlaintext(resealed))
        assertEquals(session, json.decodeFromString(serializer, resealed))
    }

    @Test
    fun `an undecryptable token fails the read without leaking the token`() {
        val stored = json.encodeToString(serializer, session)
        cipher.failDecrypt = true

        val error = assertFailsWith<SerializationException> { json.decodeFromString(serializer, stored) }
        assertFalse("syt_access_123" in error.toString())
    }

    @Test
    fun `failed encryption throws instead of writing plaintext`() {
        cipher.failEncrypt = true

        assertFailsWith<IllegalStateException> { json.encodeToString(serializer, session) }
    }

    @Test
    fun `stored data with no token at all is rejected`() {
        assertFailsWith<SerializationException> {
            json.decodeFromString(serializer, """{"baseUrl":"https://matrix.beeper.com"}""")
        }
    }

    @Test
    fun `isPlaintext is false for unparseable data`() {
        assertFalse(SealedClassicAuthSerializer.isPlaintext("not json"))
    }

    @Test
    fun `mappings swap only the classic serializer and keep the rest`() {
        val mappings = sealedAuthProviderDataMappings(cipher)
        val defaults = MatrixClientAuthProviderDataSerializerMappings.default

        assertEquals(defaults.map { it.id }.toSet(), mappings.map { it.id }.toSet())
        assertEquals(defaults.size, mappings.size)
        val classic = mappings.single { it.id == CLASSIC_AUTH_PROVIDER_ID }
        assertEquals(ClassicMatrixClientAuthProviderData::class, classic.kClass)
        assertTrue(classic.serializer is SealedClassicAuthSerializer)
        mappings.filter { it.id != CLASSIC_AUTH_PROVIDER_ID }.forEach { m ->
            assertSame(defaults.single { it.id == m.id }.serializer, m.serializer)
        }
    }
}
