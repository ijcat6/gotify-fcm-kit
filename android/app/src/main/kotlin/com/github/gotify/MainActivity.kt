package com.github.gotify

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.util.Linkify
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.firebase.messaging.FirebaseMessaging
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var adapter: MessageAdapter
    private val io = Executors.newSingleThreadExecutor()

    private val requestNotifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val newMsgReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            loadMessages()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        Notifier.ensureChannels(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            fitsSystemWindows = true
        }

        val toolbar = MaterialToolbar(this).apply {
            title = "Gotify FCM"
            menu.add(0, 1, 0, "同步").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, 2, 1, "配置").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> syncFcmToken(showToast = true)
                    2 -> showConfigDialog()
                }
                true
            }
        }

        adapter = MessageAdapter { msg -> showItemActions(msg) }
        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
            addItemDecoration(DividerItemDecoration(context, DividerItemDecoration.VERTICAL))
        }

        swipeRefresh = SwipeRefreshLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(recycler)
            setOnRefreshListener { loadMessages() }
        }

        root.addView(toolbar)
        root.addView(swipeRefresh)
        setContentView(root)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (!prefs.isConfigured()) {
            showConfigDialog()
        } else {
            syncFcmToken(showToast = false)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onResume() {
        super.onResume()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
        val filter = IntentFilter(GotifyFcmService.ACTION_NEW_MESSAGE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(newMsgReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(newMsgReceiver, filter)
        }
        if (prefs.isConfigured()) {
            loadMessages()
        }
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(newMsgReceiver)
    }

    private fun loadMessages() {
        swipeRefresh.isRefreshing = true
        io.execute {
            try {
                val apps = runCatching { GotifyApi.fetchAppNames(prefs) }.getOrDefault(emptyMap())
                Notifier.updateAppNames(apps)
                val list = GotifyApi.fetchMessages(prefs, limit = 50)
                list.maxOfOrNull { it.id }?.let { maxId ->
                    if (maxId > prefs.lastMessageId) prefs.lastMessageId = maxId
                }
                runOnUiThread {
                    adapter.submit(list)
                    swipeRefresh.isRefreshing = false
                }
            } catch (e: Exception) {
                runOnUiThread {
                    swipeRefresh.isRefreshing = false
                    Toast.makeText(this, "拉取失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun syncFcmToken(showToast: Boolean) {
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token ->
                prefs.fcmToken = token
                io.execute {
                    val res = GotifyApi.registerFcmToken(prefs, token)
                    if (showToast) {
                        runOnUiThread {
                            val text = if (res.isSuccess) "FCM 注册成功"
                            else "FCM 注册失败: ${res.exceptionOrNull()?.message}"
                            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .addOnFailureListener { e ->
                if (showToast) {
                    Toast.makeText(this, "获取 FCM Token 失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
    }

    private fun showConfigDialog() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        val etGotify = EditText(this).apply {
            hint = "Gotify 地址 (如 https://gotify.example.com)"
            setText(prefs.gotifyUrl)
            isSingleLine = true
        }
        val etToken = EditText(this).apply {
            hint = "Gotify Client Token (以 C 开头)"
            setText(prefs.clientToken)
            isSingleLine = true
        }
        val etBridge = EditText(this).apply {
            hint = "Bridge 地址 (如 https://fcm.example.com)"
            setText(prefs.bridgeUrl)
            isSingleLine = true
        }

        box.addView(etGotify)
        box.addView(etToken)
        box.addView(etBridge)

        MaterialAlertDialogBuilder(this)
            .setTitle("服务器配置")
            .setView(box)
            .setPositiveButton("保存并注册 FCM") { _, _ ->
                prefs.gotifyUrl = etGotify.text.toString()
                prefs.clientToken = etToken.text.toString()
                prefs.bridgeUrl = etBridge.text.toString()
                if (prefs.isConfigured()) {
                    loadMessages()
                    syncFcmToken(showToast = true)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showItemActions(msg: GotifyMessage) {
        MaterialAlertDialogBuilder(this)
            .setTitle(msg.title.ifBlank { "消息 #${msg.id}" })
            .setItems(arrayOf("复制正文", "删除此条消息")) { _, which ->
                when (which) {
                    0 -> {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("gotify", msg.message))
                        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
                    }
                    1 -> io.execute {
                        val ok = runCatching { GotifyApi.deleteMessage(prefs, msg.id) }.getOrDefault(false)
                        runOnUiThread {
                            if (ok) loadMessages()
                            else Toast.makeText(this, "删除失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .show()
    }

    private class MessageAdapter(
        private val onLongClick: (GotifyMessage) -> Unit
    ) : RecyclerView.Adapter<MessageAdapter.VH>() {

        private val items = ArrayList<GotifyMessage>()

        @SuppressLint("NotifyDataSetChanged")
        fun submit(newItems: List<GotifyMessage>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        class VH(
            val container: LinearLayout,
            val tvMeta: TextView,
            val tvTitle: TextView,
            val tvBody: TextView
        ) : RecyclerView.ViewHolder(container)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val dp = parent.context.resources.displayMetrics.density
            val p = (14 * dp).toInt()
            val box = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setPadding(p, p, p, p)
            }
            val tvMeta = TextView(parent.context).apply {
                textSize = 12f
                alpha = 0.65f
            }
            val tvTitle = TextView(parent.context).apply {
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
            }
            val tvBody = TextView(parent.context).apply {
                textSize = 14f
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            box.addView(tvMeta)
            box.addView(tvTitle)
            box.addView(tvBody)
            return VH(box, tvMeta, tvTitle, tvBody)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val msg = items[position]
            val appName = Notifier.getAppName(msg.appId).ifBlank { "App #${msg.appId}" }
            val shortTime = msg.date.replace("T", " ").take(19)
            holder.tvMeta.text = "$appName  ·  $shortTime  ·  P${msg.priority}"
            holder.tvTitle.text = msg.title.ifBlank { appName }
            holder.tvBody.text = msg.message
            Linkify.addLinks(holder.tvBody, Linkify.WEB_URLS)
            holder.container.setOnLongClickListener {
                onLongClick(msg)
                true
            }
        }
    }
}