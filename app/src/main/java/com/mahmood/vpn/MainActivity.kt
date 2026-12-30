package com.mahmood.vpn

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import android.provider.OpenableColumns
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.animation.ValueAnimator
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.integration.android.IntentIntegrator
import com.journeyapps.barcodescanner.CaptureActivity
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.util.EnumMap
import java.util.Locale
import java.util.concurrent.Executors

private const val MAX_CONFIG_BYTES = 256 * 1024
private const val MAX_QR_IMAGE_BYTES = 12 * 1024 * 1024
private const val MAX_QR_IMAGE_PIXELS = 4_194_304L
private const val MAX_QR_IMAGE_DIMENSION = 2048
private const val NOTIFICATION_PERMISSION_REQUEST = 4104
private const val CAMERA_PERMISSION_REQUEST = 4105
private const val WELCOME_PREFERENCES = "mahmood_vpn_preferences"
private const val WELCOME_SEEN_KEY = "welcome_screen_seen"

private class ConfigTooLargeException : IOException()
private class InvalidQrPayloadException : IOException()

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
    private val speedTestExecutor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var tunnelState: TextView
    private lateinit var configState: TextView
    private lateinit var handshakeState: TextView
    private lateinit var primaryAction: LinearLayout
    private lateinit var primaryActionTitle: TextView
    private lateinit var shieldView: ShieldSignalView
    private lateinit var speedDial: SpeedDialView
    private lateinit var liveDownloadState: TextView
    private lateinit var liveUploadState: TextView
    private lateinit var measuredPingState: TextView
    private lateinit var measuredDownloadState: TextView
    private lateinit var measuredUploadState: TextView
    private lateinit var speedTestButton: TextView
    private lateinit var speedTestStatus: TextView
    private lateinit var routeDiagnosticsState: TextView
    private lateinit var dnsDiagnosticsState: TextView
    private lateinit var mtuDiagnosticsState: TextView

    private var isSpeedTestRunning = false
    private var lastRxBytes: Long? = null
    private var lastTxBytes: Long? = null
    private var lastStatsAtMs: Long? = null

    private var pendingConfig: Config? = null
    private var activeProfileId: String? = null
    private var pendingImportName: String? = null
    private var pendingCountryQrLocation: ProtonLocation? = null
    private var isStarting = false
    private var isDisconnecting = false
    private var isUp = false

    private val pickConfig = 4102
    private val vpnConsent = 4103

    private val tunnelStateListener: (Tunnel.State) -> Unit = { state ->
        runOnUiThread {
            if (::tunnelState.isInitialized) applyTunnelState(state)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VpnRuntime.attach(applicationContext)
        window.statusBarColor = backgroundColor
        window.navigationBarColor = backgroundColor
        window.decorView.systemUiVisibility = 0
        val welcomeSeen = getSharedPreferences(WELCOME_PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(WELCOME_SEEN_KEY, false)
        if (welcomeSeen) buildScreen() else buildWelcomeScreen()
    }

    override fun onResume() {
        super.onResume()
        VpnRuntime.stateListener = tunnelStateListener
        if (::tunnelState.isInitialized) {
            applyTunnelState(if (VpnRuntime.isUp) Tunnel.State.UP else Tunnel.State.DOWN)
        }
        if (::shieldView.isInitialized) shieldView.resumeAnimation()
        if (VpnRuntime.isUp && ::handshakeState.isInitialized) scheduleHandshakeCheck()
    }

    private fun buildWelcomeScreen() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setBackgroundColor(backgroundColor)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            @Suppress("DEPRECATION")
            val systemBarInsets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                bars.top to bars.bottom
            } else {
                insets.systemWindowInsetTop to insets.systemWindowInsetBottom
            }
            view.setPadding(0, systemBarInsets.first, 0, systemBarInsets.second)
            insets
        }

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(28), dp(28), dp(28), dp(32))
            minimumHeight = resources.displayMetrics.heightPixels
        }

        page.addView(makeText("AL-AARAG SYSTEMS", 10, cyan, true).apply {
            gravity = Gravity.CENTER
            letterSpacing = .22f
        }, matchWrap())

        shieldView = ShieldSignalView(this).apply {
            contentDescription = "درع MAHMOOD VPN المتحرك"
        }
        page.addView(shieldView, LinearLayout.LayoutParams(dp(218), dp(205)).apply {
            topMargin = dp(15)
            bottomMargin = dp(8)
        })

        page.addView(makeText("أهلاً بك في تطبيقك، سيدي الرئيس", 24, silver, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(12))
        }, matchWrap())

        page.addView(makeText(
            "تحياتنا نحن من تطويرك، وبدونك نحن لا شيء.",
            14, 0xFFB6C9DB.toInt(), false
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        }, matchWrap())

        page.addView(makeText("هل تريد البدء الآن؟", 16, cyan, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(19))
        }, matchWrap())

        val start = TextView(this).apply {
            text = "بدء"
            textSize = 16f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minimumHeight = dp(60)
            isClickable = true
            isFocusable = true
            background = GradientDrawable(
                GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(0xFF55C9FF.toInt(), 0xFF168BD0.toInt(), 0xFF1266A7.toInt())
            ).apply {
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xFF8ADFFF.toInt())
            }
            elevation = dp(6).toFloat()
            setOnClickListener {
                getSharedPreferences(WELCOME_PREFERENCES, Context.MODE_PRIVATE)
                    .edit().putBoolean(WELCOME_SEEN_KEY, true).apply()
                buildScreen()
            }
        }
        page.addView(start, matchWrap())

        page.addView(makeText(
            "قراءة QR وتحليل ملفات الإعداد تتم محلياً على جهازك.",
            10, muted, false
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(19), 0, 0)
        }, matchWrap())

        scroll.addView(page)
        setContentView(scroll)
        page.alpha = 0f
        page.translationY = dp(12).toFloat()
        page.animate().alpha(1f).translationY(0f).setDuration(520L).start()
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
            @Suppress("DEPRECATION")
            val systemBarInsets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                bars.top to bars.bottom
            } else {
                insets.systemWindowInsetTop to insets.systemWindowInsetBottom
            }
            view.setPadding(0, systemBarInsets.first, 0, systemBarInsets.second)
            insets
        }

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(16), dp(18), dp(28))
        }
        scroll.addView(page)

        page.addView(buildHeader(), matchWrap())
        page.addView(makeText("اتصالك. تحت سيطرتك.", 25, silver, true).apply {
            setPadding(0, dp(22), 0, dp(4))
        }, matchWrap())
        page.addView(makeText("تحكم واضح، وقياسات فعلية، وإعداد محفوظ بأمان.", 12, muted, false), matchWrap())

        page.addView(buildConnectionCard(), matchWrap().apply { topMargin = dp(18) })

        primaryAction = buildPrimaryAction()
        primaryActionTitle = primaryAction.getChildAt(0) as TextView
        primaryAction.setOnClickListener {
            if (isUp) disconnectTunnel() else requestConnect()
        }
        page.addView(primaryAction, matchWrap().apply { topMargin = dp(12) })

        page.addView(buildSpeedDashboard(), matchWrap().apply { topMargin = dp(18) })
        page.addView(makeSectionTitle("ملف الاتصال", "PROFILE"), matchWrap().apply { topMargin = dp(23) })
        page.addView(buildConfigCard(), matchWrap().apply { topMargin = dp(10) })
        page.addView(buildSavedProfilesAction(), matchWrap().apply { topMargin = dp(8) })
        page.addView(makeSectionTitle("مواقع Proton المجانية", "10 FREE LOCATIONS"), matchWrap().apply { topMargin = dp(18) })
        page.addView(buildProtonFreeLocationsCard(), matchWrap().apply { topMargin = dp(10) })
        page.addView(buildQrActions(), matchWrap().apply { topMargin = dp(9) })
        page.addView(makeSectionTitle("تشخيص الشبكة", "NETWORK HEALTH"), matchWrap().apply { topMargin = dp(22) })
        page.addView(buildNetworkDiagnostics(), matchWrap().apply { topMargin = dp(10) })
        page.addView(buildTrustNotice(), matchWrap().apply { topMargin = dp(17) })

        page.addView(makeText("AL-AARAG SYSTEMS   •   MAHMOOD VPN   •   0.7.2", 9, 0xFF536B82.toInt(), true).apply {
            gravity = Gravity.CENTER
            letterSpacing = .08f
            setPadding(0, dp(24), 0, 0)
        }, matchWrap())

        setContentView(scroll)
        restoreSavedConfiguration()
        refreshNetworkDiagnostics()
        applyTunnelState(if (VpnRuntime.isUp) Tunnel.State.UP else Tunnel.State.DOWN)
    }

    private fun makeSectionTitle(title: String, eyebrow: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(makeText(title, 16, silver, true),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(makeText(eyebrow, 8, 0xFF62BDEB.toInt(), true).apply {
                letterSpacing = .12f
            })
        }
    }

    private fun buildSpeedDashboard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF112B45.toInt(), 0xFF0A1B2E.toInt(), 0xFF081626.toInt())
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0xFF2C5677.toInt())
            }
            elevation = dp(4).toFloat()
            setPadding(dp(15), dp(15), dp(15), dp(15))
        }

        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val headingCopy = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(makeText("مقياس سرعة الاتصال", 15, silver, true))
            addView(makeText("معدل النقل الفعلي عبر واجهة النفق", 10, muted, false).apply {
                setPadding(0, dp(4), 0, 0)
            })
        }
        heading.addView(headingCopy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        heading.addView(makeText("LIVE", 9, cyan, true).apply {
            letterSpacing = .12f
            background = rounded(0xFF102E47.toInt(), 24, 0xFF2F7198.toInt())
            setPadding(dp(10), dp(6), dp(10), dp(6))
        })
        card.addView(heading, matchWrap())

        val mainRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(0, dp(13), 0, dp(10))
        }
        speedDial = SpeedDialView(this)
        mainRow.addView(speedDial, LinearLayout.LayoutParams(dp(154), dp(154)))

        val liveValues = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        liveDownloadState = makeText("0.0 Mbps", 16, silver, true)
        liveUploadState = makeText("0.0 Mbps", 16, silver, true)
        liveValues.addView(buildSpeedValueRow("↓", "تنزيل مباشر", liveDownloadState, cyan), matchWrap())
        liveValues.addView(buildSpeedValueRow("↑", "رفع مباشر", liveUploadState, 0xFF8DA8FF.toInt()).apply {
            setPadding(0, dp(14), 0, 0)
        }, matchWrap())
        liveValues.addView(makeText("يتحدّث تلقائياً كل ثانية أثناء الاتصال", 9, muted, false).apply {
            setPadding(0, dp(12), 0, 0)
        }, matchWrap())
        mainRow.addView(liveValues, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(mainRow, matchWrap())

        card.addView(makeText("آخر اختبار سرعة", 11, 0xFFB7C9DB.toInt(), true).apply {
            setPadding(0, dp(5), 0, dp(8))
        }, matchWrap())
        val resultRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val pingMetric = buildResultMetric("PING", "— ms")
        measuredPingState = pingMetric.getChildAt(1) as TextView
        val downMetric = buildResultMetric("DOWNLOAD", "— Mbps")
        measuredDownloadState = downMetric.getChildAt(1) as TextView
        val upMetric = buildResultMetric("UPLOAD", "— Mbps")
        measuredUploadState = upMetric.getChildAt(1) as TextView
        resultRow.addView(pingMetric, LinearLayout.LayoutParams(0, dp(70), 1f))
        resultRow.addView(View(this), LinearLayout.LayoutParams(dp(7), 1))
        resultRow.addView(downMetric, LinearLayout.LayoutParams(0, dp(70), 1f))
        resultRow.addView(View(this), LinearLayout.LayoutParams(dp(7), 1))
        resultRow.addView(upMetric, LinearLayout.LayoutParams(0, dp(70), 1f))
        card.addView(resultRow, matchWrap())

        speedTestStatus = makeText(
            "الاختبار يقيس المسار الحالي؛ قد يمر خارج النفق عند استخدام توجيه جزئي.",
            9, muted, false
        ).apply { setPadding(0, dp(10), 0, dp(8)) }
        card.addView(speedTestStatus, matchWrap())

        speedTestButton = TextView(this).apply {
            text = "اختبار سرعة الإنترنت"
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minimumHeight = dp(49)
            isClickable = true
            isFocusable = true
            background = GradientDrawable(
                GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(0xFF55C9FF.toInt(), 0xFF168BD0.toInt(), 0xFF1266A7.toInt())
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), 0xFF8ADFFF.toInt())
            }
            setOnClickListener { runSpeedTest() }
        }
        card.addView(speedTestButton, matchWrap())
        return card
    }

    private fun buildSpeedValueRow(
        symbol: String,
        label: String,
        value: TextView,
        accent: Int
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(makeText(symbol, 21, accent, true), LinearLayout.LayoutParams(dp(25), dp(30)))
            val labels = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(value)
                addView(makeText(label, 9, muted, false).apply { setPadding(0, dp(3), 0, 0) })
            }
            addView(labels, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun buildResultMetric(eyebrow: String, initial: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(0xFF0A1A2C.toInt(), 13, 0xFF23435F.toInt())
            setPadding(dp(5), dp(9), dp(5), dp(8))
            addView(makeText(eyebrow, 7, 0xFF71C6EF.toInt(), true).apply {
                letterSpacing = .08f
            })
            addView(makeText(initial, 11, silver, true).apply { setPadding(0, dp(7), 0, 0) })
        }
    }

    private fun buildNetworkDiagnostics(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF0C2034.toInt(), 18, 0xFF25445F.toInt())
            setPadding(dp(14), dp(13), dp(14), dp(13))
        }
        routeDiagnosticsState = makeText("مسار النفق: بانتظار الإعداد", 11, silver, true)
        dnsDiagnosticsState = makeText("DNS: —", 10, muted, false).apply { setPadding(0, dp(9), 0, 0) }
        mtuDiagnosticsState = makeText("MTU: —", 10, muted, false).apply { setPadding(0, dp(7), 0, 0) }
        handshakeState = makeText("حالة النظير: بانتظار البيانات", 10, muted, false).apply {
            setPadding(0, dp(9), 0, 0)
        }
        card.addView(routeDiagnosticsState, matchWrap())
        card.addView(dnsDiagnosticsState, matchWrap())
        card.addView(mtuDiagnosticsState, matchWrap())
        card.addView(handshakeState, matchWrap())
        return card
    }

    private fun refreshNetworkDiagnostics() {
        if (!::routeDiagnosticsState.isInitialized) return
        val config = pendingConfig ?: VpnRuntime.activeConfig
        if (config == null) {
            routeDiagnosticsState.text = "مسار النفق: لا يوجد إعداد محفوظ"
            dnsDiagnosticsState.text = "DNS: غير متاح"
            mtuDiagnosticsState.text = "MTU: غير متاح"
            return
        }

        val allowed = config.getPeers().flatMap { peer ->
            peer.getAllowedIps().map { it.toString() }
        }.toSet()
        val fullV4 = "0.0.0.0/0" in allowed
        val fullV6 = "::/0" in allowed
        val routeLabel = when {
            fullV4 && fullV6 -> "توجيه كامل: IPv4 + IPv6"
            fullV4 -> "توجيه IPv4 كامل فقط؛ راجع تغطية IPv6"
            fullV6 -> "توجيه IPv6 كامل فقط؛ راجع تغطية IPv4"
            else -> "توجيه جزئي؛ بعض الحركة قد لا تمر عبر النفق"
        }
        routeDiagnosticsState.text = "التوجيه: " + routeLabel

        val dns = config.getInterface().getDnsServers()
        dnsDiagnosticsState.text = if (dns.isEmpty()) {
            "DNS: لا توجد خوادم محددة في الإعداد"
        } else {
            "DNS: " + dns.joinToString { it.hostAddress ?: "?" }
        }

        val mtu = config.getInterface().getMtu()
        mtuDiagnosticsState.text = if (mtu.isPresent) {
            "MTU: " + mtu.get()
        } else {
            "MTU: تلقائي من المحرك/النظام"
        }
    }

    private fun runSpeedTest() {
        if (isSpeedTestRunning || !::speedTestButton.isInitialized) return
        isSpeedTestRunning = true
        speedTestButton.isEnabled = false
        speedTestButton.alpha = .65f
        speedTestButton.text = "جارٍ قياس الاتصال…"
        speedTestStatus.text = if (isUp) {
            "القياس أثناء اتصال VPN ويخضع لقواعد AllowedIPs."
        } else {
            "قياس سرعة الشبكة الأساسية دون VPN."
        }

        speedTestExecutor.execute {
            try {
                val result = SpeedTestClient.run()
                runOnUiThread {
                    measuredPingState.text = String.format(Locale.US, "%.0f ms", result.latencyMs)
                    measuredDownloadState.text = String.format(Locale.US, "%.1f Mbps", result.downloadMbps)
                    measuredUploadState.text = String.format(Locale.US, "%.1f Mbps", result.uploadMbps)
                    speedTestStatus.text = if (isUp) "اكتمل الاختبار أثناء اتصال VPN" else "اكتمل الاختبار دون VPN"
                    isSpeedTestRunning = false
                    speedTestButton.isEnabled = true
                    speedTestButton.alpha = 1f
                    speedTestButton.text = "إعادة اختبار السرعة"
                }
            } catch (error: Exception) {
                runOnUiThread {
                    speedTestStatus.text = when (error) {
                        is java.net.SocketTimeoutException -> "انتهت مهلة القياس؛ الاتصال بطيء جداً أو الخادم غير متاح."
                        is java.net.UnknownHostException -> "تعذّر حل اسم الخادم؛ افحص DNS واتصال الإنترنت."
                        else -> "فشل الاختبار: " + (error.message?.take(90) ?: "تعذّر الوصول إلى خادم القياس")
                    }
                    isSpeedTestRunning = false
                    speedTestButton.isEnabled = true
                    speedTestButton.alpha = 1f
                    speedTestButton.text = "إعادة محاولة الاختبار"
                }
            }
        }
    }

    private fun buildQrActions(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        row.addView(
            buildImportTile("مسح QR بالكاميرا", "قراءة مباشرة", "▦") { startQrScan() },
            LinearLayout.LayoutParams(0, dp(78), 1f)
        )
        row.addView(View(this), LinearLayout.LayoutParams(dp(9), 1))
        row.addView(
            buildImportTile("اختيار صورة QR", "من المعرض", "▧") { chooseQrImage() },
            LinearLayout.LayoutParams(0, dp(78), 1f)
        )
        return row
    }

    private fun buildImportTile(
        title: String,
        subtitle: String,
        symbol: String,
        action: () -> Unit
    ): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = rounded(0xFF0D2035.toInt(), 17, 0xFF28506E.toInt())
            setPadding(dp(11), dp(10), dp(11), dp(10))
            isClickable = true
            isFocusable = true
            val typedValue = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, typedValue, true)
            if (typedValue.resourceId != 0) foreground = getDrawable(typedValue.resourceId)
            setOnClickListener { action() }

            addView(makeText(symbol, 22, cyan, true), LinearLayout.LayoutParams(dp(30), dp(34)))
            val labels = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(7), 0, 0, 0)
                addView(makeText(title, 11, silver, true))
                addView(makeText(subtitle, 9, muted, false).apply {
                    setPadding(0, dp(3), 0, 0)
                })
            }
            addView(labels, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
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

    private fun buildSavedProfilesAction(): View {
        return TextView(this).apply {
            text = "إدارة ملفات الاتصال المحفوظة"
            textSize = 11f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(cyan)
            gravity = Gravity.CENTER
            minimumHeight = dp(46)
            background = rounded(0xFF10263C.toInt(), 13, 0xFF25445F.toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener { showSavedProfiles() }
        }
    }

    private fun showSavedProfiles() {
        if (!allowProfileImport()) return
        val profiles = try { ProfileVault.list(this) } catch (_: Exception) {
            Toast.makeText(this, "تعذرت قراءة مخزن الملفات؛ لم تُحذف أي بيانات", Toast.LENGTH_LONG).show()
            return
        }
        if (profiles.isEmpty()) {
            Toast.makeText(this, "لا توجد ملفات محفوظة. استورد ملف WireGuard أولاً.", Toast.LENGTH_LONG).show()
            return
        }
        val labels = profiles.map { (if (it.id == activeProfileId) "✓ " else "") + it.name }.toTypedArray()
        AlertDialog.Builder(this).setTitle("اختر ملف الاتصال")
            .setItems(labels) { _, which -> activateSavedProfile(profiles[which]) }
            .setNeutralButton("حذف ملف") { _, _ -> confirmDeleteProfile(profiles) }
            .setNegativeButton("إغلاق", null).show()
    }

    private fun activateSavedProfile(profile: ProfileVault.Profile) {
        if (!allowProfileImport()) return
        try {
            val parsed = Config.parse(ByteArrayInputStream(profile.configText.toByteArray(Charsets.UTF_8)))
            require(parsed.getPeers().isNotEmpty())
            ProfileVault.setActive(this, profile.id)
            activeProfileId = profile.id
            pendingConfig = parsed
            configState.text = profile.name + " • محفوظ ومشفّر"
            configState.setTextColor(cyan)
            handshakeState.text = "جاهز بعد الاتصال"
            handshakeState.setTextColor(muted)
            refreshActions()
            refreshNetworkDiagnostics()
        } catch (_: Exception) {
            Toast.makeText(this, "تعذّر فتح الملف المحدد؛ بقيت الملفات الأخرى محفوظة", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmDeleteProfile(profiles: List<ProfileVault.Profile>) {
        if (!allowProfileImport()) return
        AlertDialog.Builder(this).setTitle("اختر الملف المراد حذفه")
            .setItems(profiles.map { it.name }.toTypedArray()) { _, which ->
                val selected = profiles[which]
                AlertDialog.Builder(this).setTitle("حذف ملف الاتصال؟")
                    .setMessage("سيُحذف الملف المشفّر من هذا الجهاز فقط. لا يمكن التراجع.")
                    .setNegativeButton("إلغاء", null)
                    .setPositiveButton("حذف") { _, _ ->
                        try {
                            ProfileVault.delete(this, selected.id)
                            val remaining = ProfileVault.list(this)
                            val activeId = ProfileVault.activeId(this)
                            val active = remaining.firstOrNull { it.id == activeId } ?: remaining.firstOrNull()
                            if (active == null) {
                                activeProfileId = null
                                pendingConfig = null
                                configState.text = "لا يوجد ملف اتصال محفوظ"
                                configState.setTextColor(muted)
                            } else activateSavedProfile(active)
                            refreshActions()
                            Toast.makeText(this, "تم حذف ملف الاتصال", Toast.LENGTH_SHORT).show()
                        } catch (_: Exception) {
                            Toast.makeText(this, "تعذّر حذف الملف؛ لم نغيّر الإعداد النشط", Toast.LENGTH_LONG).show()
                        }
                    }.show()
            }.setNegativeButton("إلغاء", null).show()
    }

    private data class ProtonLocation(
        val flag: String,
        val arabicName: String,
        val englishName: String,
        val countryCode: String,
        val aliases: List<String>
    )

    private val protonFreeLocations = listOf(
        ProtonLocation("🇳🇱", "هولندا", "Netherlands", "NL", listOf("netherlands", "holland", "هولندا")),
        ProtonLocation("🇯🇵", "اليابان", "Japan", "JP", listOf("japan", "اليابان")),
        ProtonLocation("🇷🇴", "رومانيا", "Romania", "RO", listOf("romania", "رومانيا")),
        ProtonLocation("🇵🇱", "بولندا", "Poland", "PL", listOf("poland", "بولندا")),
        ProtonLocation("🇳🇴", "النرويج", "Norway", "NO", listOf("norway", "النرويج")),
        ProtonLocation("🇨🇭", "سويسرا", "Switzerland", "CH", listOf("switzerland", "سويسرا")),
        ProtonLocation("🇸🇬", "سنغافورة", "Singapore", "SG", listOf("singapore", "سنغافورة")),
        ProtonLocation("🇲🇽", "المكسيك", "Mexico", "MX", listOf("mexico", "المكسيك")),
        ProtonLocation("🇨🇦", "كندا", "Canada", "CA", listOf("canada", "كندا")),
        ProtonLocation("🇺🇸", "الولايات المتحدة", "United States", "US", listOf("unitedstates", "usa", "us", "الولاياتالمتحدة"))
    )

    private fun normalizeLocationName(value: String): String =
        value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun profilesForLocation(
        location: ProtonLocation,
        profiles: List<ProfileVault.Profile>
    ): List<ProfileVault.Profile> {
        val aliases = location.aliases.map(::normalizeLocationName)
        return profiles.filter { profile ->
            val name = normalizeLocationName(profile.name)
            val protonServerSuffix = Regex(
                "(?:^|[^A-Z])" + Regex.escape(location.countryCode) + "(?:-[A-Z0-9]+)*$",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(profile.name)
            protonServerSuffix || aliases.any { alias ->
                name == alias || name.startsWith(alias + "server") ||
                    name.startsWith(alias + "node") ||
                    (name.startsWith(alias) && name.removePrefix(alias).all { it.isDigit() })
            }
        }
    }

    private fun chooseProtonLocation(location: ProtonLocation) {
        if (!allowProfileImport()) return
        val profiles = try {
            ProfileVault.list(this)
        } catch (_: Exception) {
            Toast.makeText(this, "تعذّرت قراءة مخزن الملفات؛ لم تُحذف أي بيانات", Toast.LENGTH_LONG).show()
            return
        }
        val matches = profilesForLocation(location, profiles)
        when {
            matches.size == 1 -> {
                activateSavedProfile(matches.first())
                Toast.makeText(
                    this,
                    "تم اختيار ملف ${location.arabicName}. اضغط اتصال للبدء.",
                    Toast.LENGTH_LONG
                ).show()
            }
            matches.size > 1 -> {
                val labels = matches.map {
                    (if (it.id == activeProfileId) "✓ " else "") + it.name
                }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("اختر ملف ${location.arabicName}")
                    .setItems(labels) { _, which -> activateSavedProfile(matches[which]) }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
            else -> chooseCountryImportMethod(location)
        }
    }

    /**
     * Interactive selector for the ten documented Proton VPN Free country locations.
     * A country selects only a locally saved profile whose user-assigned name matches it.
     * No server is fabricated and the label is not treated as proof of the exit location.
     */
    private fun buildProtonFreeLocationsCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF0C2034.toInt(), 18, 0xFF25445F.toInt())
            setPadding(dp(14), dp(13), dp(14), dp(14))
        }
        val savedProfiles = try {
            ProfileVault.list(this)
        } catch (_: Exception) {
            null
        }
        protonFreeLocations.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            pair.forEachIndexed { index, location ->
                val matching = savedProfiles?.let { profilesForLocation(location, it) }
                val status = when {
                    matching == null -> "تعذّرت قراءة الملفات"
                    matching.isEmpty() -> "إضافة نص أو QR"
                    matching.size == 1 -> "ملف محفوظ"
                    else -> "${matching.size} ملفات محفوظة"
                }
                val item = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = rounded(
                        if (matching.isNullOrEmpty()) 0xFF10263C.toInt() else 0xFF12364A.toInt(),
                        12,
                        if (matching.isNullOrEmpty()) 0xFF203F5A.toInt() else 0xFF347A91.toInt()
                    )
                    setPadding(dp(9), dp(8), dp(9), dp(8))
                    isClickable = true
                    isFocusable = true
                    addView(makeText(location.flag, 19, silver, true))
                    val labels = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(7), 0, 0, 0)
                        addView(makeText(location.arabicName, 11, silver, true))
                        addView(makeText(status, 8, if (matching.isNullOrEmpty()) muted else cyan, false).apply {
                            setPadding(0, dp(2), 0, 0)
                        })
                    }
                    addView(labels)
                    setOnClickListener { chooseProtonLocation(location) }
                    contentDescription = "${location.arabicName}: $status"
                }
                row.addView(item, LinearLayout.LayoutParams(0, dp(49), 1f))
                if (index == 0) row.addView(View(this), LinearLayout.LayoutParams(dp(7), 1))
            }
            card.addView(row, matchWrap().apply { topMargin = dp(6) })
        }
        card.addView(
            makeText(
                "اضغط على الدولة غير المضافة واختر لصق نص إعداد WireGuard أو اختيار صورة QR من الاستديو. تتم المعالجة محلياً ويُحفظ الإعداد مشفّراً؛ لا تُرفع الصورة أو المفاتيح لأي خادم. " +
                    "توفّر إعداد لكل دولة يعتمد على ما يسمح به حساب Proton Free، واسم الدولة لا يثبت موقع الخروج.",
                10, 0xFFFFC77A.toInt(), false
            ).apply { setPadding(0, dp(12), 0, dp(10)) },
            matchWrap()
        )
        val portal = TextView(this).apply {
            text = "فتح بوابة Proton لإدارة ملفات WireGuard"
            textSize = 11f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(cyan)
            gravity = Gravity.CENTER
            minimumHeight = dp(44)
            background = rounded(0xFF102D47.toInt(), 12, 0xFF2B597B.toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://account.protonvpn.com")))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "تعذّر فتح بوابة Proton", Toast.LENGTH_LONG).show()
                }
            }
        }
        card.addView(portal, matchWrap())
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
        val wasUp = isUp
        isUp = state == Tunnel.State.UP
        if (isUp) {
            isStarting = false
            isDisconnecting = false
            tunnelState.text = "النفق يعمل محلياً"
            tunnelState.setTextColor(cyan)
            shieldView.setConnected(true)
            if (handshakeState.text == "بانتظار البيانات") handshakeState.text = "جارٍ الرصد"
            if (!wasUp) scheduleHandshakeCheck()
        } else {
            if (!isDisconnecting) isStarting = false
            tunnelState.text = if (isDisconnecting) "جارٍ قطع الاتصال…" else "النفق غير متصل"
            tunnelState.setTextColor(if (isDisconnecting) cyan else silver)
            shieldView.setConnected(false)
            handler.removeCallbacks(handshakePoll)
            lastRxBytes = null
            lastTxBytes = null
            lastStatsAtMs = null
            if (::speedDial.isInitialized) {
                speedDial.setSpeed(0.0)
                liveDownloadState.text = "0.0 Mbps"
                liveUploadState.text = "0.0 Mbps"
            }
            if (!isDisconnecting) handshakeState.text = "بانتظار البيانات"
        }
        if (::speedTestStatus.isInitialized) {
            speedTestStatus.text = if (isUp) {
                "اختبار أثناء VPN؛ مسار الاختبار يتبع AllowedIPs."
            } else {
                "اختبار الشبكة الأساسية دون VPN."
            }
        }
        if (::routeDiagnosticsState.isInitialized) refreshNetworkDiagnostics()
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
                primaryActionTitle.text = "اتصال باستخدام الإعداد المحفوظ"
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
        when (requestCode) {
            CAMERA_PERMISSION_REQUEST -> {
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                    launchQrScanner()
                } else {
                    Toast.makeText(this, "يلزم السماح بالكاميرا لمسح رمز QR", Toast.LENGTH_LONG).show()
                }
            }
            NOTIFICATION_PERMISSION_REQUEST -> {
                // Notification denial does not silently block the VPN itself.
                continueConnect()
            }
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
                    configState.text = "الإعداد محفوظ ومشفّر؛ جاهز لإعادة الاتصال"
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
                    configState.text = "تم قطع الاتصال؛ إعدادك محفوظ وجاهز لإعادة الاتصال"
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
                    } else null

                    val now = SystemClock.elapsedRealtime()
                    val rx = stats?.totalRx() ?: 0L
                    val tx = stats?.totalTx() ?: 0L
                    val previousAt = lastStatsAtMs
                    val elapsed = if (previousAt != null) (now - previousAt).coerceAtLeast(1L) else 0L
                    val downMbps = if (elapsed > 0L && lastRxBytes != null && rx >= lastRxBytes!!) {
                        (rx - lastRxBytes!!) * 8.0 / (elapsed * 1000.0)
                    } else 0.0
                    val upMbps = if (elapsed > 0L && lastTxBytes != null && tx >= lastTxBytes!!) {
                        (tx - lastTxBytes!!) * 8.0 / (elapsed * 1000.0)
                    } else 0.0
                    lastRxBytes = rx
                    lastTxBytes = tx
                    lastStatsAtMs = now

                    val latestHandshake = cfg?.peers
                        ?.mapNotNull { peer ->
                            stats?.peer(peer.publicKey)
                                ?.latestHandshakeEpochMillis()
                                ?.takeIf { timestamp -> timestamp > 0L }
                        }
                        ?.maxOrNull() ?: 0L
                    val ageMillis = if (latestHandshake > 0L) {
                        System.currentTimeMillis() - latestHandshake
                    } else Long.MAX_VALUE
                    val recentHandshake = ageMillis in 0..180_000L

                    runOnUiThread {
                        if (VpnRuntime.isUp && ::handshakeState.isInitialized) {
                            handshakeState.text = if (recentHandshake) "مصافحة حديثة" else "لا توجد مصافحة حديثة"
                            handshakeState.setTextColor(if (recentHandshake) cyan else 0xFFFFC37A.toInt())
                            if (::speedDial.isInitialized) {
                                speedDial.setSpeed(downMbps)
                                liveDownloadState.text = String.format(Locale.US, "%.1f Mbps", downMbps)
                                liveUploadState.text = String.format(Locale.US, "%.1f Mbps", upMbps)
                            }
                            handler.postDelayed(handshakePoll, 1000L)
                        }
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        if (VpnRuntime.isUp && ::handshakeState.isInitialized) {
                            handshakeState.text = "تعذرت قراءة بيانات النظير"
                            handshakeState.setTextColor(danger)
                            handler.postDelayed(handshakePoll, 2000L)
                        }
                    }
                }
            }
        }
    }

    private fun scheduleHandshakeCheck() {
        handler.removeCallbacks(handshakePoll)
        lastRxBytes = null
        lastTxBytes = null
        lastStatsAtMs = null
        if (VpnRuntime.isUp) handler.postDelayed(handshakePoll, 350)
    }

    private fun allowProfileImport(): Boolean {
        if (isUp || isStarting || isDisconnecting || VpnRuntime.isUp) {
            Toast.makeText(
                this,
                "افصل اتصال VPN الحالي أولاً قبل استبدال ملف الاتصال",
                Toast.LENGTH_LONG
            ).show()
            return false
        }
        return true
    }

    private fun chooseConfig() {
        if (!allowProfileImport()) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(intent, pickConfig)
    }

    private fun startQrScan() {
        if (!allowProfileImport()) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_REQUEST)
            return
        }
        launchQrScanner()
    }

    private fun launchQrScanner() {
        try {
            IntentIntegrator(this).apply {
                setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                setPrompt("وجّه الكاميرا نحو رمز WireGuard QR")
                setBeepEnabled(false)
                setBarcodeImageEnabled(false)
                setOrientationLocked(false)
                setCaptureActivity(CaptureActivity::class.java)
            }.initiateScan()
        } catch (_: Exception) {
            Toast.makeText(this, "تعذّر فتح قارئ QR على هذا الجهاز", Toast.LENGTH_LONG).show()
        }
    }

    private fun chooseQrImage() {
        if (!allowProfileImport()) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, pickQrImage)
    }

    private val pickQrImage = 4106
    private val pickCountryQrImage = 4107

    private fun chooseCountryImportMethod(location: ProtonLocation) {
        if (!allowProfileImport()) return
        AlertDialog.Builder(this)
            .setTitle("${location.flag} ${location.arabicName}")
            .setMessage("اختر طريقة إضافة إعداد WireGuard لهذه الدولة: صورة QR أو لصق النص الذي نزّلته من Proton.")
            .setPositiveButton("اختيار صورة QR") { _, _ -> chooseCountryQrImage(location) }
            .setNeutralButton("لصق النص") { _, _ -> promptCountryConfigText(location) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun chooseCountryQrImage(location: ProtonLocation) {
        if (!allowProfileImport()) return
        pendingCountryQrLocation = location
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(Intent.createChooser(intent, "اختر صورة QR للدولة"), pickCountryQrImage)
        } catch (_: Exception) {
            pendingCountryQrLocation = null
            Toast.makeText(this, "تعذّر فتح الاستديو لاختيار صورة QR", Toast.LENGTH_LONG).show()
        }
    }

    private fun promptCountryConfigText(location: ProtonLocation) {
        if (!allowProfileImport()) return
        val input = EditText(this).apply {
            setSingleLine(false)
            minLines = 8
            maxLines = 14
            gravity = Gravity.TOP or Gravity.START
            hint = "[Interface]\\nPrivateKey = …\\nAddress = …\\n\\n[Peer]\\nPublicKey = …\\nEndpoint = …"
            setPadding(dp(14), dp(12), dp(14), dp(12))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        AlertDialog.Builder(this)
            .setTitle("لصق إعداد WireGuard — ${location.arabicName}")
            .setMessage("الصق النص الكامل الذي يبدأ بـ [Interface] ويتضمن [Peer]. سيُحلّل ويُحفظ محلياً بشكل مشفّر. لا تشاركه مع أحد.")
            .setView(input)
            .setPositiveButton("تحقق واحفظ") { _, _ ->
                val raw = input.text?.toString().orEmpty()
                if (raw.isBlank()) {
                    Toast.makeText(this, "لم يتم لصق أي نص", Toast.LENGTH_SHORT).show()
                } else {
                    parseAndSaveCountryConfigText(raw, location)
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun parseAndSaveCountryConfigText(rawText: String, location: ProtonLocation) {
        if (!allowProfileImport()) return
        configState.text = "جارٍ التحقق من نص ${location.arabicName} محلياً…"
        configState.setTextColor(muted)
        executor.execute {
            try {
                val parsed = parseWireGuardQrText(rawText)
                runOnUiThread { saveCountryProfile(location, parsed) }
            } catch (error: Exception) {
                runOnUiThread { showImportFailure(importErrorMessage(error, fromQr = true)) }
            }
        }
    }

    private fun parseAndSaveCountryQrImage(uri: Uri, location: ProtonLocation) {
        if (!allowProfileImport()) {
            pendingCountryQrLocation = null
            return
        }
        configState.text = "جارٍ قراءة QR الخاص بـ ${location.arabicName} محلياً…"
        configState.setTextColor(muted)
        executor.execute {
            try {
                val qrText = decodeQrImage(uri)
                val parsed = parseWireGuardQrText(qrText)
                runOnUiThread { saveCountryProfile(location, parsed) }
            } catch (error: Exception) {
                runOnUiThread {
                    pendingCountryQrLocation = null
                    showImportFailure(importErrorMessage(error, fromQr = true))
                }
            }
        }
    }

    private fun saveCountryProfile(location: ProtonLocation, parsed: Config) {
        if (!allowProfileImport()) {
            pendingCountryQrLocation = null
            return
        }
        try {
            val serialized = parsed.toWgQuickString()
            val saved = ProfileVault.save(this, location.englishName, serialized)
            val persisted = ProfileVault.list(this).firstOrNull { it.id == saved.id }
                ?: throw IOException("Encrypted profile verification failed")
            val verified = Config.parse(
                ByteArrayInputStream(persisted.configText.toByteArray(Charsets.UTF_8))
            )
            require(verified.getPeers().isNotEmpty())
            ProfileVault.setActive(this, persisted.id)
            activeProfileId = persisted.id
            pendingConfig = verified
            pendingCountryQrLocation = null
            configState.text = "${location.englishName} • محفوظ ومشفّر"
            configState.setTextColor(cyan)
            handshakeState.text = "جاهز بعد اختيار الدولة"
            handshakeState.setTextColor(muted)
            refreshActions()
            refreshNetworkDiagnostics()
            Toast.makeText(
                this,
                "تم حفظ إعداد ${location.arabicName} مشفّراً. اضغط اتصال للبدء.",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            pendingCountryQrLocation = null
            showImportFailure("تعذّر حفظ إعداد الدولة مشفّراً؛ لم نعتبره محفوظاً.")
        }
    }

    private fun parseAndApplyConfigFile(uri: Uri) {
        configState.text = "جارٍ فحص ملف الإعداد محلياً…"
        configState.setTextColor(muted)
        executor.execute {
            try {
                val parsed = parseConfig(uri)
                require(parsed.getPeers().isNotEmpty())
                runOnUiThread { applyImportedConfig(parsed, "تم استيراد ملف WireGuard محلياً") }
            } catch (error: Exception) {
                val message = if (error.message?.contains("exceeds 256 KiB", ignoreCase = true) == true) {
                    "حجم ملف الإعداد يتجاوز 256 كيلوبايت"
                } else {
                    "الملف لا يحتوي إعداد WireGuard صالحاً"
                }
                runOnUiThread {
                    pendingImportName = null
                    showImportFailure(message)
                }
            }
        }
    }

    private fun parseAndSaveConfigFiles(uris: List<Uri>) {
        if (!allowProfileImport() || uris.isEmpty()) return
        if (uris.size > 20) {
            Toast.makeText(this, "يمكن استيراد 20 ملفاً كحد أقصى في الدفعة الواحدة", Toast.LENGTH_LONG).show()
            return
        }
        configState.text = "جارٍ فحص ملفات الاتصال محلياً…"
        configState.setTextColor(muted)
        executor.execute {
            try {
                val entries = uris.mapIndexed { index, uri ->
                    val parsed = parseConfig(uri)
                    require(parsed.getPeers().isNotEmpty()) { "Invalid WireGuard profile" }
                    val displayName = queryDisplayName(uri)
                    val cleanName = displayName.substringBeforeLast('.', displayName)
                        .replace("/", "_").replace("\\", "_").trim().take(40)
                        .ifBlank { "اتصال " + (index + 1) }
                    cleanName to parsed.toWgQuickString()
                }
                runOnUiThread {
                    try {
                        if (!allowProfileImport()) return@runOnUiThread
                        val saved = ProfileVault.saveMany(this, entries)
                        val selected = saved.first()
                        activeProfileId = selected.id
                        pendingConfig = Config.parse(ByteArrayInputStream(selected.configText.toByteArray(Charsets.UTF_8)))
                        pendingImportName = null
                        configState.text = saved.size.toString() + " ملفات محفوظة ومشفّرة"
                        configState.setTextColor(cyan)
                        handshakeState.text = "جاهز بعد اختيار الدولة"
                        handshakeState.setTextColor(muted)
                        refreshActions()
                        refreshNetworkDiagnostics()
                        Toast.makeText(this, "تم استيراد " + saved.size + " ملفات وحفظها مشفّرة", Toast.LENGTH_LONG).show()
                    } catch (_: Exception) {
                        pendingImportName = null
                        Toast.makeText(this, "فشل حفظ الدفعة؛ لم تُعتمد أي ملفات جديدة", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    pendingImportName = null
                    showImportFailure("تعذّر استيراد الدفعة: يوجد ملف غير صالح أو تجاوزت الملفات حدود التخزين. لم تُحفظ الدفعة.")
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index) ?: "اتصال"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "اتصال"
    }


    private fun parseAndApplyQrText(qrText: String) {
        configState.text = "جارٍ تحليل رمز QR محلياً…"
        configState.setTextColor(muted)
        executor.execute {
            try {
                val parsed = parseWireGuardQrText(qrText)
                runOnUiThread { applyImportedConfig(parsed, "تم استيراد إعداد WireGuard من QR محلياً") }
            } catch (error: Exception) {
                runOnUiThread { showImportFailure(importErrorMessage(error, fromQr = true)) }
            }
        }
    }

    private fun parseAndApplyQrImage(uri: Uri) {
        configState.text = "جارٍ قراءة صورة QR محلياً…"
        configState.setTextColor(muted)
        executor.execute {
            try {
                val qrText = decodeQrImage(uri)
                val parsed = parseWireGuardQrText(qrText)
                runOnUiThread { applyImportedConfig(parsed, "تم استيراد إعداد WireGuard من صورة QR محلياً") }
            } catch (error: Exception) {
                runOnUiThread { showImportFailure(importErrorMessage(error, fromQr = true)) }
            }
        }
    }

    private fun parseWireGuardQrText(rawText: String): Config {
        val normalized = rawText.removePrefix("\uFEFF").trim()
        val bytes = normalized.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) throw InvalidQrPayloadException()
        if (bytes.size > MAX_CONFIG_BYTES) throw ConfigTooLargeException()
        val hasInterface = normalized.lineSequence().any {
            it.trim().equals("[Interface]", ignoreCase = true)
        }
        if (!hasInterface) throw InvalidQrPayloadException()

        val parsed = Config.parse(ByteArrayInputStream(bytes))
        if (parsed.getPeers().isEmpty()) throw InvalidQrPayloadException()
        return parsed
    }

    private fun decodeQrImage(uri: Uri): String {
        val source = contentResolver.openInputStream(uri)
            ?: throw IOException("Cannot read selected QR image")
        val imageBytes = source.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > MAX_QR_IMAGE_BYTES) throw IOException("QR image exceeds size limit")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Unsupported QR image")

        var sampleSize = 1
        while (
            (bounds.outWidth / sampleSize > MAX_QR_IMAGE_DIMENSION) ||
            (bounds.outHeight / sampleSize > MAX_QR_IMAGE_DIMENSION) ||
            ((bounds.outWidth.toLong() / sampleSize) * (bounds.outHeight.toLong() / sampleSize) > MAX_QR_IMAGE_PIXELS)
        ) {
            sampleSize *= 2
        }

        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = false
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, options)
            ?: throw IOException("Unable to decode QR image")

        return try {
            val width = bitmap.width
            val height = bitmap.height
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val luminance = RGBLuminanceSource(width, height, pixels)

            val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
                put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
                put(DecodeHintType.TRY_HARDER, true)
            }
            val reader = MultiFormatReader()
            reader.setHints(hints)
            try {
                reader.decodeWithState(BinaryBitmap(HybridBinarizer(luminance))).text
            } catch (_: NotFoundException) {
                reader.reset()
                reader.setHints(hints)
                reader.decodeWithState(
                    BinaryBitmap(HybridBinarizer(luminance.rotateCounterClockwise()))
                ).text
            } finally {
                reader.reset()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun applyImportedConfig(parsed: Config, status: String) {
        if (!allowProfileImport()) return
        val input = EditText(this).apply {
            setSingleLine(true)
            hint = "اسم الدولة أو الخادم"
            setText(pendingImportName ?: "اتصال جديد")
            setSelection(text.length)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        AlertDialog.Builder(this)
            .setTitle("احفظ ملف الاتصال")
            .setMessage("اكتب اسماً واضحاً، مثل Netherlands أو Japan، إذا كنت تعرف موقع الخادم.")
            .setView(input)
            .setPositiveButton("حفظ مشفّر") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "اتصال جديد" }
                try {
                    val saved = ProfileVault.save(this, name, parsed.toWgQuickString())
                    check(ProfileVault.list(this).any { it.id == saved.id })
                    activeProfileId = saved.id
                    pendingImportName = null
                    pendingConfig = parsed
                    // Remove the old single-profile copy only after the new encrypted
                    // record has been written and successfully decrypted.
                    runCatching { ConfigVault.clear(this, deleteKey = true) }
                    configState.text = saved.name + " • محفوظ ومشفّر"
                    configState.setTextColor(cyan)
                    handshakeState.text = "جاهز بعد الاتصال"
                    handshakeState.setTextColor(muted)
                    refreshActions()
                    refreshNetworkDiagnostics()
                    Toast.makeText(this, status + " • تم حفظ الملف بأمان", Toast.LENGTH_LONG).show()
                } catch (_: Exception) {
                    pendingImportName = null
                    Toast.makeText(this, "فشل الحفظ المشفّر؛ بقيت ملفاتك السابقة دون تغيير", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("إلغاء") { _, _ -> pendingImportName = null }
            .show()
    }

    private fun restoreSavedConfiguration() {
        if (pendingConfig != null) return
        try {
            var profiles = ProfileVault.list(this)
            if (profiles.isEmpty()) {
                // One-time migration from the old encrypted single-profile vault.
                val legacy = ConfigVault.load(this)
                if (legacy != null) {
                    val migrated = ProfileVault.save(this, "الاتصال السابق", legacy)
                    profiles = ProfileVault.list(this)
                    check(profiles.any { it.id == migrated.id }) { "Profile migration verification failed" }
                    ConfigVault.clear(this, deleteKey = true)
                }
            }
            if (profiles.isEmpty()) return
            val preferredId = ProfileVault.activeId(this)
            val selected = profiles.firstOrNull { it.id == preferredId } ?: profiles.first()
            ProfileVault.setActive(this, selected.id)
            activeProfileId = selected.id
            val parsed = Config.parse(ByteArrayInputStream(selected.configText.toByteArray(Charsets.UTF_8)))
            require(parsed.getPeers().isNotEmpty())
            pendingConfig = parsed
            configState.text = selected.name + " • محفوظ ومشفّر"
            configState.setTextColor(cyan)
            handshakeState.text = "جاهز بعد الاتصال"
            refreshActions()
        } catch (_: Exception) {
            // Fail closed: never erase encrypted data or its Keystore key on read errors.
            pendingConfig = null
            configState.text = "تعذّر فتح مخزن الملفات؛ لم تُحذف البيانات"
            configState.setTextColor(danger)
        }
    }

    private fun showImportFailure(message: String) {
        configState.text = if (pendingConfig != null) {
            message + " • تم الاحتفاظ بالإعداد السابق"
        } else {
            message
        }
        configState.setTextColor(danger)
        refreshActions()
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun importErrorMessage(error: Exception, fromQr: Boolean): String {
        return when (error) {
            is ConfigTooLargeException -> "محتوى QR يتجاوز حد 256 كيلوبايت"
            is InvalidQrPayloadException -> "هذا الرمز لا يحتوي إعداد WireGuard صالحاً"
            is NotFoundException -> "لم نعثر على رمز QR صالح في الصورة"
            else -> if (fromQr) {
                "تعذّر قراءة QR؛ استخدم صورة أو رمزاً أوضح يحتوي إعداد WireGuard"
            } else {
                "تعذّر تحليل ملف الإعداد؛ تحقق من صيغته"
            }
        }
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

        val scanResult = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (scanResult != null) {
            val contents = scanResult.contents
            if (contents.isNullOrBlank()) {
                Toast.makeText(this, "تم إلغاء مسح QR", Toast.LENGTH_SHORT).show()
            } else {
                parseAndApplyQrText(contents)
            }
            return
        }

        if (requestCode == vpnConsent) {
            if (resultCode == RESULT_OK) {
                startTunnel()
            } else {
                Toast.makeText(this, "يجب السماح بطلب VPN لبدء النفق", Toast.LENGTH_LONG).show()
            }
            return
        }

        if (resultCode != RESULT_OK) {
            if (requestCode == pickConfig) pendingImportName = null
            if (requestCode == pickCountryQrImage) pendingCountryQrLocation = null
            return
        }
        if (requestCode == pickCountryQrImage) {
            val location = pendingCountryQrLocation
            val uri = data?.data
            pendingCountryQrLocation = null
            if (location == null || uri == null) {
                Toast.makeText(this, "لم يتم اختيار صورة QR", Toast.LENGTH_SHORT).show()
            } else {
                parseAndSaveCountryQrImage(uri, location)
            }
            return
        }
        if (requestCode == pickConfig) {
            val uris = buildList {
                data?.data?.let(::add)
                val clip = data?.clipData
                if (clip != null) {
                    for (index in 0 until clip.itemCount) {
                        val itemUri = clip.getItemAt(index).uri
                        if (itemUri != null && !contains(itemUri)) add(itemUri)
                    }
                }
            }
            when (uris.size) {
                0 -> pendingImportName = null
                1 -> parseAndApplyConfigFile(uris.first())
                else -> parseAndSaveConfigFiles(uris)
            }
            return
        }
        val uri = data?.data ?: return
        if (requestCode == pickQrImage) parseAndApplyQrImage(uri)
    }

    override fun onDestroy() {
        handler.removeCallbacks(handshakePoll)
        if (VpnRuntime.stateListener === tunnelStateListener) {
            VpnRuntime.stateListener = null
        }
        // The VPN belongs to GoBackend's VpnService, not to this Activity.
        pendingConfig = null
        executor.shutdown()
        speedTestExecutor.shutdownNow()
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
