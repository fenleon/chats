package com.fenleon.chats.server

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class FloeDecryptTest {

    /** Snowflake's shared 4 KiB KAT (`kats/cpp_GCM256_IV256_4K_*.txt`): header
     *  + body ciphertext, zero key, AAD "This is AAD". Reproduced by every
     *  reference implementation (cpp/go/java/rust). */
    @Test
    fun `decrypts the shared 4k KAT`() {
        val ciphertext = hexResource("floe/kat_4k_ct.txt")
        val plaintext = hexResource("floe/kat_4k_pt.txt")
        val header = ciphertext.copyOfRange(0, 74)

        val decrypted = FloeDecrypt.decrypt(
            ByteArray(32),
            header,
            ciphertext.copyOfRange(74, ciphertext.size),
            "This is AAD".toByteArray(),
        )

        assertNotNull(decrypted)
        assertContentEquals(plaintext, decrypted)
    }

    @Test
    fun `rejects a tampered header tag`() {
        val ciphertext = hexResource("floe/kat_4k_ct.txt")
        val header = ciphertext.copyOfRange(0, 74)
        header[header.size - 1] = (header[header.size - 1].toInt() xor 1).toByte()

        assertNull(
            FloeDecrypt.decrypt(
                ByteArray(32),
                header,
                ciphertext.copyOfRange(74, ciphertext.size),
                "This is AAD".toByteArray(),
            ),
        )
    }

    @Test
    fun `rejects a tampered segment`() {
        val ciphertext = hexResource("floe/kat_4k_ct.txt")
        val body = ciphertext.copyOfRange(74, ciphertext.size)
        body[100] = (body[100].toInt() xor 1).toByte()

        assertNull(
            FloeDecrypt.decrypt(
                ByteArray(32),
                ciphertext.copyOfRange(0, 74),
                body,
                "This is AAD".toByteArray(),
            ),
        )
    }

    private fun hexResource(path: String): ByteArray {
        val hex = checkNotNull(javaClass.classLoader?.getResourceAsStream(path)) { "missing $path" }
            .bufferedReader()
            .readText()
            .trim()
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
