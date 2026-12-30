package com.mahmood.vpn

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.animation.ValueAnimator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.FilterInputStream
import java.io.IOException
import java.util.concurrent.Executors

private const val MAX_CONFIG_BYTES = 256 * 1024
private const val NOTIFICATION_PERMISSION_REQUEST = 4104

/**
 * Process-wide owner of GoBackend.
 * The backend service can outlive MainActivity, so it must not retain an Activity.
 */
private object VpnRuntime {
    @Volatile private var backendInstance: GoBackend? = null
    @Volatile private var appContext: Context? = null
    @Volatile var activeConfig: Config? = null
    @Volatile var isUp: Boolean = false
    @Volatile var stateListener: ((Tunnel.State) -> Unit)? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    val tunnel: Tunnel = object : Tunnel {
        override fun getName(): String = "mahmood-vpn"

        override fun onStateChange(newState: Tunnel.State) {
            isUp = newState == Tunnel.State.UP
            if (isUp) {
                appContext?.let { context ->
                    try {
                        context.startForegroundService(Intent(context, VpnNotificationService::class.java))
                    } catch (_: Exception) {
                        // Notification failure must not be reported as a tunnel failure.
                    }
                }
            } else {
                activeConfig = null
                appContext?.let { context ->
                    context.stopService(Intent(context, VpnNotificationService::class.java))
                }
            }
            stateListener?.invoke(newState)
        }
    }

    fun backend(context: Context): GoBackend {
        backendInstance?.let { return it }
        return synchronized(this) {
            backendInstance ?: GoBackend(context.applicationContext).also {
                backendInstance = it
            }
        }
    }
}

class MainActivity : Activity() {
    private val backgroundColor = Color.rgb(5, 13, 25)
    private val surfaceColor = Color.rgb(12, 27, 45)
    private val cyan = Color.rgb(74, 199, 255)
    private val silver = Color.rgb(211, 224, 237)
    private val muted = Color.rgb(129, 153, 177)
    private val danger = Color.rgb(255, 139, 151)

    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var tunnelState: TextView
    private lateinit var configState: TextView
    private lateinit var handshakeState: TextView
    private lateinit var primaryAction: LinearLayout
    private lateinit var primaryActionTitle: TextView
    private lateinit var shieldView: ShieldSignalView

    private var pendingConfig: Config? = null
    private var isStarting = false
    private var isDisconnecting = false
    private var isUp = false

    private val pickConfig = 4102
    private val vpnConsent = 4103

    private val tunnelStateListener: (Tunnel.State) -> Unit = { state ->
        runOnUiThread { applyTunnelState(state) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VpnRuntime.attach(applicationContext)
        window.statusBarColor = backgroundColor
        window.navigationBarColor = backgroundColor
        window.decorView.systemUiVisibility = 0
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        VpnRuntime.stateListener = tunnelStateListener
        applyTunnelState(if (VpnRuntime.isUp) Tunnel.State.UP else Tunnel.State.DOWN)
        shieldView.resumeAnimation()
        if (VpnRuntime.isUp) scheduleHandshakeCheck()
    }

    override fun onPause() {
        if (VpnRuntime.stateListener === tunnelStateListener) {
            VpnRuntime.stateListener = null
        }
        handler.removeCallbacks(handshakePoll)
        if (::shieldView.isInitialized) shieldView.pauseAnimation()
        super.onPause()
    }

    private fun buildScreen() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setBackgroundColor(backgroundColor)
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val topInset: Int
            val bottomInset: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                topInset = bars.top
                bottomInset = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                run {
                    topInset = insets.systemWindowInsetTop
                    bottomInset = insets.systemWindowInsetBottom
                }
            }
            view.setPadding(0, topInset, 0, bottomInset)
            insets
        }

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(20), dp(18), dp(20), dp(30))
        }
        scroll.addView(page)

        page.addView(buildHeader(), matchWrap())
        page.addView(
            makeText("اتصالك. تحت سيطرتك.", 25, silver, true).apply {
                setPadding(0, dp(25), 0, dp(5))
            },
            matchWrap()
        )
        page.addView(
            makeText("إدارة مباشرة لنفق WireGuard الخاص بك.", 13, muted, false),
            matchWrap()
        )

        page.addView(buildConnectionCard(), matchWrap().apply { topMargin = dp(20) })

        page.addView(
            makeText("إدارة الاتصال", 16, silver, true).apply {
                setPadding(0, dp(25), 0, dp(11))
            },
            matchWrap()
        )

        primaryAction = buildPrimaryAction()
        primaryActionTitle = primaryAction.getChildAt(0) as TextView
        primaryAction.setOnClickListener {
            if (isUp) disconnectTunnel() else requestConnect()
        }
        page.addView(primaryAction, matchWrap())

        page.addView(buildConfigCard(), matchWrap().apply { topMargin = dp(11) })

        page.addView(
            makeText("مؤشرات النفق", 16, silver, true).apply {
                setPadding(0, dp(24), 0, dp(11))
            },
            matchWrap()
        )
        page.addView(buildMetrics(), matchWrap())

        page.addView(buildTrustNotice(), matchWrap().apply { topMargin = dp(18) })

        page.addView(
            makeText("AL-AARAG SYSTEMS   •   MAHMOOD VPN   •   0.4.0", 9, 0xFF536B82.toInt(), true).apply {
                gravity = Gravity.CENTER
                letterSpacing = .08f
                setPadding(0, dp(24), 0, 0)
            },
            matchWrap()
        )

        setContentView(scroll)
        refreshActions()
    }

    private fun buildHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }

        val mark = ImageView(this).apply {
            setImageResource(R.drawable.ic_brand_shield)
            contentDescription = "MAHMOOD VPN shield"
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        header.addView(mark, LinearLayout.LayoutParams(dp(54), dp(58)))

        val identity = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), 0, 0, 0)
        }
        identity.addView(makeText("MAHMOOD VPN", 16, silver, true))
        identity.addView(makeText("AL-AARAG SYSTEMS", 9, cyan, true).apply {
            letterSpacing = .17f
            setPadding(0, dp(3), 0, 0)
        })
        header.addView(identity, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val engineTag = TextView(this).apply {
            text = "WIREGUARD"
            textSize = 9f
            letterSpacing = .08f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(0xFFB6D7EB.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = rounded(0xFF10243A.toInt(), 30, 0xFF28506E.toInt())
        }
        header.addView(engineTag)
        return header
    }

    private fun buildConnectionCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF142F4B.toInt(), 0xFF0B1C30.toInt(), 0xFF091728.toInt())
            ).apply {
                cornerRadius = dp(27).toFloat()
                setStroke(dp(1), 0xFF2C5677.toInt())
            }
            elevation = dp(7).toFloat()
            setPadding(dp(18), dp(17), dp(18), dp(21))
        }

        val topLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        topLine.addView(makeText("حالة الاتصال", 12, 0xFFB6C9DB.toInt(), true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val liveTag = TextView(this).apply {
            text = "LOCAL TUNNEL"
            textSize = 8.5f
            letterSpacing = .1f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(0xFF83CFF4.toInt())
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = rounded(0xFF102C45.toInt(), 24, 0xFF2D6488.toInt())
        }
        topLine.addView(liveTag)
        card.addView(topLine, matchWrap())

        shieldView = ShieldSignalView(this).apply {
            contentDescription = "Animated blue and silver M shield"
        }
        card.addView(shieldView, LinearLayout.LayoutParams(dp(205), dp(188)).apply {
            topMargin = dp(7)
        })

        tunnelState = makeText("النفق غير متصل", 18, silver, true).apply {
            gravity = Gravity.CENTER
        }
        card.addView(tunnelState, matchWrap())

        card.addView(
            makeText("حالة النفق المحلي من محرك WireGuard", 11, 0xFF8DA8C0.toInt(), false).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            },
            matchWrap()
        )
        return card
    }

    private fun buildPrimaryAction(): LinearLayout {
        val action = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = GradientDrawable(
                GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(0xFF55C9FF.toInt(), 0xFF168BD0.toInt(), 0xFF1266A7.toInt())
            ).apply {
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xFF8ADFFF.toInt())
            }
            elevation = dp(5).toFloat()
            isClickable = true
            isFocusable = true
            minimumHeight = dp(62)
            val typedValue = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, typedValue, true)
            if (typedValue.resourceId != 0) foreground = getDrawable(typedValue.resourceId)
        }

        val title = makeText("استورد ملف إعداد للبدء", 15, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
        }
        action.addView(title, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        return action
    }

    private fun buildConfigCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = rounded(surfaceColor, 18, 0xFF25445F.toInt())
            setPadding(dp(15), dp(15), dp(15), dp(15))
            isClickable = true
            isFocusable = true
            val typedValue = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, typedValue, true)
            if (typedValue.resourceId != 0) foreground = getDrawable(typedValue.resourceId)
            setOnClickListener { chooseConfig() }
        }

        val icon = TextView(this).apply {
            text = "＋"
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(cyan)
            background = rounded(0xFF102D47.toInt(), 13, 0xFF2B597B.toInt())
        }
        card.addView(icon, LinearLayout.LayoutParams(dp(45), dp(45)))

        val details = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        details.addView(makeText("إعداد WireGuard", 14, silver, true))
        configState = makeText("لم تتم إضافة ملف إعداد بعد", 11, muted, false).apply {
            setPadding(0, dp(4), 0, 0)
        }
        details.addView(configState)
        card.addView(details, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        card.addView(makeText("استيراد", 11, cyan, true))
        return card
    }

    private fun buildMetrics(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        val engine = metricCard("المحرك", "WireGuard Go", "ACTIVE")
        val handshake = metricCard("مصافحة النظير", "بانتظار البيانات", "PEER STATUS")
        handshakeState = handshake.getChildAt(1) as TextView

        row.addView(engine, LinearLayout.LayoutParams(0, dp(104), 1f))
        row.addView(View(this), LinearLayout.LayoutParams(dp(10), 1))
        row.addView(handshake, LinearLayout.LayoutParams(0, dp(104), 1f))
        return row
    }

    private fun metricCard(title: String, value: String, eyebrow: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(0xFF0D2035.toInt(), 17, 0xFF203D58.toInt())
            setPadding(dp(13), dp(12), dp(13), dp(12))
            addView(makeText(eyebrow, 8, 0xFF6FBFE8.toInt(), true).apply {
                letterSpacing = .08f
            })
            addView(makeText(value, 13, silver, true).apply {
                setPadding(0, dp(8), 0, dp(3))
            })
            addView(makeText(title, 10, muted, false))
        }
    }

    private fun buildTrustNotice(): View {
        val notice = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF171E2A.toInt(), 17, 0xFF594653.toInt())
            setPadding(dp(15), dp(14), dp(15), dp(14))
        }
        notice.addView(makeText("تنبيه أمني مهم", 12, 0xFFFFC4CA.toInt(), true))
        notice.addView(
            makeText(
                "نجاح تشغيل النفق أو رصد مصافحة WireGuard لا يثبت هوية الخادم. تكامل CYBER والتوثيق الأصلي غير مفعّلين في هذه النسخة.",
                10, 0xFFB6AAB2.toInt(), false
            ).apply { setPadding(0, dp(7), 0, 0) },
            matchWrap()
        )
        return notice
    }

    private fun applyTunnelState(state: Tunnel.State) {
        isUp = state == Tunnel.State.UP
        if (isUp) {
            isStarting = false
            isDisconnecting = false
            tunnelState.text = "النفق يعمل محلياً"
            tunnelState.setTextColor(cyan)
            shieldView.setConnected(true)
            if (handshakeState.text == "بانتظار البيانات") {
                handshakeState.text = "جارٍ الرصد"
            }
            scheduleHandshakeCheck()
        } else {
            if (!isDisconnecting) isStarting = false
            tunnelState.text = if (isDisconnecting) "جارٍ قطع الاتصال…" else "النفق غير متصل"
            tunnelState.setTextColor(if (isDisconnecting) cyan else silver)
            shieldView.setConnected(false)
            handler.removeCallbacks(handshakePoll)
            if (!isDisconnecting) handshakeState.text = "بانتظار البيانات"
        }
        refreshActions()
    }

    private fun refreshActions() {
        if (!::primaryAction.isInitialized || !::primaryActionTitle.isInitialized) return

        when {
            isStarting -> {
                primaryActionTitle.text = "جارٍ تشغيل WireGuard…"
                primaryAction.alpha = .72f
                primaryAction.isEnabled = false
            }
            isDisconnecting -> {
                primaryActionTitle.text = "جارٍ قطع الاتصال…"
                primaryAction.alpha = .72f
                primaryAction.isEnabled = false
            }
            isUp -> {
                primaryActionTitle.text = "قطع الاتصال"
                primaryAction.alpha = 1f
                primaryAction.isEnabled = true
            }
            pendingConfig != null -> {
                primaryActionTitle.text = "بدء اتصال WireGuard"
                primaryAction.alpha = 1f
                primaryAction.isEnabled = true
            }
            else -> {
                primaryActionTitle.text = "استورد ملف إعداد للبدء"
                primaryAction.alpha = 1f
                primaryAction.isEnabled = true
            }
        }
    }

    private fun requestConnect() {
        if (isStarting || isDisconnecting || isUp) return
        if (pendingConfig == null) {
            Toast.makeText(this, "استورد ملف WireGuard أولاً", Toast.LENGTH_SHORT).show()
            chooseConfig()
            return
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                NOTIFICATION_PERMISSION_REQUEST
            )
            return
        }
        continueConnect()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATION_PERMISSION_REQUEST) {
            // Notification denial does not silently block the VPN itself.
            continueConnect()
        }
    }

    private fun continueConnect() {
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            startActivityForResult(permissionIntent, vpnConsent)
        } else {
            startTunnel()
        }
    }

    private fun startTunnel() {
        val parsed = pendingConfig
        if (parsed == null) {
            Toast.makeText(this, "استورد إعداد WireGuard أولاً", Toast.LENGTH_SHORT).show()
            return
        }

        isStarting = true
        tunnelState.text = "جارٍ تشغيل محرك WireGuard…"
        tunnelState.setTextColor(cyan)
        refreshActions()

        executor.execute {
            try {
                VpnRuntime.activeConfig = parsed
                val state = VpnRuntime.backend(applicationContext)
                    .setState(VpnRuntime.tunnel, Tunnel.State.UP, parsed)
                check(state == Tunnel.State.UP) { "WireGuard did not enter UP state" }

                runOnUiThread {
                    isStarting = false
                    isUp = true
                    pendingConfig = null
                    configState.text = "تم تحميل الإعداد محلياً"
                    configState.setTextColor(cyan)
                    tunnelState.text = "النفق يعمل محلياً"
                    tunnelState.setTextColor(cyan)
                    shieldView.setConnected(true)
                    handshakeState.text = "جارٍ الرصد"
                    refreshActions()
                    scheduleHandshakeCheck()
                }
            } catch (_: Exception) {
                VpnRuntime.activeConfig = null
                VpnRuntime.isUp = false
                runOnUiThread {
                    isStarting = false
                    isUp = false
                    tunnelState.text = "تعذّر تشغيل النفق"
                    tunnelState.setTextColor(danger)
                    configState.text = "فشل التشغيل؛ تحقق من الملف وصلاحية VPN"
                    configState.setTextColor(danger)
                    shieldView.setConnected(false)
                    refreshActions()
                    Toast.makeText(this, "فشل تشغيل نفق WireGuard", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun disconnectTunnel() {
        if (!isUp || isDisconnecting) return

        isDisconnecting = true
        tunnelState.text = "جارٍ قطع الاتصال…"
        tunnelState.setTextColor(cyan)
        refreshActions()

        executor.execute {
            try {
                val state = VpnRuntime.backend(applicationContext)
                    .setState(VpnRuntime.tunnel, Tunnel.State.DOWN, null)
                check(state == Tunnel.State.DOWN) { "WireGuard did not enter DOWN state" }
                VpnRuntime.activeConfig = null
                runOnUiThread {
                    isDisconnecting = false
                    isStarting = false
                    isUp = false
                    pendingConfig = null
                    configState.text = "تم قطع الاتصال؛ استورد إعداداً عند الحاجة"
                    configState.setTextColor(muted)
                    tunnelState.text = "النفق غير متصل"
                    tunnelState.setTextColor(silver)
                    handshakeState.text = "بانتظار البيانات"
                    shieldView.setConnected(false)
                    refreshActions()
                }
            } catch (_: Exception) {
                runOnUiThread {
                    isDisconnecting = false
                    isUp = VpnRuntime.isUp
                    tunnelState.text = "تعذّر تأكيد قطع الاتصال"
                    tunnelState.setTextColor(danger)
                    refreshActions()
                    Toast.makeText(
                        this,
                        "تعذّر قطع نفق WireGuard. تحقق من حالة الاتصال.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private val handshakePoll: Runnable = object : Runnable {
        override fun run() {
            if (!VpnRuntime.isUp) return

            executor.execute {
                try {
                    val cfg = VpnRuntime.activeConfig
                    val stats = if (cfg != null) {
                        VpnRuntime.backend(applicationContext).getStatistics(VpnRuntime.tunnel)
                    } else {
                        null
                    }
                    val latestHandshake = cfg?.peers
                        ?.mapNotNull { peer ->
                            stats?.peer(peer.publicKey)
                                ?.latestHandshakeEpochMillis()
                                ?.takeIf { timestamp -> timestamp > 0L }
                        }
                        ?.maxOrNull() ?: 0L

                    val ageMillis = if (latestHandshake > 0L) {
                        System.currentTimeMillis() - latestHandshake
                    } else {
                        Long.MAX_VALUE
                    }
                    val recentHandshake = ageMillis in 0..180_000L

                    runOnUiThread {
                        if (VpnRuntime.isUp && ::handshakeState.isInitialized) {
                            handshakeState.text = if (recentHandshake) {
                                "مصافحة حديثة"
                            } else {
                                "لا توجد مصافحة حديثة"
                            }
                            handshakeState.setTextColor(if (recentHandshake) cyan else 0xFFFFC37A.toInt())
                            handler.postDelayed(handshakePoll, 3000)
                        }
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        if (VpnRuntime.isUp && ::handshakeState.isInitialized) {
                            handshakeState.text = "تعذرت قراءة النظير"
                            handshakeState.setTextColor(danger)
                            handler.postDelayed(handshakePoll, 5000)
                        }
                    }
                }
            }
        }
    }

    private fun scheduleHandshakeCheck() {
        handler.removeCallbacks(handshakePoll)
        if (VpnRuntime.isUp) handler.postDelayed(handshakePoll, 1200)
    }

    private fun chooseConfig() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, pickConfig)
    }

    private fun parseConfig(uri: Uri): Config {
        val source = contentResolver.openInputStream(uri)
            ?: throw IOException("Cannot read selected configuration")

        source.use { raw ->
            var totalBytes = 0
            val bounded = object : FilterInputStream(raw) {
                override fun read(): Int {
                    val value = super.read()
                    if (value >= 0) {
                        totalBytes += 1
                        if (totalBytes > MAX_CONFIG_BYTES) {
                            throw IOException("Configuration exceeds 256 KiB")
                        }
                    }
                    return value
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val allowed = minOf(length, MAX_CONFIG_BYTES - totalBytes + 1)
                    val count = super.read(buffer, offset, allowed)
                    if (count > 0) {
                        totalBytes += count
                        if (totalBytes > MAX_CONFIG_BYTES) {
                            throw IOException("Configuration exceeds 256 KiB")
                        }
                    }
                    return count
                }
            }
            return Config.parse(bounded)
        }
    }

    @Deprecated("Deprecated in Android API, retained for compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == vpnConsent) {
            if (resultCode == RESULT_OK) {
                startTunnel()
            } else {
                Toast.makeText(this, "يجب السماح بطلب VPN لبدء النفق", Toast.LENGTH_LONG).show()
            }
            return
        }

        if (requestCode != pickConfig || resultCode != RESULT_OK) return
        val uri = data?.data ?: return

        try {
            val parsed = parseConfig(uri)
            require(parsed.peers.isNotEmpty()) { "Missing WireGuard peer" }
            pendingConfig = parsed
            configState.text = "تم تحليل ملف WireGuard محلياً"
            configState.setTextColor(cyan)
            handshakeState.text = "جاهز بعد الاتصال"
            handshakeState.setTextColor(muted)
            refreshActions()
            Toast.makeText(this, "تم استيراد الإعداد محلياً", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            pendingConfig = null
            configState.text = "ملف غير صالح أو يتجاوز 256 كيلوبايت"
            configState.setTextColor(danger)
            refreshActions()
            Toast.makeText(this, "لم يتم قبول ملف الإعداد", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(handshakePoll)
        if (VpnRuntime.stateListener === tunnelStateListener) {
            VpnRuntime.stateListener = null
        }
        // The VPN belongs to GoBackend's VpnService, not to this Activity.
        executor.shutdown()
        super.onDestroy()
    }

    private fun makeText(value: String, size: Int, color: Int, bold: Boolean): TextView {
        return TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            typeface = if (bold) {
                Typeface.create("sans-serif", Typeface.BOLD)
            } else {
                Typeface.create("sans-serif", Typeface.NORMAL)
            }
            includeFontPadding = true
        }
    }

    private fun rounded(color: Int, radius: Int, stroke: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), stroke)
        }
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /**
     * Native animated shield artwork. Animation is paused whenever the Activity is not visible.
     */
    private class ShieldSignalView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var phase = 0f
        private var connected = false

        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 3000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }

        fun setConnected(value: Boolean) {
            connected = value
            invalidate()
        }

        fun pauseAnimation() {
            if (animator.isStarted) animator.cancel()
        }

        fun resumeAnimation() {
            if (!animator.isStarted) animator.start()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            resumeAnimation()
        }

        override fun onDetachedFromWindow() {
            animator.cancel()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)

            val scale = minOf(width / 120f, height / 120f)
            if (scale <= 0f) return
            canvas.save()
            canvas.translate((width - 120f * scale) / 2f, (height - 120f * scale) / 2f)
            canvas.scale(scale, scale)

            val centerX = 60f
            val centerY = 59f
            val accent = if (connected) 0xFF55DBFF.toInt() else 0xFF4BBFFF.toInt()

            for (index in 0..2) {
                val progress = (phase + index / 3f) % 1f
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.15f
                val alpha = ((1f - progress) * (if (connected) 75f else 45f)).toInt()
                paint.color = Color.argb(alpha, 67, 190, 255)
                canvas.drawCircle(centerX, centerY, 42f + progress * 15f, paint)
            }

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.6f
            paint.color = 0x665FBEEB
            canvas.drawCircle(centerX, centerY, 54f, paint)

            val shield = Path().apply {
                moveTo(60f, 10f)
                cubicTo(72f, 17f, 84f, 20f, 94f, 23f)
                cubicTo(96f, 48f, 91f, 71f, 79f, 86f)
                cubicTo(73f, 94f, 66f, 99f, 60f, 103f)
                cubicTo(54f, 99f, 47f, 94f, 41f, 86f)
                cubicTo(29f, 71f, 24f, 48f, 26f, 23f)
                cubicTo(36f, 20f, 48f, 17f, 60f, 10f)
                close()
            }

            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(
                25f, 12f, 92f, 105f,
                intArrayOf(0xFFF0F7FF.toInt(), 0xFF9FB8CE.toInt(), 0xFF637E98.toInt()),
                null,
                Shader.TileMode.CLAMP
            )
            paint.setShadowLayer(13f, 0f, 4f, 0x6645BFFF)
            canvas.drawPath(shield, paint)
            paint.clearShadowLayer()
            paint.shader = null

            val inner = Path().apply {
                moveTo(60f, 18f)
                cubicTo(70f, 24f, 80f, 26f, 87f, 29f)
                cubicTo(88f, 49f, 84f, 68f, 74f, 81f)
                cubicTo(70f, 87f, 64f, 91f, 60f, 94f)
                cubicTo(56f, 91f, 50f, 87f, 46f, 81f)
                cubicTo(36f, 68f, 32f, 49f, 33f, 29f)
                cubicTo(40f, 26f, 50f, 24f, 60f, 18f)
                close()
            }

            paint.shader = LinearGradient(
                35f, 20f, 85f, 92f,
                intArrayOf(0xFF1E689A.toInt(), 0xFF0D3559.toInt(), 0xFF071B31.toInt()),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(inner, paint)
            paint.shader = null

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.35f
            paint.color = if (connected) 0xFF85E9FF.toInt() else 0xFF72CFFF.toInt()
            canvas.drawPath(inner, paint)

            paint.style = Paint.Style.FILL
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            paint.textSize = 42f
            paint.color = 0xFFE9F5FF.toInt()
            paint.setShadowLayer(5f, 0f, 2f, 0xAA50C9FF.toInt())
            canvas.drawText("M", centerX, 73f, paint)
            paint.clearShadowLayer()

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = accent
            val orbitSweep = 95f + phase * 150f
            canvas.drawArc(9f, 8f, 111f, 110f, orbitSweep, 54f, false, paint)

            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawCircle(60f, 5f, 2f, paint)
            canvas.drawCircle(108f, 59f, 1.6f, paint)
            canvas.drawCircle(12f, 76f, 1.6f, paint)

            canvas.restore()
        }
    }
}
