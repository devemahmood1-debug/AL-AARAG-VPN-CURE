package com.mahmood.vpn

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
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
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.provider.OpenableColumns
import android.provider.Settings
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
import android.widget.FrameLayout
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
import java.net.HttpURLConnection
import java.net.URL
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
private const val WELCOME_SEEN_KEY = "welcome_screen_seen_1_0_0"
private const val TAB_HOME = 0
private const val TAB_COUNTRIES = 1
private const val TAB_PROFILES = 2
private const val TAB_DIAGNOSTICS = 3
private const val TAB_SECURITY = 4
private const val APP_LOCK_REQUEST = 4108
private const val APP_LOCK_BACKGROUND_TIMEOUT_MS = 30_000L
private const val EXPORT_BACKUP_REQUEST = 4110
private const val RESTORE_BACKUP_REQUEST = 4111
private const val SECURITY_PREFERENCES = "mahmood_vpn_security_v1"

private class ConfigTooLargeException : IOException()
private class InvalidQrPayloadException : IOException()

/**
 * Process-wide owner of GoBackend.
 * The backend service can outlive MainActivity, so it must not retain an Activity.
 */
internal object VpnRuntime {
    @Volatile private var backendInstance: GoBackend? = null
    @Volatile private var appContext: Context? = null
    @Volatile var activeConfig: Config? = null
    @Volatile var activeProfileName: String? = null
    @Volatile var activeCountryName: String? = null
    @Volatile var isUp: Boolean = false
    @Volatile var stateListener: ((Tunnel.State) -> Unit)? = null
    val lifecycle = TunnelLifecycle()

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    val tunnel: Tunnel = object : Tunnel {
        override fun getName(): String = "mahmood-vpn"

        override fun onStateChange(newState: Tunnel.State) {
            val reportedUp = newState == Tunnel.State.UP
            // Ignore transient DOWN during a pending UP request and stale UP
            // callbacks after a manual stop request.
            if (!lifecycle.observeBackendState(reportedUp)) return
            isUp = reportedUp

            if (reportedUp) {
                appContext?.let { context ->
                    try {
                        context.startForegroundService(Intent(context, VpnNotificationService::class.java))
                    } catch (_: Exception) {
                        // Notification failure must not be reported as a tunnel failure.
                    }
                }
            } else {
                activeConfig = null
                activeCountryName = null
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
    private val backgroundColor = Color.rgb(8, 15, 24)
    private val surfaceColor = Color.rgb(17, 31, 44)
    private val cyan = Color.rgb(112, 211, 226)
    private val silver = Color.rgb(233, 239, 245)
    private val muted = Color.rgb(147, 162, 177)
    private val danger = Color.rgb(255, 139, 151)

    private val executor = Executors.newSingleThreadExecutor()
    private val speedTestExecutor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var tabContentHost: FrameLayout
    private val tabViews = mutableMapOf<Int, View>()
    private val bottomNavEntries = mutableListOf<BottomNavEntry>()
    private var currentTab = TAB_HOME
    private var autoReconnectCallback: ConnectivityManager.NetworkCallback? = null
    private var recoveryRetryTask: Runnable? = null
    private var isActivityResumed = false
    private var baselineIpv4: String? = null
    private var baselineIpv6: String? = null
    private var ipCheckStatus: TextView? = null
    private var dnsLeakStatus: TextView? = null
    private var pendingBackupBytes: ByteArray? = null
    private var pendingRestorePassphrase: CharArray? = null
    private lateinit var homeProfileNameText: TextView
    private lateinit var homeProfileStatusText: TextView

    private data class UnderlyingNetworkSnapshot(val type: String, val handle: Long)

    private data class BottomNavEntry(
        val tab: Int,
        val root: LinearLayout,
        val icon: ImageView,
        val label: TextView
    )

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
    private var speedTestStartNetworkType: String? = null
    private var speedTestStartNetworkHandle: Long? = null
    private var speedTestTunnelGeneration: Long? = null
    private var speedTestStartedWithVpn = false
    private var speedTestAppRouteAtStart: Boolean? = null
    private var lastRxBytes: Long? = null
    private var lastTxBytes: Long? = null
    private var lastStatsAtMs: Long? = null

    private var pendingConfig: Config? = null
    private var activeProfileId: String? = null
    private var pendingImportName: String? = null
    private var pendingCountryQrLocation: ProtonLocation? = null
    private var isStarting = false
    private var isDisconnecting = false
    private var isProfileEditInProgress = false
    private var hasEnteredApp = false
    private var isUnlockPromptActive = false
    private var backgroundedAtMs: Long? = null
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
        if (isAppLockEnabled() && !requestAppUnlock()) return
        window.statusBarColor = backgroundColor
        window.navigationBarColor = backgroundColor
        window.decorView.systemUiVisibility = 0
        val welcomeSeen = getSharedPreferences(WELCOME_PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(WELCOME_SEEN_KEY, false)
        if (welcomeSeen) buildScreen() else buildWelcomeScreen()
    }

    override fun onResume() {
        super.onResume()
        if (isUnlockPromptActive) return
        val backgroundedAt = backgroundedAtMs
        if (hasEnteredApp && isAppLockEnabled() && backgroundedAt != null &&
            SystemClock.elapsedRealtime() - backgroundedAt >= APP_LOCK_BACKGROUND_TIMEOUT_MS) {
            backgroundedAtMs = null
            if (!requestAppUnlock()) return
        } else {
            backgroundedAtMs = null
        }
        isActivityResumed = true
        VpnRuntime.stateListener = tunnelStateListener
        if (::tunnelState.isInitialized) {
            applyTunnelState(if (VpnRuntime.isUp) Tunnel.State.UP else Tunnel.State.DOWN)
        }
        if (::shieldView.isInitialized) shieldView.resumeAnimation()
        if (VpnRuntime.isUp && ::handshakeState.isInitialized) scheduleHandshakeCheck()
        registerAutoReconnectMonitor()
        if (VpnRuntime.lifecycle.canAttemptRecovery()) scheduleRecoveryRetry()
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
                intArrayOf(0xFF42A9B8.toInt(), 0xFF267D8C.toInt(), 0xFF195A68.toInt())
            ).apply {
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xFF78D7E2.toInt())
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
            "تُحلَّل صور QR والإعدادات محلياً على جهازك.",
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

    @Deprecated("Deprecated in Android API 33; retained for consistent back navigation")
    override fun onBackPressed() {
        if (::tabContentHost.isInitialized && currentTab != TAB_HOME) {
            showTab(TAB_HOME)
            return
        }
        super.onBackPressed()
    }

    override fun onPause() {
        isActivityResumed = false
        if (hasEnteredApp && isAppLockEnabled() && !isUnlockPromptActive) {
            backgroundedAtMs = SystemClock.elapsedRealtime()
        }
        if (VpnRuntime.stateListener === tunnelStateListener) {
            VpnRuntime.stateListener = null
        }
        handler.removeCallbacks(handshakePoll)
        cancelRecoveryRetry()
        unregisterAutoReconnectMonitor()
        if (::shieldView.isInitialized) shieldView.pauseAnimation()
        super.onPause()
    }

    private fun buildScreen() {
        hasEnteredApp = true
        window.statusBarColor = backgroundColor
        window.navigationBarColor = backgroundColor
        window.decorView.systemUiVisibility = 0

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setBackgroundColor(backgroundColor)
        }
        tabContentHost = FrameLayout(this)
        shell.addView(tabContentHost, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        shell.addView(buildBottomNavigation(), matchWrap())
        setContentView(shell)

        // Build every tab once so live status controls are initialized even while hidden.
        tabViews.clear()
        tabViews[TAB_HOME] = buildHomePage()
        tabViews[TAB_COUNTRIES] = buildLocationsPage()
        tabViews[TAB_PROFILES] = buildProfilesPage()
        tabViews[TAB_DIAGNOSTICS] = buildDiagnosticsPage()
        tabViews[TAB_SECURITY] = buildSecurityPage()

        showTab(TAB_HOME)
        restoreSavedConfiguration()
        updateHomeProfileSummary()
        refreshNetworkDiagnostics()
        applyTunnelState(if (VpnRuntime.isUp) Tunnel.State.UP else Tunnel.State.DOWN)
    }

    private fun createPage(): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF080F18.toInt(), 0xFF0C1824.toInt(), 0xFF080F18.toInt())
            )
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
            setPadding(dp(18), dp(18), dp(18), dp(28))
        }
        scroll.addView(page)
        return scroll to page
    }

    private fun buildHomePage(): View {
        val (scroll,page) = createPage()
        page.addView(buildHeader(), matchWrap())
        page.addView(makeText("شبكتك. تحت سيطرتك.", 25, silver, true).apply {
            setPadding(0, dp(18), 0, dp(4))
        }, matchWrap())
        page.addView(makeText("اتصال واضح. تحكّم كامل.", 11, muted, false), matchWrap())
        page.addView(buildConnectionCard(), matchWrap().apply { topMargin = dp(18) })

        primaryAction = buildPrimaryAction()
        primaryActionTitle = primaryAction.getChildAt(0) as TextView
        primaryAction.setOnClickListener {
            if (isUp) disconnectTunnel() else requestConnect()
        }
        page.addView(primaryAction, matchWrap().apply { topMargin = dp(11) })
        page.addView(buildHomeProfileSummary(), matchWrap().apply { topMargin = dp(14) })
        return scroll
    }

    private fun buildHomeProfileSummary(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF102331.toInt(), 17, 0xFF2C5662.toInt())
            setPadding(dp(15), dp(13), dp(15), dp(13))
            addView(makeText("الدولة / الملف النشط", 10, muted, true))
        }
        homeProfileNameText = makeText("جارٍ تحميل الملف…", 16, silver, true).apply {
            setPadding(0, dp(6), 0, 0)
        }
        homeProfileStatusText = makeText("حالة الاتصال", 9, muted, false).apply {
            setPadding(0, dp(4), 0, 0)
        }
        card.addView(homeProfileNameText, matchWrap())
        card.addView(homeProfileStatusText, matchWrap())
        card.isClickable = true
        card.isFocusable = true
        card.setOnClickListener { showTab(TAB_COUNTRIES,true) }
        return card
    }

    private fun updateHomeProfileSummary() {
        if (!::homeProfileNameText.isInitialized || !::homeProfileStatusText.isInitialized) return
        val location = activeProtonLocation()
        val name = activeProfileName()
        homeProfileNameText.text = when {
            location != null -> "${location.flag}  ${location.arabicName}"
            name != null -> name
            else -> "لا يوجد ملف اتصال محفوظ"
        }
        val connected = VpnRuntime.isUp
        homeProfileStatusText.text = when {
            connected && location != null -> "متصل عبر ملف ${location.arabicName}"
            connected -> "نفق WireGuard نشط"
            name != null -> "ملف محدد · غير متصل"
            else -> "اختر دولة لإضافة إعداد الاتصال"
        }
        homeProfileStatusText.setTextColor(if (connected) 0xFF79D8B5.toInt() else muted)
    }

    private fun buildLocationsPage(): View {
        val (scroll,page) = createPage()
        page.addView(buildPageHeading("الدول", "اختر دولة تملك ملف اتصالها."), matchWrap())
        page.addView(buildRecommendationCard(), matchWrap().apply { topMargin = dp(14) })
        page.addView(buildCountryGrid(), matchWrap().apply { topMargin = dp(15) })
        page.addView(makeText(
            "✓ تعني أن ملفاً محفوظاً لهذه الدولة. تظليل الدولة المتصلة يعتمد على اسم الملف المختار، وليس إثباتاً جغرافياً لموقع IP.",
            9, muted, false
        ).apply { setPadding(dp(3), dp(13), dp(3), 0) }, matchWrap())
        return scroll
    }

    private fun buildProfilesPage(): View {
        val (scroll,page) = createPage()
        page.addView(buildPageHeading("ملفات الاتصال", "مفاتيحك محفوظة محلياً بتشفير."), matchWrap())
        page.addView(buildConfigCard(), matchWrap().apply { topMargin = dp(17) })
        page.addView(buildSavedProfilesAction(), matchWrap().apply { topMargin = dp(10) })
        page.addView(buildQrActions(), matchWrap().apply { topMargin = dp(10) })
        page.addView(makeText(
            "يمكنك استيراد ملف واحد أو عدة ملفات دفعة واحدة. تُحفظ الإعدادات داخل مخزن AES-GCM المحمي بمفتاح Android Keystore.",
            10, muted, false
        ).apply { setPadding(dp(4), dp(13), dp(4), 0) }, matchWrap())
        return scroll
    }

    private fun buildDiagnosticsPage(): View {
        val (scroll,page) = createPage()
        page.addView(buildPageHeading("الأداء والتشخيص", "قياسات من اتصالك الفعلي."), matchWrap())
        page.addView(buildSpeedDashboard(), matchWrap().apply { topMargin = dp(17) })
        page.addView(makeSectionTitle("حالة الشبكة", "NETWORK HEALTH"),
            matchWrap().apply { topMargin = dp(20) })
        page.addView(buildNetworkDiagnostics(), matchWrap().apply { topMargin = dp(9) })
        page.addView(buildTrustNotice(), matchWrap().apply { topMargin = dp(14) })
        return scroll
    }

    private fun buildPageHeading(title: String, subtitle: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(makeText(title, 24, silver, true))
            addView(makeText(subtitle, 11, muted, false).apply {
                setPadding(0, dp(5), 0, 0)
            })
        }
    }

    private fun buildBottomNavigation(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFF0B1722.toInt())
                setStroke(dp(1),0xFF263B49.toInt())
                cornerRadii = floatArrayOf(dp(18).toFloat(),dp(18).toFloat(),dp(18).toFloat(),dp(18).toFloat(),0f,0f,0f,0f)
            }
            setPadding(dp(6),dp(1),dp(6),dp(5))
        }
        container.addView(View(this).apply {
            setBackgroundColor(0xFF263B49.toInt())
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,dp(1)))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER
            setPadding(0,dp(5),0,0)
        }
        bottomNavEntries.clear()
        val tabs = listOf(
            Triple(TAB_HOME,"الرئيسية",R.drawable.ic_nav_home),
            Triple(TAB_COUNTRIES,"الدول",R.drawable.ic_nav_globe),
            Triple(TAB_PROFILES,"ملفاتي",R.drawable.ic_nav_profiles),
            Triple(TAB_DIAGNOSTICS,"الأداء",R.drawable.ic_nav_activity),
            Triple(TAB_SECURITY,"الأمان",R.drawable.ic_nav_security)
        )
        tabs.forEach { (tab,labelText,iconRes) ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                minimumHeight = dp(57)
                setPadding(dp(4),dp(5),dp(4),dp(4))
                isClickable = true
                isFocusable = true
                val rippleValue = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, rippleValue, true)
                if (rippleValue.resourceId != 0) foreground = getDrawable(rippleValue.resourceId)
            }
            val icon = ImageView(this).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setColorFilter(muted)
                contentDescription = labelText
            }
            item.addView(icon,LinearLayout.LayoutParams(dp(23),dp(23)))
            val label = makeText(labelText,9,muted,false).apply {
                gravity = Gravity.CENTER
                setPadding(0,dp(3),0,0)
            }
            item.addView(label,matchWrap())
            item.setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                showTab(tab,tab == TAB_COUNTRIES)
            }
            bottomNavEntries.add(BottomNavEntry(tab,item,icon,label))
            row.addView(item,LinearLayout.LayoutParams(0,dp(60),1f))
        }
        container.addView(row,matchWrap())
        return container
    }

    private fun showTab(tab: Int, refresh: Boolean = false) {
        if (!::tabContentHost.isInitialized) return
        if (refresh || !tabViews.containsKey(tab)) {
            tabViews[tab] = when (tab) {
                TAB_COUNTRIES -> buildLocationsPage()
                TAB_PROFILES -> buildProfilesPage()
                TAB_DIAGNOSTICS -> buildDiagnosticsPage()
                TAB_SECURITY -> buildSecurityPage()
                else -> buildHomePage()
            }
        }
        val page = tabViews[tab] ?: return
        tabContentHost.removeAllViews()
        tabContentHost.addView(page,FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        currentTab = tab
        bottomNavEntries.forEach { entry ->
            val selected = entry.tab == tab
            entry.root.background = if (selected) {
                rounded(0xFF17303B.toInt(),14,0xFF315D68.toInt())
            } else GradientDrawable().apply { setColor(Color.TRANSPARENT) }
            entry.root.isSelected = selected
            entry.root.contentDescription = if (selected) "${entry.label.text}، الشاشة الحالية" else entry.label.text
            entry.icon.setColorFilter(if (selected) cyan else muted)
            entry.icon.animate().cancel()
            entry.icon.animate()
                .scaleX(if (selected) 1.10f else 1f)
                .scaleY(if (selected) 1.10f else 1f)
                .setDuration(150L)
                .start()
            entry.label.setTextColor(if (selected) cyan else muted)
            entry.label.typeface = Typeface.create("sans-serif",
                if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun refreshCountryTabIfVisible() {
        if (::tabContentHost.isInitialized && currentTab == TAB_COUNTRIES) {
            showTab(TAB_COUNTRIES,true)
        }
    }

    private fun makeSectionTitle(title: String, eyebrow: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(makeText(title, 16, silver, true),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(makeText(eyebrow, 8, 0xFF79C8D5.toInt(), true).apply {
                letterSpacing = .12f
            })
        }
    }

    private fun buildSpeedDashboard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF173344.toInt(), 0xFF0D1D2B.toInt(), 0xFF091521.toInt())
            ).apply {
                cornerRadius = dp(22).toFloat()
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
            addView(makeText("سرعة الاتصال", 15, silver, true))
            addView(makeText("البيانات المارة عبر النفق", 10, muted, false).apply {
                setPadding(0, dp(4), 0, 0)
            })
        }
        heading.addView(headingCopy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        heading.addView(makeText("LIVE", 9, cyan, true).apply {
            letterSpacing = .12f
            background = rounded(0xFF15303D.toInt(), 24, 0xFF3B8290.toInt())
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
        mainRow.addView(speedDial, LinearLayout.LayoutParams(dp(146), dp(146)))

        val liveValues = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        liveDownloadState = makeText("0.0 Mbps", 16, silver, true)
        liveUploadState = makeText("0.0 Mbps", 16, silver, true)
        liveValues.addView(buildSpeedValueRow("↓", "تنزيل مباشر", liveDownloadState, cyan), matchWrap())
        liveValues.addView(buildSpeedValueRow("↑", "رفع مباشر", liveUploadState, 0xFF9AAAD5.toInt()).apply {
            setPadding(0, dp(14), 0, 0)
        }, matchWrap())
        liveValues.addView(makeText("تحديث مباشر أثناء الاتصال", 9, muted, false).apply {
            setPadding(0, dp(12), 0, 0)
        }, matchWrap())
        mainRow.addView(liveValues, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(mainRow, matchWrap())

        card.addView(makeText("نتيجة آخر اختبار", 11, 0xFFC4D0DC.toInt(), true).apply {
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
            "تُحفظ نتيجة التوصية فقط عند اتصال VPN وتوجيه IPv4 كاملاً.",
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
                intArrayOf(0xFF42A9B8.toInt(), 0xFF267D8C.toInt(), 0xFF195A68.toInt())
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), 0xFF78D7E2.toInt())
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
            background = rounded(0xFF0D1A27.toInt(), 13, 0xFF2A4051.toInt())
            setPadding(dp(5), dp(9), dp(5), dp(8))
            addView(makeText(eyebrow, 7, 0xFF79C8D5.toInt(), true).apply {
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
        val appRouteLabel = when (currentAppVpnRoutingStatus()) {
            true -> "تطبيق MAHMOOD VPN يمر عبر النفق"
            false -> "تطبيق MAHMOOD VPN مستثنى عبر Split Tunneling"
            null -> "تعذّر التحقق من مسار التطبيق"
        }
        routeDiagnosticsState.text = "التوجيه: " + routeLabel + "\n" + appRouteLabel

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
        val startNetwork = currentUnderlyingNetworkSnapshot()
        speedTestStartNetworkType = startNetwork?.type
        speedTestStartNetworkHandle = startNetwork?.handle
        speedTestTunnelGeneration = VpnRuntime.lifecycle.snapshot().generation
        speedTestStartedWithVpn = VpnRuntime.isUp && isUp
        speedTestAppRouteAtStart = if (speedTestStartedWithVpn) currentAppVpnRoutingStatus() else null

        speedTestButton.isEnabled = false
        speedTestButton.alpha = .65f
        speedTestButton.text = "جارٍ قياس الاتصال…"
        speedTestStatus.text = when {
            !speedTestStartedWithVpn -> "قياس سرعة الشبكة الأساسية دون VPN."
            speedTestAppRouteAtStart == true -> "القياس بدأ مع تطبيق موجّه عبر VPN؛ يجري التحقق من ثبات المسار."
            speedTestAppRouteAtStart == false -> "التطبيق مستثنى من VPN؛ سيقيس الاختبار مسار التطبيق الحالي ولن يُستخدم لترشيح الدول."
            else -> "تعذّر التحقق من مسار التطبيق؛ لن تُستخدم النتيجة لترشيح الدول."
        }

        speedTestExecutor.execute {
            try {
                val result = SpeedTestClient.run()
                runOnUiThread {
                    measuredPingState.text = String.format(Locale.US, "%.0f ms", result.latencyMs)
                    measuredDownloadState.text = String.format(Locale.US, "%.1f Mbps", result.downloadMbps)
                    measuredUploadState.text = String.format(Locale.US, "%.1f Mbps", result.uploadMbps)

                    val finishNetwork = currentUnderlyingNetworkSnapshot()
                    val benchmarkStatus = if (speedTestStartedWithVpn) {
                        saveBenchmarkIfEligible(
                            result = result,
                            startNetworkType = speedTestStartNetworkType,
                            finishNetworkType = finishNetwork?.type ?: "other",
                            startNetworkHandle = speedTestStartNetworkHandle,
                            finishNetworkHandle = finishNetwork?.handle,
                            startTunnelGeneration = speedTestTunnelGeneration,
                            startedWithVpn = speedTestStartedWithVpn,
                            appRoutedThroughVpnAtStart = speedTestAppRouteAtStart
                        )
                    } else {
                        "اكتمل الاختبار دون VPN؛ لم يُستخدم لترشيح الدول."
                    }

                    val qualitySummary = String.format(
                        Locale.US,
                        "جودة مجسّات HTTP: تذبذب %.1f ms • فشل %.0f%% (%d/%d ناجح)",
                        result.jitterMs,
                        result.failedProbePercent,
                        result.successfulProbes,
                        result.totalProbes
                    )
                    speedTestStatus.text = benchmarkStatus + "\n" + qualitySummary

                    speedTestStartNetworkType = null
                    speedTestStartNetworkHandle = null
                    speedTestTunnelGeneration = null
                    speedTestStartedWithVpn = false
                    speedTestAppRouteAtStart = null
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
                    speedTestStartNetworkType = null
                    speedTestStartNetworkHandle = null
                    speedTestTunnelGeneration = null
                    speedTestStartedWithVpn = false
                    speedTestAppRouteAtStart = null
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
            buildImportTile("مسح QR", "قراءة مباشرة", "▦") { startQrScan() },
            LinearLayout.LayoutParams(0, dp(78), 1f)
        )
        row.addView(View(this), LinearLayout.LayoutParams(dp(9), 1))
        row.addView(
            buildImportTile("صورة QR", "من المعرض", "▧") { chooseQrImage() },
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
            setTextColor(0xFFC0D8E2.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = rounded(0xFF152A37.toInt(), 30, 0xFF28506E.toInt())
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
                intArrayOf(0xFF193646.toInt(), 0xFF0D1D2B.toInt(), 0xFF091521.toInt())
            ).apply {
                cornerRadius = dp(25).toFloat()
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
            text = "LOCAL"
            textSize = 8.5f
            letterSpacing = .1f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(0xFFA8DCE3.toInt())
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = rounded(0xFF15303D.toInt(), 24, 0xFF3B8290.toInt())
        }
        topLine.addView(liveTag)
        card.addView(topLine, matchWrap())

        shieldView = ShieldSignalView(this).apply {
            contentDescription = "Animated blue and silver M shield"
        }
        card.addView(shieldView, LinearLayout.LayoutParams(dp(196), dp(178)).apply {
            topMargin = dp(7)
        })

        tunnelState = makeText("غير متصل", 18, silver, true).apply {
            gravity = Gravity.CENTER
        }
        card.addView(tunnelState, matchWrap())

        card.addView(
            makeText("حالة مباشرة من المحرك", 11, 0xFF9BAEBF.toInt(), false).apply {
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
                intArrayOf(0xFF42A9B8.toInt(), 0xFF267D8C.toInt(), 0xFF195A68.toInt())
            ).apply {
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xFF78D7E2.toInt())
            }
            elevation = dp(5).toFloat()
            isClickable = true
            isFocusable = true
            minimumHeight = dp(62)
            val typedValue = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, typedValue, true)
            if (typedValue.resourceId != 0) foreground = getDrawable(typedValue.resourceId)
        }

        val title = makeText("أضف إعداداً للاتصال", 15, Color.WHITE, true).apply {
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
        details.addView(makeText("ملف WireGuard", 14, silver, true))
        configState = makeText("لا يوجد إعداد محفوظ", 11, muted, false).apply {
            setPadding(0, dp(4), 0, 0)
        }
        details.addView(configState)
        card.addView(details, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        card.addView(makeText("إضافة", 11, cyan, true))
        return card
    }

    private fun buildSavedProfilesAction(): View {
        return TextView(this).apply {
            text = "إدارة الاتصالات المحفوظة"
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
            Toast.makeText(this, "لا توجد ملفات محفوظة. أضف ملف WireGuard أولاً.", Toast.LENGTH_LONG).show()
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
            updateVpnRuntimeProfileIdentity()
            refreshActions()
            refreshNetworkDiagnostics()
            refreshCountryTabIfVisible()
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
                                updateVpnRuntimeProfileIdentity()
                            } else activateSavedProfile(active)
                            refreshActions()
                            updateHomeProfileSummary()
                            refreshCountryTabIfVisible()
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
        if (isUp || isStarting || isDisconnecting || VpnRuntime.isUp) {
            val current = activeProtonLocation()
            val message = if (current?.countryCode == location.countryCode) {
                "أنت متصل بالفعل عبر ملف ${location.arabicName}."
            } else {
                "افصل اتصال VPN الحالي أولاً قبل اختيار دولة أخرى."
            }
            Toast.makeText(this,message,Toast.LENGTH_LONG).show()
            return
        }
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
    private fun currentUnderlyingNetworkSnapshot(): UnderlyingNetworkSnapshot? {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = manager.activeNetwork
        val activeCapabilities = active?.let { manager.getNetworkCapabilities(it) }
        val selected = if (active != null && activeCapabilities != null &&
            !activeCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            activeCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            activeCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        ) {
            active to activeCapabilities
        } else {
            val candidates = manager.allNetworks.mapNotNull { network ->
                val capabilities = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ) return@mapNotNull null
                network to capabilities
            }
            // With a VPN as the app's active network, Android may expose several
            // validated physical networks. Do not guess which one carried traffic.
            if (candidates.size != 1) return null
            candidates.single()
        } ?: return null

        val type = when {
            selected.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            selected.second.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            selected.second.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        return UnderlyingNetworkSnapshot(type, selected.first.networkHandle)
    }

    private fun networkTypeLabel(networkType: String): String = when (networkType) {
        "wifi" -> "Wi‑Fi"
        "mobile" -> "بيانات الهاتف"
        "ethernet" -> "Ethernet"
        else -> "الشبكة الحالية"
    }

    private fun activeProfile(): ProfileVault.Profile? {
        val profiles = runCatching { ProfileVault.list(this) }.getOrNull() ?: return null
        val id = activeProfileId ?: runCatching { ProfileVault.activeId(this) }.getOrNull()
        return profiles.firstOrNull { it.id == id }
    }

    private fun activeProfileName(): String? = activeProfile()?.name

    private fun activeProtonLocation(): ProtonLocation? {
        val profile = activeProfile() ?: return null
        return protonFreeLocations.firstOrNull { location ->
            profilesForLocation(location,listOf(profile)).isNotEmpty()
        }
    }

    private fun updateVpnRuntimeProfileIdentity() {
        val profile = activeProfile()
        val location = activeProtonLocation()
        VpnRuntime.activeProfileName = profile?.name
        VpnRuntime.activeCountryName = location?.arabicName
        updateHomeProfileSummary()
    }

    private fun saveBenchmarkIfEligible(
        result: SpeedTestResult,
        startNetworkType: String?,
        finishNetworkType: String,
        startNetworkHandle: Long?,
        finishNetworkHandle: Long?,
        startTunnelGeneration: Long?,
        startedWithVpn: Boolean,
        appRoutedThroughVpnAtStart: Boolean?
    ): String {
        if (!startedWithVpn || !VpnRuntime.isUp || !isUp) {
            return "لم تُستخدم النتيجة لترشيح الدول؛ النفق لم يبقَ نشطاً طوال القياس."
        }
        if (startTunnelGeneration == null ||
            startTunnelGeneration != VpnRuntime.lifecycle.snapshot().generation
        ) {
            return "لم تُستخدم النتيجة؛ تغيّرت دورة حياة النفق أثناء القياس."
        }
        if (appRoutedThroughVpnAtStart != true || currentAppVpnRoutingStatus() != true) {
            return "لم تُستخدم النتيجة؛ تعذّر إثبات أن تطبيق MAHMOOD VPN نفسه مرّ عبر النفق."
        }
        if (startNetworkHandle == null || finishNetworkHandle == null ||
            startNetworkHandle != finishNetworkHandle
        ) {
            return "اكتمل الاختبار، لكن الشبكة الأساسية تغيّرت أو تعذّر التحقق من هويتها؛ لم نستخدمه للتوصية."
        }
        if (startNetworkType == null ||
            startNetworkType !in setOf("wifi", "mobile", "ethernet") ||
            finishNetworkType !in setOf("wifi", "mobile", "ethernet")
        ) {
            return "لم تُستخدم النتيجة؛ نوع شبكة الوصول غير محدد بما يكفي لبناء مقارنة موثوقة."
        }
        if (startNetworkType != finishNetworkType) {
            return "اكتمل الاختبار، لكن تغيّر نوع الشبكة أثناء القياس؛ لم نستخدمه للتوصية."
        }
        if (result.successfulProbes < 5) {
            return "القياس غير مستقر: نجحت ${result.successfulProbes} من ${result.totalProbes} مجسات فقط؛ لم نستخدمه للتوصية."
        }
        val config = VpnRuntime.activeConfig
            ?: return "لم تُحفظ النتيجة؛ تعذّر تحديد إعداد النفق النشط."
        val allowedRoutes = config.getPeers().flatMap { it.getAllowedIps() }
            .map { it.toString() }.toSet()
        val fullIpv4 = "0.0.0.0/0" in allowedRoutes
        val fullIpv6 = "::/0" in allowedRoutes
        if (!fullIpv4 || !fullIpv6) {
            return "لم تُحفظ النتيجة؛ يلزم توجيه IPv4 وIPv6 كاملاً عبر VPN لضمان مسار الاختبار."
        }
        val location = activeProtonLocation()
            ?: return "لم تُحفظ النتيجة؛ الملف النشط غير مصنّف ضمن دول Proton."
        val networkType = finishNetworkType
        return try {
            CountryBenchmarkStore.save(this,CountryBenchmark(
                countryCode = location.countryCode,
                countryName = location.arabicName,
                latencyMs = result.latencyMs,
                downloadMbps = result.downloadMbps,
                uploadMbps = result.uploadMbps,
                measuredAtMs = System.currentTimeMillis(),
                networkType = networkType,
                jitterMs = result.jitterMs,
                failedProbePercent = result.failedProbePercent,
                successfulProbes = result.successfulProbes
            ))
            val qualityCount = CountryBenchmarkStore.recent(this,networkType)
                .count { it.jitterMs != null && it.failedProbePercent != null && it.successfulProbes != null }
            if (qualityCount >= 2) {
                "تم تحديث الترشيح بنتيجة ${location.arabicName}؛ أصبح لدينا قياسا جودة على الأقل على ${networkTypeLabel(networkType)}."
            } else {
                "حُفظ قياس ${location.arabicName}. اختبر دولة أخرى للحصول على ترشيح جودة فعلي."
            }
        } catch (_: Exception) {
            "اكتمل الاختبار، لكن تعذّر حفظ القياس للتوصية."
        }
    }

    private fun buildRecommendationCard(): View {
        val networkType = currentUnderlyingNetworkSnapshot()?.type
            ?.takeIf { it in setOf("wifi", "mobile", "ethernet") }
        val recent = networkType?.let { CountryBenchmarkStore.recent(this,it) }.orEmpty()
        val qualityRecent = recent.filter {
            it.jitterMs != null && it.failedProbePercent != null && it.successfulProbes != null
        }
        val best = networkType?.let { CountryBenchmarkStore.best(this,it) }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF173641.toInt(),0xFF102530.toInt())
            ).apply {
                cornerRadius = dp(19).toFloat()
                setStroke(dp(1),0xFF39717A.toInt())
            }
            setPadding(dp(15),dp(14),dp(15),dp(14))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        head.addView(makeText("ترشيح مبني على قياسك",13,silver,true),
            LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
        head.addView(makeText("LIVE DATA",8,cyan,true).apply {
            letterSpacing = .08f
            background = rounded(0xFF153C45.toInt(),20,0xFF39717A.toInt())
            setPadding(dp(8),dp(5),dp(8),dp(5))
        })
        card.addView(head,matchWrap())
        if (networkType == null) {
            card.addView(makeText(
                "لا يمكن التحقق من شبكة الوصول الفعلية حالياً. لم نعرض ترشيحاً حتى لا نقارن قياسات من مسارات غير مؤكدة.",
                10,muted,false
            ).apply { setPadding(0,dp(10),0,0) },matchWrap())
            return card
        }
        if (best != null) {
            val location = protonFreeLocations.firstOrNull { it.countryCode == best.countryCode }
            card.addView(makeText(
                "${location?.flag ?: "🌐"}  ${best.countryName}",20,silver,true
            ).apply { setPadding(0,dp(9),0,dp(3)) },matchWrap())
            card.addView(makeText(
                "تنزيل ${String.format(Locale.US,"%.1f",best.downloadMbps)} Mbps  ·  ${String.format(Locale.US,"%.0f",best.latencyMs)} ms",
                10,0xFFB8D7D9.toInt(),true
            ),matchWrap())
            card.addView(makeText(
                "مقارنة جودة من ${qualityRecent.size} قياسات دول على ${networkTypeLabel(networkType)}. الترتيب حسب فشل مجسات HTTP ثم التذبذب وزمن الاستجابة والتنزيل.",
                9,muted,false
            ).apply { setPadding(0,dp(5),0,0) },matchWrap())
            val choose = TextView(this).apply {
                text = "عرض الدولة الموصى بها"
                textSize = 10f
                typeface = Typeface.create("sans-serif",Typeface.BOLD)
                setTextColor(cyan)
                gravity = Gravity.CENTER
                minimumHeight = dp(38)
                background = rounded(0xFF102B35.toInt(),11,0xFF39717A.toInt())
                setOnClickListener {
                    if (location != null) chooseProtonLocation(location)
                }
            }
            card.addView(choose,matchWrap().apply { topMargin = dp(9) })
        } else {
            card.addView(makeText("لا يوجد ترشيح موثوق بعد",15,silver,true)
                .apply { setPadding(0,dp(10),0,dp(3)) },matchWrap())
            val missing = (2 - qualityRecent.map { it.countryCode }.distinct().size).coerceAtLeast(1)
            card.addView(makeText(
                "اختبر ${missing} دولة أخرى على ${networkTypeLabel(networkType)}. يلزم نجاح خمسة مجسات HTTP على الأقل مع ثبات المسار والنفق وتوجيه IPv4 وIPv6 كاملاً. صلاحية القياس 7 أيام.",
                9,muted,false
            ),matchWrap())
        }
        return card
    }

    private fun buildCountryGrid(): View {
        val profiles = runCatching { ProfileVault.list(this) }.getOrNull().orEmpty()
        val selectedId = activeProfileId ?: runCatching { ProfileVault.activeId(this) }.getOrNull()
        val activeLocation = activeProtonLocation()
        val networkType = currentUnderlyingNetworkSnapshot()?.type
            ?.takeIf { it in setOf("wifi", "mobile", "ethernet") }
        val recommendation = networkType?.let { CountryBenchmarkStore.best(this,it) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        protonFreeLocations.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            pair.forEachIndexed { index,location ->
                val matching = profilesForLocation(location,profiles)
                val ready = matching.isNotEmpty()
                val selected = matching.any { it.id == selectedId }
                val connected = VpnRuntime.isUp &&
                    activeLocation?.countryCode == location.countryCode
                val benchmark = networkType?.let {
                    CountryBenchmarkStore.forCountry(this@MainActivity,location.countryCode,it)
                }
                val recommended = recommendation?.countryCode == location.countryCode
                row.addView(
                    buildCountryTile(location,matching.size,ready,selected,connected,recommended,benchmark),
                    LinearLayout.LayoutParams(0,dp(122),1f)
                )
                if (index == 0) row.addView(View(this),LinearLayout.LayoutParams(dp(8),1))
            }
            if (pair.size == 1) row.addView(View(this),LinearLayout.LayoutParams(0,1,1f))
            column.addView(row,matchWrap().apply { topMargin = dp(8) })
        }
        return column
    }

    private fun buildCountryTile(
        location: ProtonLocation,
        profileCount: Int,
        ready: Boolean,
        selected: Boolean,
        connected: Boolean,
        recommended: Boolean,
        benchmark: CountryBenchmark?
    ): View {
        val border = when {
            connected -> 0xFF65D7B3.toInt()
            recommended -> 0xFF79C8D5.toInt()
            selected -> 0xFF4E8793.toInt()
            ready -> 0xFF365966.toInt()
            else -> 0xFF273C4C.toInt()
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    if (connected) 0xFF173B39.toInt()
                    else if (ready) 0xFF142A35.toInt()
                    else 0xFF101E2A.toInt(),
                    0xFF0C1823.toInt()
                )
            ).apply {
                cornerRadius = dp(16).toFloat()
                setStroke(dp(if (connected) 2 else 1),border)
            }
            setPadding(dp(10),dp(9),dp(10),dp(8))
            isClickable = true
            isFocusable = true
            val rippleValue = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, rippleValue, true)
            if (rippleValue.resourceId != 0) foreground = getDrawable(rippleValue.resourceId)

            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            addView(top,matchWrap())
            top.addView(makeText(location.flag,20,silver,true),
                LinearLayout.LayoutParams(dp(28),dp(28)))
            val title = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6),0,0,0)
                addView(makeText(location.arabicName,11,silver,true))
                addView(makeText(location.countryCode,8,muted,true).apply {
                    letterSpacing = .12f
                    setPadding(0,dp(2),0,0)
                })
            }
            top.addView(title,LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
            top.addView(makeText(if (ready) "✓" else "＋",15,
                if (ready) 0xFF79D8B5.toInt() else muted,true).apply {
                gravity = Gravity.CENTER
                background = rounded(
                    if (ready) 0xFF173A35.toInt() else 0xFF182A36.toInt(),
                    20,
                    if (ready) 0xFF397B68.toInt() else 0xFF304758.toInt()
                )
                setPadding(dp(7),dp(3),dp(7),dp(3))
                contentDescription = if (ready) "ملف محفوظ" else "إضافة ملف"
            },LinearLayout.LayoutParams(dp(29),dp(29)))

            val status = when {
                connected -> "متصل الآن"
                selected -> "الملف محدد"
                ready -> if (profileCount == 1) "ملف جاهز" else "${profileCount} ملفات"
                else -> "إضافة مفتاح"
            }
            addView(makeText(status,9,
                if (connected) 0xFF79D8B5.toInt() else if (ready) cyan else muted,true
            ).apply { setPadding(0,dp(7),0,0) },matchWrap())
            if (recommended) {
                addView(makeText("★ موصى بها حسب جودة القياس",8,0xFFE7C98E.toInt(),true)
                    .apply { setPadding(0,dp(3),0,0) },matchWrap())
            }
            if (benchmark != null) {
                val hasQuality = benchmark.jitterMs != null &&
                    benchmark.failedProbePercent != null &&
                    benchmark.successfulProbes != null
                val summary = if (hasQuality) {
                    "${String.format(Locale.US,"%.1f",benchmark.downloadMbps)} Mbps · " +
                        "${String.format(Locale.US,"%.0f",benchmark.latencyMs)} ms\n" +
                        "تذبذب ${String.format(Locale.US,"%.1f",benchmark.jitterMs!!)} ms · " +
                        "فشل HTTP ${String.format(Locale.US,"%.0f",benchmark.failedProbePercent!!)}%"
                } else {
                    "قياس سابق: ${String.format(Locale.US,"%.1f",benchmark.downloadMbps)} Mbps · " +
                        "${String.format(Locale.US,"%.0f",benchmark.latencyMs)} ms"
                }
                addView(makeText(summary,8,muted,false)
                    .apply { setPadding(0,dp(3),0,0) },matchWrap())
            }
            contentDescription = "${location.arabicName}, ${if (ready) "ملف محفوظ" else "لا يوجد ملف"}${if (connected) ", متصل الآن" else ""}"
            setOnClickListener { chooseProtonLocation(location) }
        }
    }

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
                        if (matching.isNullOrEmpty()) 0xFF10263C.toInt() else 0xFF173B46.toInt(),
                        12,
                        if (matching.isNullOrEmpty()) 0xFF2A4652.toInt() else 0xFF438D98.toInt()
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
                "اختر دولة لإضافة إعدادها بصورة QR أو بلصق النص. يُحفظ الإعداد مشفّراً على جهازك. " +
                    "توفر الدول يعتمد على حساب Proton؛ اسم الدولة لا يثبت موقع الخروج. تحقّق من IP.",
                10, 0xFFE7C98E.toInt(), false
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
            background = rounded(0xFF0D2035.toInt(), 17, 0xFF2A4051.toInt())
            setPadding(dp(13), dp(12), dp(13), dp(12))
            addView(makeText(eyebrow, 8, 0xFF79C8D5.toInt(), true).apply {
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
            background = rounded(0xFF241F2C.toInt(), 17, 0xFF5C464F.toInt())
            setPadding(dp(15), dp(14), dp(15), dp(14))
        }
        notice.addView(makeText("تنبيه أمني مهم", 12, 0xFFF0BCC3.toInt(), true))
        notice.addView(
            makeText(
                "حالة النفق لا تثبت هوية الخادم أو موقع IP. تكامل CYBER غير مفعّل في هذا الإصدار.",
                10, 0xFFC0B1B8.toInt(), false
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
            tunnelState.text = "متصل"
            tunnelState.setTextColor(Color.rgb(103, 211, 176))
            shieldView.setConnected(true)
            if (handshakeState.text == "بانتظار البيانات") handshakeState.text = "جارٍ الرصد"
            if (!wasUp) scheduleHandshakeCheck()
        } else {
            if (!isDisconnecting) isStarting = false
            val waitingForRecovery = VpnRuntime.lifecycle.canAttemptRecovery() && isAutoReconnectEnabled()
            tunnelState.text = when {
                isDisconnecting -> "جارٍ قطع الاتصال…"
                waitingForRecovery -> "انقطع الاتصال · بانتظار الشبكة"
                else -> "غير متصل"
            }
            tunnelState.setTextColor(if (isDisconnecting || waitingForRecovery) cyan else silver)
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
            if (!isDisconnecting) {
                handshakeState.text = if (waitingForRecovery) {
                    "ستبدأ محاولة الاستعادة عند عودة الشبكة"
                } else {
                    "بانتظار البيانات"
                }
            }
            if (waitingForRecovery && isActivityResumed) scheduleRecoveryRetry()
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
        updateHomeProfileSummary()
        refreshCountryTabIfVisible()
    }

    private fun refreshActions() {
        if (!::primaryAction.isInitialized || !::primaryActionTitle.isInitialized) return

        when {
            isProfileEditInProgress -> {
                primaryActionTitle.text = "جارٍ حفظ إعدادات الاتصال…"
                primaryAction.alpha = .72f
                primaryAction.isEnabled = false
            }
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
                primaryActionTitle.text = "اتصال الآن"
                primaryAction.alpha = 1f
                primaryAction.isEnabled = true
            }
            else -> {
                primaryActionTitle.text = "أضف إعداداً للاتصال"
                primaryAction.alpha = 1f
                primaryAction.isEnabled = true
            }
        }
    }

    private fun requestConnect() {
        if (isProfileEditInProgress) {
            Toast.makeText(this, "انتظر انتهاء حفظ إعدادات الاتصال.", Toast.LENGTH_LONG).show()
            return
        }
        if (isStarting || isDisconnecting || isUp) return
        if (pendingConfig == null) {
            Toast.makeText(this, "أضف ملف WireGuard أولاً", Toast.LENGTH_SHORT).show()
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

    private fun startTunnel(recovery: Boolean = false) {
        if (isProfileEditInProgress) {
            Toast.makeText(this, "انتظر انتهاء حفظ إعدادات الاتصال.", Toast.LENGTH_LONG).show()
            return
        }
        val parsed = pendingConfig
        if (parsed == null) {
            Toast.makeText(this, "أضف ملف WireGuard أولاً", Toast.LENGTH_SHORT).show()
            return
        }
        if (recovery && !hasValidatedUnderlyingNetwork()) return

        val operationToken = if (recovery) {
            VpnRuntime.lifecycle.beginRecoveryConnect()
        } else {
            VpnRuntime.lifecycle.beginUserConnect()
        } ?: return

        updateVpnRuntimeProfileIdentity()
        isStarting = true
        tunnelState.text = "جارٍ الاتصال…"
        tunnelState.setTextColor(cyan)
        refreshActions()

        executor.execute {
            try {
                VpnRuntime.activeConfig = parsed
                val state = VpnRuntime.backend(applicationContext)
                    .setState(VpnRuntime.tunnel, Tunnel.State.UP, parsed)
                check(state == Tunnel.State.UP) { "WireGuard did not enter UP state" }
                VpnRuntime.lifecycle.completeConnect(operationToken)
                VpnRuntime.isUp = true

                runOnUiThread {
                    cancelRecoveryRetry()
                    isStarting = false
                    isUp = true
                    configState.text = "الإعداد محفوظ ومشفّر؛ جاهز لإعادة الاتصال"
                    configState.setTextColor(cyan)
                    tunnelState.text = "متصل"
                    tunnelState.setTextColor(cyan)
                    shieldView.setConnected(true)
                    handshakeState.text = "جارٍ الرصد"
                    refreshActions()
                    scheduleHandshakeCheck()
                    updateHomeProfileSummary()
                    val connectedLabel = VpnRuntime.activeCountryName ?: VpnRuntime.activeProfileName
                    Toast.makeText(
                        this,
                        if (connectedLabel != null) "تم الاتصال عبر ملف $connectedLabel" else "تم اتصال WireGuard",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshCountryTabIfVisible()
                }
            } catch (_: Exception) {
                VpnRuntime.lifecycle.failConnect(
                    operationToken,
                    VpnRuntime.isUp,
                    wasRecoveryAttempt = recovery
                )
                if (!VpnRuntime.isUp) {
                    VpnRuntime.activeConfig = null
                    VpnRuntime.activeCountryName = null
                    applicationContext.stopService(Intent(applicationContext, VpnNotificationService::class.java))
                }
                runOnUiThread {
                    isStarting = false
                    isUp = VpnRuntime.isUp
                    if (isUp) {
                        tunnelState.text = "متصل"
                        tunnelState.setTextColor(Color.rgb(103, 211, 176))
                        configState.text = "النفق ما زال نشطاً؛ تعذّر تأكيد اكتمال العملية"
                        configState.setTextColor(cyan)
                    } else if (recovery && VpnRuntime.lifecycle.canAttemptRecovery()) {
                        tunnelState.text = "تعذّرت الاستعادة · إعادة المحاولة"
                        tunnelState.setTextColor(cyan)
                        configState.text = "سيُعاد اختبار النفق على الشبكة المتاحة ضمن ثلاث محاولات كحد أقصى"
                        configState.setTextColor(cyan)
                    } else {
                        tunnelState.text = "تعذّر تشغيل النفق"
                        tunnelState.setTextColor(danger)
                        configState.text = "فشل التشغيل؛ تحقق من الملف وصلاحية VPN"
                        configState.setTextColor(danger)
                    }
                    shieldView.setConnected(isUp)
                    refreshActions()
                    if (recovery && VpnRuntime.lifecycle.canAttemptRecovery()) {
                        scheduleRecoveryRetry()
                        val attempt = VpnRuntime.lifecycle.snapshot().recoveryAttempts
                        handshakeState.text = "فشلت المحاولة $attempt؛ ستُجرّب الاستعادة مجدداً"
                    }
                    Toast.makeText(
                        this,
                        if (isUp) "النفق ما زال متصلاً" else if (recovery && VpnRuntime.lifecycle.canAttemptRecovery()) {
                            "تعذّرت الاستعادة؛ ستُجرّب محاولة محدودة أخرى"
                        } else {
                            "فشل تشغيل نفق WireGuard"
                        },
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun disconnectTunnel() {
        if (!isUp || isDisconnecting) return
        cancelRecoveryRetry()
        val operationToken = VpnRuntime.lifecycle.beginManualDisconnect() ?: return

        isDisconnecting = true
        tunnelState.text = "جارٍ قطع الاتصال…"
        tunnelState.setTextColor(cyan)
        refreshActions()

        executor.execute {
            try {
                val state = VpnRuntime.backend(applicationContext)
                    .setState(VpnRuntime.tunnel, Tunnel.State.DOWN, null)
                check(state == Tunnel.State.DOWN) { "WireGuard did not enter DOWN state" }
                VpnRuntime.lifecycle.completeDisconnect(operationToken)
                VpnRuntime.isUp = false
                VpnRuntime.activeConfig = null
                VpnRuntime.activeCountryName = null
                applicationContext.stopService(Intent(applicationContext, VpnNotificationService::class.java))
                runOnUiThread {
                    isDisconnecting = false
                    isStarting = false
                    isUp = false
                    configState.text = "تم قطع الاتصال؛ إعدادك محفوظ وجاهز لإعادة الاتصال"
                    configState.setTextColor(muted)
                    tunnelState.text = "غير متصل"
                    tunnelState.setTextColor(silver)
                    handshakeState.text = "بانتظار البيانات"
                    shieldView.setConnected(false)
                    refreshActions()
                }
            } catch (_: Exception) {
                VpnRuntime.lifecycle.failDisconnect(operationToken, VpnRuntime.isUp)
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
        if (isProfileEditInProgress) {
            Toast.makeText(this, "انتظر انتهاء حفظ إعداد الملف الحالي.", Toast.LENGTH_LONG).show()
            return false
        }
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
            .setMessage("اختر طريقة إضافة ملف WireGuard لهذه الدولة: صورة QR أو لصق النص الذي نزّلته من Proton.")
            .setPositiveButton("صورة QR") { _, _ -> chooseCountryQrImage(location) }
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
            Toast.makeText(this, "تعذّر فتح الاستديو لصورة QR", Toast.LENGTH_LONG).show()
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
            .setTitle("لصق ملف WireGuard — ${location.arabicName}")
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
                runOnUiThread { confirmCountryProfileDestination(location, parsed, rawText) }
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
                runOnUiThread { confirmCountryProfileDestination(location, parsed, qrText) }
            } catch (error: Exception) {
                runOnUiThread {
                    pendingCountryQrLocation = null
                    showImportFailure(importErrorMessage(error, fromQr = true))
                }
            }
        }
    }


    /**
     * Detect a Proton server country only from explicit server metadata:
     * e.g. "# SG#1234", "# NL-FREE#70", or a Proton server hostname.
     * An IP-only Endpoint is deliberately inconclusive; never geolocate it
     * remotely or guess from the user-selected country / filename.
     */
    private fun detectProtonServerCountry(rawText: String): ProtonLocation? {
        val supportedCodes = protonFreeLocations.map { it.countryCode }.toSet()
        val code = CountryProfileDetector.detectCountryCode(rawText, supportedCodes) ?: return null
        return protonFreeLocations.firstOrNull { it.countryCode == code }
    }
    private fun confirmCountryProfileDestination(
        selected: ProtonLocation,
        parsed: Config,
        rawText: String
    ) {
        val detected = detectProtonServerCountry(rawText)
        if (detected == null || detected.countryCode == selected.countryCode) {
            saveCountryProfile(selected, parsed)
            return
        }
        if (!allowProfileImport()) return
        AlertDialog.Builder(this)
            .setTitle("اختلاف الدولة")
            .setMessage(
                "هذا الملف يبدو مخصصاً لدولة ${detected.arabicName}، وليس ${selected.arabicName}. " +
                    "هل تريد حفظه ضمن دولة ${detected.arabicName} بدلاً من الدولة التي اخترتها؟"
            )
            .setPositiveButton("نعم، انقله إلى ${detected.arabicName}") { _, _ ->
                if (allowProfileImport()) {
                    saveCountryProfile(detected, parsed)
                    showTab(TAB_COUNTRIES, true)
                }
            }
            .setNegativeButton("إلغاء") { _, _ ->
                pendingCountryQrLocation = null
                configState.text = "تم إلغاء استيراد الملف"
                configState.setTextColor(muted)
            }
            .setOnCancelListener {
                pendingCountryQrLocation = null
            }
            .show()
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
            updateVpnRuntimeProfileIdentity()
            pendingCountryQrLocation = null
            configState.text = "${location.englishName} • محفوظ ومشفّر"
            configState.setTextColor(cyan)
            handshakeState.text = "جاهز بعد اختيار الدولة"
            handshakeState.setTextColor(muted)
            refreshActions()
            refreshNetworkDiagnostics()
            refreshCountryTabIfVisible()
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
                runOnUiThread { applyImportedConfig(parsed, "تم إضافة ملف WireGuard محلياً") }
            } catch (error: Exception) {
                val message = if (error.message?.contains("exceeds 256 KiB", ignoreCase = true) == true) {
                    "حجم ملف الإعداد يتجاوز 256 كيلوبايت"
                } else {
                    "الملف لا يحتوي ملف WireGuard صالحاً"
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
            Toast.makeText(this, "يمكن إضافة 20 ملفاً كحد أقصى في الدفعة الواحدة", Toast.LENGTH_LONG).show()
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
                        updateVpnRuntimeProfileIdentity()
                        pendingImportName = null
                        configState.text = saved.size.toString() + " ملفات محفوظة ومشفّرة"
                        configState.setTextColor(cyan)
                        handshakeState.text = "جاهز بعد اختيار الدولة"
                        handshakeState.setTextColor(muted)
                        refreshActions()
                        refreshNetworkDiagnostics()
                        refreshCountryTabIfVisible()
                        Toast.makeText(this, "تم إضافة " + saved.size + " ملفات وحفظها مشفّرة", Toast.LENGTH_LONG).show()
                    } catch (_: Exception) {
                        pendingImportName = null
                        Toast.makeText(this, "فشل حفظ الدفعة؛ لم تُعتمد أي ملفات جديدة", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    pendingImportName = null
                    showImportFailure("تعذّر إضافة الدفعة: يوجد ملف غير صالح أو تجاوزت الملفات حدود التخزين. لم تُحفظ الدفعة.")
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
                runOnUiThread { applyImportedConfig(parsed, "تم إضافة ملف WireGuard من QR محلياً") }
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
                runOnUiThread { applyImportedConfig(parsed, "تم إضافة ملف WireGuard من صورة QR محلياً") }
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
                    updateVpnRuntimeProfileIdentity()
                    // Remove the old single-profile copy only after the new encrypted
                    // record has been written and successfully decrypted.
                    runCatching { ConfigVault.clear(this, deleteKey = true) }
                    configState.text = saved.name + " • محفوظ ومشفّر"
                    configState.setTextColor(cyan)
                    handshakeState.text = "جاهز بعد الاتصال"
                    handshakeState.setTextColor(muted)
                    refreshActions()
                    refreshNetworkDiagnostics()
                    refreshCountryTabIfVisible()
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
            updateVpnRuntimeProfileIdentity()
            val parsed = Config.parse(ByteArrayInputStream(selected.configText.toByteArray(Charsets.UTF_8)))
            require(parsed.getPeers().isNotEmpty())
            pendingConfig = parsed
            configState.text = selected.name + " • محفوظ ومشفّر"
            configState.setTextColor(cyan)
            handshakeState.text = "جاهز بعد الاتصال"
            refreshActions()
            updateHomeProfileSummary()
            refreshCountryTabIfVisible()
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
            is InvalidQrPayloadException -> "هذا الرمز لا يحتوي ملف WireGuard صالحاً"
            is NotFoundException -> "لم نعثر على رمز QR صالح في الصورة"
            else -> if (fromQr) {
                "تعذّر قراءة QR؛ استخدم صورة أو رمزاً أوضح يحتوي ملف WireGuard"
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


        if (requestCode == EXPORT_BACKUP_REQUEST) {
            val uri = if (resultCode == RESULT_OK) data?.data else null
            if (uri == null) {
                pendingBackupBytes?.fill(0)
                pendingBackupBytes = null
                return
            }
            writeEncryptedBackup(uri)
            return
        }
        if (requestCode == RESTORE_BACKUP_REQUEST) {
            val uri = if (resultCode == RESULT_OK) data?.data else null
            val passphrase = pendingRestorePassphrase
            pendingRestorePassphrase = null
            if (uri == null || passphrase == null) {
                passphrase?.fill('\u0000')
                return
            }
            restoreEncryptedBackup(uri, passphrase)
            return
        }
        if (requestCode == APP_LOCK_REQUEST) {
            isUnlockPromptActive = false
            if (resultCode == RESULT_OK) {
                backgroundedAtMs = null
                if (!hasEnteredApp) buildScreen()
                VpnRuntime.stateListener = tunnelStateListener
                if (::tunnelState.isInitialized) {
                    applyTunnelState(if (VpnRuntime.isUp) Tunnel.State.UP else Tunnel.State.DOWN)
                }
                if (::shieldView.isInitialized) shieldView.resumeAnimation()
                if (VpnRuntime.isUp && ::handshakeState.isInitialized) scheduleHandshakeCheck()
                registerAutoReconnectMonitor()
            } else {
                finish()
            }
            return
        }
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
                Toast.makeText(this, "لم يتم صورة QR", Toast.LENGTH_SHORT).show()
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
        pendingBackupBytes?.fill(0)
        pendingBackupBytes = null
        pendingRestorePassphrase?.fill('\u0000')
        pendingRestorePassphrase = null
        handler.removeCallbacks(handshakePoll)
        if (VpnRuntime.stateListener === tunnelStateListener) {
            VpnRuntime.stateListener = null
        }
        // The VPN belongs to GoBackend's VpnService, not to this Activity.
        pendingConfig = null
        executor.shutdown()
        speedTestExecutor.shutdownNow()
        cancelRecoveryRetry()
        super.onDestroy()
    }


    private fun buildSecurityPage(): View {
        val (scroll, page) = createPage()
        page.addView(buildPageHeading("مركز الأمان", "حماية الجهاز والنفق — بإعدادات قابلة للتحقق."), matchWrap())
        page.addView(makeSecurityCard("قفل التطبيق",
            if (isAppLockEnabled()) "مفعّل • تحقق عند التشغيل وبعد 30 ثانية بالخلفية" else "متوقف • فعّله لحماية فتح التطبيق",
            "تفعيل / إيقاف") { toggleAppLock() }, matchWrap().apply { topMargin = dp(16) })
        page.addView(makeSecurityCard("استعادة النفق بعد انقطاع غير متوقع",
            if (isAutoReconnectEnabled()) "مفعّلة أثناء بقاء التطبيق في الواجهة؛ تعالج الانقطاع غير المتوقع فقط" else "متوقفة",
            "تغيير") { toggleAutoReconnect() }, matchWrap().apply { topMargin = dp(9) })
        page.addView(makeSecurityCard("Always-on VPN و Lockdown",
            "إعدادات النظام هي التي تفرض منع المرور خارج VPN. لا يستطيع التطبيق تفعيل Lockdown بصمت.",
            "فتح إعدادات VPN") { openSystemVpnSettings() }, matchWrap().apply { topMargin = dp(9) })

        val ipCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF102536.toInt(), 18, 0xFF31566A.toInt())
            setPadding(dp(15), dp(14), dp(15), dp(14))
        }
        ipCard.addView(makeText("مقارنة عنوان الخروج", 14, silver, true), matchWrap())
        ipCard.addView(makeText(
            "سجّل عنوانك قبل VPN ثم افحصه بعد الاتصال. هذه مقارنة IP عام فقط وليست اختبار DNS leak كاملاً.",
            10, muted, false
        ).apply { setPadding(0, dp(6), 0, dp(10)) }, matchWrap())
        ipCheckStatus = makeText("لم تُجرَ مقارنة بعد.", 10, 0xFFB8D7D9.toInt(), true)
        ipCard.addView(ipCheckStatus!!, matchWrap())
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        buttons.addView(makeSecurityAction("تسجيل الأساس") { captureBaselineIp() },
            LinearLayout.LayoutParams(0, dp(45), 1f))
        buttons.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
        buttons.addView(makeSecurityAction("فحص الآن") { compareExitIp() },
            LinearLayout.LayoutParams(0, dp(45), 1f))
        ipCard.addView(buttons, matchWrap().apply { topMargin = dp(10) })
        page.addView(ipCard, matchWrap().apply { topMargin = dp(12) })

        page.addView(makeSecurityCard("تقسيم التطبيقات (Split Tunneling)",
            "اختر التطبيقات التي تمر عبر النفق أو تستثنيها. يتطلب قطع الاتصال لتعديل الملف.",
            "إدارة التطبيقات") { chooseSplitTunnelMode() }, matchWrap().apply { topMargin = dp(9) })
        page.addView(makeSecurityCard("ضبط MTU",
            "قيم WireGuard يدوية مع خيار Auto. بعد التغيير أعد الاتصال وقارن السرعة والاستقرار.",
            "ضبط MTU") { chooseMtuPreset() }, matchWrap().apply { topMargin = dp(9) })
        page.addView(makeSecurityCard("اختبار DNS Leak",
            "يرصد خوادم DNS التي أجابت عن أسماء اختبار فريدة. يتطلب اتصال VPN وموافقتك على إرسال استعلامات إلى dnsleak.dev.",
            "تشغيل الاختبار") { confirmDnsLeakTest() }, matchWrap().apply { topMargin = dp(9) })
        dnsLeakStatus = makeText("لم يُجرَ اختبار DNS بعد.", 10, 0xFFB8D7D9.toInt(), false)
        page.addView(dnsLeakStatus!!, matchWrap().apply {
            topMargin = dp(8); leftMargin = dp(4); rightMargin = dp(4)
        })
        page.addView(makeSecurityCard("نسخة احتياطية مشفّرة",
            "تصدير أو استعادة جميع ملفات WireGuard بكلمة مرور مستقلة؛ لا يتم تصدير مفتاح Android Keystore.",
            "نسخ / استعادة") { showBackupActions() }, matchWrap().apply { topMargin = dp(9) })
        page.addView(makeSecurityCard("التوجيه و DNS و MTU",
            "عرض إعدادات الملف لا يثبت عدم وجود تسرب. راجع صفحة الأداء للتفاصيل.",
            "فتح التشخيص") { showTab(TAB_DIAGNOSTICS) }, matchWrap().apply { topMargin = dp(9) })
        page.addView(makeText(
            "Kill Switch النهائي: فعّل Always-on VPN لهذا التطبيق ثم خيار Android «Block connections without VPN». تحقّق منه يدوياً في إعدادات النظام.",
            10, 0xFFE7C98E.toInt(), false
        ).apply { setPadding(dp(4), dp(14), dp(4), 0) }, matchWrap())
        return scroll
    }

    private fun makeSecurityCard(title: String, description: String, actionLabel: String, action: () -> Unit): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = rounded(0xFF0D2030.toInt(), 16, 0xFF29485C.toInt())
            setPadding(dp(13), dp(12), dp(13), dp(12))
            val copy = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(makeText(title, 12, silver, true))
                addView(makeText(description, 9, muted, false).apply { setPadding(0, dp(4), 0, 0) })
            }
            addView(copy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(makeText(actionLabel, 9, cyan, true).apply {
                gravity = Gravity.CENTER
                background = rounded(0xFF153342.toInt(), 10, 0xFF376574.toInt())
                setPadding(dp(9), dp(9), dp(9), dp(9))
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
            })
        }
    }

    private fun makeSecurityAction(label: String, action: () -> Unit): View =
        makeText(label, 10, cyan, true).apply {
            gravity = Gravity.CENTER
            background = rounded(0xFF153342.toInt(), 11, 0xFF376574.toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }

    private fun securityPrefs() = getSharedPreferences(SECURITY_PREFERENCES, Context.MODE_PRIVATE)
    private fun isAppLockEnabled() = securityPrefs().getBoolean("app_lock", false)
    private fun isAutoReconnectEnabled() = securityPrefs().getBoolean("auto_reconnect", false)

    private fun requestAppUnlock(): Boolean {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!keyguard.isDeviceSecure) {
            securityPrefs().edit().putBoolean("app_lock", false).apply()
            Toast.makeText(this, "قفل الشاشة غير مضبوط؛ أوقفنا قفل التطبيق بأمان.", Toast.LENGTH_LONG).show()
            return true
        }
        val intent = keyguard.createConfirmDeviceCredentialIntent(
            "فتح MAHMOOD VPN", "أكد هويتك للوصول إلى ملفات الاتصال."
        )
        if (intent == null) {
            Toast.makeText(this, "تعذّر فتح تحقق قفل الجهاز؛ لم نعرض بيانات التطبيق.", Toast.LENGTH_LONG).show()
            finish()
            return false
        }
        isUnlockPromptActive = true
        try {
            startActivityForResult(intent, APP_LOCK_REQUEST)
        } catch (_: Exception) {
            isUnlockPromptActive = false
            Toast.makeText(this, "تعذّر فتح شاشة التحقق.", Toast.LENGTH_LONG).show()
            finish()
        }
        return false
    }

    private fun toggleAppLock() {
        if (isAppLockEnabled()) {
            securityPrefs().edit().putBoolean("app_lock", false).apply()
            refreshSecurityTab()
            Toast.makeText(this, "تم إيقاف قفل التطبيق.", Toast.LENGTH_SHORT).show()
            return
        }
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!keyguard.isDeviceSecure) {
            AlertDialog.Builder(this).setTitle("قفل الشاشة مطلوب")
                .setMessage("اضبط PIN أو كلمة مرور أو بصمة من إعدادات Android أولاً.")
                .setPositiveButton("إعدادات الأمان") { _, _ ->
                    startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                }.setNegativeButton("إلغاء", null).show()
            return
        }
        securityPrefs().edit().putBoolean("app_lock", true).apply()
        refreshSecurityTab()
        Toast.makeText(this, "سيُطلب تحقق الجهاز عند التشغيل أو بعد مرور 30 ثانية في الخلفية.", Toast.LENGTH_LONG).show()
    }

    private fun toggleAutoReconnect() {
        val enabled = !isAutoReconnectEnabled()
        securityPrefs().edit().putBoolean("auto_reconnect", enabled).apply()
        if (enabled) {
            registerAutoReconnectMonitor()
            if (VpnRuntime.lifecycle.canAttemptRecovery()) scheduleRecoveryRetry()
        } else {
            cancelRecoveryRetry()
            unregisterAutoReconnectMonitor()
        }
        refreshSecurityTab()
        Toast.makeText(this,
            if (enabled) "تُجرّب الاستعادة بعد هبوط غير متوقع للنفق، عند عودة شبكة صالحة والتطبيق في الواجهة."
            else "تم إيقاف الاستعادة التلقائية.", Toast.LENGTH_LONG).show()
    }

    private fun refreshSecurityTab() {
        if (::tabContentHost.isInitialized && currentTab == TAB_SECURITY) showTab(TAB_SECURITY, true)
    }

    private fun openSystemVpnSettings() {
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {
                Toast.makeText(this, "تعذّر فتح إعدادات Android.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun registerAutoReconnectMonitor() {
        if (autoReconnectCallback != null || !isAutoReconnectEnabled()) return
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = manager.getNetworkCapabilities(network) ?: return
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
                handler.post { scheduleRecoveryRetry() }
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
            autoReconnectCallback = callback
        } catch (_: Exception) {
            autoReconnectCallback = null
        }
    }

    private fun unregisterAutoReconnectMonitor() {
        val callback = autoReconnectCallback ?: return
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        runCatching { manager.unregisterNetworkCallback(callback) }
        autoReconnectCallback = null
    }

    private fun hasValidatedUnderlyingNetwork(): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun scheduleRecoveryRetry() {
        if (recoveryRetryTask != null || !isActivityResumed ||
            !isAutoReconnectEnabled() || !VpnRuntime.lifecycle.canAttemptRecovery() ||
            isStarting || isDisconnecting || isProfileEditInProgress || pendingConfig == null
        ) return

        val attempt = VpnRuntime.lifecycle.snapshot().recoveryAttempts
        val delayMs = when (attempt) {
            0 -> 1_200L
            1 -> 2_500L
            else -> 5_000L
        }
        val task = Runnable {
            recoveryRetryTask = null
            if (isActivityResumed && isAutoReconnectEnabled() &&
                VpnRuntime.lifecycle.canAttemptRecovery() && !isStarting &&
                !isDisconnecting && !isProfileEditInProgress && pendingConfig != null &&
                hasValidatedUnderlyingNetwork()
            ) {
                startTunnel(recovery = true)
            }
        }
        recoveryRetryTask = task
        handler.postDelayed(task, delayMs)
    }

    private fun cancelRecoveryRetry() {
        recoveryRetryTask?.let { handler.removeCallbacks(it) }
        recoveryRetryTask = null
    }

    private fun fetchPublicIp(ipv6: Boolean): String {
        val endpoint = if (ipv6) "https://api6.ipify.org" else "https://api.ipify.org"
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        connection.connectTimeout = 6500
        connection.readTimeout = 6500
        connection.requestMethod = "GET"
        return try {
            val value = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
            require(value.length in 2..64 && value.none { it.isWhitespace() })
            value
        } finally { connection.disconnect() }
    }

    private fun captureBaselineIp() {
        if (VpnRuntime.isUp) {
            ipCheckStatus?.text = "افصل VPN أولاً لتسجيل عنوان الشبكة الأساسية."
            return
        }
        ipCheckStatus?.text = "جارٍ جلب عنوان الشبكة الأساسية…"
        executor.execute {
            val v4 = runCatching { fetchPublicIp(false) }.getOrNull()
            val v6 = runCatching { fetchPublicIp(true) }.getOrNull()
            runOnUiThread {
                baselineIpv4 = v4
                baselineIpv6 = v6
                ipCheckStatus?.text = if (v4 == null && v6 == null)
                    "تعذّر جلب عنوان IP. افحص الإنترنت وحاول مجدداً."
                else "تم تسجيل الأساس مؤقتاً: IPv4 " + (v4 ?: "غير متاح") +
                    " • IPv6 " + (v6 ?: "غير متاح")
            }
        }
    }

    private fun currentAppVpnRoutingStatus(): Boolean? {
        val profile = runCatching { activeStoredProfile() }.getOrNull() ?: return null
        val included = interfaceOptionValues(profile.configText, "IncludedApplications")
        val excluded = interfaceOptionValues(profile.configText, "ExcludedApplications")
        return SplitTunnelRouting.isApplicationRouted(packageName, included, excluded)
    }

    private fun isCurrentAppExcludedFromVpn(): Boolean = currentAppVpnRoutingStatus() != true

    private fun compareExitIp() {
        if (VpnRuntime.isUp && isCurrentAppExcludedFromVpn()) {
            ipCheckStatus?.text = "تطبيق MAHMOOD VPN غير مثبت أنه يمر عبر النفق (مستثنى أو تعذّر التحقق). افتح فحص IP في متصفح موجّه عبر VPN."
            try {
                startActivity(Intent.createChooser(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://api.ipify.org")),
                    "اختيار متصفح يمر عبر VPN"
                ))
            } catch (_: Exception) {
                Toast.makeText(this, "تعذّر فتح فحص IP في المتصفح.", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (!VpnRuntime.isUp) {
            ipCheckStatus?.text = "اتصل عبر VPN أولاً ثم نفّذ المقارنة."
            return
        }
        if (baselineIpv4 == null && baselineIpv6 == null) {
            ipCheckStatus?.text = "سجّل عنوان الشبكة الأساسية قبل الاتصال أولاً."
            return
        }
        ipCheckStatus?.text = "جارٍ فحص عنوان الخروج عبر النفق…"
        executor.execute {
            val v4 = runCatching { fetchPublicIp(false) }.getOrNull()
            val v6 = runCatching { fetchPublicIp(true) }.getOrNull()
            runOnUiThread {
                val v4Text = when {
                    baselineIpv4 == null && v4 == null -> "IPv4 غير متاح"
                    baselineIpv4 == null -> "IPv4 متاح الآن؛ لا يوجد أساس للمقارنة"
                    v4 == null -> "تعذّر فحص IPv4"
                    v4 == baselineIpv4 -> "تحذير: IPv4 لم يتغير عن الأساس"
                    else -> "IPv4 تغيّر عن الأساس"
                }
                val v6Text = when {
                    baselineIpv6 == null && v6 == null -> "IPv6 غير متاح"
                    baselineIpv6 == null -> "IPv6 متاح الآن؛ لا يوجد أساس للمقارنة"
                    v6 == null -> "IPv6 غير متاح عبر الاختبار"
                    v6 == baselineIpv6 -> "تحذير: IPv6 لم يتغير عن الأساس"
                    else -> "IPv6 تغيّر عن الأساس"
                }
                ipCheckStatus?.text = v4Text + " • " + v6Text + ". مقارنة IP وليست شهادة منع تسرب."
            }
        }
    }


    private data class LaunchableVpnApp(val label: String, val packageName: String)

    private fun activeStoredProfile(): ProfileVault.Profile? {
        val profiles = ProfileVault.list(this)
        val active = activeProfileId ?: ProfileVault.activeId(this)
        return profiles.firstOrNull { it.id == active } ?: profiles.firstOrNull()
    }

    private fun interfaceOptionValues(configText: String, keyName: String): Set<String> {
        val lines = configText.lineSequence().toList()
        val start = lines.indexOfFirst { it.trim().equals("[Interface]", true) }
        if (start < 0) return emptySet()
        for (i in start + 1 until lines.size) {
            if (lines[i].trim().startsWith("[") && lines[i].trim().endsWith("]")) break
            val key = lines[i].substringBefore('=', "").trim()
            if (key.equals(keyName, true)) {
                return lines[i].substringAfter('=', "").split(',').map { it.trim() }
                    .filter { it.isNotBlank() }.toSet()
            }
        }
        return emptySet()
    }

    private fun chooseSplitTunnelMode() {
        if (!allowProfileImport()) return
        val profile = runCatching { activeStoredProfile() }.getOrNull()
        if (profile == null) {
            Toast.makeText(this, "احفظ ملف WireGuard أولاً.", Toast.LENGTH_LONG).show()
            return
        }
        val choices = arrayOf(
            "تمرير تطبيقات محددة فقط عبر VPN (Include)",
            "تمرير كل التطبيقات عدا المحددة (Exclude)",
            "إلغاء تقسيم التطبيقات والعودة إلى الكل"
        )
        AlertDialog.Builder(this).setTitle("طريقة تقسيم الاتصال")
            .setItems(choices) { _, which ->
                when (which) {
                    0 -> chooseAppsForSplit(profile, true)
                    1 -> chooseAppsForSplit(profile, false)
                    2 -> applyProfileEdit(included = emptySet(), excluded = emptySet())
                }
            }.setNegativeButton("إلغاء", null).show()
    }

    private fun chooseAppsForSplit(profile: ProfileVault.Profile, includeOnly: Boolean) {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(intent, 0)
            .mapNotNull { info ->
                val activity = info.activityInfo ?: return@mapNotNull null
                val pkg = activity.packageName
                if (pkg == packageName) return@mapNotNull null
                val label = runCatching { info.loadLabel(packageManager).toString() }
                    .getOrDefault(pkg).take(64)
                LaunchableVpnApp(label, pkg)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.ROOT) }
        if (apps.isEmpty()) {
            Toast.makeText(this, "لم يعثر Android على تطبيقات قابلة للاختيار.", Toast.LENGTH_LONG).show()
            return
        }
        val currentKey = if (includeOnly) "IncludedApplications" else "ExcludedApplications"
        val existing = interfaceOptionValues(profile.configText, currentKey)
        val checked = BooleanArray(apps.size) { apps[it].packageName in existing }
        val labels = apps.map { it.label + "\n" + it.packageName }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(if (includeOnly) "التطبيقات المسموح لها عبر VPN" else "التطبيقات المستثناة من VPN")
            .setMultiChoiceItems(labels, checked) { _, which, selected -> checked[which] = selected }
            .setPositiveButton("حفظ الاختيار") { _, _ ->
                val selected = apps.indices.filter { checked[it] }.map { apps[it].packageName }.toSet()
                if (includeOnly && selected.isEmpty()) {
                    Toast.makeText(this, "اختر تطبيقاً واحداً على الأقل أو ألغِ التقسيم.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (includeOnly) applyProfileEdit(included = selected, excluded = null)
                else applyProfileEdit(included = null, excluded = selected)
            }
            .setNegativeButton("إلغاء", null).show()
    }

    private fun chooseMtuPreset() {
        if (!allowProfileImport()) return
        val options = arrayOf("Auto — إزالة MTU الصريح", "1280", "1360", "1380", "1420", "1440")
        AlertDialog.Builder(this).setTitle("قيمة MTU للملف الحالي")
            .setItems(options) { _, which ->
                val value = when (which) {
                    0 -> null
                    1 -> 1280
                    2 -> 1360
                    3 -> 1380
                    4 -> 1420
                    else -> 1440
                }
                applyProfileEdit(mtu = value, updateMtu = true)
            }.setNegativeButton("إلغاء", null).show()
    }

    private fun applyProfileEdit(
        included: Set<String>? = null,
        excluded: Set<String>? = null,
        mtu: Int? = null,
        updateMtu: Boolean = false
    ) {
        if (!allowProfileImport() || isProfileEditInProgress) return
        isProfileEditInProgress = true
        refreshActions()
        executor.execute {
            try {
                val profile = activeStoredProfile() ?: throw IOException("No saved profile")
                val updated = WireGuardProfileEditor.update(
                    profile.configText,
                    includedApplications = included,
                    excludedApplications = excluded,
                    mtu = mtu,
                    updateMtu = updateMtu
                )
                val parsed = Config.parse(ByteArrayInputStream(updated.toByteArray(Charsets.UTF_8)))
                require(parsed.getPeers().isNotEmpty())
                val saved = ProfileVault.save(this, profile.name, updated, profile.id)
                check(ProfileVault.list(this).any { it.id == saved.id && it.configText == updated })
                runOnUiThread {
                    isProfileEditInProgress = false
                    activeProfileId = saved.id
                    pendingConfig = parsed
                    updateVpnRuntimeProfileIdentity()
                    configState.text = saved.name + " • حُدّث الإعداد المشفّر"
                    configState.setTextColor(cyan)
                    handshakeState.text = "جاهز بعد إعادة الاتصال"
                    refreshActions()
                    updateHomeProfileSummary()
                    refreshCountryTabIfVisible()
                    refreshSecurityTab()
                    Toast.makeText(this, "تم حفظ التعديل. أعد الاتصال لتطبيقه.", Toast.LENGTH_LONG).show()
                }
            } catch (_: Exception) {
                runOnUiThread {
                    isProfileEditInProgress = false
                    refreshActions()
                    Toast.makeText(this, "فشل تعديل الملف؛ لم يتم اعتماد إعداد غير صالح.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun confirmDnsLeakTest() {
        if (!VpnRuntime.isUp) {
            Toast.makeText(this, "اتصل عبر WireGuard أولاً.", Toast.LENGTH_LONG).show()
            return
        }
        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://dnsleak.dev"))
        val browserPackage = runCatching { browserIntent.resolveActivity(packageManager)?.packageName }.getOrNull()
        val profile = runCatching { activeStoredProfile() }.getOrNull()
        val included = profile?.let { interfaceOptionValues(it.configText, "IncludedApplications") }.orEmpty()
        val excluded = profile?.let { interfaceOptionValues(it.configText, "ExcludedApplications") }.orEmpty()
        val splitWarning = when {
            included.isNotEmpty() && (browserPackage == null || browserPackage !in included) ->
                "ملفك يستخدم Include. يجب أن يكون المتصفح الذي ستختاره ضمن التطبيقات المسموح بها، وإلا سيخرج الاختبار خارج VPN."
            browserPackage != null && browserPackage in excluded ->
                "المتصفح الافتراضي مستثنى من VPN. اختر متصفحاً آخر غير مستثنى أو عدّل التقسيم."
            else ->
                "إذا كان Split Tunneling مفعّلاً، تأكد أن المتصفح المختار يمر عبر VPN."
        }
        AlertDialog.Builder(this)
            .setTitle("اختبار DNS في المتصفح")
            .setMessage(
                "سيُفتح dnsleak.dev في متصفح خارجي لإجراء اختبار resolver من مسار المتصفح نفسه. " +
                "قد يرى الموقع عناوين IP لخوادم DNS التي تستعلم عنه. لا تشارك رابط نتيجة الاختبار علناً.\n\n" +
                splitWarning + "\n\nالاختبار يقيس المتصفح فقط، ولا يثبت خلو كل التطبيقات من التسرب."
            )
            .setPositiveButton("فتح المتصفح") { _, _ ->
                try {
                    startActivity(Intent.createChooser(browserIntent, "اختيار متصفح لاختبار DNS"))
                    dnsLeakStatus?.text = "تم فتح المتصفح. شغّل اختبار DNS في dnsleak.dev وتأكد أن المتصفح يمر عبر VPN."
                } catch (_: Exception) {
                    dnsLeakStatus?.text = "لم يتم العثور على متصفح لفتح الاختبار."
                    Toast.makeText(this, "تعذّر فتح المتصفح.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("إلغاء", null).show()
    }

    private fun showBackupActions() {
        AlertDialog.Builder(this).setTitle("النسخ الاحتياطي المشفّر")
            .setItems(arrayOf("إنشاء نسخة مشفّرة", "استعادة نسخة مشفّرة")) { _, which ->
                if (which == 0) promptBackupPassphrase() else promptRestorePassphrase()
            }.setNegativeButton("إلغاء", null).show()
    }

    private fun promptBackupPassphrase() {
        val password = EditText(this).apply {
            hint = "كلمة مرور النسخة (12 حرفاً على الأقل)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val confirmation = EditText(this).apply {
            hint = "تأكيد كلمة المرور"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(password, matchWrap())
            addView(confirmation, matchWrap())
        }
        AlertDialog.Builder(this).setTitle("تشفير النسخة الاحتياطية")
            .setMessage("استخدم كلمة مرور قوية واحفظها خارج الهاتف. لا يمكن استعادة النسخة بدونها.")
            .setView(panel)
            .setPositiveButton("متابعة") { _, _ ->
                val first = password.text.toString()
                val second = confirmation.text.toString()
                if (first.length < 12 || first != second) {
                    Toast.makeText(this, "كلمتا المرور غير متطابقتين أو أقصر من 12 حرفاً.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                createEncryptedBackup(first.toCharArray())
            }
            .setNegativeButton("إلغاء", null).show()
    }

    private fun createEncryptedBackup(passphrase: CharArray) {
        executor.execute {
            try {
                val profiles = ProfileVault.list(this)
                if (profiles.isEmpty()) throw IOException("No profiles to back up")
                val bytes = EncryptedBackup.encrypt(profiles, ProfileVault.activeId(this), passphrase)
                runOnUiThread {
                    pendingBackupBytes?.fill(0)
                    pendingBackupBytes = bytes
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/octet-stream"
                        putExtra(Intent.EXTRA_TITLE, "MAHMOOD-VPN-backup.mvpn")
                    }
                    startActivityForResult(intent, EXPORT_BACKUP_REQUEST)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "فشل إنشاء النسخة: " + (error.message ?: "خطأ"), Toast.LENGTH_LONG).show()
                }
            } finally {
                passphrase.fill('\u0000')
            }
        }
    }

    private fun promptRestorePassphrase() {
        val password = EditText(this).apply {
            hint = "كلمة مرور النسخة"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this).setTitle("استعادة نسخة مشفّرة")
            .setMessage("الاستعادة تستبدل قائمة الملفات المحفوظة الحالية. سيتم التحقق من جميع الملفات قبل الاستبدال.")
            .setView(password)
            .setPositiveButton("اختيار النسخة") { _, _ ->
                val pass = password.text.toString()
                if (pass.length < 12) {
                    Toast.makeText(this, "كلمة المرور غير صالحة.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                pendingRestorePassphrase?.fill('\u0000')
                pendingRestorePassphrase = pass.toCharArray()
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/octet-stream"
                }
                startActivityForResult(intent, RESTORE_BACKUP_REQUEST)
            }.setNegativeButton("إلغاء", null).show()
    }

    private fun writeEncryptedBackup(uri: Uri) {
        val bytes = pendingBackupBytes ?: return
        pendingBackupBytes = null
        executor.execute {
            try {
                contentResolver.openOutputStream(uri, "w")?.use { it.write(bytes) }
                    ?: throw IOException("Cannot open destination")
                runOnUiThread {
                    Toast.makeText(this, "تم حفظ النسخة المشفّرة. احتفظ بكلمة المرور.", Toast.LENGTH_LONG).show()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "فشل كتابة النسخة: " + (error.message ?: "خطأ"), Toast.LENGTH_LONG).show()
                }
            } finally { bytes.fill(0) }
        }
    }

    private fun restoreEncryptedBackup(uri: Uri, passphrase: CharArray) {
        if (isProfileEditInProgress || VpnRuntime.isUp || isStarting || isDisconnecting) {
            passphrase.fill('\u0000')
            Toast.makeText(this, "اقطع اتصال VPN وانتظر انتهاء أي تعديل قبل الاستعادة.", Toast.LENGTH_LONG).show()
            return
        }
        isProfileEditInProgress = true
        refreshActions()
        executor.execute {
            try {
                if (VpnRuntime.isUp || isStarting || isDisconnecting) throw IOException("قطع اتصال VPN قبل الاستعادة")
                val bytes = contentResolver.openInputStream(uri)?.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > 3 * 1024 * 1024) throw IOException("Backup file exceeds 3 MiB")
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                } ?: throw IOException("Cannot open backup file")
                val payload = EncryptedBackup.decrypt(bytes, passphrase)
                payload.profiles.forEach { profile ->
                    val parsed = Config.parse(ByteArrayInputStream(profile.configText.toByteArray(Charsets.UTF_8)))
                    require(parsed.getPeers().isNotEmpty())
                }
                ProfileVault.replaceAll(this, payload.profiles, payload.activeProfileId)
                runOnUiThread {
                    isProfileEditInProgress = false
                    pendingConfig = null
                    activeProfileId = payload.activeProfileId
                    restoreSavedConfiguration()
                    refreshActions()
                    refreshCountryTabIfVisible()
                    refreshSecurityTab()
                    Toast.makeText(this, "تمت استعادة " + payload.profiles.size + " ملفات بعد التحقق منها.", Toast.LENGTH_LONG).show()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    isProfileEditInProgress = false
                    refreshActions()
                    Toast.makeText(this, "فشلت الاستعادة؛ لم تُستبدل الملفات: " + (error.message ?: "خطأ"), Toast.LENGTH_LONG).show()
                }
            } finally {
                passphrase.fill('\u0000')
            }
        }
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
            if (isAttachedToWindow && !animator.isStarted) animator.start()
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
            val accent = if (connected) 0xFF79E5E5.toInt() else 0xFF5ACBDA.toInt()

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
            paint.color = 0x665FC6CE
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
            paint.setShadowLayer(13f, 0f, 4f, 0x6645C5CE)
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
                intArrayOf(0xFF286E7B.toInt(), 0xFF123C4B.toInt(), 0xFF0A202C.toInt()),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(inner, paint)
            paint.shader = null

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.35f
            paint.color = if (connected) 0xFF8CE4E7.toInt() else 0xFF71D5DF.toInt()
            canvas.drawPath(inner, paint)

            paint.style = Paint.Style.FILL
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            paint.textSize = 42f
            paint.color = 0xFFF0F7F9.toInt()
            paint.setShadowLayer(5f, 0f, 2f, 0xAA50C5CE.toInt())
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