package com.nocry.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import java.util.Calendar
import java.util.Locale

/**
 * Retrospectiva NOCRY do ano: o resumo do ano de cada um (tudo calculado no celular), pronto pra postar no status.
 * Aparece de 20/12 até 15/01 (faixa no início e uma notificação a partir de 26/12).
 */
object Retro {
    class Numero(val valor: String, val rotulo: String)

    private const val ID_NOTIF = 7301

    /** o ano da retrospectiva: em janeiro ainda é a do ano que passou */
    fun ano(agora: Calendar = Calendar.getInstance()): Int =
        if (agora.get(Calendar.MONTH) == Calendar.JANUARY) agora.get(Calendar.YEAR) - 1 else agora.get(Calendar.YEAR)

    fun temporada(agora: Calendar = Calendar.getInstance()): Boolean {
        val m = agora.get(Calendar.MONTH); val d = agora.get(Calendar.DAY_OF_MONTH)
        return (m == Calendar.DECEMBER && d >= 20) || (m == Calendar.JANUARY && d <= 15)
    }

    private fun inicioDoAno(a: Int): Long = Calendar.getInstance().apply { clear(); set(a, Calendar.JANUARY, 1) }.timeInMillis
    private fun fimDoAno(a: Int): Long = inicioDoAno(a + 1)

    /**
     * a lista de partidas guarda só as últimas 30: a conta do ano fica em contadores próprios.
     * Na 1ª vez, começa pelas partidas que ainda estão na lista (chame antes de pôr uma partida nova na lista).
     */
    fun semeia() {
        val a = Calendar.getInstance().get(Calendar.YEAR)
        if (Prefs.lerNum("retro_sem_$a") == 1L) return
        val l = Partida.lista()
        var n = 0L; var ms = 0L
        for (i in 0 until l.length()) {
            val o = l.optJSONObject(i) ?: continue
            val t = o.optLong("t")
            if (t >= inicioDoAno(a) && t < fimDoAno(a)) { n++; ms += o.optLong("dur") }
        }
        Prefs.gravaNum("retro_partidas_$a", n)
        Prefs.gravaNum("retro_jogo_$a", ms)
        Prefs.gravaNum("retro_sem_$a", 1L)
    }

    /** uma partida nova terminou (Partida chama) */
    fun contaPartida(inicio: Long, dur: Long) {
        val a = Calendar.getInstance().apply { timeInMillis = inicio }.get(Calendar.YEAR)
        Prefs.gravaNum("retro_partidas_$a", Prefs.lerNum("retro_partidas_$a") + 1)
        Prefs.gravaNum("retro_jogo_$a", Prefs.lerNum("retro_jogo_$a") + dur)
    }

    fun numeros(): List<Numero> {
        try { semeia() } catch (_: Throwable) {}
        val a = ano()
        val r = ArrayList<Numero>()
        val dias = (Prefs.extraTxt("dias") ?: "").split(',').count { it.startsWith(a.toString()) && it.length == 8 }
        if (dias > 0) r += Numero("$dias", if (dias == 1) "dia com o NOCRY" else "dias com o NOCRY")
        val horasApp = Prefs.lerNum("uso_total") / 3_600_000L
        if (horasApp > 0) r += Numero("${horasApp}h", "com o app aberto")
        val partidas = Prefs.lerNum("retro_partidas_$a")
        val jogoH = Prefs.lerNum("retro_jogo_$a") / 3_600_000.0
        if (partidas > 0) r += Numero("$partidas", "partidas de Free Fire" + if (jogoH >= 1) " · ${String.format(Locale("pt", "BR"), "%.0f", jogoH)}h jogando" else "")
        val cad = Caderno.resumo(inicioDoAno(a))
        if (cad.salas > 0) {
            r += Numero("${cad.salas}", "salas pelo bot de fila")
            if (cad.ganhou + cad.perdeu > 0) r += Numero("${cad.ganhou}V · ${cad.perdeu}D", "nas apostas marcadas")
            if (cad.maisJogada != "—") r += Numero(cad.maisJogada.substringBefore(" ("), "org que você mais jogou")
        }
        val byp = Prefs.lerNum("byp_total")
        if (byp > 0) r += Numero("$byp", "vezes que usou o bypass")
        val conq = try { Conquistas.todas().count { it.tem } } catch (_: Throwable) { 0 }
        if (conq > 0) r += Numero("$conq", if (conq == 1) "medalha conquistada" else "medalhas conquistadas")
        val tema = if (Prefs.tema == "custom") "Personalizado" else Temas.get(Prefs.tema).nome
        r += Numero(tema, "seu tema")
        return r
    }

    /** aviso uma vez por ano, a partir de 26/12 (chame quando o app abre) */
    fun talvezAvisar(c: Context) {
        val agora = Calendar.getInstance()
        if (!temporada(agora)) return
        if (agora.get(Calendar.MONTH) == Calendar.DECEMBER && agora.get(Calendar.DAY_OF_MONTH) < 26) return
        val a = ano(agora)
        if (Prefs.lerNum("retro_avisou_$a") == 1L) return
        Prefs.gravaNum("retro_avisou_$a", 1L)
        Comunidade.notifica(c, ID_NOTIF, "Sua Retrospectiva NOCRY $a chegou", "Veja como foi o seu ano e poste no status", "retro")
    }

    /** a imagem pronta pra postar (formato de status: 1080 x 1920) */
    fun imagem(c: Context): Bitmap {
        val w = 1080; val h = 1920
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), Theme.mix(Theme.base, Theme.accent, 0.35f), Theme.base, Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = null
        val fonte = Theme.fonte(c, true, true)
        val texto = Theme.fonte(c, false, false)
        p.typeface = fonte
        p.textAlign = Paint.Align.LEFT
        p.color = Theme.alpha(android.graphics.Color.WHITE, 0xB0)
        p.textSize = 44f
        cv.drawText("MINHA RETROSPECTIVA", 90f, 210f, p)
        p.shader = LinearGradient(90f, 0f, 990f, 0f, Theme.luz1(), Theme.luz2(), Shader.TileMode.CLAMP)
        p.textSize = 150f
        cv.drawText("NOCRY ${ano()}", 84f, 370f, p)
        p.shader = null
        var y = 520f
        for (n in numeros().take(8)) {
            val caixa = RectF(80f, y, 1000f, y + 150f)
            p.color = Theme.alpha(android.graphics.Color.WHITE, 0x14)
            cv.drawRoundRect(caixa, 34f, 34f, p)
            p.typeface = fonte
            p.color = Theme.luz1()
            p.textSize = if (n.valor.length > 10) 54f else 70f
            cv.drawText(n.valor, 120f, y + 96f, p)
            val larg = p.measureText(n.valor)
            p.typeface = texto
            p.color = Theme.alpha(android.graphics.Color.WHITE, 0xD0)
            p.textSize = 38f
            val rot = n.rotulo
            val x = (120f + larg + 34f).coerceAtMost(620f)
            cv.drawText(if (p.measureText(rot) > 1000f - x - 30f) rot.take(26) + "…" else rot, x, y + 92f, p)
            y += 175f
        }
        p.typeface = fonte
        p.textAlign = Paint.Align.CENTER
        p.color = Theme.alpha(android.graphics.Color.WHITE, 0x88)
        p.textSize = 36f
        cv.drawText("feito com o NOCRY", w / 2f, h - 110f, p)
        return bmp
    }

    /** salva a imagem e abre o "compartilhar" do Android (status, story, conversa...) */
    fun compartilhar(act: MainActivity) {
        Bg.run({
            try {
                val f = java.io.File(act.filesDir, "retrospectiva_nocry_${ano()}.png")
                f.outputStream().use { imagem(act).compress(Bitmap.CompressFormat.PNG, 100, it) }
                f
            } catch (_: Throwable) { null }
        }) { f ->
            if (f == null) { Ui.toast(act, "não consegui montar a imagem"); return@run }
            try {
                val uri = androidx.core.content.FileProvider.getUriForFile(act, act.packageName + ".fileprovider", f)
                val i = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                act.startActivity(Intent.createChooser(i, "Postar a retrospectiva"))
            } catch (_: Throwable) { Ui.toast(act, "não consegui abrir o compartilhar") }
        }
    }
}

class RetroScreen(a: MainActivity) : Screen(a) {
    override val titulo = "Retrospectiva ${Retro.ano()}"

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "Como foi o seu ano com o NOCRY. Tudo calculado no seu celular.")
        val nums = Retro.numeros()
        val k = Ui.card(c, forte = true, ligado = true)
        k.addView(Ui.text(c, "MINHA RETROSPECTIVA", 10.5f, Ui.MUTED, true, mono = true))
        k.addView(Ui.gradTexto(c, "NOCRY ${Retro.ano()}", 30f), Ui.lp(top = 4, c = c))
        for (n in nums) {
            val l = Ui.hbox(c)
            l.gravity = Gravity.CENTER_VERTICAL
            l.addView(Ui.text(c, n.valor, 22f, Theme.luz1(), true).also { it.maxLines = 1 }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.rightMargin = Ui.dp(c, 12) })
            l.addView(Ui.text(c, n.rotulo, 13f, Ui.TEXT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            k.addView(l, Ui.lp(top = 14, c = c))
        }
        add(k, 14)
        add(Ui.button(c, "postar no status", Ui.Kind.PRIMARY, R.drawable.ic_globe) { Retro.compartilhar(act) }, 16)
        add(Ui.dica(c, "Sai uma imagem no tamanho do status com esses números. Nada disso sai do celular sem você mandar.", Ui.Dica.INFO), 12)
    }
}
