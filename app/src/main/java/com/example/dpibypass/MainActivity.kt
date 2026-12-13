package com.example.dpibypass

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast

/** Большая кнопка питания, статус, переход в настройки; диагностика спрятана под кнопкой. */
class MainActivity : Activity() {

    private lateinit var power: ImageButton
    private lateinit var settings: Button
    private lateinit var next: Button
    private lateinit var state: TextView
    private lateinit var sub: TextView
    private lateinit var diagToggle: TextView
    private lateinit var diagBox: View
    private lateinit var diag: TextView
    private var lastCrash: String? = null
    private val onStatus: () -> Unit = { runOnUiThread { render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(applicationContext)
        lastCrash = CrashLog.take(this)
        setContentView(R.layout.activity_main)
        power = findViewById(R.id.power)
        settings = findViewById(R.id.settings)
        next = findViewById(R.id.next)
        state = findViewById(R.id.state)
        sub = findViewById(R.id.sub)
        diagToggle = findViewById(R.id.diag_toggle)
        diagBox = findViewById(R.id.diag_box)
        diag = findViewById(R.id.diag)
        power.setOnClickListener { onToggle() }
        next.setOnClickListener { sendToService(BypassService.ACTION_NEXT) }
        settings.setOnClickListener { startActivity(Intent(this, AppsActivity::class.java)) }
        diagToggle.setOnClickListener { setDiagVisible(diagBox.visibility != View.VISIBLE) }
        // После сбоя сразу показываем подробности
        if (lastCrash != null) setDiagVisible(true)

        // Android 13+: без этого разрешения уведомление о работе обхода не показывается
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    override fun onStart() {
        super.onStart()
        Status.addListener(onStatus)
        render()
    }

    override fun onStop() {
        Status.removeListener(onStatus)
        super.onStop()
    }

    private fun setDiagVisible(v: Boolean) {
        diagBox.visibility = if (v) View.VISIBLE else View.GONE
        diagToggle.text = if (v) "Скрыть диагностику" else "Показать диагностику"
    }

    private fun onToggle() {
        when (Status.state) {
            State.OFF, State.ERROR -> requestStart()
            State.SEARCHING, State.ON -> sendToService(BypassService.ACTION_STOP)
            State.STOPPING -> Unit
        }
    }

    private fun requestStart() {
        if (Apps.needsChoice(this)) {
            Toast.makeText(this, "Выберите приложения в настройках", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, AppsActivity::class.java))
            return
        }
        // Системный диалог подтверждения VPN (нужен один раз)
        val consent = VpnService.prepare(this)
        if (consent != null) {
            startActivityForResult(consent, REQ_VPN)
        } else {
            launchService()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN && resultCode == RESULT_OK) launchService()
    }

    private fun launchService() {
        val i = Intent(this, BypassService::class.java).setAction(BypassService.ACTION_START)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun sendToService(action: String) {
        startService(Intent(this, BypassService::class.java).setAction(action))
    }

    private fun circle(color: Int) {
        power.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun render() {
        val d = Status.detail
        val sel = Apps.selected(this)
        val appsText = if (sel.isEmpty()) "Приложения: все" else "Приложения: выбрано ${sel.size}"
        val running = Status.state == State.ON || Status.state == State.SEARCHING
        next.visibility = if (Status.state == State.ON) View.VISIBLE else View.INVISIBLE
        val stale = if (running && Status.applied != sel) {
            "\nСписок приложений изменён: выключите и включите обход заново"
        } else {
            ""
        }
        val head = d.lines().take(2).joinToString("\n")
        when (Status.state) {
            State.OFF -> {
                circle(Color.parseColor("#3A4056"))
                state.text = "Выключено"
                sub.text = appsText
                diag.text = lastCrash?.let { "Прошлый сбой:\n$it" } ?: "Пока нет данных"
            }
            State.SEARCHING -> {
                circle(Color.parseColor("#F5A623"))
                state.text = "Подбираю способ…"
                sub.text = head + "\n" + appsText + stale
                diag.text = d
            }
            State.ON -> {
                circle(Color.parseColor("#2ECC71"))
                state.text = "Работает"
                sub.text = head + "\n" + appsText + stale
                diag.text = d
            }
            State.STOPPING -> {
                circle(Color.parseColor("#3A4056"))
                state.text = "Выключаю…"
                sub.text = ""
            }
            State.ERROR -> {
                circle(Color.parseColor("#E5484D"))
                state.text = "Ошибка"
                sub.text = "Нажмите, чтобы попробовать снова"
                diag.text = d
            }
        }
    }

    private companion object {
        const val REQ_VPN = 1
    }
}
