package com.mahmood.vpn

import android.app.Activity
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.RadialGradient
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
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
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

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
    private var configText: String? = null
    private var backend: GoBackend? = null
    private var activeConfig: Config? = null
    private val pickConfig = 4102
    private val vpnConsent = 4103
    private var isStarting = false
    private var isUp = false

    private val tunnel = object : Tunnel {
        override fun getName(): String = "mahmood-vpn"
        override fun onStateChange(newState: Tunnel.State) {
            runOnUiThread {
                isUp = newState == Tunnel.State.UP
                if (isUp) {
                    tunnelState.text = "النفق يعمل • نتحقق من مصافحة الخادم"
                    tunnelState.setTextColor(cyan)
                    scheduleHandshakeCheck()
                } else {
                    tunnelState.text = "النفق غير متصل"
                    tunnelState.setTextColor(silver)
                    handler.removeCallbacks(handshakePoll)
                }
                refreshActions()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        buildScreen()
        backend = GoBackend(applicationContext)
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
            setPadding(0, dp(7), 0, 0); letterSpacing = .035f
        })
        page.addView(label("PRIVATE NETWORK • ANDROID", 10, 0xFF7891A9.toInt(), true).apply {
            setPadding(0, dp(5), 0, dp(18)); letterSpacing = .16f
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
        tunnelState = label("النفق غير متصل", 19, silver, true).apply { gravity = Gravity.CENTER }
        hero.addView(tunnelState)
        hero.addView(label("اتصال WireGuard عبر المحرك الرسمي", 12, 0xFF8FA7BD.toInt(), false).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(7), 0, 0)
        })
        page.addView(hero, matchWrap())

        page.addView(label("لوحة التحكم", 16, silver, true).apply { setPadding(0, dp(23), 0, dp(10)) })
        connectAction = actionButton("بدء الاتصال", "يتطلب ملف إعداد WireGuard", cyan)
        page.addView(connectAction, matchWrap())
        connectAction.setOnClickListener { requestConnect() }

        disconnectAction = actionButton("قطع الاتصال", "إيقاف نفق WireGuard الحالي", 0xFFFFA7A7.toInt())
        page.addView(disconnectAction, matchWrap().apply { topMargin = dp(10) })
        disconnectAction.setOnClickListener { disconnectTunnel() }

        val import = actionButton("استيراد إعداد WireGuard", "ملف .conf من جهازك", 0xFFB9C8D8.toInt())
        page.addView(import, matchWrap().apply { topMargin = dp(11) })
        import.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/*"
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
        page.addView(statusCard, matchWrap().apply { topMargin = dp(15) })

        val note = label(
            "يتم تحليل الإعداد محلياً. لا نرفع ملفك إلى خادم. حالة تشغيل النفق منفصلة عن إثبات المصافحة الموثّق؛ ولا تتضمن هذه النسخة Kill Switch أو ضمان منع التسرب.",
            11, 0xFF7891A9.toInt(), false
        ).apply { setPadding(dp(3), dp(20), dp(3), 0); gravity = Gravity.CENTER }
        page.addView(note, matchWrap())
        page.addView(label("MAHMOOD VPN  •  BUILD 0.2.0", 9, 0xFF536B82.toInt(), true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(25), 0, 0); letterSpacing = .12f
        }, matchWrap())
        refreshActions()
        setContentView(scroll)
    }

    private fun requestConnect() {
        if (isStarting || isUp) return
        if (configText == null) {
            Toast.makeText(this, "استورد ملف WireGuard أولاً", Toast.LENGTH_SHORT).show()
            return
        }
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            startActivityForResult(permissionIntent, vpnConsent)
        } else {
            startTunnel()
        }
    }

    private fun startTunnel() {
        val raw = configText ?: return
        isStarting = true
        tunnelState.text = "جارٍ تشغيل محرك WireGuard…"
        tunnelState.setTextColor(cyan)
        refreshActions()
        executor.execute {
            try {
                val parsed = ByteArrayInputStream(raw.toByteArray(StandardCharsets.UTF_8)).use { Config.parse(it) }
                require(parsed.peers.isNotEmpty()) { "لا يوجد Peer صالح في الملف" }
                val currentBackend = backend ?: GoBackend(applicationContext).also { backend = it }
                val state = currentBackend.setState(tunnel, Tunnel.State.UP, parsed)
                check(state == Tunnel.State.UP) { "لم يؤكد محرك WireGuard حالة UP" }
                activeConfig = parsed
                runOnUiThread {
                    isStarting = false
                    isUp = true
                    tunnelState.text = "النفق يعمل • ننتظر مصافحة النظير"
                    tunnelState.setTextColor(cyan)
                    configState.text = "تم تشغيل محرك WireGuard"
                    configState.setTextColor(cyan)
                    refreshActions()
                    scheduleHandshakeCheck()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    isStarting = false
                    isUp = false
                    tunnelState.text = "تعذر تشغيل النفق"
                    tunnelState.setTextColor(0xFFFF9A9A.toInt())
                    configState.text = error.message ?: "فشل تشغيل WireGuard"
                    configState.setTextColor(0xFFFF9A9A.toInt())
                    refreshActions()
                    Toast.makeText(this, "فشل الاتصال: ${error.message ?: "خطأ غير معروف"}", Toast.LENGTH_LONG).show()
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
                backend?.setState(tunnel, Tunnel.State.DOWN, null)
                activeConfig = null
                runOnUiThread {
                    isUp = false
                    tunnelState.text = "النفق غير متصل"
                    tunnelState.setTextColor(silver)
                    configState.text = if (configText == null) "لم يتم استيراد ملف إعداد" else "الإعداد محفوظ مؤقتاً في الذاكرة"
                    configState.setTextColor(0xFF8FA7BD.toInt())
                    refreshActions()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    tunnelState.text = "تعذر تأكيد قطع الاتصال"
                    tunnelState.setTextColor(0xFFFF9A9A.toInt())
                    Toast.makeText(this, error.message ?: "خطأ أثناء القطع", Toast.LENGTH_LONG).show()
                    refreshActions()
                }
            }
        }
    }

    private val handshakePoll = object : Runnable {
        override fun run() {
            if (!isUp) return
            executor.execute {
                try {
                    val cfg = activeConfig
                    val stats = if (cfg != null) backend?.getStatistics(tunnel) else null
                    val hasHandshake = cfg?.peers?.any { peer ->
                        (stats?.peer(peer.publicKey)?.latestHandshakeEpochMillis() ?: 0L) > 0L
                    } ?: false
                    runOnUiThread {
                        if (isUp) {
                            tunnelState.text = if (hasHandshake)
                                "النفق يعمل • رُصدت مصافحة WireGuard"
                            else
                                "النفق يعمل • بانتظار مصافحة النظير"
                            tunnelState.setTextColor(cyan)
                            handler.postDelayed(this, 3000)
                        }
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        if (isUp) {
                            tunnelState.text = "النفق يعمل • تعذّر قراءة حالة النظير"
                            handler.postDelayed(this, 5000)
                        }
                    }
                }
            }
        }
    }

    private fun scheduleHandshakeCheck() {
        handler.removeCallbacks(handshakePoll)
        handler.postDelayed(handshakePoll, 1200)
    }

    private fun refreshActions() {
        if (!::connectAction.isInitialized || !::disconnectAction.isInitialized) return
        connectAction.alpha = if (isUp || isStarting) .45f else 1f
        disconnectAction.alpha = if (isUp || isStarting) 1f else .45f
    }

    @Deprecated("Deprecated in Android API, retained for compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == vpnConsent) {
            if (resultCode == RESULT_OK) startTunnel()
            else Toast.makeText(this, "يجب السماح بطلب VPN لبدء النفق", Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode != pickConfig || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 256 * 1024) throw IllegalArgumentException("حجم الملف أكبر من 256KB")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } ?: throw IllegalArgumentException("تعذر قراءة الملف")
            val candidate = String(bytes, StandardCharsets.UTF_8)
            bytes.fill(0)
            val parsed = ByteArrayInputStream(candidate.toByteArray(StandardCharsets.UTF_8)).use { Config.parse(it) }
            require(parsed.peers.isNotEmpty()) { "يجب أن يحتوي الملف على Peer واحد على الأقل" }
            configText = candidate
            configState.text = "تم تحليل إعداد WireGuard محلياً ✓"
            configState.setTextColor(cyan)
            Toast.makeText(this, "تم استيراد الإعداد. اضغط بدء الاتصال.", Toast.LENGTH_LONG).show()
        } catch (error: Exception) {
            configText = null
            configState.text = "ملف غير صالح: ${error.message ?: "صيغة غير مدعومة"}"
            configState.setTextColor(0xFFFF9A9A.toInt())
            Toast.makeText(this, "لم يتم قبول ملف الإعداد", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(handshakePoll)
        if (isFinishing) {
            try { executor.execute { backend?.setState(tunnel, Tunnel.State.DOWN, null) } } catch (_: Exception) {}
            executor.shutdown()
        }
        super.onDestroy()
    }

    private fun actionButton(title: String, subtitle: String, accent: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF10243A.toInt(), 17, 0xFF254766.toInt(), 1)
            setPadding(dp(17), dp(15), dp(17), dp(15))
            addView(label(title, 15, accent, true))
            addView(label(subtitle, 11, 0xFF829AB0.toInt(), false).apply { setPadding(0, dp(5), 0, 0) })
            isClickable = true
            isFocusable = true
            val out = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
            if (out.resourceId != 0) foreground = getDrawable(out.resourceId)
            setOnTouchListener { v, event ->
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> v.animate().scaleX(.985f).scaleY(.985f).setDuration(90).start()
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(130).start()
                }
                false
            }
        }
    }

    private fun label(text: String, size: Int, color: Int, bold: Boolean) = TextView(this).apply {
        this.text = text
        textSize = size.toFloat()
        setTextColor(color)
        typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
    }

    private fun rounded(color: Int, radius: Int, stroke: Int, width: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat(); setStroke(dp(width), stroke)
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    )
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private class PulseOrb(context: android.content.Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var phase = 0f
        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2600; repeatCount = ValueAnimator.INFINITE; interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
        }
        init { animator.start() }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val base = minOf(width, height) * .34f
            for (i in 0..2) {
                val p = (phase + i / 3f) % 1f
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.2f
                paint.color = Color.argb(((1f - p) * 65).toInt(), 66, 190, 255)
                canvas.drawCircle(cx, cy, base + p * 25f, paint)
            }
            paint.style = Paint.Style.FILL
            paint.shader = RadialGradient(cx - base*.25f, cy - base*.3f, base*1.45f,
                intArrayOf(0xFF4CCBFF.toInt(), 0xFF17608D.toInt(), 0xFF0A2037.toInt()), null, Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, base, paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.2f
            paint.color = 0xFFB9D8EE.toInt()
            canvas.drawArc(cx-base*.48f, cy-base*.48f, cx+base*.48f, cy+base*.48f, -35f, 245f, false, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawCircle(cx, cy, 3.5f, paint)
        }
        override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }
    }
}
