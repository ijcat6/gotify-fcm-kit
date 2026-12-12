package com.github.gotifyfcm

import android.Manifest
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.text.util.Linkify
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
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
    private lateinit var recycler: RecyclerView
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var emptyView: TextView
    private lateinit var filterBar: HorizontalScrollView
    private lateinit var filterContainer: LinearLayout
    private lateinit var filterDivider: View
    private lateinit var adapter: MessageAdapter

    private var allMessages: List<GotifyMessage> = emptyList()
    private var selectedAppId: Long = ALL_APPS
    private var renderedFilters: List<Pair<Long, String>> = emptyList()

    private val requestNotifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = Prefs(this)
        AppCompatDelegate.setDefaultNightMode(prefs.themeMode)
        super.onCreate(savedInstanceState)

        selectedAppId = savedInstanceState?.getLong(STATE_SELECTED_APP, ALL_APPS) ?: ALL_APPS
        Notifier.ensureChannels(this)
        Notifier.ensureLocalCache(prefs)

        val isNight = isNightMode(this)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        val bgPage = ContextCompat.getColor(this, R.color.bg_page)
        val bgToolbar = ContextCompat.getColor(this, R.color.bg_toolbar)
        val bgSurface = ContextCompat.getColor(this, R.color.bg_surface)
        val strokeCard = ContextCompat.getColor(this, R.color.stroke_card)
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

        filterContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt())
        }

        filterBar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(bgToolbar)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(filterContainer)
        }

        filterDivider = View(this).apply {
            setBackgroundColor(strokeCard)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (1 * dp).toInt().coerceAtLeast(1)
            )
        }

        adapter = MessageAdapter(
            onClick = { msg -> openClickUrlIfAny(msg) },
            onLongClick = { msg -> showItemActions(msg) }
        )

        layoutManager = LinearLayoutManager(this@MainActivity)
        recycler = RecyclerView(this).apply {
            layoutManager = this@MainActivity.layoutManager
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
        root.addView(filterBar)
        root.addView(filterDivider)
        root.addView(swipeRefresh)
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            toolbar.setPadding(bars.left, bars.top, bars.right, 0)
            filterBar.setPadding(bars.left, 0, bars.right, 0)
            recycler.setPadding(bars.left, (6 * dp).toInt(), bars.right, bars.bottom + (12 * dp).toInt())
            insets
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        rebuildFilterBar()

        if (!prefs.isConfigured()) {
            showConfigDialog()
        } else {
            syncFcmToken(showToast = false, force = false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_SELECTED_APP, selectedAppId)
    }

    override fun onResume() {
        super.onResume()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
        Notifier.onMessagesArrived = { incoming ->
            runOnUiSafe {
                val wasAtTop = !recycler.canScrollVertically(-1) ||
                    layoutManager.findFirstVisibleItemPosition() <= 1
                allMessages = (incoming.reversed() + allMessages)
                    .distinctBy { it.id }
                    .take(FETCH_LIMIT)
                rebuildFilterBar()
                applyFilter(scrollToTop = wasAtTop)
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

    private fun buildFilterOptions(): List<Pair<Long, String>> {
        val appMap = prefs.loadAppNames().toMutableMap()
        val recentOrder = LinkedHashMap<Long, Int>()
        allMessages.forEachIndexed { index, msg ->
            if (msg.appId > 0L) {
                recentOrder.putIfAbsent(msg.appId, index)
                appMap.putIfAbsent(msg.appId, "App #${msg.appId}")
            }
        }
        if (appMap.isEmpty()) return emptyList()

        val sortedApps = appMap.entries.sortedWith(
            Comparator { a, b ->
                val orderA = recentOrder[a.key] ?: Int.MAX_VALUE
                val orderB = recentOrder[b.key] ?: Int.MAX_VALUE
                if (orderA != orderB) orderA.compareTo(orderB)
                else a.value.lowercase().compareTo(b.value.lowercase())
            }
        )
        return buildList(sortedApps.size + 1) {
            add(ALL_APPS to "全部")
            sortedApps.forEach { (id, name) ->
                add(id to name.ifBlank { "App #$id" })
            }
        }
    }

    private fun rebuildFilterBar() {
        val options = buildFilterOptions()
        if (options.isEmpty()) {
            filterBar.visibility = View.GONE
            filterDivider.visibility = View.GONE
            renderedFilters = emptyList()
            selectedAppId = ALL_APPS
            return
        }
        if (selectedAppId != ALL_APPS && options.none { it.first == selectedAppId }) {
            selectedAppId = ALL_APPS
        }

        filterBar.visibility = View.VISIBLE
        filterDivider.visibility = View.VISIBLE

        if (options != renderedFilters) {
            renderedFilters = options
            filterContainer.removeAllViews()
            val dp = resources.displayMetrics.density
            options.forEach { (appId, label) ->
                val chip = TextView(this).apply {
                    tag = appId
                    text = label
                    textSize = 12.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = (128 * dp).toInt()
                    gravity = Gravity.CENTER
                    setPadding(
                        (11 * dp).toInt(),
                        (4.5f * dp).toInt(),
                        (11 * dp).toInt(),
                        (4.5f * dp).toInt()
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = (6 * dp).toInt()
                    }
                    setOnClickListener {
                        if (selectedAppId != appId) {
                            selectedAppId = appId
                            updateFilterChipStyles()
                            applyFilter(scrollToTop = true)
                        } else if (adapter.itemCount > 0) {
                            recycler.smoothScrollToPosition(0)
                        }
                    }
                }
                filterContainer.addView(chip)
            }
        }
        updateFilterChipStyles()
    }

    private fun updateFilterChipStyles() {
        val dp = resources.displayMetrics.density
        val radius = 14 * dp
        val strokeWidth = (1 * dp).toInt().coerceAtLeast(1)
        val isNight = isNightMode(this)

        val bgSurface = ContextCompat.getColor(this, R.color.bg_surface)
        val strokeCard = ContextCompat.getColor(this, R.color.stroke_card)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val selectedOnColor = if (isNight) 0xFF0B0D0F.toInt() else Color.WHITE

        for (i in 0 until filterContainer.childCount) {
            val chip = filterContainer.getChildAt(i) as? TextView ?: continue
            val appId = chip.tag as? Long ?: ALL_APPS
            val selected = appId == selectedAppId
            chip.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)

            if (appId == ALL_APPS) {
                chip.setTextColor(if (selected) selectedOnColor else textSecondary)
                chip.background = GradientDrawable().apply {
                    cornerRadius = radius
                    if (selected) {
                        setColor(textPrimary)
                    } else {
                        setColor(bgSurface)
                        setStroke(strokeWidth, strokeCard)
                    }
                }
            } else {
                val baseColor = appColor(this, appId)
                chip.setTextColor(if (selected) selectedOnColor else baseColor)
                chip.background = GradientDrawable().apply {
                    cornerRadius = radius
                    if (selected) {
                        setColor(baseColor)
                    } else {
                        setColor(ColorUtils.setAlphaComponent(baseColor, if (isNight) 38 else 24))
                        setStroke(strokeWidth, ColorUtils.setAlphaComponent(baseColor, if (isNight) 120 else 110))
                    }
                }
            }
        }
    }

    private fun applyFilter(scrollToTop: Boolean = false) {
        val filtered = if (selectedAppId == ALL_APPS) {
            allMessages
        } else {
            allMessages.filter { it.appId == selectedAppId }
        }
        adapter.submitList(filtered) {
            if (scrollToTop && filtered.isNotEmpty()) {
                layoutManager.scrollToPositionWithOffset(0, 0)
            }
        }
        emptyView.text = if (selectedAppId == ALL_APPS) {
            "暂无消息，下拉刷新或点击右上角配置"
        } else {
            "该应用暂无近期消息"
        }
        emptyView.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun loadMessages(refreshApps: Boolean, scrollToTop: Boolean = true) {
        if (!prefs.isConfigured()) {
            swipeRefresh.isRefreshing = false
            showConfigDialog()
            return
        }
        swipeRefresh.isRefreshing = true
        GotifyApi.io.execute {
            try {
                if (refreshApps) {
                    runCatching { GotifyApi.fetchAppNames(prefs) }
                        .getOrNull()
                        ?.let { Notifier.updateAppNames(prefs, it) }
                }
                val list = GotifyApi.fetchMessages(prefs, limit = FETCH_LIMIT)
                list.maxOfOrNull { it.id }?.let { maxId ->
                    if (maxId > prefs.lastMessageId) prefs.lastMessageId = maxId
                }
                runOnUiSafe {
                    allMessages = list
                    rebuildFilterBar()
                    applyFilter(scrollToTop = scrollToTop)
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
        val uriInputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_URI or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS

        val etGotify = EditText(this).apply {
            hint = "Gotify 地址 (如 https://gotify.example.com)"
            setText(prefs.gotifyUrl)
            isSingleLine = true
            inputType = uriInputType
        }
        val etToken = EditText(this).apply {
            hint = "Gotify Client Token (以 C 开头)"
            setText(prefs.clientToken)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val etBridge = EditText(this).apply {
            hint = "Bridge 地址 (如 https://gotify.example.com/fcm-bridge)"
            setText(prefs.bridgeUrl)
            isSingleLine = true
            inputType = uriInputType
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
                            if (ok) {
                                allMessages = allMessages.filterNot { it.id == msg.id }
                                applyFilter()
                            } else {
                                Toast.makeText(this, "删除失败", Toast.LENGTH_SHORT).show()
                            }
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

    companion object {
        private const val ALL_APPS = -1L
        private const val FETCH_LIMIT = 100
        private const val STATE_SELECTED_APP = "selected_app_id"

        // 8 组浅色 / OLED 深色专属调色板，按 appId 稳定映射
        private val PALETTE_LIGHT = intArrayOf(
            0xFF2563EB.toInt(), // 蓝
            0xFF059669.toInt(), // 绿
            0xFFD97706.toInt(), // 琥珀
            0xFF7C3AED.toInt(), // 紫
            0xFFDB2777.toInt(), // 玫红
            0xFF0891B2.toInt(), // 青
            0xFFDC2626.toInt(), // 红
            0xFF4F46E5.toInt()  // 靛蓝
        )
        private val PALETTE_DARK = intArrayOf(
            0xFF60A5FA.toInt(), // 浅蓝
            0xFF34D399.toInt(), // 浅绿
            0xFFFBBF24.toInt(), // 亮琥珀
            0xFFA78BFA.toInt(), // 浅紫
            0xFFF472B6.toInt(), // 浅玫红
            0xFF22D3EE.toInt(), // 浅青
            0xFFF87171.toInt(), // 浅红
            0xFF818CF8.toInt()  // 浅靛蓝
        )

        private fun isNightMode(context: Context): Boolean =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

        internal fun appColor(context: Context, appId: Long): Int {
            val palette = if (isNightMode(context)) PALETTE_DARK else PALETTE_LIGHT
            val idx = ((appId % palette.size).toInt() + palette.size) % palette.size
            return palette[idx]
        }
    }

    private class MessageAdapter(
        private val onClick: (GotifyMessage) -> Unit,
        private val onLongClick: (GotifyMessage) -> Unit
    ) : ListAdapter<GotifyMessage, MessageAdapter.VH>(DIFF) {

        class VH(
            val card: LinearLayout,
            val barBg: GradientDrawable,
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

            val barBg = GradientDrawable().apply {
                cornerRadius = 2 * dp
            }

            val bar = View(ctx).apply {
                background = barBg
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
            return VH(card, barBg, tvApp, tvTime, tvTitle, tvBody)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val msg = getItem(position)
            val ctx = holder.card.context

            val prioColorRes = when {
                msg.priority >= 8 -> R.color.prio_high
                msg.priority >= 4 -> R.color.prio_default
                msg.priority >= 1 -> R.color.prio_low
                else -> R.color.prio_min
            }
            holder.barBg.setColor(ContextCompat.getColor(ctx, prioColorRes))

            val appName = Notifier.getAppName(msg.appId).ifBlank { "App #${msg.appId}" }
            holder.tvApp.setTextColor(MainActivity.appColor(ctx, msg.appId))
            holder.tvApp.text = if (msg.priority >= 8) "$appName · P${msg.priority}" else appName
            holder.tvTime.text = formatLocalTime(msg.date)

            if (msg.title.isBlank() || msg.title.equals(appName, ignoreCase = true)) {
                holder.tvTitle.visibility = View.GONE
            } else {
                holder.tvTitle.visibility = View.VISIBLE
                holder.tvTitle.text = msg.title
            }

            holder.tvBody.text = msg.message
            holder.tvBody.movementMethod = null
            holder.tvBody.isClickable = false
            holder.tvBody.isLongClickable = false
            if (Linkify.addLinks(holder.tvBody, Linkify.WEB_URLS)) {
                holder.tvBody.isFocusable = false
            }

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