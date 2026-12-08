package com.github.gotify

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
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

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    fun fetchMessages(prefs: Prefs, limit: Int = 50): List<GotifyMessage> {
        val req = Request.Builder()
            .url("${prefs.gotifyUrl}/message?limit=$limit")
            .header("X-Gotify-Key", prefs.clientToken)
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
            val body = resp.body?.string() ?: "{}"
            val arr = JSONObject(body).optJSONArray("messages") ?: JSONArray()
            val list = ArrayList<GotifyMessage>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val extras = obj.optJSONObject("extras")
                val clickUrl = extras
                    ?.optJSONObject("client::notification")
                    ?.optJSONObject("click")
                    ?.optString("url")
                    ?.takeIf { it.isNotBlank() }

                list.add(
                    GotifyMessage(
                        id = obj.getLong("id"),
                        appId = obj.optLong("appid", 0L),
                        title = obj.optString("title", ""),
                        message = obj.optString("message", ""),
                        priority = obj.optInt("priority", 0),
                        date = obj.optString("date", ""),
                        clickUrl = clickUrl
                    )
                )
            }
            return list
        }
    }

    fun fetchAppNames(prefs: Prefs): Map<Long, String> {
        val req = Request.Builder()
            .url("${prefs.gotifyUrl}/application")
            .header("X-Gotify-Key", prefs.clientToken)
            .get()
            .build()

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
        val req = Request.Builder()
            .url("${prefs.gotifyUrl}/message/$id")
            .header("X-Gotify-Key", prefs.clientToken)
            .delete()
            .build()
        client.newCall(req).execute().use { return it.isSuccessful }
    }

    fun registerFcmToken(prefs: Prefs, fcmToken: String): Result<Unit> {
        if (prefs.bridgeUrl.isEmpty() || prefs.clientToken.isEmpty() || fcmToken.isEmpty()) {
            return Result.failure(IllegalStateException("配置或 FCM Token 为空"))
        }
        val payload = JSONObject().put("fcm_token", fcmToken).toString()
        val req = Request.Builder()
            .url("${prefs.bridgeUrl}/register")
            .header("X-Gotify-Key", prefs.clientToken)
            .post(payload.toRequestBody(jsonType))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) Result.success(Unit)
                else Result.failure(RuntimeException("Bridge HTTP ${resp.code}"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}