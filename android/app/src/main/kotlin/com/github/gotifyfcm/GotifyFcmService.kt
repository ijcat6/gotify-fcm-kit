package com.github.gotifyfcm

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.io.IOException

class GotifyFcmService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val prefs = Prefs(this)
        prefs.fcmToken = token
        if (prefs.isConfigured() && prefs.bridgeUrl.isNotEmpty() && token != prefs.syncedFcmToken) {
            // onNewToken 本身运行在 Firebase 后台线程，同步执行可避免返回后进程提前被冻结
            if (GotifyApi.registerFcmToken(prefs, token).isSuccess) {
                prefs.syncedFcmToken = token
            }
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        val prefs = Prefs(this)
        if (!prefs.isConfigured()) return

        val wakeId = remoteMessage.data["message_id"]?.toLongOrNull() ?: 0L
        if (wakeId > 0L && wakeId <= prefs.lastMessageId) return

        val messages = fetchWithRetry(prefs) ?: return
        Notifier.notifyNewMessages(this, prefs, messages)
    }

    private fun fetchWithRetry(prefs: Prefs): List<GotifyMessage>? {
        return try {
            GotifyApi.fetchMessages(prefs, limit = 20)
        } catch (_: IOException) {
            // 深度休眠初醒时偶发短暂网络/DNS 抖动，等待 1.5 秒重试 1 次
            runCatching {
                Thread.sleep(1500L)
                GotifyApi.fetchMessages(prefs, limit = 20)
            }.getOrNull()
        } catch (_: Exception) {
            null
        }
    }
}