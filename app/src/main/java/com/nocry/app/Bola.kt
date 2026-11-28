package com.nocry.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.SystemClock
import android.widget.FrameLayout
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * A IA como uma bolinha na barra de baixo, tipo a Siri (o dono escolheu o rosto dela saindo da barra, 1.0.157).
 * [siri] = bolha colorida que se mexe (sem rosto, só na prévia); senão o rosto dela (a foto de perfil) com um anel.
 * Parada ela gira devagar; ouvindo pulsa; pensando o anel corre; falando a bolha "fala".
 * Toque abre a IA; segurar = ela começa a ouvir.
 */
class IaBola(c: Context, private val siri: Boolean) : FrameLayout(c) {
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val anel = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val circ = Path()
    // o mesmo relógio pra todas: a barra é refeita a cada troca de tela e a bolha continua de onde estava
    private val t0 = T0
    private val vis = android.graphics.Rect()
    /** só na prévia: troca de estado sozinha (parada, ouvindo, pensando, falando) pra mostrar no vídeo */
    var demo = false

    init {
        setWillNotDraw(false)
        clipChildren = true
        if (!siri) {
            val m = (8 * d).toInt()
            addView(MascoteView(c, false), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).also { it.setMargins(m, m, m, m) })
        }
    }

    private companion object { val T0 = SystemClock.uptimeMillis() }

    /** 0 parada, 1 ouvindo, 2 pensando, 3 falando */
    private fun modo(): Int = if (demo) (((SystemClock.uptimeMillis() - t0) / 2600L) % 4L).toInt() else when {
        Assistente.pensando || SessaoIA.estado == SessaoIA.Estado.PENSANDO -> 2
        SessaoIA.estado == SessaoIA.Estado.FALANDO -> 3
        SessaoIA.ligada -> 1
        else -> 0
    }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f) return
        val cx = w / 2f; val cy = h / 2f
        val r = min(w, h) / 2f - 2f * d
        val t = (SystemClock.uptimeMillis() - t0) / 1000f
        val m = modo()
        val c1 = Theme.accent; val c2 = Theme.accent2
        // brilho em volta (mais forte ouvindo/falando)
        val pulso = when (m) { 1 -> 0.5f + 0.5f * sin(t * 4f); 3 -> 0.5f + 0.5f * kotlin.math.abs(sin(t * 9f)); 2 -> 0.7f; else -> 0.35f + 0.15f * sin(t * 1.5f) }
        p.shader = RadialGradient(cx, cy, r * 1.0f, intArrayOf(Theme.alpha(c1, (0x50 * pulso).toInt()), Theme.alpha(c1, 0)), floatArrayOf(0.6f, 1f), Shader.TileMode.CLAMP)
        cv.drawCircle(cx, cy, r, p)
        p.shader = null
        // a bola (fundo escuro)
        val rb = r * 0.86f
        circ.reset(); circ.addCircle(cx, cy, rb, Path.Direction.CW)
        cv.save()
        cv.clipPath(circ)
        p.color = Theme.mix(Theme.base, Color.BLACK, 0.3f)
        cv.drawCircle(cx, cy, rb, p)
        if (siri) {
            // bolhas de cor girando e se misturando (tipo Siri): mais rápido e maior quando está fazendo algo
            val vel = when (m) { 1 -> 1.6f; 2 -> 2.6f; 3 -> 2.0f; else -> 0.6f }
            val amp = when (m) { 3 -> 0.10f * kotlin.math.abs(sin(t * 9f)); 1 -> 0.06f * sin(t * 4f); else -> 0f }
            val cores = intArrayOf(c1, c2, Theme.mix(c1, Color.WHITE, 0.45f))
            for (k in 0 until 3) {
                val a = t * vel * (0.8f + k * 0.35f) + k * 2.1f
                val bx = cx + rb * 0.38f * cos(a)
                val by = cy + rb * 0.38f * sin(a * 1.27f)
                val br = rb * (0.78f + 0.08f * sin(t * 1.3f + k) + amp)
                p.shader = RadialGradient(bx, by, br, intArrayOf(Theme.alpha(cores[k], 0xE6), Theme.alpha(cores[k], 0x55), Theme.alpha(cores[k], 0)), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
                cv.drawCircle(bx, by, br, p)
            }
            // reflexo de vidro em cima
            p.shader = RadialGradient(cx - rb * 0.3f, cy - rb * 0.4f, rb * 0.6f, intArrayOf(Theme.alpha(Color.WHITE, 0x70), Theme.alpha(Color.WHITE, 0)), null, Shader.TileMode.CLAMP)
            cv.drawCircle(cx, cy, rb, p)
            p.shader = null
        }
        cv.restore()
        // continua só se estiver na tela; parada anima mais devagar e sem "Animações" (Estúdio) quase não mexe (bateria)
        val prox = when {
            !getGlobalVisibleRect(vis) -> 400L
            !Prefs.anim -> 500L
            m == 0 -> 50L
            else -> 33L
        }
        if (isAttachedToWindow) postInvalidateDelayed(prox)
    }

    override fun dispatchDraw(cv: Canvas) {
        super.dispatchDraw(cv)
        // anel por cima do rosto/bolha: degradê nas cores do tema, gira; pensando corre rápido
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f) return
        val cx = w / 2f; val cy = h / 2f
        val r = min(w, h) / 2f - 2f * d
        val t = (SystemClock.uptimeMillis() - t0) / 1000f
        val m = modo()
        val ra = r * 0.86f
        val giro = when (m) { 2 -> t * 420f; 1 -> t * 90f; 3 -> t * 140f; else -> t * 30f }
        anel.strokeWidth = (if (m == 0) 2f else 3f) * d
        anel.shader = SweepGradient(cx, cy, intArrayOf(Theme.accent, Theme.accent2, Theme.alpha(Theme.accent2, 0x40), Theme.accent), null)
        cv.save()
        cv.rotate(giro % 360f, cx, cy)
        cv.drawCircle(cx, cy, ra, anel)
        cv.restore()
        anel.shader = null
    }
}
