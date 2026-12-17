package com.fenleon.chats

import com.fenleon.chats.server.MatrixRepository
import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightEntryPoint
import com.thelightphone.sdk.SealedLightContext

@EntryPoint
object ChatsEntryPoint : LightEntryPoint {
    override suspend fun onBackgroundSyncStart(lightContext: SealedLightContext) {
        ChatClient.bootstrap(lightContext)
        MatrixRepository.setAlwaysOnSync(true)
    }
}
