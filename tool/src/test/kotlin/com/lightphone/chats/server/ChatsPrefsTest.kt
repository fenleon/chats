package com.lightphone.chats.server

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ChatsPrefsTest {

    private val file = File.createTempFile("chats-prefs", ".properties")
        .also { it.deleteOnExit() }

    @AfterTest
    fun cleanUp() {
        file.delete()
    }

    @Test
    fun concurrentWritersKeepEveryKey() {
        val writers = 4
        val keys = 50
        val threads = (0 until writers).map { writer ->
            Thread {
                repeat(keys) { i ->
                    MatrixRepository.ChatsPrefs(file)
                        .edit()
                        .putString("k-$writer-$i", "v")
                        .apply()
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        val prefs = MatrixRepository.ChatsPrefs(file)
        for (writer in 0 until writers) {
            for (i in 0 until keys) {
                assertEquals("v", prefs.getString("k-$writer-$i", null))
            }
        }
    }
}
