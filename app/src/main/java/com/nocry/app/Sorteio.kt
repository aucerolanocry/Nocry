package com.nocry.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import org.json.JSONObject

/**
 * Sorteio ao vivo: o dono (ou a staff) cria no painel ou aqui no app; quem tem key entra; na hora a roleta
 * gira no app de todo mundo ao mesmo tempo e para em quem ganhou (o servidor escolhe, o app só mostra).
 */
object Sorteio {
    private const val ID_NOTIF = 7304
    @Volatile var atual: JSONObject? = null
        private set
    /** roleta que ainda não foi mostrada (id do sorteio que girou) */
    @Volatile private var pendente = 0L

    fun doPing(c: Context, j: JSONObject) {
        val s = j.optJSONObject("sorteio")
        val antes = atual
        atual = s
        if ((antes?.toString() ?: "") != (s?.toString() ?: "")) Comunidade.versao++
        if (s == null) return
        val id = s.optLong("id")
        // sorteio novo: avisa uma vez
        if (s.optString("status") == "aberto" && Prefs.lerNum("sr_avisado") != id) {
            Prefs.gravaNum("sr_avisado", id)
            if (!s.optBoolean("eu")) Comunidade.notifica(c.applicationContext, ID_NOTIF, "Sorteio valendo: ${s.optString("premio")}", "Toque pra entrar. A roleta gira ao vivo no app.", "sorteio")
        }
        // girou: mostra a roleta pra quem estava dentro (uma vez)
        if (s.optString("status") == "girado" && s.optBoolean("eu") && Prefs.lerNum("sr_visto") != id) {
            if (Presenca.naTela) pendente = id
            else {
                Prefs.gravaNum("sr_visto", id)
                Comunidade.notifica(c.applicationContext, ID_NOTIF, if (s.optBoolean("ganhei")) "Você ganhou o sorteio!" else "Saiu o resultado do sorteio",
                    if (s.optBoolean("ganhei")) s.optString("premio") else "Quem ganhou: ${s.optString("vencedor")}", "sorteio")
            }
        }
    }

    /** chamado a cada 1,2 s com o app aberto: abre a roleta quando o sorteio gira */
    fun talvezMostrar(act: MainActivity) {
        val id = pendente
        if (id == 0L) return
        pendente = 0L
        Prefs.gravaNum("sr_visto", id)
        if (act.atual() !is SorteioScreen) act.abre(SorteioScreen(act, girar = true))
    }

    fun entrar(c: Context): String {
        val ap = Prefs.apelido.ifEmpty { License.label() }.ifEmpty { "jogador" }
        val j = Comunidade.x(c, "sr_entrar", JSONObject().put("apelido", ap)) ?: return "net"
        return if (j.optBoolean("ok")) "ok" else j.optString("reason")
    }
}

/** a roleta: fatias com os nomes, seta em cima; gira e para no vencedor */
class RoletaView(c: Context) : View(c) {
    var nomes: List<String> = emptyList()
        set(v) { field = v; invalidate() }
    private var angulo = 0f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val seta = Path()
    var aoParar: (() -> Unit)? = null

    /** ângulo em que o meio da fatia do vencedor fica embaixo da seta (em cima, 270°) */
    private fun alvo(vencedor: String): Float {
        val i = nomes.indexOf(vencedor).coerceAtLeast(0)
        val fatia = 360f / nomes.size.coerceAtLeast(1)
        val a = 270f - (i * fatia + fatia / 2f)
        return ((a % 360f) + 360f) % 360f
    }

    /** já parado no vencedor (sem animação) */
    fun mostrar(vencedor: String) { angulo = alvo(vencedor); invalidate() }

    fun girar(vencedor: String) {
        val fatia = 360f / nomes.size.coerceAtLeast(1)
        val fim = 6 * 360f + alvo(vencedor)
        var ultimaFatia = -1
        ValueAnimator.ofFloat(0f, fim).apply {
            duration = 6500
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener { a ->
                angulo = a.animatedValue as Float
                val f = (((270f - angulo) % 360f + 360f) % 360f / fatia).toInt()
                if (f != ultimaFatia) { ultimaFatia = f; performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); aoParar?.invoke() }
            })
            start()
        }
    }

    override fun onDraw(cv: Canvas) {
        super.onDraw(cv)
        val w = width.toFloat(); val h = height.toFloat()
        val r = minOf(w, h) / 2f - Ui.dp(context, 10)
        val cx = w / 2f; val cy = h / 2f + Ui.dp(context, 6)
        val l = nomes.ifEmpty { listOf("...") }
        val fatia = 360f / l.size
        val box = RectF(cx - r, cy - r, cx + r, cy + r)
        for ((i, nome) in l.withIndex()) {
            p.style = Paint.Style.FILL
            p.color = if (i % 2 == 0) Theme.alpha(Theme.luz1(), 0xD0) else Theme.alpha(Theme.luz2(), 0x90)
            cv.drawArc(box, angulo + i * fatia, fatia, true, p)
            // nome na fatia
            cv.save()
            cv.rotate(angulo + i * fatia + fatia / 2f, cx, cy)
            p.color = 0xFF0A0A0F.toInt()
            p.textSize = Ui.dp(context, if (l.size > 12) 9 else 12).toFloat()
            p.typeface = Theme.fonte(context, true, true)
            p.textAlign = Paint.Align.RIGHT
            cv.drawText(nome.take(14), cx + r - Ui.dp(context, 12), cy + p.textSize / 3f, p)
            cv.restore()
        }
        p.style = Paint.Style.STROKE; p.strokeWidth = Ui.dp(context, 3).toFloat(); p.color = Theme.base
        cv.drawCircle(cx, cy, r, p)
        p.style = Paint.Style.FILL; p.color = Theme.base
        cv.drawCircle(cx, cy, r * 0.16f, p)
        // seta em cima
        val s = Ui.dp(context, 14).toFloat()
        seta.reset(); seta.moveTo(cx - s, cy - r - s * 0.9f); seta.lineTo(cx + s, cy - r - s * 0.9f); seta.lineTo(cx, cy - r + s * 0.8f); seta.close()
        p.color = Ui.TEXT
        cv.drawPath(seta, p)
    }
}

class SorteioScreen(a: MainActivity, girar: Boolean = false) : Screen(a) {
    private var animar = girar
    override val titulo = "Sorteio ao vivo"
    private var dados: JSONObject? = null
    private var carregando = false
    private var v = 0
    private var girou = false
    private var parou = false

    override fun key(): String = "$v|$carregando|$parou"
    override fun aoMostrar() { super.aoMostrar(); carregar() }
    override fun leve() {
        // passou da hora: confere de novo (o servidor gira sozinho)
        val s = dados?.optJSONObject("sorteio") ?: return
        if (s.optString("status") == "aberto" && System.currentTimeMillis() > s.optLong("fim") + 4000 && !carregando) carregar()
    }

    private fun carregar() {
        if (carregando) return
        carregando = true
        val app = act.applicationContext
        Bg.run({ if (BuildConfig.PREVIEW) demo() else Comunidade.x(app, "sr_ver") }, 20_000) { j -> carregando = false; dados = j; v++; redesenha() }
    }

    private fun demo() = JSONObject().put("ok", true).put("staff", true)
        .put("sorteio", JSONObject().put("id", 1).put("premio", "30 dias de key").put("dias", 30).put("fim", System.currentTimeMillis() + 9 * 60000).put("status", "aberto").put("n", 6).put("eu", false))
        .put("nomes", org.json.JSONArray(listOf("kauã", "biel", "lari", "zé", "duda", "vini")))

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "Entre com um toque. Na hora marcada a roleta gira no app de todo mundo e para em quem ganhou.")
        val j = dados
        if (j == null) { add(Ui.dica(c, if (carregando) "Carregando..." else "Sem internet agora. Toque pra tentar de novo.", if (carregando) Ui.Dica.INFO else Ui.Dica.AVISO).also { x -> Ui.clique(x) { carregar() } }, 14); return }
        val s = j.optJSONObject("sorteio")
        val staff = j.optBoolean("staff")
        val nomes = j.optJSONArray("nomes")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        if (s == null) {
            add(Ui.dica(c, "Nenhum sorteio agora. Quando tiver, você recebe um aviso.", Ui.Dica.INFO), 14)
            if (staff) add(Ui.button(c, "criar sorteio", Ui.Kind.PRIMARY, R.drawable.ic_trofeu) { criarSorteio() }, 14)
            return
        }
        val k = Ui.card(c, forte = true, ligado = true)
        k.addView(Ui.text(c, "PRÊMIO", 10.5f, Ui.MUTED, true, mono = true))
        k.addView(Ui.gradTexto(c, s.optString("premio"), 24f), Ui.lp(top = 2, c = c))
        val aberto = s.optString("status") == "aberto"
        val falta = ((s.optLong("fim") - System.currentTimeMillis()) / 60000).coerceAtLeast(0)
        k.addView(Ui.text(c, if (aberto) "${s.optInt("n")} participando · gira em ${if (falta < 1) "menos de 1 min" else "$falta min"}" else "${s.optInt("n")} participaram",
            12f, Ui.TEXT, true), Ui.lp(top = 8, c = c))
        add(k, 14)

        val roleta = RoletaView(c)
        roleta.nomes = nomes.take(16).let { l -> val venc = s.optString("vencedor"); if (venc.isNotEmpty() && venc !in l) l.dropLast(1) + venc else l }
        add(roleta, 14)
        roleta.layoutParams = (roleta.layoutParams as LinearLayout.LayoutParams).also { it.height = Ui.dp(c, 300) }

        if (!aberto && s.optString("vencedor").isNotEmpty()) {
            val venc = s.optString("vencedor")
            val res = Ui.text(c, if (parou || !animar) (if (s.optBoolean("ganhei")) "VOCÊ GANHOU! 🎉" else "Ganhou: $venc") else "girando...", 18f, Ui.TEXT, true)
            res.gravity = Gravity.CENTER
            add(res, 12)
            if (animar && !girou) {
                girou = true
                roleta.post { roleta.aoParar = { parou = true; v++; redesenha() }; roleta.girar(venc) }
            } else roleta.mostrar(venc)
            if (s.optBoolean("ganhei") && (parou || !animar)) add(Ui.text(c, if (s.optInt("dias") > 0) "Os ${s.optInt("dias")} dias já estão na sua key." else "A staff vai falar com você pelo suporte.", 11f, Ui.MUTED).also { it.gravity = Gravity.CENTER }, 6)
            return
        }
        if (aberto) {
            if (s.optBoolean("eu")) add(Ui.dica(c, "Você está dentro! Deixe o app aberto na hora pra ver a roleta girar.", Ui.Dica.INFO), 6)
            else add(Ui.button(c, "participar", Ui.Kind.PRIMARY, R.drawable.ic_trofeu) { entrar() }, 6)
            if (staff) add(Ui.chips(c,
                Ui.button(c, "girar agora", Ui.Kind.GHOST) { acao("sr_girar", "GIRAR AGORA?", "A roleta gira no app de todo mundo e mostra quem ganhou.") },
                Ui.button(c, "cancelar", Ui.Kind.GHOST) { acao("sr_cancelar", "CANCELAR O SORTEIO?", "Ele some pra todo mundo.") }
            ), 14)
        }
    }

    private fun entrar() {
        val app = act.applicationContext
        Bg.run({ if (BuildConfig.PREVIEW) "ok" else Sorteio.entrar(app) }) { r ->
            Ui.toast(act, when (r) { "ok" -> "Você está no sorteio!"; "fechado" -> "Esse sorteio já fechou"; "net" -> "Sem internet agora"; else -> "Não deu certo" })
            carregar()
        }
    }

    private fun acao(op: String, titulo: String, texto: String) {
        Ui.dialogConfirma(act, titulo, texto, "SIM") {
            val app = act.applicationContext
            Bg.run({ Comunidade.x(app, op) }) { j ->
                if (op == "sr_girar" && j?.optBoolean("ok") == true) dadosGirar()
                else { if (j?.optString("reason") == "ninguem") Ui.toast(act, "Ninguém entrou: sorteio cancelado"); carregar() }
            }
        }
    }

    /** quem girou daqui também vê a roleta rodando */
    private fun dadosGirar() {
        val app = act.applicationContext
        carregando = true
        Bg.run({ Comunidade.x(app, "sr_ver") }, 20_000) { j -> carregando = false; dados = j; animar = true; girou = false; parou = false; v++; redesenha() }
    }

    private fun criarSorteio() {
        Ui.dialogTexto(act, "PRÊMIO DO SORTEIO", "ex.: 30 dias de key") { premio ->
            if (premio.isBlank()) return@dialogTexto
            Ui.dialogEscolha(act, "GIRA EM QUANTO TEMPO?", listOf("5 minutos", "15 minutos", "30 minutos", "1 hora")) { i ->
                val min = listOf(5, 15, 30, 60)[i]
                val dias = Regex("(\\d+)\\s*dias?").find(premio.lowercase())?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val app = act.applicationContext
                Bg.run({ Comunidade.x(app, "sr_criar", JSONObject().put("premio", premio.trim()).put("minutos", min).put("dias", if (premio.lowercase().contains("key")) dias else 0)) }) { j ->
                    Ui.toast(act, if (j?.optBoolean("ok") == true) "Sorteio criado! Já aparece pra todo mundo" else "Não deu certo")
                    carregar()
                }
            }
        }
    }
}
