package com.mahmood.vpn

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.RadialGradient
import android.graphics.Color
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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.graphics.Typeface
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
                        // The WireGuard state remains authoritative; notification failure is not a tunnel failure.
                    }
                }
            } else {
                activeConfig = null
                appContext?.let { context -> context.stopService(Intent(context, VpnNotificationService::class.java)) }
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
    private val bg = Color.rgb(7, 17, 31)
    private val panel = Color.rgb(13, 29, 49)
    private val cyan = Color.rgb(62, 196, 255)
    private val silver = Color.rgb(208, 220, 232)
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var configState: TextView
    private lateinit var tunnelState: TextView
    private lateinit var connectAction: LinearLayout
    private lateinit var disconnectAction: LinearLayout
    private var pendingConfig: Config? = null
    private var isStarting = false
    private var isUp = false

    private val pickConfig = 4102
    private val vpnConsent = 4103
    private val tunnelStateListener: (Tunnel.State) -> Unit = { state ->
        runOnUiThread { applyTunnelState(state) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VpnRuntime.attach(applicationContext)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        VpnRuntime.stateListener = tunnelStateListener
        applyTunnelState(if (VpnRuntime.isUp) Tunnel.State.UP else Tunnel.State.DOWN)
        if (VpnRuntime.isUp) scheduleHandshakeCheck()
    }

    override fun onPause() {
        if (VpnRuntime.stateListener === tunnelStateListener) {
            VpnRuntime.stateListener = null
        }
        handler.removeCallbacks(handshakePoll)
        super.onPause()
    }

    private fun applyTunnelState(state: Tunnel.State) {
        isUp = state == Tunnel.State.UP
        if (isUp) {
            tunnelState.text = "النفق يعمل • حالة التوثيق غير متاحة"
            tunnelState.setTextColor(cyan)
            scheduleHandshakeCheck()
        } else {
            isStarting = false
            tunnelState.text = "النفق غير متصل"
            tunnelState.setTextColor(silver)
            handler.removeCallbacks(handshakePoll)
        }
        refreshActions()
    }

    private fun buildScreen() {
        val scroll = ScrollView(this).apply { setBackgroundColor(bg); isFillViewport = true }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(24), dp(22), dp(28))
        }
        scroll.addView(page)

        page.addView(label("AL-AARAG SYSTEMS", 11, cyan, true).apply { letterSpacing = .24f })
        page.addView(label("MAHMOOD VPN", 29, silver, true).apply {
            setPadding(0, dp(7), 0, 0)
            letterSpacing = .035f
        })
        page.addView(label("PRIVATE NETWORK • ANDROID", 10, 0xFF7891A9.toInt(), true).apply {
            setPadding(0, dp(5), 0, dp(18))
            letterSpacing = .16f
        })

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(panel, 25, 0xFF1B4262.toInt(), 1)
            setPadding(dp(18), dp(18), dp(18), dp(20))
        }
        hero.addView(PulseOrb(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(190), dp(174))
        })
        tunnelState = label("النفق غير متصل", 19, silver, true).apply {
            gravity = Gravity.CENTER
        }
        hero.addView(tunnelState)
        hero.addView(label("اتصال WireGuard عبر المحرك الرسمي", 12, 0xFF8FA7BD.toInt(), false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, 0)
        })
        page.addView(hero, matchWrap())

        page.addView(label("لوحة التحكم", 16, silver, true).apply {
            setPadding(0, dp(23), 0, dp(10))
        })

        connectAction = actionButton("بدء الاتصال", "يتطلب ملف إعداد WireGuard", cyan)
        page.addView(connectAction, matchWrap())
        connectAction.setOnClickListener { requestConnect() }

        disconnectAction = actionButton("قطع الاتصال", "إيقاف نفق WireGuard الحالي", 0xFFFFA7A7.toInt())
        page.addView(disconnectAction, matchWrap().apply { topMargin = dp(10) })
        disconnectAction.setOnClickListener { disconnectTunnel() }

        val import = actionButton("استيراد إعداد WireGuard", "ملف إعداد من جهازك", 0xFFB9C8D8.toInt())
        page.addView(import, matchWrap().apply { topMargin = dp(11) })
        import.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, pickConfig)
        }

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF0B1B2D.toInt(), 18, 0xFF203B56.toInt(), 1)
            setPadding(dp(16), dp(15), dp(16), dp(15))
        }
        statusCard.addView(label("حالة الإعداد", 14, silver, true))
        configState = label("لم يتم استيراد ملف إعداد", 12, 0xFF8FA7BD.toInt(), false).apply {
            setPadding(0, dp(9), 0, 0)
        }
        statusCard.addView(configState)
        statusCard.addView(label("حدود التحقق", 13, silver, true).apply {
            setPadding(0, dp(14), 0, 0)
        })
        statusCard.addView(label(
            "رصد مصافحة WireGuard لا يساوي مصادقة هوية الخادم عبر cipher-core.",
            11, 0xFF8FA7BD.toInt(), false
        ).apply { setPadding(0, dp(7), 0, 0) })
        page.addView(statusCard, matchWrap().apply { topMargin = dp(15) })

        val note = label(
            "يتم تحليل الإعداد محلياً ولا يُرفع إلى خادم. هذه النسخة لا تدّعي Kill Switch أو حماية مثبتة من تسرب DNS أو IPv4 أو IPv6.",
            11, 0xFF7891A9.toInt(), false
        ).apply {
            setPadding(dp(3), dp(20), dp(3), 0)
            gravity = Gravity.CENTER
        }
        page.addView(note, matchWrap())
        page.addView(label("MAHMOOD VPN  •  BUILD 0.3.0", 9, 0xFF536B82.toInt(), true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(25), 0, 0)
            letterSpacing = .12f
        }, matchWrap())

        refreshActions()
        setContentView(scroll)
    }

    private fun requestConnect() {
        if (isStarting || isUp) return
        if (pendingConfig == null) {
            Toast.makeText(this, "استورد ملف WireGuard أولاً", Toast.LENGTH_SHORT).show()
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
            // A denied notification permission does not silently block the VPN itself.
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
                    tunnelState.text = "النفق يعمل • ننتظر بيانات النظير"
                    tunnelState.setTextColor(cyan)
                    configState.text = "تم تشغيل محرك WireGuard"
                    configState.setTextColor(cyan)
                    refreshActions()
                    scheduleHandshakeCheck()
                }
            } catch (_: Exception) {
                VpnRuntime.activeConfig = null
                VpnRuntime.isUp = false
                runOnUiThread {
                    isStarting = false
                    isUp = false
                    tunnelState.text = "تعذر تشغيل النفق"
                    tunnelState.setTextColor(0xFFFF9A9A.toInt())
                    configState.text = "فشل تشغيل WireGuard. تحقق من ملف الإعداد وصلاحية VPN."
                    configState.setTextColor(0xFFFF9A9A.toInt())
                    refreshActions()
                    Toast.makeText(this, "فشل تشغيل نفق WireGuard", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun disconnectTunnel() {
        if (!isUp && !isStarting) return

        isStarting = false
        tunnelState.text = "جارٍ قطع الاتصال…"
        refreshActions()

        executor.execute {
            try {
                val state = VpnRuntime.backend(applicationContext)
                    .setState(VpnRuntime.tunnel, Tunnel.State.DOWN, null)
                check(state == Tunnel.State.DOWN) { "WireGuard did not enter DOWN state" }
                VpnRuntime.activeConfig = null
                runOnUiThread {
                    isUp = false
                    tunnelState.text = "النفق غير متصل"
                    tunnelState.setTextColor(silver)
                    pendingConfig = null
                    configState.text = "تم قطع الاتصال؛ استورد ملف الإعداد عند الحاجة"
                    configState.setTextColor(0xFF8FA7BD.toInt())
                    refreshActions()
                }
            } catch (_: Exception) {
                runOnUiThread {
                    tunnelState.text = "تعذر تأكيد قطع الاتصال"
                    tunnelState.setTextColor(0xFFFF9A9A.toInt())
                    Toast.makeText(this, "تعذر قطع نفق WireGuard. افتح التطبيق وتحقق من الحالة.", Toast.LENGTH_LONG).show()
                    refreshActions()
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
                        if (VpnRuntime.isUp) {
                            tunnelState.text = if (recentHandshake) {
                                "النفق يعمل • رُصدت مصافحة حديثة"
                            } else {
                                "النفق يعمل • لا توجد مصافحة حديثة"
                            }
                            tunnelState.setTextColor(cyan)
                            handler.postDelayed(handshakePoll, 3000)
                        }
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        if (VpnRuntime.isUp) {
                            tunnelState.text = "النفق يعمل • تعذّر قراءة حالة النظير"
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
            configState.text = "تم تحليل إعداد WireGuard محلياً ✓"
            configState.setTextColor(cyan)
            Toast.makeText(this, "تم استيراد الإعداد. اضغط بدء الاتصال.", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            pendingConfig = null
            configState.text = "ملف غير صالح أو يتجاوز الحد المسموح"
            configState.setTextColor(0xFFFF9A9A.toInt())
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

    private fun refreshActions() {
        if (!::connectAction.isInitialized || !::disconnectAction.isInitialized) return
        connectAction.alpha = if (isUp || isStarting) .45f else 1f
        disconnectAction.alpha = if (isUp || isStarting) 1f else .45f
        connectAction.isEnabled = !isUp && !isStarting
        disconnectAction.isEnabled = isUp || isStarting
    }

    private fun actionButton(title: String, subtitle: String, accent: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF10243A.toInt(), 17, 0xFF254766.toInt(), 1)
            setPadding(dp(17), dp(15), dp(17), dp(15))
            addView(label(title, 15, accent, true))
            addView(label(subtitle, 11, 0xFF829AB0.toInt(), false).apply {
                setPadding(0, dp(5), 0, 0)
            })
            isClickable = true
            isFocusable = true
            val out = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
            if (out.resourceId != 0) foreground = getDrawable(out.resourceId)
            setOnTouchListener { view, event ->
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN ->
                        view.animate().scaleX(.985f).scaleY(.985f).setDuration(90).start()
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL ->
                        view.animate().scaleX(1f).scaleY(1f).setDuration(130).start()
                }
                false
            }
        }
    }

    private fun label(text: String, size: Int, color: Int, bold: Boolean) = TextView(this).apply {
        this.text = text
        textSize = size.toFloat()
        setTextColor(color)
        typeface = if (bold) {
            Typeface.create("sans-serif", Typeface.BOLD)
        } else {
            Typeface.create("sans-serif", Typeface.NORMAL)
        }
    }

    private fun rounded(color: Int, radius: Int, stroke: Int, width: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(width), stroke)
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private class PulseOrb(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var phase = 0f
        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2600
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }

        init {
            animator.start()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val centerX = width / 2f
            val centerY = height / 2f
            val base = minOf(width, height) * .34f

            for (index in 0..2) {
                val progress = (phase + index / 3f) % 1f
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.2f
                paint.color = Color.argb(((1f - progress) * 65).toInt(), 66, 190, 255)
                canvas.drawCircle(centerX, centerY, base + progress * 25f, paint)
            }

            paint.style = Paint.Style.FILL
            paint.shader = RadialGradient(
                centerX - base * .25f,
                centerY - base * .3f,
                base * 1.45f,
                intArrayOf(0xFF4CCBFF.toInt(), 0xFF17608D.toInt(), 0xFF0A2037.toInt()),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(centerX, centerY, base, paint)
            paint.shader = null

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.2f
            paint.color = 0xFFB9D8EE.toInt()
            canvas.drawArc(
                centerX - base * .48f, centerY - base * .48f,
                centerX + base * .48f, centerY + base * .48f,
                -35f, 245f, false, paint
            )
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawCircle(centerX, centerY, 3.5f, paint)
        }

        override fun onDetachedFromWindow() {
            animator.cancel()
            super.onDetachedFromWindow()
        }
    }
}
