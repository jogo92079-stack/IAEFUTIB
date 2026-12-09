package com.legend.aiassistant.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.legend.aiassistant.R
import com.legend.aiassistant.model.HsvTarget
import com.legend.aiassistant.touch.AutoTouchService
import com.legend.aiassistant.util.ColorUtils
import com.legend.aiassistant.util.GameBus
import com.legend.aiassistant.util.PrefsStore
import com.legend.aiassistant.util.ScreenUtils

/**
 * Overlay flutuante: HUD com Raio-X ao vivo + Play/Pause + Inverter Lado + modo Calibrar.
 * O HUD é minimizável e arrastável (pela barra superior).
 */
class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private val ui = Handler(Looper.getMainLooper())

    private var hudView: View? = null
    private lateinit var hudParams: WindowManager.LayoutParams
    private var txtXray: TextView? = null
    private var btnPlayPause: Button? = null
    private var hudControls: View? = null
    private var btnMinimize: Button? = null
    private var minimized = false

    private var calView: View? = null
    private var pendingAlly: HsvTarget? = null
    private var pendingEnemy: HsvTarget? = null
    private var wasEnabledBeforeCal = false

    private val ticker = object : Runnable {
        override fun run() {
            updateHud()
            ui.postDelayed(this, 200L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createHud()
        ui.post(ticker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        closeCalibration(restore = false)
        hudView?.let { runCatching { wm.removeView(it) } }
        hudView = null
        GameBus.aiEnabled = false
        super.onDestroy()
    }

    // =====================================================================================
    // HUD
    // =====================================================================================
    private fun createHud() {
        val v = LayoutInflater.from(this).inflate(R.layout.overlay_hud, null)
        hudView = v
        txtXray = v.findViewById(R.id.txtXray)
        btnPlayPause = v.findViewById(R.id.btnPlayPause)
        hudControls = v.findViewById(R.id.hudControls)
        btnMinimize = v.findViewById(R.id.btnMinimize)

        hudParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ScreenUtils.dp(this@OverlayService, 8f).toInt()
            y = ScreenUtils.dp(this@OverlayService, 8f).toInt()
        }

        // arrastar pela barra superior
        val dragBar = v.findViewById<View>(R.id.hudDragBar)
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        dragBar.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = hudParams.x
                    startY = hudParams.y
                    touchX = e.rawX
                    touchY = e.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    hudParams.x = startX + (e.rawX - touchX).toInt()
                    hudParams.y = startY + (e.rawY - touchY).toInt()
                    hudView?.let { runCatching { wm.updateViewLayout(it, hudParams) } }
                    true
                }
                else -> false
            }
        }

        btnMinimize?.setOnClickListener { toggleMinimize() }

        btnPlayPause?.setOnClickListener {
            if (GameBus.aiEnabled) {
                GameBus.aiEnabled = false
            } else {
                if (!GameBus.captureRunning) {
                    toast("Inicie a captura de tela no app primeiro")
                } else if (AutoTouchService.instance == null) {
                    toast("Ative o serviço de toque em Acessibilidade")
                } else {
                    GameBus.resetRequested = true
                    GameBus.aiEnabled = true
                }
            }
            updateHud()
        }

        v.findViewById<Button>(R.id.btnFlipSide).setOnClickListener {
            val cfg = GameBus.config(this)
            val flipped = cfg.copy(flipSide = !cfg.flipSide)
            GameBus.updateConfig(flipped)
            PrefsStore.save(this, flipped)
            GameBus.resetRequested = true
            toast(if (flipped.flipSide) "Atacando para a ESQUERDA do radar" else "Atacando para a DIREITA do radar")
        }

        v.findViewById<Button>(R.id.btnCalibrate).setOnClickListener { openCalibration() }
        v.findViewById<Button>(R.id.btnClose).setOnClickListener { stopSelf() }

        wm.addView(v, hudParams)
    }

    private fun toggleMinimize() {
        minimized = !minimized
        hudControls?.visibility = if (minimized) View.GONE else View.VISIBLE
        txtXray?.visibility = if (minimized) View.GONE else View.VISIBLE
        btnMinimize?.text = if (minimized) "+" else getString(R.string.hud_minimize)
    }

    private fun updateHud() {
        val x = GameBus.xray
        txtXray?.text = "Bola: ${if (x.ballOk) "OK" else "OFF"} | Aliados: ${x.allies} | " +
            "Rivais: ${x.enemies} | Ação: ${x.actionLabel}"
        txtXray?.setTextColor(if (x.ballOk) Color.parseColor("#FF00E676") else Color.parseColor("#FFFF5252"))
        btnPlayPause?.text = if (GameBus.aiEnabled) getString(R.string.hud_pause) else getString(R.string.hud_play)
        if (minimized) {
            btnMinimize?.text = if (GameBus.aiEnabled) "+ ▶" else "+ ⏸"
        }
    }

    // =====================================================================================
    // Calibração
    // =====================================================================================
    private fun openCalibration() {
        if (calView != null) return
        wasEnabledBeforeCal = GameBus.aiEnabled
        GameBus.aiEnabled = false
        GameBus.calibrating = true
        pendingAlly = null
        pendingEnemy = null
        hudView?.visibility = View.GONE

        val root = LayoutInflater.from(this).inflate(R.layout.overlay_calibration, null)
        val cv = root.findViewById<CalibrationView>(R.id.calibrationView)
        val hint = root.findViewById<TextView>(R.id.txtCalHint)
        cv.setConfig(GameBus.config(this))

        cv.onColorPick = { sx, sy, target ->
            val argb = GameBus.colorSampler?.invoke(sx, sy)
            if (argb == null) {
                hint.text = "Inicie a captura de tela para capturar cores."
            } else {
                val t = ColorUtils.toTarget(argb)
                if (target == CalibrationView.PickTarget.ALLY) pendingAlly = t else pendingEnemy = t
                val who = if (target == CalibrationView.PickTarget.ALLY) "Meu Time" else "Adversário"
                hint.text = "$who capturado: H=${t.h.toInt()}° S=${(t.s * 100).toInt()}% V=${(t.v * 100).toInt()}%"
            }
        }

        root.findViewById<Button>(R.id.btnPickAlly).setOnClickListener {
            cv.pickTarget = CalibrationView.PickTarget.ALLY
            hint.text = getString(R.string.cal_pick_waiting)
        }
        root.findViewById<Button>(R.id.btnPickEnemy).setOnClickListener {
            cv.pickTarget = CalibrationView.PickTarget.ENEMY
            hint.text = getString(R.string.cal_pick_waiting)
        }
        root.findViewById<Button>(R.id.btnCalSave).setOnClickListener {
            var cfg = cv.buildConfig(GameBus.config(this))
            pendingAlly?.let { cfg = cfg.copy(ally = it) }
            pendingEnemy?.let { cfg = cfg.copy(enemy = it) }
            GameBus.updateConfig(cfg)
            PrefsStore.save(this, cfg)
            GameBus.resetRequested = true
            toast("Calibração salva")
            closeCalibration(restore = true)
        }
        root.findViewById<Button>(R.id.btnCalCancel).setOnClickListener {
            closeCalibration(restore = true)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        calView = root
        wm.addView(root, params)
    }

    private fun closeCalibration(restore: Boolean) {
        calView?.let { runCatching { wm.removeView(it) } }
        calView = null
        GameBus.calibrating = false
        if (restore) {
            hudView?.visibility = View.VISIBLE
            GameBus.aiEnabled = wasEnabledBeforeCal
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
