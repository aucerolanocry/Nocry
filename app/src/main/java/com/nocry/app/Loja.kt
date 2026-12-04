package com.nocry.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Plano VIP: o servidor manda até quando vale (no ping) */
object Vip {
    fun ate(): Long = Prefs.lerNum("vip_ate")
    fun ativo(): Boolean = BuildConfig.PREVIEW || License.isOwner() || ate() > System.currentTimeMillis()
    fun guarda(t: Long) {
        if (Prefs.lerNum("vip_sinc") != 1L) Prefs.gravaNum("vip_sinc", 1)
        if (t == ate()) return
        Prefs.gravaNum("vip_ate", t)
        Comunidade.versao++
    }
    /** o VIP acabou e a pessoa estava com tema VIP: volta pro tema padrão */
    fun confere(act: MainActivity) {
        // só depois que o servidor disse até quando vai o VIP (senão quem é VIP perderia o tema ao abrir sem internet)
        if (Prefs.lerNum("vip_sinc") == 1L && !ativo() && Prefs.tema.startsWith("v_")) {
            Temas.aplica(Temas.lista[0]); act.reaplica()
            Ui.toast(act, "Seu VIP acabou: o tema voltou pro padrão")
        }
    }
}

/** Loja NOCRY: planos com o preço que o dono põe no painel, pagamento pelo pix e comprovante pelo app */
object Loja {
    @Volatile var dados: JSONObject? = null
    @Volatile var versao = 0

    fun carregar(c: Context): JSONObject? {
        if (BuildConfig.PREVIEW) { dados = demo(); versao++; return dados }
        val j = Comunidade.x(c, "lj_ver") ?: return null
        if (!j.optBoolean("ok")) return null
        dados = j; versao++
        if (j.has("vip_ate")) Vip.guarda(j.optLong("vip_ate"))
        return j
    }

    private fun demo(): JSONObject = JSONObject().put("ok", true).put("aberta", true).put("pix", "exemplo@nocry.app").put("pix_nome", "NOCRY")
        .put("contato", "Discord do NOCRY").put("exp", System.currentTimeMillis() + 12 * 86400000L).put("vip_ate", 0).put("revenda", true)
        .put("planos", JSONArray()
            .put(JSONObject().put("id", "dias7").put("nome", "7 dias").put("dias", 7).put("preco", 10).put("vip", false))
            .put(JSONObject().put("id", "dias30").put("nome", "30 dias").put("dias", 30).put("preco", 25).put("vip", false))
            .put(JSONObject().put("id", "vip30").put("nome", "VIP 30 dias").put("dias", 30).put("preco", 40).put("vip", true)))
        .put("meus", JSONArray().put(JSONObject().put("id", 1).put("t", System.currentTimeMillis() - 3600_000L).put("nome", "30 dias").put("preco", 25).put("status", "ok")))

    /** a foto do comprovante, pequena o bastante pro servidor (até ~300 KB) */
    fun comprovante(c: Context, u: Uri): String? = try {
        val op = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        c.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, op) }
        var amostra = 1
        while (maxOf(op.outWidth, op.outHeight) / amostra > 1600) amostra *= 2
        val b = c.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = amostra }) }
        if (b == null) null else {
            val maior = maxOf(b.width, b.height)
            val esc = if (maior > 1280) 1280f / maior else 1f
            val peq = if (esc < 1f) Bitmap.createScaledBitmap(b, (b.width * esc).toInt(), (b.height * esc).toInt(), true) else b
            var q = 75
            var bytes: ByteArray
            do {
                val out = java.io.ByteArrayOutputStream()
                peq.compress(Bitmap.CompressFormat.JPEG, q, out)
                bytes = out.toByteArray()
                q -= 10
            } while (bytes.size > 290_000 && q >= 35)
            if (bytes.size > 290_000) null else Base64.encodeToString(bytes, Base64.NO_WRAP)
        }
    } catch (_: Throwable) { null }

    fun pedir(c: Context, plano: String, img: String): String {
        val j = Comunidade.x(c, "lj_pedir", JSONObject().put("plano", plano).put("img", img)) ?: return "net"
        return if (j.optBoolean("ok")) "ok" else j.optString("reason")
    }

    fun brl(v: Double): String = "R$ " + String.format(Locale("pt", "BR"), "%.2f", v)
    fun data(t: Long): String = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "BR")).format(Date(t))

    fun copiar(c: Context, rotulo: String, texto: String) {
        try {
            (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(rotulo, texto))
            Ui.toast(c, "$rotulo copiado")
        } catch (_: Throwable) { Ui.toast(c, "Não deu pra copiar") }
    }
}

class LojaScreen(a: MainActivity) : Screen(a) {
    override val titulo = "Loja NOCRY"
    private var carregando = false
    private var erro = false
    private var enviando = false

    override fun key(): String = "${Loja.versao}|$carregando|$erro|$enviando|${Vip.ate()}"
    override fun aoMostrar() { super.aoMostrar(); carregar() }

    private fun carregar() {
        if (carregando) return
        carregando = true; erro = false
        val app = act.applicationContext
        Bg.run({ Loja.carregar(app) }, 20_000) { j -> carregando = false; erro = j == null; redesenha() }
    }

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "Renove sua key ou pegue o Plano VIP. Você paga pelo pix e manda o comprovante aqui; a staff confere e os dias entram sozinhos na sua key.")
        val d = Loja.dados
        if (d == null) {
            add(if (erro) Ui.dica(c, "Sem internet agora. Toque pra tentar de novo.", Ui.Dica.AVISO).also { v -> Ui.clique(v) { carregar() } }
                else Ui.dica(c, "Carregando a loja...", Ui.Dica.INFO), 14)
            return
        }
        // situação da key
        val k = Ui.card(c, forte = true)
        val exp = d.optLong("exp")
        k.addView(Ui.text(c, "SUA KEY", 10.5f, Ui.MUTED, true, mono = true))
        k.addView(Ui.text(c, if (exp > 0) "Vale até ${Loja.data(exp)}" else "Sem data pra vencer", 17f, Ui.TEXT, true), Ui.lp(top = 4, c = c))
        val vip = d.optLong("vip_ate")
        k.addView(Ui.text(c, if (vip > System.currentTimeMillis()) "VIP até ${Loja.data(vip)}" else "Sem VIP", 12f,
            if (vip > System.currentTimeMillis()) 0xFFFFC94A.toInt() else Ui.MUTED, true), Ui.lp(top = 4, c = c))
        add(k, 14)

        if (!d.optBoolean("aberta")) {
            add(Ui.dica(c, "A loja ainda não abriu. Por enquanto fale com a staff pelo suporte pra renovar.", Ui.Dica.INFO), 14)
        } else {
            add(Ui.secao(c, "planos"), 22)
            val ps = d.optJSONArray("planos") ?: JSONArray()
            for (i in 0 until ps.length()) {
                val p = ps.optJSONObject(i) ?: continue
                val card = Ui.card(c, ligado = p.optBoolean("vip"))
                val l = Ui.hbox(c); l.gravity = Gravity.CENTER_VERTICAL
                val col = Ui.vbox(c)
                col.addView(Ui.text(c, p.optString("nome"), 15f, if (p.optBoolean("vip")) 0xFFFFC94A.toInt() else Ui.TEXT, true))
                col.addView(Ui.text(c, if (p.optBoolean("vip")) "${p.optInt("dias")} dias de key + temas VIP, selo VIP no rank e o dobro de pedidos pra IA"
                    else "${p.optInt("dias")} dias a mais na sua key", 10.5f, Ui.MUTED), Ui.lp(top = 2, c = c))
                l.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                l.addView(Ui.text(c, Loja.brl(p.optDouble("preco")), 16f, Ui.TEXT, true, mono = true))
                card.addView(l)
                Ui.clique(card) { pagar(p) }
                add(card, 8)
            }
            d.optString("contato").takeIf { it.isNotBlank() }?.let { add(Ui.text(c, "Dúvida? $it", 11f, Ui.MUTED), 10) }
        }

        val meus = d.optJSONArray("meus")
        if (meus != null && meus.length() > 0) {
            add(Ui.secao(c, "meus pedidos"), 22)
            val itens = ArrayList<View>()
            for (i in 0 until meus.length()) {
                val m = meus.optJSONObject(i) ?: continue
                val st = when (m.optString("status")) { "ok" -> "aprovado ✓"; "recusado" -> "não aprovado"; else -> "esperando a staff" }
                val sub = Loja.data(m.optLong("t")) + " · " + Loja.brl(m.optDouble("preco")) + (m.optString("motivo").takeIf { it.isNotBlank() && it != "null" }?.let { " · $it" } ?: "")
                itens.add(Ui.item(c, m.optString("nome"), sub, R.drawable.ic_log, st))
            }
            add(Ui.grupo(c, null, itens), 8)
        }
        if (d.optBoolean("revenda")) add(Ui.button(c, "painel do revendedor", Ui.Kind.GHOST, R.drawable.ic_crown) { act.abre(RevendaScreen(act)) }, 22)
    }

    /** mostra o pix (QR e copia e cola) e o botão de mandar o comprovante */
    private fun pagar(p: JSONObject) {
        val d = Loja.dados ?: return
        val c = act
        val chave = d.optString("pix")
        val valor = p.optDouble("preco")
        val cc = try { Pix.copiaECola(chave, valor) } catch (_: Throwable) { "" }
        val box = Ui.vbox(c)
        box.addView(Ui.text(c, "${p.optString("nome")} · ${Loja.brl(valor)}", 15f, Ui.TEXT, true))
        if (cc.isNotEmpty()) Pix.qr(cc, Ui.dp(c, 200))?.let { bmp ->
            val iv = ImageView(c); iv.setImageBitmap(bmp)
            box.addView(iv, LinearLayout.LayoutParams(Ui.dp(c, 200), Ui.dp(c, 200)).also { it.topMargin = Ui.dp(c, 12); it.gravity = Gravity.CENTER_HORIZONTAL })
        }
        box.addView(Ui.text(c, "Chave pix: $chave" + (d.optString("pix_nome").takeIf { it.isNotBlank() }?.let { "\nNome: $it" } ?: ""), 12f, Ui.MUTED), Ui.lp(top = 12, c = c))
        box.addView(Ui.chips(c,
            Ui.button(c, "copiar pix copia e cola", Ui.Kind.GHOST) { Loja.copiar(c, "Pix", cc.ifEmpty { chave }) },
            Ui.button(c, "copiar chave", Ui.Kind.GHOST) { Loja.copiar(c, "Chave pix", chave) }
        ), Ui.lp(top = 10, c = c))
        box.addView(Ui.text(c, "Depois de pagar, mande o print do comprovante. A staff confere e os dias entram sozinhos.", 11f, Ui.MUTED), Ui.lp(top = 12, c = c))
        Ui.janela(act, "PAGAR PELO PIX", box, listOf(Triple("fechar", false) {}, Triple("mandar comprovante", true) { if (!enviando) escolher(p.optString("id")) }), icone = R.drawable.ic_key)
    }

    private fun escolher(plano: String) {
        val it = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
        act.aoResultado = { req, res, data ->
            val u = data?.data
            if (req == REQ && res == android.app.Activity.RESULT_OK && u != null) {
                enviando = true; redesenha()
                val app = act.applicationContext
                Bg.run({ Loja.comprovante(app, u)?.let { img -> Loja.pedir(app, plano, img) } ?: "foto" }) { r ->
                    enviando = false
                    Ui.toast(act, when (r) {
                        "ok" -> "Comprovante enviado! Você recebe aviso quando a staff aprovar"
                        "muitos" -> "Você já tem pedidos esperando a staff"
                        "foto" -> "Não consegui abrir essa imagem"
                        "fechada" -> "A loja está fechada agora"
                        "net" -> "Sem internet agora"
                        else -> "Não deu certo, tente de novo"
                    })
                    carregar()
                }
            }
        }
        try {
            @Suppress("DEPRECATION")
            act.startActivityForResult(it, REQ)
        } catch (_: Throwable) { Ui.toast(act, "nenhum app de galeria encontrado") }
    }

    companion object { const val REQ = 7411 }
}

/** revendedor: cria keys gastando os créditos que o dono deu */
class RevendaScreen(a: MainActivity) : Screen(a) {
    override val titulo = "Revendedor"
    private var d: JSONObject? = null
    private var carregando = false
    private var v = 0

    override fun key(): String = "$v|$carregando"
    override fun aoMostrar() { super.aoMostrar(); carregar() }

    private fun carregar() {
        if (carregando) return
        carregando = true
        val app = act.applicationContext
        Bg.run({ if (BuildConfig.PREVIEW) demo() else Comunidade.x(app, "rv_ver") }, 20_000) { j -> carregando = false; d = j; v++; redesenha() }
    }

    private fun demo() = JSONObject().put("ok", true).put("nome", "Loja do Zé").put("creditos", 12).put("vendidas", 8)
        .put("custos", JSONObject().put("7", 1).put("30", 3).put("90", 8))
        .put("keys", JSONArray().put(JSONObject().put("k", "NCRY-EXEM-PLO1").put("dias", 30).put("label", "cliente João").put("t", System.currentTimeMillis()).put("usada", 1)))

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "Crie keys pros seus clientes. Cada key gasta créditos; quem te dá créditos é o dono.")
        val j = d
        if (j == null || !j.optBoolean("ok")) {
            add(Ui.dica(c, if (carregando) "Carregando..." else if (j?.optString("reason") == "denied") "Sua key não é de revendedor." else "Sem internet agora. Toque pra tentar de novo.",
                if (carregando) Ui.Dica.INFO else Ui.Dica.AVISO).also { x -> Ui.clique(x) { carregar() } }, 14)
            return
        }
        val k = Ui.card(c, forte = true, ligado = true)
        k.addView(Ui.text(c, j.optString("nome").uppercase(), 10.5f, Ui.MUTED, true, mono = true))
        k.addView(Ui.gradTexto(c, "${j.optInt("creditos")} créditos", 28f), Ui.lp(top = 2, c = c))
        k.addView(Ui.text(c, "${j.optInt("vendidas")} keys criadas", 11f, Ui.MUTED), Ui.lp(top = 4, c = c))
        add(k, 14)
        add(Ui.secao(c, "criar key"), 22)
        val custos = j.optJSONObject("custos") ?: JSONObject()
        val bts = ArrayList<View>()
        for (dias in listOf("7", "30", "90")) {
            val custo = custos.optInt(dias)
            if (custo <= 0) continue
            bts.add(Ui.button(c, "$dias dias · $custo", Ui.Kind.GHOST) { criarKey(dias, custo) })
        }
        add(Ui.chips(c, *bts.toTypedArray()), 8)
        val ks = j.optJSONArray("keys") ?: JSONArray()
        if (ks.length() > 0) {
            add(Ui.secao(c, "keys que você criou"), 22)
            val itens = ArrayList<View>()
            for (i in 0 until ks.length()) {
                val x = ks.optJSONObject(i) ?: continue
                val key = x.optString("k")
                val sub = "${x.optInt("dias")} dias · " + Loja.data(x.optLong("t")) + (x.optString("label").takeIf { it.isNotBlank() && it != "null" }?.let { " · $it" } ?: "") +
                    if (x.optInt("usada") > 0) " · em uso" else " · ainda não usada"
                itens.add(Ui.item(c, key, sub, R.drawable.ic_copy, "copiar") { Loja.copiar(c, "Key", key) })
            }
            add(Ui.grupo(c, null, itens), 8)
        }
    }

    private fun criarKey(dias: String, custo: Int) {
        Ui.dialogTexto(act, "KEY DE $dias DIAS", "nome do cliente (opcional) · gasta $custo créditos") { nome ->
            val app = act.applicationContext
            Bg.run({ Comunidade.x(app, "rv_criar", JSONObject().put("dias", dias).put("label", nome)) }) { r ->
                when {
                    r == null -> Ui.toast(act, "Sem internet agora")
                    r.optBoolean("ok") -> { Loja.copiar(act, "Key", r.optString("key")); Ui.toast(act, "Key criada e copiada: ${r.optString("key")}") }
                    r.optString("reason") == "sem_creditos" -> Ui.toast(act, "Créditos não dão. Peça mais pro dono.")
                    else -> Ui.toast(act, "Não deu certo")
                }
                carregar()
            }
        }
    }
}
