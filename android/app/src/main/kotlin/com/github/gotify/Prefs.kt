package com.github.gotify

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("gotify_fcm_prefs", Context.MODE_PRIVATE)

    var gotifyUrl: String
        get() = sp.getString("gotify_url", "") ?: ""
        set(value) = sp.edit().putString("gotify_url", value.trim().trimEnd('/')).apply()

    var clientToken: String
        get() = sp.getString("client_token", "") ?: ""
        set(value) = sp.edit().putString("client_token", value.trim()).apply()

    var bridgeUrl: String
        get() = sp.getString("bridge_url", "") ?: ""
        set(value) = sp.edit().putString("bridge_url", value.trim().trimEnd('/')).apply()

    var fcmToken: String
        get() = sp.getString("fcm_token", "") ?: ""
        set(value) = sp.edit().putString("fcm_token", value).apply()

    var lastMessageId: Long
        get() = sp.getLong("last_message_id", 0L)
        set(value) = sp.edit().putLong("last_message_id", value).apply()

    fun isConfigured(): Boolean = gotifyUrl.isNotEmpty() && clientToken.isNotEmpty()
}