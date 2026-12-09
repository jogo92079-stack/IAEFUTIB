package com.legend.aiassistant.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.legend.aiassistant.model.CalibrationConfig
import com.legend.aiassistant.model.KnobId
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Tela de calibração: retângulo vermelho (radar) arrastável/redimensionável e círculos
 * arrastáveis para cada botão do jogo. Internamente trabalha em coordenadas da View; as
 * conversões de/para coordenadas de TELA usam getLocationOnScreen.
 */
class CalibrationView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class PickTarget { NONE, ALLY, ENEMY }

    private enum class Drag { NONE, RECT, TL, TR, BL, BR, KNOB }

    /** Chamado com coordenadas de TELA quando o usuário toca dentro do radar em modo captura de cor. */
    var onColorPick: ((Float, Float, PickTarget) -> Unit)? = null
    var pickTarget: PickTarget = PickTarget.NONE

    private val density = resources.displayMetrics.density
    private val knobRadius = 26f * density
    private val handleSize = 10f * density
    private val handleHit = 36f * density
    private val minSize = 60f * density

    private val radar = RectF()
    private val knobs = LinkedHashMap<KnobId, PointF>()
    private var pending: CalibrationConfig? = null
    private val loc = IntArray(2)

    private var drag = Drag.NONE
    private var dragKnob: KnobId? = null
    private var grabDx = 0f
    private var grabDy = 0f
    private var lastX = 0f
    private var lastY = 0f

    private val rectStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.RED
        strokeWidth = 3f * density
    }
    private val rectFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(28, 255, 0, 0)
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.RED
    }
    private val knobFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val knobStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 2f * density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 9f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private fun knobColor(id: KnobId): Int = when (id) {
        KnobId.ANALOG -> Color.argb(150, 33, 150, 243)
        KnobId.PASS -> Color.argb(150, 76, 175, 80)
        KnobId.THROUGH -> Color.argb(150, 0, 188, 212)
        KnobId.SHOOT -> Color.argb(150, 244, 67, 54)
        KnobId.SPRINT -> Color.argb(150, 255, 193, 7)
        KnobId.POSSESSION -> Color.argb(150, 156, 39, 176)
    }

    // ------------------------------------------------------------------ configuração
    fun setConfig(cfg: CalibrationConfig) {
        pending = cfg
        if (width > 0 && height > 0) applyPending()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyPending()
    }

    private fun applyPending() {
        val cfg = pending ?: return
        getLocationOnScreen(loc)
        radar.set(
            cfg.radar.left - loc[0], cfg.radar.top - loc[1],
            cfg.radar.right - loc[0], cfg.radar.bottom - loc[1]
        )
        knobs.clear()
        for (id in KnobId.values()) {
            val p = cfg.knob(id)
            knobs[id] = PointF(p.x - loc[0], p.y - loc[1])
        }
        pending = null
    }

    /** Gera uma nova configuração (coordenadas de TELA) mantendo cores/flip de [base]. */
    fun buildConfig(base: CalibrationConfig): CalibrationConfig {
        getLocationOnScreen(loc)
        val screenRadar = RectF(
            radar.left + loc[0], radar.top + loc[1],
            radar.right + loc[0], radar.bottom + loc[1]
        )
        val screenKnobs = LinkedHashMap<KnobId, PointF>()
        for ((id, p) in knobs) {
            screenKnobs[id] = PointF(p.x + loc[0], p.y + loc[1])
        }
        return base.copy(radar = screenRadar, knobs = screenKnobs)
    }

    // ------------------------------------------------------------------ desenho
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        canvas.drawRect(radar, rectFill)
        canvas.drawRect(radar, rectStroke)
        canvas.drawText("RADAR", radar.centerX(), radar.top + handleSize * 2.2f, textPaint)
        for (c in cornerPoints()) {
            canvas.drawRect(
                c.x - handleSize, c.y - handleSize, c.x + handleSize, c.y + handleSize, handlePaint
            )
        }

        for ((id, p) in knobs) {
            knobFill.color = knobColor(id)
            canvas.drawCircle(p.x, p.y, knobRadius, knobFill)
            canvas.drawCircle(p.x, p.y, knobRadius, knobStroke)
            canvas.drawText(id.label, p.x, p.y + textPaint.textSize / 3f, textPaint)
        }
    }

    private fun cornerPoints(): List<PointF> = listOf(
        PointF(radar.left, radar.top),
        PointF(radar.right, radar.top),
        PointF(radar.left, radar.bottom),
        PointF(radar.right, radar.bottom)
    )

    // ------------------------------------------------------------------ toque
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.x
        val y = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (pickTarget != PickTarget.NONE) {
                    if (radar.contains(x, y)) {
                        getLocationOnScreen(loc)
                        val target = pickTarget
                        pickTarget = PickTarget.NONE
                        onColorPick?.invoke(x + loc[0], y + loc[1], target)
                        invalidate()
                    }
                    return true
                }

                var hitKnob: KnobId? = null
                for ((id, p) in knobs) {
                    if (hypot(x - p.x, y - p.y) <= knobRadius * 1.4f) hitKnob = id
                }
                if (hitKnob != null) {
                    drag = Drag.KNOB
                    dragKnob = hitKnob
                    val p = knobs.getValue(hitKnob)
                    grabDx = x - p.x
                    grabDy = y - p.y
                    return true
                }

                val corners = cornerPoints()
                val kinds = arrayOf(Drag.TL, Drag.TR, Drag.BL, Drag.BR)
                drag = Drag.NONE
                for (i in corners.indices) {
                    if (hypot(x - corners[i].x, y - corners[i].y) <= handleHit) {
                        drag = kinds[i]
                        break
                    }
                }
                if (drag == Drag.NONE && radar.contains(x, y)) drag = Drag.RECT
                lastX = x
                lastY = y
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (drag) {
                    Drag.KNOB -> {
                        val id = dragKnob
                        if (id != null) {
                            val p = knobs.getValue(id)
                            p.x = (x - grabDx).coerceIn(0f, width.toFloat())
                            p.y = (y - grabDy).coerceIn(0f, height.toFloat())
                        }
                    }
                    Drag.RECT -> {
                        var dx = x - lastX
                        var dy = y - lastY
                        if (radar.left + dx < 0f) dx = -radar.left
                        if (radar.right + dx > width) dx = width - radar.right
                        if (radar.top + dy < 0f) dy = -radar.top
                        if (radar.bottom + dy > height) dy = height - radar.bottom
                        radar.offset(dx, dy)
                    }
                    Drag.TL -> {
                        radar.left = min(x.coerceAtLeast(0f), radar.right - minSize)
                        radar.top = min(y.coerceAtLeast(0f), radar.bottom - minSize)
                    }
                    Drag.TR -> {
                        radar.right = max(x.coerceAtMost(width.toFloat()), radar.left + minSize)
                        radar.top = min(y.coerceAtLeast(0f), radar.bottom - minSize)
                    }
                    Drag.BL -> {
                        radar.left = min(x.coerceAtLeast(0f), radar.right - minSize)
                        radar.bottom = max(y.coerceAtMost(height.toFloat()), radar.top + minSize)
                    }
                    Drag.BR -> {
                        radar.right = max(x.coerceAtMost(width.toFloat()), radar.left + minSize)
                        radar.bottom = max(y.coerceAtMost(height.toFloat()), radar.top + minSize)
                    }
                    Drag.NONE -> Unit
                }
                lastX = x
                lastY = y
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                drag = Drag.NONE
                dragKnob = null
                return true
            }
        }
        return super.onTouchEvent(e)
    }
}
