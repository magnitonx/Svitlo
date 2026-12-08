package ua.svitlo.app

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.util.Date

class MainActivity : Activity() {
    private val yellow = Color.parseColor("#FFD400")
    private val coal = Color.parseColor("#141414")
    private val grey = Color.parseColor("#F1F1EC")
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var store: Store

    private lateinit var statusCard: LinearLayout
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var eventsBox: LinearLayout
    private lateinit var checked: TextView
    private lateinit var queueTitle: TextView
    private lateinit var queueText: TextView
    private lateinit var allQueues: TextView
    private lateinit var addrLabel: TextView
    private lateinit var city: EditText
    private lateinit var street: EditText
    private lateinit var house: EditText
    private lateinit var addrMsg: TextView
    private lateinit var sw: Switch
    private lateinit var batteryBtn: Button

    private val updated = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = render()
    }

    private val tick = object : Runnable {
        override fun run() {
            // Поки застосунок відкритий і фонову перевірку вимкнено — оновлюємо самі щохвилини.
            if (!store.enabled) checkNow(silent = true) else render()
            ui.postDelayed(this, 60_000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(size: Float, bold: Boolean = false, color: Int = coal) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(0f, 1.15f)
    }

    private fun card(bg: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(16))
        background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(18).toFloat() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) }
    }

    private fun button(label: String, bg: Int, fg: Int, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setTextColor(fg)
        background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(12).toFloat() }
        minHeight = dp(52)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
        setOnClickListener { onClick() }
    }

    private fun field(hint: String, value: String) = EditText(this).apply {
        this.hint = hint
        setText(value)
        textSize = 17f
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        isSingleLine = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        Checker.channels(this)
        window.statusBarColor = yellow

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(32))
            setBackgroundColor(Color.WHITE)
        }

        // Шапка з адресою
        val head = card(yellow)
        head.addView(text(13f, true).apply { text = "Світло за адресою"; alpha = .7f })
        addrLabel = text(24f, true)
        head.addView(addrLabel)
        root.addView(head)

        // Стан зараз
        statusCard = card(grey)
        statusTitle = text(28f, true).apply { text = "Перевіряю…" }
        statusSub = text(16f, true)
        eventsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        checked = text(13f).apply { alpha = .7f; setPadding(0, dp(10), 0, 0) }
        statusCard.addView(statusTitle); statusCard.addView(statusSub); statusCard.addView(eventsBox); statusCard.addView(checked)
        root.addView(statusCard)
        root.addView(button("Перевірити зараз", coal, yellow) { checkNow(silent = false) })

        // Графік черг
        val qc = card(grey)
        queueTitle = text(20f, true).apply { text = "Графік черг" }
        queueText = text(16f).apply { setPadding(0, dp(6), 0, 0) }
        allQueues = text(14f).apply { setPadding(0, dp(10), 0, 0); visibility = View.GONE }
        val toggle = text(15f, true).apply {
            text = "Показати всі черги ▾"; setPadding(0, dp(12), 0, dp(4))
            setOnClickListener {
                val show = allQueues.visibility != View.VISIBLE
                allQueues.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "Сховати всі черги ▴" else "Показати всі черги ▾"
            }
        }
        qc.addView(queueTitle); qc.addView(queueText); qc.addView(toggle); qc.addView(allQueues)
        root.addView(qc)

        // Сповіщення
        val nc = card(grey)
        sw = Switch(this).apply {
            text = "Перевіряти щохвилини і сповіщати"
            textSize = 17f
            isChecked = store.enabled
            setOnCheckedChangeListener { _, on -> setEnabledCheck(on) }
        }
        nc.addView(sw)
        nc.addView(text(14f).apply {
            alpha = .75f; setPadding(0, dp(6), 0, 0)
            text = "Сповіщу, коли вимкнуть або дадуть світло, за 15 хв до вимкнення, а також коли зміниться графік вашої черги. Перевірка працює у фоні, навіть коли застосунок закритий."
        })
        batteryBtn = button("Дозволити роботу у фоні без обмежень", Color.WHITE, coal) { askBattery() }
        nc.addView(batteryBtn)
        root.addView(nc)

        // Адреса
        val ac = card(grey)
        ac.addView(text(20f, true).apply { text = "Адреса" })
        city = field("Населений пункт", store.city); street = field("Вулиця", store.street); house = field("Будинок", store.house)
        ac.addView(city); ac.addView(street); ac.addView(house)
        addrMsg = text(14f).apply { setPadding(0, dp(6), 0, 0) }
        ac.addView(addrMsg)
        ac.addView(button("Зберегти адресу", coal, yellow) { saveAddress() })
        root.addView(ac)

        root.addView(text(13f).apply {
            alpha = .6f; gravity = Gravity.CENTER; setPadding(0, dp(18), 0, 0)
            text = "Дані: hoe.com.ua (АТ «Хмельницькобленерго»). Неофіційний застосунок."
        })

        setContentView(ScrollView(this).apply { addView(root) })
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        if (store.enabled) CheckService.start(this)
        render()
    }

    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(updated, IntentFilter(Checker.ACTION_UPDATED), Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(updated, IntentFilter(Checker.ACTION_UPDATED))
        ui.removeCallbacks(tick)
        // Одразу після запуску — свіжа перевірка.
        checkNow(silent = true)
        ui.postDelayed(tick, 60_000)
        batteryBtn.visibility = if (ignoringBattery()) View.GONE else View.VISIBLE
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
        try { unregisterReceiver(updated) } catch (e: Exception) { }
    }

    private fun checkNow(silent: Boolean) {
        if (!silent) statusSub.text = "Оновлюю…"
        Thread {
            try { Checker.runOnce(this, notify = store.enabled) } catch (e: Exception) { }
            runOnUiThread { render() }
        }.start()
    }

    private fun render() {
        addrLabel.text = store.resolvedName
        val rows = store.lastRows()
        val now = Date()
        if (rows == null) {
            statusTitle.text = if (store.lastError != null) "Немає зв'язку з сайтом" else "Перевіряю…"
            statusSub.text = store.lastError ?: ""
        } else {
            val (cur, next) = Hoe.status(rows, now)
            statusTitle.text = if (cur != null) "Світла немає" else "Світло є"
            statusSub.text = when {
                cur != null -> "Увімкнуть о " + (cur.endDate?.let { Hoe.hm(it) } ?: "?") + (next?.let { " · наступне вимкнення о " + Hoe.hm(it) } ?: "")
                next != null -> "Наступне вимкнення о " + Hoe.hm(next)
                else -> "Відключень за адресою не зареєстровано"
            }
            val bg = statusCard.background as GradientDrawable
            bg.setColor(if (cur != null) coal else Color.parseColor("#E3F6E8"))
            val fg = if (cur != null) yellow else coal
            statusTitle.setTextColor(fg); statusSub.setTextColor(fg); checked.setTextColor(fg)
            eventsBox.removeAllViews()
            rows.filter { it.endDate?.after(now) ?: true }.forEach { r ->
                val line = text(15f, color = fg).apply {
                    setPadding(0, dp(10), 0, 0)
                    text = "${r.start} – ${r.end.takeLast(5)}\n" +
                        listOf(r.type, if (r.queue.isNotBlank() && r.queue != "-") "черга ${r.queue}" else "", r.kind)
                            .filter { it.isNotBlank() }.joinToString(" · ")
                }
                eventsBox.addView(line)
            }
            val ago = (now.time - store.lastCheck) / 60000
            checked.text = "Перевірено о " + Hoe.hm(Date(store.lastCheck)) +
                (if (ago >= 3) " ($ago хв тому)" else "") +
                (store.lastError?.let { " · остання спроба: $it" } ?: "")
        }
        val blocks = Hoe.blocksFromJson(store.scheduleJson)
        val q = store.queue
        queueTitle.text = if (q.isNotEmpty()) "Графік черг · ваша підчерга $q" else "Графік черг"
        queueText.text = when {
            blocks.isEmpty() -> "Завантажую графік…"
            q.isEmpty() -> "Підчергу для адреси ще не визначено."
            else -> Hoe.queueText(q, blocks).ifEmpty { "У свіжих оголошеннях вашої підчерги немає." }
        }
        allQueues.text = blocks.take(2).joinToString("\n\n") { b ->
            (if (b.extra) "➕ " else "") + b.title + "\n" + b.queues.entries.joinToString("\n") { "${it.key} — ${it.value}" }
        }
    }

    private fun setEnabledCheck(on: Boolean) {
        store.enabled = on
        if (on) {
            CheckService.start(this)
            if (!ignoringBattery()) askBattery()
        } else CheckService.stop(this)
    }

    private fun ignoringBattery() = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    @Suppress("BatteryLife")
    private fun askBattery() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { }
        }
    }

    private fun saveAddress() {
        val c = city.text.toString().trim(); val s = street.text.toString().trim(); val h = house.text.toString().trim()
        if (c.isEmpty() || s.isEmpty() || h.isEmpty()) { addrMsg.text = "Заповніть усі три поля."; return }
        addrMsg.text = "Шукаю адресу на hoe.com.ua…"
        Thread {
            val msg = try {
                val cities = Hoe.settlements(c)
                val ct = cities.firstOrNull { Hoe.shortName(it.text) == Hoe.norm(c) } ?: cities.firstOrNull()
                    ?: throw RuntimeException("Не знайшов населений пункт «$c».")
                val streets = Hoe.streets(ct.id, s)
                val st = streets.firstOrNull { Hoe.shortName(it.text) == Hoe.norm(s) } ?: streets.firstOrNull()
                    ?: throw RuntimeException("Не знайшов вулицю «$s» у ${ct.text}.")
                val houses = Hoe.houses(st.id)
                val hh = houses.firstOrNull { Hoe.norm(it) == Hoe.norm(h) }
                    ?: throw RuntimeException("Будинку «$h» немає в базі. Є: " + houses.take(40).joinToString(", "))
                store.city = c; store.street = s; store.house = hh; store.streetId = st.id
                store.resolvedName = ct.text.substringBefore(" (") + ", " + st.text + ", " + hh
                store.lastJson = null; store.lastCheck = 0; store.queue = ""; store.queueAt = 0; store.warned = 0
                try { Checker.runOnce(this, notify = false) } catch (e: Exception) { }
                "Збережено: ${store.resolvedName}"
            } catch (e: Exception) {
                e.message ?: "Помилка зв'язку з сайтом"
            }
            runOnUiThread { addrMsg.text = msg; render() }
        }.start()
    }
}
