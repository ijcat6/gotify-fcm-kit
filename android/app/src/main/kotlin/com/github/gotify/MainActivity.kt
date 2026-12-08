package com.github.gotify

import android.Manifest
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.text.util.Linkify
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.firebase.messaging.FirebaseMessaging
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var emptyView: TextView
    private lateinit var adapter: MessageAdapter

    private val requestNotifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = Prefs(this)
        AppCompatDelegate.setDefaultNightMode(prefs.themeMode)
        super.onCreate(savedInstanceState)

        Notifier.ensureChannels(this)
        Notifier.ensureLocalCache(prefs)

        val bgPage = ContextCompat.getColor(this, R.color.bg_page)
        val bgToolbar = ContextCompat.getColor(this, R.color.bg_toolbar)
        val bgSurface = ContextCompat.getColor(this, R.color.bg_surface)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textMeta = ContextCompat.getColor(this, R.color.text_meta)
        val accent = ContextCompat.getColor(this, R.color.accent)
        val dp = resources.displayMetrics.density

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgPage)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val toolbar = MaterialToolbar(this).apply {
            title = "Gotify"
            setTitleTextColor(textPrimary)
            setBackgroundColor(bgToolbar)
            elevation = 1 * dp
            menu.add(0, 1, 0, "主题").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, 2, 1, "同步").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, 3, 2, "配置").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> showThemeDialog()
                    2 -> syncFcmToken(showToast = true, force = true)
                    3 -> showConfigDialog()
                }
                true
            }
        }

        adapter = MessageAdapter(
            onClick = { msg -> openClickUrlIfAny(msg) },
            onLongClick = { msg -> showItemActions(msg) }
        )

        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
            setHasFixedSize(true)
            clipToPadding = false
            setPadding(0, (6 * dp).toInt(), 0, (12 * dp).toInt())
        }

        emptyView = TextView(this).apply {
            text = "暂无消息，下拉刷新或点击右上角配置"
            textSize = 14f
            setTextColor(textMeta)
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val contentBox = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(recycler)
            addView(emptyView)
        }

        swipeRefresh = SwipeRefreshLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setProgressBackgroundColorSchemeColor(bgSurface)
            setColorSchemeColors(accent)
            addView(contentBox)
            setOnRefreshListener { loadMessages(refreshApps = true) }
        }

        root.addView(toolbar)
        root.addView(swipeRefresh)
        setContentView(root)

        // 适配 Android 14/15 状态栏与手势导航条留白
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            toolbar.setPadding(0, bars.top, 0, 0)
            recycler.setPadding(0, (6 * dp).toInt(), 0, bars.bottom + (12 * dp).toInt())
            insets
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (!prefs.isConfigured()) {
            showConfigDialog()
        } else {
            syncFcmToken(showToast = false, force = false)
        }
    }

    override fun onResume() {
        super.onResume()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
        Notifier.onMessagesArrived = { incoming ->
            runOnUiSafe {
                val merged = (incoming.reversed() + adapter.currentList)
                    .distinctBy { it.id }
                    .take(50)
                submitList(merged)
            }
        }
        if (prefs.isConfigured()) {
            loadMessages(refreshApps = prefs.loadAppNames().isEmpty())
        }
    }

    override fun onPause() {
        Notifier.onMessagesArrived = null
        super.onPause()
    }

    private fun runOnUiSafe(block: () -> Unit) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) block()
        }
    }

    private fun submitList(list: List<GotifyMessage>) {
        adapter.submitList(list)
        emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun loadMessages(refreshApps: Boolean) {
        swipeRefresh.isRefreshing = true
        GotifyApi.io.execute {
            try {
                if (refreshApps) {
                    runCatching { GotifyApi.fetchAppNames(prefs) }
                        .getOrNull()
                        ?.let { Notifier.updateAppNames(prefs, it) }
                }
                val list = GotifyApi.fetchMessages(prefs, limit = 50)
                list.maxOfOrNull { it.id }?.let { maxId ->
                    if (maxId > prefs.lastMessageId) prefs.lastMessageId = maxId
                }
                runOnUiSafe {
                    submitList(list)
                    swipeRefresh.isRefreshing = false
                }
            } catch (e: Exception) {
                runOnUiSafe {
                    swipeRefresh.isRefreshing = false
                    Toast.makeText(this, "拉取失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun syncFcmToken(showToast: Boolean, force: Boolean) {
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token ->
                prefs.fcmToken = token
                if (!force && token == prefs.syncedFcmToken) return@addOnSuccessListener
                GotifyApi.io.execute {
                    val res = GotifyApi.registerFcmToken(prefs, token)
                    if (res.isSuccess) prefs.syncedFcmToken = token
                    if (showToast) {
                        runOnUiSafe {
                            val msg = if (res.isSuccess) "FCM 注册成功"
                            else "FCM 注册失败: ${res.exceptionOrNull()?.message}"
                            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .addOnFailureListener { e ->
                if (showToast) {
                    runOnUiSafe {
                        Toast.makeText(this, "获取 FCM Token 失败: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
    }

    private fun showThemeDialog() {
        val labels = arrayOf("跟随系统", "浅色模式", "深色模式 (OLED 纯黑)")
        val modes = intArrayOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES
        )
        val checked = modes.indexOf(prefs.themeMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("界面主题")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val target = modes[which]
                if (prefs.themeMode != target) {
                    prefs.themeMode = target
                    AppCompatDelegate.setDefaultNightMode(target)
                }
                dialog.dismiss()
            }
            .show()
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
            hint = "Bridge 地址 (如 https://gotify.example.com/fcm-bridge)"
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
                prefs.syncedFcmToken = ""
                if (prefs.isConfigured()) {
                    loadMessages(refreshApps = true)
                    syncFcmToken(showToast = true, force = true)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openClickUrlIfAny(msg: GotifyMessage) {
        val url = msg.clickUrl ?: return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun showItemActions(msg: GotifyMessage) {
        val actions = ArrayList<String>().apply {
            add("复制正文")
            if (msg.title.isNotBlank()) add("复制标题与正文")
            if (msg.clickUrl != null) add("打开附带链接")
            add("删除此条消息")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(msg.title.ifBlank { "消息 #${msg.id}" })
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "复制正文" -> copyToClipboard(msg.message)
                    "复制标题与正文" -> copyToClipboard("${msg.title}\n${msg.message}")
                    "打开附带链接" -> openClickUrlIfAny(msg)
                    "删除此条消息" -> GotifyApi.io.execute {
                        val ok = runCatching { GotifyApi.deleteMessage(prefs, msg.id) }.getOrDefault(false)
                        runOnUiSafe {
                            if (ok) submitList(adapter.currentList.filterNot { it.id == msg.id })
                            else Toast.makeText(this, "删除失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .show()
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("gotify", text))
        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
    }

    private class MessageAdapter(
        private val onClick: (GotifyMessage) -> Unit,
        private val onLongClick: (GotifyMessage) -> Unit
    ) : ListAdapter<GotifyMessage, MessageAdapter.VH>(DIFF) {

        class VH(
            val card: LinearLayout,
            val bar: View,
            val tvApp: TextView,
            val tvTime: TextView,
            val tvTitle: TextView,
            val tvBody: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            val surface = ContextCompat.getColor(ctx, R.color.bg_surface)
            val stroke = ContextCompat.getColor(ctx, R.color.stroke_card)
            val textPrimary = ContextCompat.getColor(ctx, R.color.text_primary)
            val textSecondary = ContextCompat.getColor(ctx, R.color.text_secondary)
            val textMeta = ContextCompat.getColor(ctx, R.color.text_meta)
            val accent = ContextCompat.getColor(ctx, R.color.accent)

            val cardBg = GradientDrawable().apply {
                setColor(surface)
                cornerRadius = 10 * dp
                setStroke((1 * dp).toInt().coerceAtLeast(1), stroke)
            }

            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                background = cardBg
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins((8 * dp).toInt(), (3.5f * dp).toInt(), (8 * dp).toInt(), (3.5f * dp).toInt())
                }
                setPadding((10 * dp).toInt(), (9 * dp).toInt(), (12 * dp).toInt(), (9 * dp).toInt())
            }

            val bar = View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    (3.5f * dp).toInt(),
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply {
                    marginEnd = (10 * dp).toInt()
                }
            }

            val content = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val tvApp = TextView(ctx).apply {
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(accent)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvTime = TextView(ctx).apply {
                textSize = 11.5f
                setTextColor(textMeta)
                maxLines = 1
            }

            header.addView(tvApp)
            header.addView(tvTime)

            val tvTitle = TextView(ctx).apply {
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(textPrimary)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, (3 * dp).toInt(), 0, 0)
            }

            val tvBody = TextView(ctx).apply {
                textSize = 13.5f
                setTextColor(textSecondary)
                setLineSpacing(0f, 1.18f)
                setPadding(0, (3 * dp).toInt(), 0, 0)
            }

            content.addView(header)
            content.addView(tvTitle)
            content.addView(tvBody)
            card.addView(bar)
            card.addView(content)
            return VH(card, bar, tvApp, tvTime, tvTitle, tvBody)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val msg = getItem(position)
            val ctx = holder.card.context
            val dp = ctx.resources.displayMetrics.density

            val prioColorRes = when {
                msg.priority >= 8 -> R.color.prio_high
                msg.priority >= 4 -> R.color.prio_default
                msg.priority >= 1 -> R.color.prio_low
                else -> R.color.prio_min
            }
            holder.bar.background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(ctx, prioColorRes))
                cornerRadius = 2 * dp
            }

            val appName = Notifier.getAppName(msg.appId).ifBlank { "App #${msg.appId}" }
            holder.tvApp.text = if (msg.priority >= 8) "$appName · P${msg.priority}" else appName
            holder.tvTime.text = formatLocalTime(msg.date)

            // 标题为空或与应用名完全相同时隐藏标题行，释放垂直空间
            if (msg.title.isBlank() || msg.title.equals(appName, ignoreCase = true)) {
                holder.tvTitle.visibility = View.GONE
            } else {
                holder.tvTitle.visibility = View.VISIBLE
                holder.tvTitle.text = msg.title
            }

            holder.tvBody.text = msg.message
            Linkify.addLinks(holder.tvBody, Linkify.WEB_URLS)

            holder.card.setOnClickListener { onClick(msg) }
            holder.card.setOnLongClickListener {
                onLongClick(msg)
                true
            }
        }

        companion object {
            private val FMT_TODAY = DateTimeFormatter.ofPattern("HH:mm")
            private val FMT_YEAR = DateTimeFormatter.ofPattern("MM-dd HH:mm")
            private val FMT_FULL = DateTimeFormatter.ofPattern("yy-MM-dd HH:mm")

            private fun formatLocalTime(raw: String): String {
                return runCatching {
                    val zoned = OffsetDateTime.parse(raw).atZoneSameInstant(ZoneId.systemDefault())
                    val today = LocalDate.now()
                    val date = zoned.toLocalDate()
                    when {
                        date == today -> zoned.format(FMT_TODAY)
                        date.year == today.year -> zoned.format(FMT_YEAR)
                        else -> zoned.format(FMT_FULL)
                    }
                }.getOrElse { raw.replace("T", " ").take(16) }
            }

            private val DIFF = object : DiffUtil.ItemCallback<GotifyMessage>() {
                override fun areItemsTheSame(a: GotifyMessage, b: GotifyMessage): Boolean = a.id == b.id
                override fun areContentsTheSame(a: GotifyMessage, b: GotifyMessage): Boolean = a == b
            }
        }
    }
}