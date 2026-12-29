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
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.animation.ValueAnimator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.graphics.Typeface

class MainActivity : Activity() {
    private val bg = Color.rgb(7, 17, 31)
    private val panel = Color.rgb(13, 29, 49)
    private val cyan = Color.rgb(62, 196, 255)
    private val silver = Color.rgb(208, 220, 232)
    private lateinit var configState: TextView
    private val pickConfig = 4102

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        buildScreen()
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
        hero.addView(label("النفق غير متصل", 19, silver, true).apply { gravity = Gravity.CENTER })
        hero.addView(label("لا يوجد اتصال نشط حالياً", 12, 0xFF8FA7BD.toInt(), false).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(7), 0, 0)
        })
        page.addView(hero, matchWrap())

        page.addView(label("لوحة التحكم", 16, silver, true).apply { setPadding(0, dp(23), 0, dp(10)) })
        val connect = actionButton("بدء الاتصال", "محرك النفق لم يُربط بعد", cyan)
        page.addView(connect, matchWrap())
        connect.setOnClickListener {
            Toast.makeText(this, "لن نعرض اتصالاً وهمياً: محرك VPN الحقيقي قيد الدمج والاختبار.", Toast.LENGTH_LONG).show()
        }

        val import = actionButton("استيراد إعداد WireGuard", "ملف إعداد من جهازك", 0xFFB9C8D8.toInt())
        val importLp = matchWrap().apply { topMargin = dp(11) }
        page.addView(import, importLp)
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
        page.addView(statusCard, matchWrap().apply { topMargin = dp(15) })

        val note = label(
            "خصوصيتك أولاً\nيتم فحص بنية الملف محلياً فقط. لا يتم رفعه إلى خادم أو حفظ مفاتيحه في هذه النسخة.",
            11, 0xFF7891A9.toInt(), false
        ).apply { setPadding(dp(3), dp(20), dp(3), 0); gravity = Gravity.CENTER }
        page.addView(note, matchWrap())
        page.addView(label("MAHMOOD VPN  •  BUILD 0.1.0", 9, 0xFF536B82.toInt(), true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(25), 0, 0); letterSpacing = .12f
        }, matchWrap())
        setContentView(scroll)
    }

    @Deprecated("Deprecated in Android API, retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != pickConfig || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: throw IllegalArgumentException("تعذر قراءة الملف")
            if (text.length > 256 * 1024) throw IllegalArgumentException("حجم الملف أكبر من 256KB")
            val hasInterface = text.lineSequence().any { it.trim() == "[Interface]" }
            val hasPeer = text.lineSequence().any { it.trim() == "[Peer]" }
            val hasPrivateKey = text.lineSequence().any { it.trim().startsWith("PrivateKey") && it.contains("=") }
            if (!hasInterface || !hasPeer || !hasPrivateKey) {
                throw IllegalArgumentException("الملف لا يطابق بنية WireGuard الأساسية")
            }
            configState.text = "تم التحقق من البنية محلياً ✓  •  جاهز للربط بالمحرك"
            configState.setTextColor(cyan)
            Toast.makeText(this, "تم التحقق من الملف. لم يبدأ اتصال VPN بعد.", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            configState.text = "تعذر اعتماد الملف: ${e.message ?: "صيغة غير صالحة"}"
            configState.setTextColor(0xFFFF9A9A.toInt())
            Toast.makeText(this, "لم يتم قبول الملف", Toast.LENGTH_SHORT).show()
        }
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
