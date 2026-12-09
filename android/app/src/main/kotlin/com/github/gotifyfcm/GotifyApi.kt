package com.github.gotifyfcm

import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

data class GotifyMessage(
    val id: Long,
    val appId: Long,
    val title: String,
    val message: String,
    val priority: Int,
    val date: String,
    val clickUrl: String?
)

object GotifyApi {
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    // 空闲 15 秒自动回收全部工作线程，后台零常驻线程
    val io: ThreadPoolExecutor = ThreadPoolExecutor(
        1, 2, 15L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply { allowCoreThreadTimeOut(true) }

    // 30 秒空闲连接快速释放 + 12 秒硬超时，避免弱网拖长 FCM 唤醒锁
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private fun buildRequest(url: String, token: String): Request.Builder {
        val validUrl = url.toHttpUrlOrNull() ?: throw IllegalArgumentException("地址格式无效")
        return Request.Builder().url(validUrl).header("X-Gotify-Key", token)
    }

    fun fetchMessages(prefs: Prefs, limit: Int = 50): List<GotifyMessage> {
        val req = buildRequest("${prefs.gotifyUrl}/message?limit=$limit", prefs.clientToken).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
            val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("messages") ?: JSONArray()
            return List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val clickUrl = obj.optJSONObject("extras")
                    ?.optJSONObject("client::notification")
                    ?.optJSONObject("click")
                    ?.optString("url")
                    ?.takeIf { it.isNotBlank() }
                GotifyMessage(
                    id = obj.getLong("id"),
                    appId = obj.optLong("appid", 0L),
                    title = obj.optString("title", ""),
                    message = obj.optString("message", ""),
                    priority = obj.optInt("priority", 0),
                    date = obj.optString("date", ""),
                    clickUrl = clickUrl
                )
            }
        }
    }

    fun fetchAppNames(prefs: Prefs): Map<Long, String> {
        val req = buildRequest("${prefs.gotifyUrl}/application", prefs.clientToken).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyMap()
            val arr = JSONArray(resp.body?.string() ?: "[]")
            val map = HashMap<Long, String>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                map[obj.getLong("id")] = obj.optString("name", "")
            }
            return map
        }
    }

    fun deleteMessage(prefs: Prefs, id: Long): Boolean {
        val req = buildRequest("${prefs.gotifyUrl}/message/$id", prefs.clientToken).delete().build()
        client.newCall(req).execute().use { return it.isSuccessful }
    }

    fun registerFcmToken(prefs: Prefs, fcmToken: String): Result<Unit> {
        if (prefs.bridgeUrl.isEmpty() || prefs.clientToken.isEmpty() || fcmToken.isEmpty()) {
            return Result.failure(IllegalStateException("配置或 FCM Token 为空"))
        }
        val payload = JSONObject().put("fcm_token", fcmToken).toString()
        return runCatching {
            val req = buildRequest("${prefs.bridgeUrl}/register", prefs.clientToken)
                .post(payload.toRequestBody(jsonType))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw RuntimeException("Bridge HTTP ${resp.code}")
            }
        }
    }
}