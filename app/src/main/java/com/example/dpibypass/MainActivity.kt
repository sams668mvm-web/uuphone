package com.example.dpibypass

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView

/** Кнопка «Включить / Выключить», строка состояния и переход к выбору приложений. */
class MainActivity : Activity() {

    private lateinit var button: Button
    private lateinit var apps: Button
    private lateinit var next: Button
    private lateinit var status: TextView
    private var lastCrash: String? = null
    private val onStatus: () -> Unit = { runOnUiThread { render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(applicationContext)
        lastCrash = CrashLog.take(this)
        setContentView(R.layout.activity_main)
        button = findViewById(R.id.toggle)
        apps = findViewById(R.id.apps)
        next = findViewById(R.id.next)
        status = findViewById(R.id.status)
        button.setOnClickListener { onToggle() }
        next.setOnClickListener { sendToService(BypassService.ACTION_NEXT) }
        apps.setOnClickListener { startActivity(Intent(this, AppsActivity::class.java)) }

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

    private fun onToggle() {
        when (Status.state) {
            State.OFF, State.ERROR -> requestStart()
            State.SEARCHING, State.ON -> sendToService(BypassService.ACTION_STOP)
            State.STOPPING -> Unit
        }
    }

    private fun requestStart() {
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

    private fun render() {
        val d = Status.detail
        val sel = Apps.selected(this)
        apps.text = if (sel.isEmpty()) "Приложения: все" else "Приложения: выбрано ${sel.size}"
        val running = Status.state == State.ON || Status.state == State.SEARCHING
        next.isEnabled = Status.state == State.ON
        next.alpha = if (next.isEnabled) 1f else 0.4f
        val stale = if (running && Status.applied != sel) {
            "\n\nСписок приложений изменён. Выключите и включите обход заново."
        } else {
            ""
        }
        when (Status.state) {
            State.OFF -> {
                button.text = "ВКЛЮЧИТЬ"
                button.setBackgroundResource(R.drawable.btn_start)
                status.text = "Выключено" + (lastCrash?.let { "\n\nПрошлый сбой:\n$it" } ?: "")
            }
            State.SEARCHING -> {
                button.text = "ВЫКЛЮЧИТЬ"
                button.setBackgroundResource(R.drawable.btn_stop)
                status.text = "Подбираю способ обхода…\n$d$stale"
            }
            State.ON -> {
                button.text = "ВЫКЛЮЧИТЬ"
                button.setBackgroundResource(R.drawable.btn_stop)
                status.text = "Работает\n$d$stale"
            }
            State.STOPPING -> {
                button.text = "ВЫКЛЮЧАЮ…"
                button.setBackgroundResource(R.drawable.btn_stop)
                status.text = ""
            }
            State.ERROR -> {
                button.text = "ВКЛЮЧИТЬ"
                button.setBackgroundResource(R.drawable.btn_start)
                status.text = "Ошибка: $d"
            }
        }
    }

    private companion object {
        const val REQ_VPN = 1
    }
}
