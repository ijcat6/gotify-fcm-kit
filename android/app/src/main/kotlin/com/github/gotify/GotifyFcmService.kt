package com.github.gotify

import android.content.Intent
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class GotifyFcmService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val prefs = Prefs(this)
        prefs.fcmToken = token
        if (prefs.isConfigured() && prefs.bridgeUrl.isNotEmpty()) {
            Thread { GotifyApi.registerFcmToken(prefs, token) }.start()
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        val prefs = Prefs(this)
        if (!prefs.isConfigured()) return

        // 方案 B：收到静默唤醒后直接回源拉取增量消息
        runCatching {
            val messages = GotifyApi.fetchMessages(prefs, limit = 20)
            Notifier.notifyNewMessages(this, prefs, messages)
            val intent = Intent(ACTION_NEW_MESSAGE).setPackage(packageName)
            sendBroadcast(intent)
        }
    }

    companion object {
        const val ACTION_NEW_MESSAGE = "com.github.gotify.ACTION_NEW_MESSAGE"
    }
}