package com.github.gotifyfcm

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import org.json.JSONObject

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

    var syncedFcmToken: String
        get() = sp.getString("synced_fcm_token", "") ?: ""
        set(value) = sp.edit().putString("synced_fcm_token", value).apply()

    // 使用 commit() 同步落盘，避免后台 FCM 进程立即被系统回收导致游标丢失、重复弹窗
    var lastMessageId: Long
        get() = sp.getLong("last_message_id", 0L)
        set(value) {
            sp.edit().putLong("last_message_id", value).commit()
        }

    var themeMode: Int
        get() = sp.getInt("theme_mode", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        set(value) = sp.edit().putInt("theme_mode", value).apply()

    fun loadAppNames(): Map<Long, String> {
        val raw = sp.getString("app_names_json", null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = HashMap<Long, String>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                k.toLongOrNull()?.let { map[it] = obj.optString(k, "") }
            }
            map
        }.getOrDefault(emptyMap())
    }

    fun saveAppNames(names: Map<Long, String>) {
        if (names.isEmpty()) return
        val obj = JSONObject()
        names.forEach { (id, name) -> obj.put(id.toString(), name) }
        sp.edit().putString("app_names_json", obj.toString()).apply()
    }

    fun isConfigured(): Boolean = gotifyUrl.isNotEmpty() && clientToken.isNotEmpty()
}