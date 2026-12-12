package com.fenleon.chats.server

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * FLOE (`com.beeper.floe.v1`, MSC4571) attachment decryption — the scheme
 * Beeper's WhatsApp bridge uses for disappearing-chat media. AES-256-GCM per
 * 4 KiB segment, per-segment keys derived with HKDF-Expand-SHA-384; the media
 * repository stores only the segment body, while the key and header ride on
 * the event (`file.floe_key` / `file.floe_header`, unpadded standard base64).
 *
 * Ported from the reference implementations (Snowflake-Labs/floe-specification,
 * mautrix/go `crypto/floe`); the KAT in [FloeDecryptTest] is their shared
 * 4 KiB vector. MSC4571 uses an empty AAD — [aad] exists only so the vector,
 * which was generated with a non-empty one, can be checked.
 */
object FloeDecrypt {

    /** Wire-encoded params: AEAD 0 (AES-256-GCM), hash 0 (SHA-384), 4096-byte
     *  encrypted segments, 32-byte FLOE IV. MSC4571 hardcodes all of them. */
    private val PARAMS = byteArrayOf(0, 0, 0, 0, 0x10, 0, 0, 0, 0, 32)

    private const val IV_LEN = 32
    private const val HEADER_TAG_LEN = 32
    private const val HEADER_LEN = 10 + IV_LEN + HEADER_TAG_LEN
    private const val SEG_LEN = 4096
    private const val NONCE_LEN = 12
    private const val GCM_TAG_LEN = 16

    /** Marker + nonce; the rest of a segment is ciphertext + tag. */
    private const val SEG_PREFIX = 4 + NONCE_LEN
    private const val MIN_SEG_LEN = SEG_PREFIX + GCM_TAG_LEN

    /** Segments per key-rotation window (rotation mask = low 20 bits cleared). */
    private const val ROTATION_MASK = -1L shl 20

    private val HEADER_TAG = "HEADER_TAG:".toByteArray()
    private val MESSAGE_KEY = "MESSAGE_KEY:".toByteArray()
    private val DEK = "DEK:".toByteArray()

    /** Decrypts [body] (the FLOE_BODY fetched from the media repo) with the
     *  event's base64 key + header. Null on any malformed or unauthentic input. */
    fun decrypt(keyBase64: String, headerBase64: String, body: ByteArray): ByteArray? =
        runCatching {
            decrypt(
                Base64.getDecoder().decode(keyBase64),
                Base64.getDecoder().decode(headerBase64),
                body,
                ByteArray(0),
            )
        }.getOrNull()

    fun decrypt(key: ByteArray, header: ByteArray, body: ByteArray, aad: ByteArray): ByteArray? =
        runCatching {
            require(key.size == 32)
            require(header.size == HEADER_LEN)
            require(header.copyOfRange(0, 10).contentEquals(PARAMS))
            val iv = header.copyOfRange(10, 10 + IV_LEN)
            val headerTag = header.copyOfRange(10 + IV_LEN, HEADER_LEN)
            require(MessageDigest.isEqual(headerTag, kdf(key, iv, HEADER_TAG, aad, HEADER_TAG_LEN)))
            val messageKey = kdf(key, iv, MESSAGE_KEY, aad, 48)

            val out = ByteArrayOutputStream(body.size)
            var offset = 0
            var counter = 0L
            while (offset < body.size) {
                val length = minOf(SEG_LEN, body.size - offset)
                val final = offset + SEG_LEN >= body.size
                require(length >= MIN_SEG_LEN)
                // Non-final segments carry 0xFFFFFFFF; the final one carries its
                // own total length.
                val marker = ByteBuffer.wrap(body, offset, 4).int
                require(if (final) marker == length else marker == -1)
                val segKey = kdf(messageKey, iv, DEK + be64(counter and ROTATION_MASK), aad, 32)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(segKey, "AES"),
                    GCMParameterSpec(GCM_TAG_LEN * 8, body.copyOfRange(offset + 4, offset + SEG_PREFIX)),
                )
                cipher.updateAAD(ByteBuffer.allocate(9).putLong(counter).put(if (final) 1 else 0).array())
                out.write(
                    cipher.doFinal(body, offset + SEG_PREFIX, length - SEG_PREFIX),
                )
                offset += SEG_LEN
                counter++
            }
            out.toByteArray()
        }.getOrNull()

    /** HKDF-Expand-SHA-384 (one block — every requested length here is ≤ 48):
     *  info = encoded params || IV || purpose || AAD. */
    private fun kdf(key: ByteArray, iv: ByteArray, purpose: ByteArray, aad: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA384")
        mac.init(SecretKeySpec(key, "HmacSHA384"))
        mac.update(PARAMS)
        mac.update(iv)
        mac.update(purpose)
        mac.update(aad)
        mac.update(1)
        return mac.doFinal().copyOf(length)
    }

    private fun be64(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()
}
