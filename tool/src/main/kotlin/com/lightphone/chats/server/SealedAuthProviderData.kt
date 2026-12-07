package com.lightphone.chats.server

import de.connect2x.trixnity.client.MatrixClientAuthProviderDataSerializerMapping
import de.connect2x.trixnity.client.MatrixClientAuthProviderDataSerializerMappings
import de.connect2x.trixnity.client.default
import de.connect2x.trixnity.client.invoke
import de.connect2x.trixnity.clientserverapi.client.ClassicMatrixClientAuthProviderData
import io.ktor.http.Url
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Turns a token into what's written to disk and back. [KeystoreTokenCipher] on
 * the device; a fake in unit tests (no Android Keystore on the JVM).
 */
internal interface TokenCipher {
    fun encrypt(plaintext: String): String

    /** Throws if [stored] can't be decrypted (e.g. the Keystore key is gone). */
    fun decrypt(stored: String): String
}

/** Trixnity's id for [ClassicMatrixClientAuthProviderData] in the `Authentication` row. */
internal const val CLASSIC_AUTH_PROVIDER_ID = "classic"

/**
 * The JSON configuration Trixnity's store uses for `Authentication.providerData`
 * (AuthenticationStoreMatrixClientAuthProviderDataStore). Mirrored so the
 * migration and [MatrixRepository]'s bearer lookup read and write exactly what
 * Trixnity does.
 */
internal val authProviderDataJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/**
 * On-disk shape of a classic (access/refresh token) session. Builds before
 * sealing wrote [accessToken]/[refreshToken] in plaintext (Trixnity's own
 * serializer); this one writes only the sealed fields, and still reads the
 * plaintext ones so an existing session survives the update.
 */
@Serializable
private data class StoredClassicAuth(
    val baseUrl: String,
    val accessToken: String? = null,
    val accessTokenExpiresInMs: Long? = null,
    val refreshToken: String? = null,
    val sealedAccessToken: String? = null,
    val sealedRefreshToken: String? = null,
)

/**
 * Serializes Trixnity's [ClassicMatrixClientAuthProviderData] with both tokens
 * sealed by [cipher]. Installed in place of Trixnity's default mapping (see
 * [sealedAuthProviderDataMappings]), so the `Authentication` row in the Room
 * store never holds the bearer token in plaintext. Encrypting throws when the
 * Keystore fails: a login then fails visibly instead of quietly saving the
 * token in the clear.
 */
internal class SealedClassicAuthSerializer(
    private val cipher: TokenCipher,
) : KSerializer<ClassicMatrixClientAuthProviderData> {
    private val stored = StoredClassicAuth.serializer()

    override val descriptor = stored.descriptor

    override fun serialize(encoder: Encoder, value: ClassicMatrixClientAuthProviderData) {
        encoder.encodeSerializableValue(
            stored,
            StoredClassicAuth(
                baseUrl = value.baseUrl.toString(),
                accessTokenExpiresInMs = value.accessTokenExpiresInMs,
                sealedAccessToken = cipher.encrypt(value.accessToken),
                sealedRefreshToken = value.refreshToken?.let(cipher::encrypt),
            ),
        )
    }

    override fun deserialize(decoder: Decoder): ClassicMatrixClientAuthProviderData {
        val s = decoder.decodeSerializableValue(stored)
        val accessToken = s.sealedAccessToken?.let { unseal(it, "access") }
            ?: s.accessToken
            ?: throw SerializationException("stored session has no access token")
        val refreshToken = if (s.sealedAccessToken != null) {
            s.sealedRefreshToken?.let { unseal(it, "refresh") }
        } else {
            s.refreshToken
        }
        return ClassicMatrixClientAuthProviderData(
            baseUrl = Url(s.baseUrl),
            accessToken = accessToken,
            accessTokenExpiresInMs = s.accessTokenExpiresInMs,
            refreshToken = refreshToken,
        )
    }

    // The cause's message never contains the token (it's a Keystore/GCM error),
    // but keep it out of ours anyway: this can end up in logcat.
    private fun unseal(sealed: String, which: String): String =
        try {
            cipher.decrypt(sealed)
        } catch (e: Exception) {
            throw SerializationException("couldn't decrypt the stored $which token", e)
        }

    companion object {
        /**
         * True when [providerData] (a classic session's JSON) still carries a
         * plaintext token, i.e. it was written before sealing and should be
         * re-written. False for sealed or unparseable data.
         */
        fun isPlaintext(providerData: String): Boolean =
            runCatching {
                val obj = authProviderDataJson.parseToJsonElement(providerData).jsonObject
                "accessToken" in obj || "refreshToken" in obj
            }.getOrDefault(false)
    }
}

/**
 * Trixnity's default auth-data mappings with the classic one swapped for
 * [SealedClassicAuthSerializer]. Same id, so rows written by earlier builds
 * still resolve to it (and are read through its plaintext fallback).
 */
internal fun sealedAuthProviderDataMappings(cipher: TokenCipher): MatrixClientAuthProviderDataSerializerMappings {
    val sealed = MatrixClientAuthProviderDataSerializerMapping(
        CLASSIC_AUTH_PROVIDER_ID,
        ClassicMatrixClientAuthProviderData::class,
        SealedClassicAuthSerializer(cipher),
    )
    return MatrixClientAuthProviderDataSerializerMappings {
        MatrixClientAuthProviderDataSerializerMappings.default.forEach { mapping ->
            mappings += if (mapping.id == CLASSIC_AUTH_PROVIDER_ID) sealed else mapping
        }
    }
}
