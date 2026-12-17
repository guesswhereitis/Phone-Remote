package dev.remote.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * One screen in a Material-3 style, built in code (no extra libraries):
 * a status card, a checklist of what the service needs, server settings
 * folded away once they are filled in, and the off switch.
 * Follows the system light/dark theme and, on Android 12+, the wallpaper colours.
 */
class MainActivity : Activity() {

    private class Palette(
        val bg: Int, val card: Int, val text: Int, val sub: Int, val accent: Int, val onAccent: Int,
        val tonal: Int, val onTonal: Int, val ok: Int, val warn: Int, val bad: Int, val outline: Int,
    )

    private lateinit var p: Palette
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { refresh(); ui.postDelayed(this, 1000) } }

    private lateinit var dot: View
    private lateinit var stateTitle: TextView
    private lateinit var stateSub: TextView
    private lateinit var statusCard: LinearLayout
    private lateinit var rowAccess: Row
    private lateinit var rowBattery: Row
    private lateinit var rowNotif: Row
    private lateinit var rowFiles: Row
    private lateinit var rowSms: Row
    private lateinit var rowContacts: Row
    private lateinit var rowCallLog: Row
    private lateinit var rowCamera: Row
    private lateinit var rowMic: Row
    private lateinit var serverBody: LinearLayout
    private lateinit var serverSummary: TextView
    private lateinit var offButton: TextView
    private lateinit var greyHint: TextView

    private fun dp(v: Float) = (v * resources.displayMetrics.density)
    private fun dpi(v: Int) = dp(v.toFloat()).toInt()

    // ------------------------------------------------------------------ colours

    private fun palette(): Palette {
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= 31) {
            fun c(id: Int) = getColor(id)
            return if (dark) Palette(
                bg = c(android.R.color.system_neutral1_900), card = c(android.R.color.system_neutral2_800),
                text = c(android.R.color.system_neutral1_50), sub = c(android.R.color.system_neutral2_200),
                accent = c(android.R.color.system_accent1_200), onAccent = c(android.R.color.system_accent1_800),
                tonal = c(android.R.color.system_accent2_700), onTonal = c(android.R.color.system_accent2_100),
                ok = 0xFF6DD58C.toInt(), warn = 0xFFFFB74D.toInt(), bad = 0xFFFFB4AB.toInt(),
                outline = c(android.R.color.system_neutral2_600),
            ) else Palette(
                bg = c(android.R.color.system_neutral1_10), card = c(android.R.color.system_neutral2_50),
                text = c(android.R.color.system_neutral1_900), sub = c(android.R.color.system_neutral2_700),
                accent = c(android.R.color.system_accent1_600), onAccent = Color.WHITE,
                tonal = c(android.R.color.system_accent2_100), onTonal = c(android.R.color.system_accent2_900),
                ok = 0xFF1E8E3E.toInt(), warn = 0xFFE37400.toInt(), bad = 0xFFBA1A1A.toInt(),
                outline = c(android.R.color.system_neutral2_300),
            )
        }
        return if (dark) Palette(0xFF121318.toInt(), 0xFF1F2129.toInt(), 0xFFE3E2E9.toInt(), 0xFFC5C6D0.toInt(),
            0xFFB7C4FF.toInt(), 0xFF1E2C60.toInt(), 0xFF3A4060.toInt(), 0xFFDCE1FF.toInt(),
            0xFF6DD58C.toInt(), 0xFFFFB74D.toInt(), 0xFFFFB4AB.toInt(), 0xFF45464F.toInt())
        else Palette(0xFFFBF8FF.toInt(), 0xFFEFEDF6.toInt(), 0xFF1B1B21.toInt(), 0xFF45464F.toInt(),
            0xFF3D5AFE.toInt(), Color.WHITE, 0xFFDDE1FF.toInt(), 0xFF141B3C.toInt(),
            0xFF1E8E3E.toInt(), 0xFFE37400.toInt(), 0xFFBA1A1A.toInt(), 0xFFC6C5D0.toInt())
    }

    private fun round(color: Int, radius: Float, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius)
        if (stroke != 0) setStroke(dpi(1), stroke)
    }

    private fun ripple(bg: GradientDrawable, rippleColor: Int) =
        RippleDrawable(ColorStateList.valueOf(rippleColor), bg, null)

    // -------------------------------------------------------------- components

    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(0f, 1.15f)
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(p.card, 28f)
        setPadding(dpi(20), dpi(18), dpi(20), dpi(18))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(14) }
    }

    /** Pill button: filled (accent), tonal or text style. */
    private fun pill(t: String, style: String = "filled", onClick: () -> Unit) = TextView(this).apply {
        text = t; textSize = 15f; gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dpi(22), dpi(12), dpi(22), dpi(12))
        minHeight = dpi(44)
        val (bg, fg) = when (style) {
            "tonal" -> p.tonal to p.onTonal
            "danger" -> Color.TRANSPARENT to p.bad
            "text" -> Color.TRANSPARENT to p.accent
            else -> p.accent to p.onAccent
        }
        setTextColor(fg)
        background = ripple(round(bg, 100f, if (style == "danger") p.bad else 0), (fg and 0x00FFFFFF) or 0x33000000)
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun field(label: String, value: String, password: Boolean): EditText = EditText(this).apply {
        hint = label; setText(value); setSingleLine(); textSize = 15f
        setTextColor(p.text); setHintTextColor(p.sub)
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        background = round(p.bg, 14f, p.outline)
        setPadding(dpi(16), dpi(14), dpi(16), dpi(14))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(10) }
    }

    /** Checklist line: round mark, title + hint, and an action shown while the item is not done. */
    private inner class Row(title: String, private val hint: String, action: String, onClick: () -> Unit) {
        val view = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dpi(10), 0, dpi(10))
        }
        private val mark = TextView(this@MainActivity).apply {
            gravity = Gravity.CENTER; textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(dpi(32), dpi(32)).apply { marginEnd = dpi(14) }
        }
        private val sub = text(hint, 13f, p.sub)
        private val btn = pill(action, "tonal", onClick).apply { textSize = 13f; setPadding(dpi(14), dpi(8), dpi(14), dpi(8)); minHeight = dpi(36) }
        init {
            view.addView(mark)
            view.addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(title, 16f, p.text, bold = true))
                addView(sub)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            view.addView(btn)
        }
        fun set(done: Boolean, doneText: String = "Готово") {
            mark.text = if (done) "✓" else "!"
            mark.setTextColor(if (done) p.onAccent else p.text)
            mark.background = round(if (done) p.ok else p.outline, 100f)
            sub.text = if (done) doneText else hint
            btn.visibility = if (done) View.GONE else View.VISIBLE
        }
    }

    // ------------------------------------------------------------------- screen

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        p = palette()
        window.decorView.setBackgroundColor(p.bg)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(18), dpi(12), dpi(18), dpi(24))
        }

        // header
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(4), dpi(20), 0, dpi(6))
            addView(FrameLayout(this@MainActivity).apply {
                background = round(p.accent, 16f)
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_remote); setColorFilter(p.onAccent)
                }, FrameLayout.LayoutParams(dpi(28), dpi(28), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dpi(48), dpi(48)).apply { marginEnd = dpi(14) })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text("Phone Remote", 26f, p.text, bold = true))
                addView(text("Удалённое управление · v${RemoteService.VERSION}", 13f, p.sub))
            })
        })

        // status
        statusCard = card().apply { setPadding(dpi(20), dpi(22), dpi(20), dpi(22)) }
        dot = View(this)
        stateTitle = text("", 20f, p.text, bold = true)
        stateSub = text("", 14f, p.sub)
        statusCard.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(dot, LinearLayout.LayoutParams(dpi(12), dpi(12)).apply { marginEnd = dpi(12) })
            addView(stateTitle)
        })
        statusCard.addView(stateSub.apply { setPadding(dpi(24), dpi(4), 0, 0) })
        col.addView(statusCard)

        // checklist
        val checks = card()
        checks.addView(text("Разрешения", 14f, p.accent, bold = true).apply { setPadding(0, 0, 0, dpi(4)) })
        rowAccess = Row("Специальные возможности", "Включите службу «Phone Remote»", "Открыть") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        rowBattery = Row("Работа в фоне", "Снимите ограничение батареи", "Разрешить") { askBattery() }
        rowNotif = Row("Уведомление", "Нужно для кнопки «Отключить»", "Разрешить") {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        rowFiles = Row("Файлы на телефоне", "Доступ к общему хранилищу (Загрузки, Галерея…)", "Разрешить") { askFiles() }
        rowSms = Row("СМС", "Чтение входящих сообщений (коды, уведомления банков)", "Разрешить") { askPerm(Manifest.permission.READ_SMS, 3) }
        rowContacts = Row("Контакты", "Список контактов", "Разрешить") { askPerm(Manifest.permission.READ_CONTACTS, 4) }
        rowCallLog = Row("Журнал звонков", "Кто и когда звонил", "Разрешить") { askPerm(Manifest.permission.READ_CALL_LOG, 5) }
        rowCamera = Row("Камера", "Снимок по команде", "Разрешить") { askPerm(Manifest.permission.CAMERA, 6) }
        rowMic = Row("Микрофон", "Запись звука по команде", "Разрешить") { askPerm(Manifest.permission.RECORD_AUDIO, 7) }
        checks.addView(rowAccess.view); checks.addView(rowBattery.view); checks.addView(rowNotif.view); checks.addView(rowFiles.view)
        checks.addView(rowSms.view); checks.addView(rowContacts.view); checks.addView(rowCallLog.view)
        checks.addView(rowCamera.view); checks.addView(rowMic.view)
        greyHint = text("Переключатель серый? Сведения о приложении → ⋮ → «Разрешить ограниченные настройки».",
            12f, p.sub).apply {
            setPadding(0, dpi(6), 0, 0)
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
        checks.addView(greyHint)
        col.addView(checks)

        // server (folded when filled in)
        val server = card()
        serverSummary = text("", 13f, p.sub)
        val url = field("Адрес сервера (https://…)", Prefs.url(this), false)
        val key = field("Ключ доступа", Prefs.key(this), true)
        serverBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(url); addView(key)
            addView(pill("Сохранить и переподключить") {
                Prefs.save(this@MainActivity, url.text.toString(), key.text.toString())
                RemoteService.instance?.reconnectNow()
                Toast.makeText(this@MainActivity, "Сохранено", Toast.LENGTH_SHORT).show()
                setServerOpen(false)
            }.apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(14) } })
        }
        server.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener { setServerOpen(serverBody.visibility != View.VISIBLE) }
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text("Сервер", 14f, p.accent, bold = true))
                addView(serverSummary)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(text("Изменить", 14f, p.accent, bold = true))
        })
        server.addView(serverBody)
        col.addView(server)
        setServerOpen(Prefs.url(this).isBlank() || Prefs.key(this).isBlank())

        // off switch
        offButton = pill("Отключить управление", "danger") {
            RemoteService.instance?.disableSelf(); refresh()
        }.apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(20) } }
        col.addView(offButton)
        col.addView(text("Отключить можно и кнопкой в уведомлении.", 12f, p.sub).apply {
            gravity = Gravity.CENTER; setPadding(0, dpi(8), 0, 0)
        })

        val scroll = ScrollView(this).apply { addView(col); isFillViewport = true; clipToPadding = false }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom); insets
        }
        setContentView(scroll)

        if (Build.VERSION.SDK_INT >= 33 && !notifAllowed())
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    private fun setServerOpen(open: Boolean) {
        serverBody.visibility = if (open) View.VISIBLE else View.GONE
        val host = Prefs.url(this).removePrefix("https://").removePrefix("http://").trimEnd('/')
        serverSummary.text = if (host.isBlank()) "Не настроен" else host
    }

    private fun notifAllowed() = Build.VERSION.SDK_INT < 33 ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    private fun filesAllowed() = Build.VERSION.SDK_INT < 30 || android.os.Environment.isExternalStorageManager()

    private fun askPerm(perm: String, code: Int) { requestPermissions(arrayOf(perm), code) }
    private fun has(perm: String) = checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun askFiles() {
        if (Build.VERSION.SDK_INT < 30) {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 2)
        } else {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        }
    }

    private fun refresh() {
        val on = RemoteService.instance != null
        val st = RemoteService.status
        val (color, title, sub) = when {
            !on -> Triple(p.sub, "Служба выключена", "Включите её в специальных возможностях")
            st == "подключено" -> Triple(p.ok, "Подключено", "Телефоном можно управлять удалённо")
            st.startsWith("подключение") -> Triple(p.warn, "Подключение…", "Связываюсь с сервером")
            else -> Triple(p.bad, "Нет связи", st.replaceFirstChar { it.uppercase() })
        }
        dot.background = round(color, 100f)
        stateTitle.text = title
        stateSub.text = sub
        statusCard.background = round(blend(p.card, color, if (on) 0.12f else 0f), 28f)
        rowAccess.set(on, "Служба включена")
        rowBattery.set(getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName), "Без ограничений")
        rowNotif.set(notifAllowed(), "Разрешено")
        rowFiles.set(filesAllowed(), "Разрешено")
        rowSms.set(has(Manifest.permission.READ_SMS), "Разрешено")
        rowContacts.set(has(Manifest.permission.READ_CONTACTS), "Разрешено")
        rowCallLog.set(has(Manifest.permission.READ_CALL_LOG), "Разрешено")
        rowCamera.set(has(Manifest.permission.CAMERA), "Разрешено")
        rowMic.set(has(Manifest.permission.RECORD_AUDIO), "Разрешено")
        offButton.visibility = if (on) View.VISIBLE else View.GONE
        greyHint.visibility = if (on) View.GONE else View.VISIBLE
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = ((a shr s and 0xFF) * (1 - t) + (b shr s and 0xFF) * t).toInt() shl s
        return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }

    override fun onResume() { super.onResume(); ui.post(tick) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(tick) }
}
