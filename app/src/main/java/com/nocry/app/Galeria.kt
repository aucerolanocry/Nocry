package com.nocry.app

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject

/** Galeria de temas da comunidade: cada um posta o visual do Estúdio, os outros curtem e usam com um toque */
class GaleriaScreen(a: MainActivity) : Screen(a) {
    override val titulo = "Galeria de temas"
    private var lista: JSONArray? = null
    private var staff = false
    private var ordem = "top"
    private var carregando = false
    private var erro = false
    private var v = 0

    override fun key(): String = "$v|$carregando|$erro|$ordem"
    override fun aoMostrar() { super.aoMostrar(); carregar() }

    private fun carregar() {
        if (carregando) return
        carregando = true; erro = false; v++
        val app = act.applicationContext
        Bg.run({ if (BuildConfig.PREVIEW) demo() else Comunidade.x(app, "gl_lista", JSONObject().put("ordem", ordem)) }, 20_000) { j ->
            carregando = false
            if (j != null && j.optBoolean("ok")) { lista = j.optJSONArray("lista"); staff = j.optBoolean("staff") } else erro = true
            v++; redesenha()
        }
    }

    private fun demo(): JSONObject {
        fun t(nome: String, ap: String, a1: Long, a2: Long, base: Long, cur: Int) = JSONObject().put("id", cur).put("nome", nome).put("apelido", ap).put("curtidas", cur)
            .put("visual", JSONObject().put("a1", a1.toInt()).put("a2", a2.toInt()).put("base", base.toInt()).put("fonte", "orbitron").toString())
        return JSONObject().put("ok", true).put("lista", JSONArray()
            .put(t("Roxo do Mestre", "kauã", 0xFFB14DFF, 0xFFFF4D6D, 0xFF0B0512, 42))
            .put(t("Verde Tóxico", "biel", 0xFF5CFF4A, 0xFF0FA64A, 0xFF020A03, 27))
            .put(t("Gelo Fino", "lari", 0xFFE6F6FF, 0xFF6FC8FF, 0xFF060A12, 15)))
    }

    /** mini do visual: o fundo, a barra com as duas cores e um "botão" de exemplo */
    private fun mini(c: Context, vis: JSONObject): View {
        val a1 = vis.optInt("a1", Theme.accent); val a2 = vis.optInt("a2", a1); val base = vis.optInt("base", 0xFF08090D.toInt())
        val f = LinearLayout(c); f.orientation = LinearLayout.VERTICAL
        f.setPadding(Ui.dp(c, 12), Ui.dp(c, 12), Ui.dp(c, 12), Ui.dp(c, 12))
        f.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Theme.mix(base, a1, 0.28f), base)).apply { cornerRadius = Ui.dp(c, 12).toFloat() }
        val barra = View(c)
        barra.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(a1, a2)).apply { cornerRadius = Ui.dp(c, 99).toFloat() }
        f.addView(barra, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 8)))
        val bt = View(c)
        bt.background = GradientDrawable().apply { setColor(Theme.alpha(a1, 0x33)); setStroke(Ui.dp(c, 1), a1); cornerRadius = Ui.dp(c, 8).toFloat() }
        f.addView(bt, LinearLayout.LayoutParams(Ui.dp(c, 90), Ui.dp(c, 22)).also { it.topMargin = Ui.dp(c, 10) })
        return f
    }

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "Visuais que a galera montou no Estúdio. Toque em usar e o app fica igual. Só vão cores, formato, fonte e efeitos (nunca foto ou vídeo).")
        add(Ui.chips(c,
            Ui.button(c, "mais curtidos", if (ordem == "top") Ui.Kind.PRIMARY else Ui.Kind.GHOST) { if (ordem != "top") { ordem = "top"; carregar() } },
            Ui.button(c, "novos", if (ordem == "novos") Ui.Kind.PRIMARY else Ui.Kind.GHOST) { if (ordem != "novos") { ordem = "novos"; carregar() } },
            Ui.button(c, "postar o meu", Ui.Kind.GHOST, R.drawable.ic_up) { postar() }
        ), 12)
        val l = lista
        if (l == null) {
            add(if (erro) Ui.dica(c, "Sem internet agora. Toque pra tentar de novo.", Ui.Dica.AVISO).also { x -> Ui.clique(x) { carregar() } }
                else Ui.dica(c, "Carregando...", Ui.Dica.INFO), 14)
            return
        }
        if (l.length() == 0) { add(Ui.dica(c, "Ninguém postou ainda. Seja o primeiro: toque em \"postar o meu\".", Ui.Dica.INFO), 14); return }
        for (i in 0 until l.length()) {
            val o = l.optJSONObject(i) ?: continue
            val vis = try { JSONObject(o.optString("visual")) } catch (_: Throwable) { continue }
            val card = Ui.card(c)
            card.addView(mini(c, vis), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 76)))
            val linha = Ui.hbox(c); linha.gravity = Gravity.CENTER_VERTICAL
            val col = Ui.vbox(c)
            col.addView(Ui.text(c, o.optString("nome"), 14f, Ui.TEXT, true))
            col.addView(Ui.text(c, "por ${o.optString("apelido")} · ${o.optInt("curtidas")} ${if (o.optInt("curtidas") == 1) "curtida" else "curtidas"}", 10.5f, Ui.MUTED), Ui.lp(top = 2, c = c))
            linha.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            linha.addView(Ui.button(c, if (o.optBoolean("curti")) "♥" else "♡", Ui.Kind.GHOST) { curtir(o.optInt("id")) })
            linha.addView(Ui.button(c, "usar", Ui.Kind.PRIMARY) { usar(o.optString("nome"), o.optString("visual")) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.leftMargin = Ui.dp(c, 8) })
            card.addView(linha, Ui.lp(top = 10, c = c))
            if (o.optBoolean("minha") || staff) {
                val ap = Ui.text(c, if (o.optBoolean("minha")) "tirar da galeria" else "tirar (staff)", 10.5f, Ui.BAD, true)
                Ui.clique(ap) { apagar(o.optInt("id"), o.optString("nome")) }
                card.addView(ap, Ui.lp(top = 8, c = c))
            }
            add(card, 10)
        }
    }

    private fun usar(nome: String, visual: String) {
        if (!VisualSalvo.aplica(visual)) { Ui.toast(act, "Esse visual estragou"); return }
        act.reaplica()
        Ui.toast(act, "Visual \"$nome\" aplicado")
    }

    private fun curtir(id: Int) {
        val app = act.applicationContext
        Bg.run({ Comunidade.x(app, "gl_curtir", JSONObject().put("id", id)) }) { carregar() }
    }

    private fun apagar(id: Int, nome: String) {
        Ui.dialogConfirma(act, "TIRAR DA GALERIA", "\"$nome\" some da galeria pra todo mundo.", "TIRAR") {
            val app = act.applicationContext
            Bg.run({ Comunidade.x(app, "gl_apagar", JSONObject().put("id", id)) }) { carregar() }
        }
    }

    private fun postar() {
        Ui.dialogTexto(act, "POSTAR MEU VISUAL", "nome do visual (ex.: Roxo do Mestre)") { nome ->
            val n = nome.trim()
            if (n.isEmpty()) { Ui.toast(act, "Dê um nome pro visual"); return@dialogTexto }
            val app = act.applicationContext
            val corpo = JSONObject().put("nome", n.take(30)).put("visual", VisualSalvo.atual()).put("apelido", Prefs.apelido.ifEmpty { License.label() })
            Bg.run({ Comunidade.x(app, "gl_postar", corpo) }) { j ->
                Ui.toast(act, when {
                    j == null -> "Sem internet agora"
                    j.optBoolean("ok") -> "Postado na galeria!"
                    j.optString("reason") == "limite" -> "Você já postou 3 hoje. Tente amanhã."
                    j.optString("reason") == "cheio" -> "Você já tem 12 na galeria. Tire um antes."
                    else -> "Não deu certo"
                })
                if (j?.optBoolean("ok") == true) { ordem = "novos"; carregar() }
            }
        }
    }
}
