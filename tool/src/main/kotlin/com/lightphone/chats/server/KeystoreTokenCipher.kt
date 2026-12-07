package com.lightphone.chats.server

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM with a key that lives in the Android Keystore and can't be read
 * out of it: the SDK authenticator example's approach (`TotpKeystore` /
 * `TotpSecretCipher`). A copy of the app's files taken off the phone is useless
 * without the key. Stored as Base64 of IV + ciphertext.
 */
internal class KeystoreTokenCipher(private val keyAlias: String = KEY_ALIAS) : TokenCipher {
    override fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv + ciphertext)
    }

    override fun decrypt(stored: String): String {
        val blob = Base64.getDecoder().decode(stored)
        require(blob.size > GCM_IV_LENGTH) { "stored token is too short" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            existingKey() ?: error("token key '$keyAlias' is missing"),
            GCMParameterSpec(GCM_TAG_LENGTH_BITS, blob, 0, GCM_IV_LENGTH),
        )
        val plaintext = cipher.doFinal(blob, GCM_IV_LENGTH, blob.size - GCM_IV_LENGTH)
        return String(plaintext, StandardCharsets.UTF_8)
    }

    private fun existingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return (keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    // Locked so two first-time callers (login + a restore on another thread)
    // can't both create one, the second replacing the first.
    private fun key(): SecretKey = synchronized(KEY_LOCK) {
        existingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    // No user-auth or unlocked-device requirement: the dev
                    // line's sync service and boot receiver restore the
                    // session while the phone is locked, and both lines share
                    // this package, store path and key alias — keep the spec
                    // identical so a main↔dev switch still reads the token.
                    .build(),
            )
            generateKey()
        }
    }

    companion object {
        const val KEY_ALIAS = "chats_matrix_token_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private val KEY_LOCK = Any()
    }
}
