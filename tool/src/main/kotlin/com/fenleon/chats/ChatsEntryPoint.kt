package com.fenleon.chats

import com.fenleon.chats.server.MatrixRepository
import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightEntryPoint
import com.thelightphone.sdk.SealedLightContext

@EntryPoint
object ChatsEntryPoint : LightEntryPoint {
    /** Tool left the foreground (home/toolbox/screen off): end the open-only sync loop. */
    override fun onToolPaused() {
        ChatClient.stopSync()
    }

    /** Tool back on screen: resume the open-only sync loop. */
    override fun onToolResumed() {
        ChatClient.startSync()
    }

    override suspend fun onBackgroundSyncStart(lightContext: SealedLightContext) {
        ChatClient.bootstrap(lightContext)
        MatrixRepository.setAlwaysOnSync(true)
        scheduleAlwaysOnFallback(lightContext)
    }
}
