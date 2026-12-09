package com.legend.aiassistant.touch

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import com.legend.aiassistant.model.KnobId
import com.legend.aiassistant.model.TacticalAction
import com.legend.aiassistant.util.GameBus
import com.legend.aiassistant.util.ScreenUtils
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Executor de toques humanizado.
 *
 * Cada ciclo (~90 ms) despacha UM gesto composto por até 3 dedos simultâneos:
 *  - dedo do analógico: traço contínuo (continueStroke) com ângulo interpolado, nunca solta entre ciclos;
 *  - dedo de corrida/pressão (sprint): mantido enquanto a decisão pedir;
 *  - dedo de ação única (PASS / THROUGH / SHOOT): toque curto ou segurado em fatias de ciclo.
 *
 * Como dispatchGesture cancela gestos anteriores, tudo vai no mesmo gesto e os traços longos
 * são encadeados com continueStroke. O ciclo seguinte é disparado no onCompleted do anterior.
 */
class AutoTouchService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoTouchService? = null

        const val CYCLE_MS = 90L
        private const val JITTER_PX = 5
        private const val JITTER_MS = 12
        private const val STALE_MS = 400L
        private const val DASH_MS = 380L
        private const val PASS_TAP_MS = 55L
        private const val MAX_ANGLE_STEP_RAD = 0.70f      // ~40° por ciclo
        private const val ANALOG_RADIUS_DP = 50f
    }

    private val main = Handler(Looper.getMainLooper())
    private val rnd = Random()
    private var running = false

    private var screenW = 0f
    private var screenH = 0f
    private var analogRadiusPx = 120f

    // --- canal do analógico ---
    private var analogStroke: StrokeDescription? = null
    private var analogEndX = 0f
    private var analogEndY = 0f
    private var analogAngle = 0f

    // --- canal de corrida ---
    private var sprintStroke: StrokeDescription? = null
    private var sprintX = 0f
    private var sprintY = 0f
    private var sprintWantedUntil = 0L

    // --- canal de ação única ---
    private var actionStroke: StrokeDescription? = null
    private var actionX = 0f
    private var actionY = 0f
    private var actionRemainingMs = 0L
    private var pendingAction: TacticalAction? = null
    private var pendingHold = 0L

    private var lastSeq = -1L

    private val cycleRunnable = Runnable { runCycle() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val size = ScreenUtils.realSize(this)
        screenW = size.x.toFloat()
        screenH = size.y.toFloat()
        analogRadiusPx = ScreenUtils.dp(this, ANALOG_RADIUS_DP)
        running = true
        main.post(cycleRunnable)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Serviço usado apenas para injetar gestos; nenhum evento é processado.
    }

    override fun onInterrupt() {
        resetChannels()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        running = false
        main.removeCallbacksAndMessages(null)
        resetChannels()
        instance = null
    }

    private fun resetChannels() {
        analogStroke = null
        sprintStroke = null
        actionStroke = null
        actionRemainingMs = 0L
        pendingAction = null
        sprintWantedUntil = 0L
    }

    // =====================================================================================
    // Ciclo principal
    // =====================================================================================
    private fun runCycle() {
        if (!running) return

        val now = SystemClock.elapsedRealtime()
        val cfg = GameBus.config(this)
        val d = GameBus.decision

        val active = GameBus.aiEnabled && !GameBus.calibrating && !d.paused &&
            (now - d.timestampMs) <= STALE_MS

        // nova ação única?
        if (d.oneShotSeq != lastSeq) {
            lastSeq = d.oneShotSeq
            if (active) queueOneShot(d.oneShotAction, d.oneShotHoldMs, now)
        }
        if (!active) {
            pendingAction = null
            sprintWantedUntil = 0L
        }

        val analogWanted = active && d.analogActive
        val sprintWanted = active && (d.sprintHeld || now < sprintWantedUntil)

        val builder = GestureDescription.Builder()
        var strokes = 0

        // ---------- analógico ----------
        if (analogWanted) {
            val center = cfg.knob(KnobId.ANALOG)
            val current = analogStroke
            analogAngle = if (current == null) d.analogAngleRad else stepAngle(analogAngle, d.analogAngleRad)
            val tx = clampX(center.x + cos(analogAngle) * analogRadiusPx + jitterPx())
            val ty = clampY(center.y + sin(analogAngle) * analogRadiusPx + jitterPx())
            val path = Path()
            val stroke: StrokeDescription
            if (current == null) {
                path.moveTo(clampX(center.x), clampY(center.y))
                path.lineTo(tx, ty)
                stroke = StrokeDescription(path, 0L, CYCLE_MS, true)
            } else {
                path.moveTo(analogEndX, analogEndY)
                path.lineTo(tx, ty)
                stroke = current.continueStroke(path, 0L, CYCLE_MS, true)
            }
            analogStroke = stroke
            analogEndX = tx
            analogEndY = ty
            builder.addStroke(stroke)
            strokes++
        } else {
            val current = analogStroke
            if (current != null) {
                val path = Path()
                path.moveTo(analogEndX, analogEndY)
                builder.addStroke(current.continueStroke(path, 0L, 20L, false))
                analogStroke = null
                strokes++
            }
        }

        // ---------- corrida / pressão ----------
        if (sprintWanted) {
            val p = cfg.knob(KnobId.SPRINT)
            val current = sprintStroke
            val path = Path()
            val stroke: StrokeDescription
            if (current == null) {
                sprintX = clampX(p.x + jitterPx())
                sprintY = clampY(p.y + jitterPx())
                path.moveTo(sprintX, sprintY)
                stroke = StrokeDescription(path, 0L, CYCLE_MS, true)
            } else {
                path.moveTo(sprintX, sprintY)
                stroke = current.continueStroke(path, 0L, CYCLE_MS, true)
            }
            sprintStroke = stroke
            builder.addStroke(stroke)
            strokes++
        } else {
            val current = sprintStroke
            if (current != null) {
                val path = Path()
                path.moveTo(sprintX, sprintY)
                builder.addStroke(current.continueStroke(path, 0L, 20L, false))
                sprintStroke = null
                strokes++
            }
        }

        // ---------- ação única (passe / profundidade / chute) ----------
        val runningAction = actionStroke
        if (runningAction != null && actionRemainingMs > 0L) {
            val slice = max(1L, min(CYCLE_MS, actionRemainingMs))
            val willContinue = actionRemainingMs > CYCLE_MS
            val path = Path()
            path.moveTo(actionX, actionY)
            val stroke = runningAction.continueStroke(path, 0L, slice, willContinue)
            actionRemainingMs -= slice
            actionStroke = if (willContinue) stroke else null
            builder.addStroke(stroke)
            strokes++
        } else {
            actionStroke = null
            val pending = pendingAction
            if (pending != null) {
                val knob = when (pending) {
                    TacticalAction.PASS -> KnobId.PASS
                    TacticalAction.THROUGH -> KnobId.THROUGH
                    else -> KnobId.SHOOT
                }
                val p = cfg.knob(knob)
                actionX = clampX(p.x + jitterPx())
                actionY = clampY(p.y + jitterPx())
                val total = max(20L, pendingHold)
                val slice = max(1L, min(CYCLE_MS, total))
                val willContinue = total > CYCLE_MS
                val path = Path()
                path.moveTo(actionX, actionY)
                val stroke = StrokeDescription(path, 0L, slice, willContinue)
                actionRemainingMs = total - slice
                actionStroke = if (willContinue) stroke else null
                pendingAction = null
                builder.addStroke(stroke)
                strokes++
            }
        }

        if (strokes == 0) {
            main.postDelayed(cycleRunnable, CYCLE_MS)
            return
        }

        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                main.post(cycleRunnable)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                resetChannels()
                main.postDelayed(cycleRunnable, CYCLE_MS)
            }
        }

        val dispatched = try {
            dispatchGesture(builder.build(), callback, main)
        } catch (t: Throwable) {
            false
        }
        if (!dispatched) {
            resetChannels()
            main.postDelayed(cycleRunnable, CYCLE_MS)
        }
    }

    // =====================================================================================
    // Ações únicas e humanização
    // =====================================================================================
    private fun queueOneShot(action: TacticalAction, holdMs: Long, now: Long) {
        when (action) {
            TacticalAction.PASS -> {
                pendingAction = action
                pendingHold = jitterMs(PASS_TAP_MS)
            }
            TacticalAction.THROUGH -> {
                pendingAction = action
                pendingHold = jitterMs(max(holdMs, PASS_TAP_MS))
            }
            TacticalAction.SHOOT -> {
                pendingAction = action
                pendingHold = jitterMs(holdMs)
            }
            TacticalAction.DASH -> {
                sprintWantedUntil = now + jitterMs(DASH_MS)
            }
            else -> Unit
        }
    }

    private fun jitterPx(): Float = (rnd.nextInt(2 * JITTER_PX + 1) - JITTER_PX).toFloat()

    private fun jitterMs(base: Long): Long =
        max(20L, base + (rnd.nextInt(2 * JITTER_MS + 1) - JITTER_MS))

    /** Interpolação angular pelo caminho mais curto, limitada por ciclo para o analógico não "teleportar". */
    private fun stepAngle(current: Float, target: Float): Float {
        val twoPi = (2.0 * PI).toFloat()
        val pi = PI.toFloat()
        var diff = target - current
        while (diff > pi) diff -= twoPi
        while (diff < -pi) diff += twoPi
        val step = (diff * 0.6f).coerceIn(-MAX_ANGLE_STEP_RAD, MAX_ANGLE_STEP_RAD)
        return current + step
    }

    private fun clampX(x: Float): Float = x.coerceIn(1f, max(2f, screenW - 2f))
    private fun clampY(y: Float): Float = y.coerceIn(1f, max(2f, screenH - 2f))
}
