package com.legend.aiassistant.model

import android.graphics.PointF
import android.graphics.RectF

enum class TacticalAction(val label: String) {
    IDLE("PARADO"),
    PAUSED("PAUSA"),
    MOVE("CONDUZ"),
    PASS("PASSE"),
    THROUGH("PROFUNDIDADE"),
    SHOOT("CHUTE"),
    DASH("DRIBLE/DASH"),
    PRESS("PRESSAO"),
    INTERCEPT("INTERCEPTA");

    /** Ações que geram um toque único (executadas uma vez por sequência). */
    val isOneShot: Boolean
        get() = this == PASS || this == THROUGH || this == SHOOT || this == DASH
}

enum class KnobId(val label: String) {
    ANALOG("ANALOGICO"),
    PASS("PASSE"),
    THROUGH("PROFUNDIDADE"),
    SHOOT("CHUTE"),
    SPRINT("CORRER/PRESSAO"),
    POSSESSION("PIXEL_POSSE_BOLA")
}

/** Alvo de cor em HSV: h em graus (0..360), s e v em 0..1. */
data class HsvTarget(
    val h: Float,
    val s: Float,
    val v: Float,
    val tolH: Float = 18f,
    val tolS: Float = 0.30f,
    val tolV: Float = 0.35f
) {
    companion object {
        val ALLY_DEFAULT = HsvTarget(h = 215f, s = 0.70f, v = 0.80f)
        val ENEMY_DEFAULT = HsvTarget(h = 0f, s = 0.75f, v = 0.85f)
    }
}

data class CalibrationConfig(
    val radar: RectF,
    val knobs: Map<KnobId, PointF>,
    val ally: HsvTarget,
    val enemy: HsvTarget,
    val flipSide: Boolean,
    val ballVMin: Float = 0.92f,
    val ballSMax: Float = 0.22f
) {
    fun knob(id: KnobId): PointF = knobs.getValue(id)

    companion object {
        fun defaults(screenW: Float, screenH: Float): CalibrationConfig {
            val radar = RectF(screenW * 0.30f, screenH * 0.02f, screenW * 0.70f, screenH * 0.22f)
            val knobs = LinkedHashMap<KnobId, PointF>()
            knobs[KnobId.ANALOG] = PointF(screenW * 0.13f, screenH * 0.72f)
            knobs[KnobId.PASS] = PointF(screenW * 0.78f, screenH * 0.80f)
            knobs[KnobId.THROUGH] = PointF(screenW * 0.86f, screenH * 0.62f)
            knobs[KnobId.SHOOT] = PointF(screenW * 0.90f, screenH * 0.82f)
            knobs[KnobId.SPRINT] = PointF(screenW * 0.70f, screenH * 0.90f)
            knobs[KnobId.POSSESSION] = PointF(screenW * 0.50f, screenH * 0.50f)
            return CalibrationConfig(
                radar = radar,
                knobs = knobs,
                ally = HsvTarget.ALLY_DEFAULT,
                enemy = HsvTarget.ENEMY_DEFAULT,
                flipSide = false
            )
        }
    }
}

/**
 * Decisão produzida pelo motor tático a cada frame.
 * analogAngleRad: ângulo em coordenadas de tela (0 = direita, +PI/2 = para baixo).
 * oneShotSeq muda sempre que um novo toque único (PASS/THROUGH/SHOOT/DASH) deve ser disparado.
 */
data class Decision(
    val timestampMs: Long,
    val action: TacticalAction,
    val paused: Boolean,
    val analogActive: Boolean,
    val analogAngleRad: Float,
    val sprintHeld: Boolean,
    val oneShotSeq: Long,
    val oneShotAction: TacticalAction,
    val oneShotHoldMs: Long,
    val label: String
) {
    companion object {
        fun initial(): Decision = Decision(
            timestampMs = 0L,
            action = TacticalAction.PAUSED,
            paused = true,
            analogActive = false,
            analogAngleRad = 0f,
            sprintHeld = false,
            oneShotSeq = 0L,
            oneShotAction = TacticalAction.IDLE,
            oneShotHoldMs = 0L,
            label = "-"
        )
    }
}

/** Dados exibidos no Raio-X do HUD. */
data class XRay(
    val ballOk: Boolean,
    val allies: Int,
    val enemies: Int,
    val actionLabel: String
) {
    companion object {
        val EMPTY = XRay(false, 0, 0, "-")
    }
}
