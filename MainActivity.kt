package com.legend.aiassistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.legend.aiassistant.capture.ProjectionRequestActivity
import com.legend.aiassistant.capture.ScreenCaptureService
import com.legend.aiassistant.overlay.OverlayService
import com.legend.aiassistant.touch.AutoTouchService
import com.legend.aiassistant.util.GameBus

class MainActivity : Activity() {

    private lateinit var txtStatus: TextView
    private val ui = Handler(Looper.getMainLooper())

    private val refresher = object : Runnable {
        override fun run() {
            refreshStatus()
            ui.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        txtStatus = findViewById(R.id.txtStatus)

        findViewById<Button>(R.id.btnOverlayPermission).setOnClickListener {
            if (Settings.canDrawOverlays(this)) {
                toast("Sobreposição já permitida")
            } else {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            }
        }

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            toast("Abra \"Legend AI Toque\" e ative o serviço")
        }

        findViewById<Button>(R.id.btnStartCapture).setOnClickListener {
            requestNotificationPermissionIfNeeded()
            startActivity(Intent(this, ProjectionRequestActivity::class.java))
        }

        findViewById<Button>(R.id.btnOpenOverlay).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                toast("Permita a sobreposição primeiro (passo 1)")
            } else {
                startService(Intent(this, OverlayService::class.java))
                toast("Overlay aberto — volte ao jogo")
            }
        }

        findViewById<Button>(R.id.btnStopAll).setOnClickListener {
            GameBus.aiEnabled = false
            startService(Intent(this, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_STOP))
            stopService(Intent(this, OverlayService::class.java))
            toast("Tudo parado")
        }

        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresher)
    }

    override fun onPause() {
        ui.removeCallbacks(refresher)
        super.onPause()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    private fun refreshStatus() {
        fun mark(ok: Boolean) = if (ok) "OK" else "pendente"
        txtStatus.text = "1. Sobreposição: ${mark(Settings.canDrawOverlays(this))}\n" +
            "2. Serviço de toque: ${mark(AutoTouchService.instance != null)}\n" +
            "3. Captura de tela: ${mark(GameBus.captureRunning)}\n" +
            "IA: ${if (GameBus.aiEnabled) "ATIVA" else "pausada"}"
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
