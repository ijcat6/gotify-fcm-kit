package com.github.gotifyfcm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap

object Notifier {
    private val lock = Any()
    private val appNameCache = ConcurrentHashMap<Long, String>()

    @Volatile
    private var cacheLoaded = false

    @Volatile
    var onMessagesArrived: ((List<GotifyMessage>) -> Unit)? = null

    private const val CH_MIN = "gotify_p_min"
    private const val CH_LOW = "gotify_p_low"
    private const val CH_DEFAULT = "gotify_p_default"
    private const val CH_HIGH = "gotify_p_high"
    private const val GROUP_KEY = "com.github.gotifyfcm.MESSAGES"
    private const val BATCH_ID = -100
    private const val SUMMARY_ID = -101

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CH_MIN, "静默通知 (优先级 0)", NotificationManager.IMPORTANCE_MIN),
                NotificationChannel(CH_LOW, "低优先级 (1-3)", NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CH_DEFAULT, "常规通知 (4-7)", NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(CH_HIGH, "高优先级 (8-10)", NotificationManager.IMPORTANCE_HIGH)
            )
        )
    }

    private fun channelForPriority(priority: Int): String = when {
        priority <= 0 -> CH_MIN
        priority <= 3 -> CH_LOW
        priority <= 7 -> CH_DEFAULT
        else -> CH_HIGH
    }

    private fun mainIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }

    fun ensureLocalCache(prefs: Prefs) {
        if (!cacheLoaded) {
            appNameCache.putAll(prefs.loadAppNames())
            cacheLoaded = true
        }
    }

    fun updateAppNames(prefs: Prefs, names: Map<Long, String>) {
        if (names.isNotEmpty()) {
            appNameCache.clear()
            appNameCache.putAll(names)
            cacheLoaded = true
            prefs.saveAppNames(names)
        }
    }

    fun getAppName(appId: Long): String = appNameCache[appId].orEmpty()

    fun notifyNewMessages(context: Context, prefs: Prefs, fetchedDesc: List<GotifyMessage>) {
        if (fetchedDesc.isEmpty()) return
        ensureChannels(context)
        ensureLocalCache(prefs)

        val toShow: List<GotifyMessage>
        synchronized(lock) {
            val lastId = prefs.lastMessageId
            toShow = if (lastId <= 0L) {
                listOf(fetchedDesc.first())
            } else {
                fetchedDesc.filter { it.id > lastId }.reversed()
            }
            val maxId = toShow.maxOfOrNull { it.id } ?: return
            prefs.lastMessageId = maxId
        }

        if (toShow.any { it.appId > 0L && !appNameCache.containsKey(it.appId) }) {
            runCatching { updateAppNames(prefs, GotifyApi.fetchAppNames(prefs)) }
        }

        onMessagesArrived?.let { callback ->
            callback(toShow)
            return
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val accentColor = ContextCompat.getColor(context, R.color.accent)

        if (toShow.size > 5) {
            val maxPrio = toShow.maxOf { it.priority }
            val pi = PendingIntent.getActivity(
                context, BATCH_ID, mainIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(context, channelForPriority(maxPrio))
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(accentColor)
                .setContentTitle("收到 ${toShow.size} 条新消息")
                .setContentText(toShow.last().title.ifBlank { toShow.last().message })
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(BATCH_ID, n)
            return
        }

        var highestPrio = 0
        toShow.forEach { msg ->
            if (msg.priority > highestPrio) highestPrio = msg.priority

            val targetIntent = msg.clickUrl?.let { raw ->
                runCatching { Intent(Intent.ACTION_VIEW, Uri.parse(raw)) }.getOrNull()
            } ?: mainIntent(context)

            val pi = PendingIntent.getActivity(
                context, msg.id.toInt(), targetIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val appName = appNameCache[msg.appId]
            val builder = NotificationCompat.Builder(context, channelForPriority(msg.priority))
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(accentColor)
                .setContentTitle(msg.title.ifBlank { appName ?: "Gotify" })
                .setContentText(msg.message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(msg.message))
                .setGroup(GROUP_KEY)
                .setAutoCancel(true)
                .setContentIntent(pi)

            if (!appName.isNullOrBlank()) {
                builder.setSubText(appName)
            }
            nm.notify(msg.id.toInt(), builder.build())
        }

        // 补发无声分组摘要，确保多条通知在通知栏中整齐折叠且不重复响铃
        val summaryPi = PendingIntent.getActivity(
            context, SUMMARY_ID, mainIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val summary = NotificationCompat.Builder(context, channelForPriority(highestPrio))
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(accentColor)
            .setContentTitle("Gotify")
            .setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .setContentIntent(summaryPi)
            .build()
        nm.notify(SUMMARY_ID, summary)
    }
}