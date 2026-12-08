package com.github.gotify

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class GotifyFcmService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val prefs = Prefs(this)
        prefs.fcmToken = token
        if (prefs.isConfigured() && prefs.bridgeUrl.isNotEmpty() && token != prefs.syncedFcmToken) {
            GotifyApi.io.execute {
                if (GotifyApi.registerFcmToken(prefs, token).isSuccess) {
                    prefs.syncedFcmToken = token
                }
            }
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        val prefs = Prefs(this)
        if (!prefs.isConfigured()) return

        // 如果该条唤醒消息已经读过或处理过，直接跳过联网，零射频耗电
        val wakeId = remoteMessage.data["message_id"]?.toLongOrNull() ?: 0L
        if (wakeId > 0L && wakeId <= prefs.lastMessageId) return

        runCatching {
            val messages = GotifyApi.fetchMessages(prefs, limit = 10)
            Notifier.notifyNewMessages(this, prefs, messages)
        }
    }
}