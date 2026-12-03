package com.nocry.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** imagem pra postar o resultado: a partida que acabou ou a posição no rank (no tema de cada um) */
object Compartilhar {
    private const val W = 1080
    private const val H = 1350

    /** monta o fundo, o título e as linhas (rótulo, valor) */
    private fun cartao(c: Context, sobre: String, titulo: String, linhas: List<Pair<String, String>>, rodape: String): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, W.toFloat(), H.toFloat(), Theme.mix(Theme.base, Theme.accent, 0.35f), Theme.base, Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, W.toFloat(), H.toFloat(), p)
        p.shader = null
        val fonte = Theme.fonte(c, true, true)
        p.typeface = fonte
        p.color = Theme.alpha(Color.WHITE, 0xB0)
        p.textSize = 42f
        cv.drawText(sobre.uppercase(), 90f, 190f, p)
        p.shader = LinearGradient(90f, 0f, 990f, 0f, Theme.luz1(), Theme.luz2(), Shader.TileMode.CLAMP)
        p.textSize = if (titulo.length > 10) 108f else 140f
        cv.drawText(titulo, 84f, 340f, p)
        p.shader = null
        var y = 440f
        for ((rot, valor) in linhas.take(6)) {
            p.color = Theme.alpha(Color.WHITE, 0x14)
            cv.drawRoundRect(RectF(80f, y, 1000f, y + 140f), 28f, 28f, p)
            p.color = Theme.alpha(Color.WHITE, 0x99)
            p.textSize = 34f
            p.typeface = Theme.fonte(c, false, false)
            cv.drawText(rot, 124f, y + 58f, p)
            p.color = Color.WHITE
            p.textSize = 52f
            p.typeface = fonte
            cv.drawText(valor, 124f, y + 116f, p)
            y += 160f
        }
        p.color = Theme.alpha(Color.WHITE, 0x80)
        p.textSize = 34f
        p.typeface = fonte
        cv.drawText(rodape, 90f, H - 90f, p)
        return bmp
    }

    fun partida(c: Context, o: JSONObject): Bitmap {
        val min = o.optLong("dur") / 60000
        val l = ArrayList<Pair<String, String>>()
        l.add("Tempo de jogo" to "$min min")
        val b0 = o.optInt("b0", -1); val b1 = o.optInt("b1", -1)
        if (b0 >= 0 && b1 >= 0) l.add("Bateria" to "$b0% → $b1%")
        val t = o.optDouble("temp", 0.0)
        if (t > 0) l.add("Calor máximo" to "${t.toInt()}°C")
        l.add("Memória" to if (o.optBoolean("memBaixa")) "apertada" else "ok")
        val quando = SimpleDateFormat("dd/MM 'às' HH:mm", Locale("pt", "BR")).format(Date(o.optLong("t")))
        return cartao(c, "minha partida · $quando", if (o.optString("ff") == "max") "FF MAX" else "FREE FIRE", l, "jogado com o NOCRY")
    }

    fun rank(c: Context, pos: Int, r: Rank.Linha, mes: String): Bitmap {
        val l = ArrayList<Pair<String, String>>()
        l.add("Vitórias no mês" to "${r.vit}")
        l.add("Derrotas" to "${r.der}")
        if (r.seq >= 2) l.add("Vitórias seguidas" to "${r.seq}")
        if (r.nivel > 0) l.add("Nível" to "${r.nivel}" + if (r.vip) " · VIP" else "")
        return cartao(c, "${r.apelido} no rank de $mes", "${pos}º LUGAR", l, "rank do NOCRY")
    }

    /** gera o arquivo e abre o "compartilhar" do Android */
    fun mandar(act: MainActivity, nome: String, gera: () -> Bitmap) {
        Bg.run({
            try {
                val f = java.io.File(act.filesDir, "$nome.png")
                f.outputStream().use { gera().compress(Bitmap.CompressFormat.PNG, 100, it) }
                f
            } catch (_: Throwable) { null }
        }) { f ->
            if (f == null) { Ui.toast(act, "não consegui montar a imagem"); return@run }
            try {
                val uri = androidx.core.content.FileProvider.getUriForFile(act, act.packageName + ".fileprovider", f)
                val i = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                act.startActivity(Intent.createChooser(i, "Compartilhar"))
            } catch (_: Throwable) { Ui.toast(act, "não consegui abrir o compartilhar") }
        }
    }
}
