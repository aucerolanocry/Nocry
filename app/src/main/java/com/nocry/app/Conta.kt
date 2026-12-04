package com.nocry.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.util.Base64
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Moedas NOCRY, nível, missões da semana, prêmio por dias seguidos, selo de veterano, molduras e foto do rank.
 * O que vale moeda é conferido no servidor (cada prêmio sai uma vez só). O app só conta o progresso das missões.
 */
object Conta {
    @Volatile var estado: JSONObject? = null
        private set
    @Volatile var versao = 0

    /** a semana igual à do servidor (ISO, horário de Brasília): "2026-49" */
    fun semana(t: Long = System.currentTimeMillis()): String {
        val c = Calendar.getInstance(TimeZone.getTimeZone("America/Sao_Paulo"))
        c.firstDayOfWeek = Calendar.MONDAY
        c.minimalDaysInFirstWeek = 4
        c.timeInMillis = t
        return String.format(Locale.US, "%d-%02d", c.weekYear, c.get(Calendar.WEEK_OF_YEAR))
    }

    /** algo que conta pras missões aconteceu: partidas, byp, dias, ia, teste, comp, salas, tema */
    fun conta(tipo: String) {
        try {
            val k = "mis_${semana()}_$tipo"
            Prefs.gravaNum(k, Prefs.lerNum(k) + 1)
            versao++
        } catch (_: Throwable) {}
    }

    fun progresso(tipo: String): Long = Prefs.lerNum("mis_${semana()}_$tipo")

    fun moedas(): Int = estado?.optInt("moedas") ?: Prefs.lerNum("ct_moedas").toInt()
    fun nivel(): Int = estado?.optInt("nivel", 1) ?: 1

    private fun guarda(j: JSONObject?) {
        if (j == null || !j.optBoolean("ok")) return
        estado = j
        Prefs.gravaNum("ct_moedas", j.optLong("moedas"))
        versao++
    }

    /** busca o estado da conta (chame fora da tela) */
    fun atualizar(c: Context): JSONObject? {
        if (BuildConfig.PREVIEW) { guarda(demo()); return estado }
        val j = Comunidade.x(c, "ct_ver") ?: return null
        guarda(j)
        return j.takeIf { it.optBoolean("ok") }
    }

    /** pega um prêmio. Volta as moedas ganhas (0 = não deu) e o motivo */
    fun pegar(c: Context, id: String, extra: JSONObject = JSONObject()): Pair<Int, String> {
        val j = Comunidade.x(c, "ct_premio", extra.put("id", id)) ?: return 0 to "net"
        if (!j.optBoolean("ok")) return 0 to j.optString("reason")
        guarda(j)
        return j.optInt("ganhou") to "ok"
    }

    /** quando o app abre: pega as moedas do dia sozinho (uma vez por dia) */
    fun aoAbrir(act: MainActivity) {
        if (BuildConfig.PREVIEW || Prefs.licKey == null) return
        val hoje = java.text.SimpleDateFormat("yyyyMMdd", Locale.US).also { it.timeZone = TimeZone.getTimeZone("America/Sao_Paulo") }.format(java.util.Date())
        if (Prefs.extraTxt("ct_dia") == hoje) return
        val app = act.applicationContext
        Bg.run({
            val (m, motivo) = pegar(app, "dia_$hoje")
            if (motivo == "ok" || motivo == "ja_pegou") Prefs.extraTxt("ct_dia", hoje)
            m
        }) { m -> if (m > 0) Ui.toast(act, "+$m moedas NOCRY pelo dia de hoje") }
    }

    /** exemplo pra prévia e prints (sem servidor) */
    private fun demo(): JSONObject {
        val sem = semana()
        val ms = org.json.JSONArray()
        fun m(id: String, nome: String, meta: Int, tipo: String, moedas: Int, pego: Boolean) =
            ms.put(JSONObject().put("id", id).put("nome", nome).put("meta", meta).put("tipo", tipo).put("moedas", moedas).put("pego", pego))
        m("partidas5", "Jogue 5 partidas de Free Fire", 5, "partidas", 40, false)
        m("bypass3", "Use o bypass 3 vezes", 3, "byp", 30, true)
        m("ia3", "Peça 3 coisas pra IA", 3, "ia", 25, false)
        m("tema1", "Troque o tema no Estúdio", 1, "tema", 15, false)
        return JSONObject().put("ok", true).put("moedas", 365).put("xp", 520).put("nivel", 5).put("xp_nivel", 400).put("xp_prox", 625)
            .put("vet", 7).put("pid", "000000000000").put("moldura", "neon").put("molduras", org.json.JSONArray().put("ouro").put("neon"))
            .put("precos", JSONObject().put("ouro", 200).put("neon", 300).put("fogo", 400).put("gelo", 400).put("sangue", 500).put("diamante", 800))
            .put("foto_t", 0).put("semana", sem).put("hoje", "20261203").put("missoes", ms).put("seq7_pego", false).put("seq30_pego", false)
            .put("premios", JSONObject().put("dia", 5).put("seq7", 40).put("seq30", 150))
    }

    fun mudaMoldura(c: Context, id: String): String {
        val j = Comunidade.x(c, "ct_moldura", JSONObject().put("id", id)) ?: return "net"
        if (!j.optBoolean("ok")) return j.optString("reason")
        guarda(j); return "ok"
    }

    /** manda a foto do perfil (a do Estúdio) pro rank, pequena */
    fun mandarFoto(c: Context): String {
        val b = Perfil.foto(c) ?: return "sem_foto"
        val lado = minOf(b.width, b.height)
        val quad = Bitmap.createBitmap(b, (b.width - lado) / 2, (b.height - lado) / 2, lado, lado)
        val peq = Bitmap.createScaledBitmap(quad, 160, 160, true)
        val out = java.io.ByteArrayOutputStream()
        peq.compress(Bitmap.CompressFormat.JPEG, 78, out)
        val img = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        val j = Comunidade.x(c, "ct_foto", JSONObject().put("img", img)) ?: return "net"
        if (!j.optBoolean("ok")) return j.optString("reason")
        guarda(j); return "ok"
    }

    fun tirarFoto(c: Context): String {
        val j = Comunidade.x(c, "ct_foto", JSONObject().put("apagar", true)) ?: return "net"
        if (!j.optBoolean("ok")) return j.optString("reason")
        guarda(j); return "ok"
    }

    // ---- fotos do rank (baixa uma vez e guarda)
    private val fotos = LruCache<String, Bitmap>(60)
    private val semFoto = HashSet<String>()

    fun fotoDe(c: Context, pid: String, fv: Long, pronto: (Bitmap?) -> Unit) {
        if (pid.isEmpty() || fv <= 0) { pronto(null); return }
        val k = "$pid|$fv"
        fotos.get(k)?.let { pronto(it); return }
        if (k in semFoto) { pronto(null); return }
        val app = c.applicationContext
        Bg.run({
            try {
                val j = Comunidade.x(app, "ct_foto_de", JSONObject().put("pid", pid))
                val img = j?.optString("img").orEmpty()
                if (img.isEmpty()) null else Base64.decode(img, Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            } catch (_: Throwable) { null }
        }) { b -> if (b != null) fotos.put(k, b) else semFoto.add(k); pronto(b) }
    }

    /** cor de cada moldura */
    fun corMoldura(id: String): IntArray? = when (id) {
        "ouro" -> intArrayOf(0xFFFFD54A.toInt(), 0xFFB8860B.toInt())
        "neon" -> intArrayOf(0xFF22E4FF.toInt(), 0xFFFF3CAC.toInt())
        "fogo" -> intArrayOf(0xFFFFB020.toInt(), 0xFFFF2A00.toInt())
        "gelo" -> intArrayOf(0xFFE6F6FF.toInt(), 0xFF6FC8FF.toInt())
        "sangue" -> intArrayOf(0xFFFF2337.toInt(), 0xFF5A0010.toInt())
        "diamante" -> intArrayOf(0xFF9EF6FF.toInt(), 0xFFFF8AF0.toInt())
        else -> null
    }

    val NOMES_MOLDURA = linkedMapOf("ouro" to "Ouro", "neon" to "Neon", "fogo" to "Fogo", "gelo" to "Gelo", "sangue" to "Sangue", "diamante" to "Diamante")

    /** selo de veterano pelo tempo de key */
    fun selo(meses: Int): String? = when {
        meses >= 12 -> "veterano 1 ano+"
        meses >= 6 -> "veterano 6 meses"
        meses >= 3 -> "veterano 3 meses"
        meses >= 1 -> "veterano 1 mês"
        else -> null
    }

    // ---- "fulano te passou no rank"
    private const val ID_PASSOU = 7303

    /** confere a posição no rank do mês (no máximo a cada 30 min) e avisa quem te passou */
    fun conferePassou(c: Context) {
        if (BuildConfig.PREVIEW || Prefs.licKey == null) return
        val agora = System.currentTimeMillis()
        if (agora - Prefs.lerNum("rk_pos_t") < 30 * 60_000L) return
        Prefs.gravaNum("rk_pos_t", agora)
        val mes = Rank.mesAtual()
        val l = Rank.lista(c, mes, "vit") ?: return
        val semDono = l.filter { !it.dono }
        val i = semDono.indexOfFirst { it.eu }
        if (i < 0) return
        val pos = i + 1
        val acima = semDono.take(i).map { it.apelido }
        val antes = Prefs.lerNum("rk_pos").toInt()
        val antesAcima = (Prefs.extraTxt("rk_acima") ?: "").split('\n').filter { it.isNotEmpty() }.toSet()
        val mesAntes = Prefs.extraTxt("rk_pos_mes")
        Prefs.gravaNum("rk_pos", pos.toLong())
        Prefs.extraTxt("rk_acima", acima.joinToString("\n"))
        Prefs.extraTxt("rk_pos_mes", mes)
        if (mesAntes != mes || antes <= 0 || pos <= antes) return
        val novo = acima.lastOrNull { it !in antesAcima } ?: return
        Comunidade.notifica(c, ID_PASSOU, "$novo te passou no Rank", "Você caiu pro ${pos}º lugar no rank do mês. Bora recuperar?", "rank")
    }
}

/** foto redonda do rank com a moldura (ou a inicial do apelido, se não tem foto) */
class AvatarRank(c: Context, private val nome: String, private val moldura: String) : View(c) {
    var foto: Bitmap? = null
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val anel = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val m = android.graphics.Matrix()

    override fun onDraw(cv: Canvas) {
        super.onDraw(cv)
        val w = width.toFloat(); val h = height.toFloat()
        val cores = Conta.corMoldura(moldura)
        val esp = (if (cores != null) 3f else 1.5f) * resources.displayMetrics.density
        val r = minOf(w, h) / 2f - esp
        val b = foto
        if (b != null) {
            val esc = (2 * r) / minOf(b.width, b.height)
            m.reset(); m.setScale(esc, esc); m.postTranslate((w - b.width * esc) / 2f, (h - b.height * esc) / 2f)
            val sh = android.graphics.BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            sh.setLocalMatrix(m)
            p.shader = sh
            cv.drawCircle(w / 2f, h / 2f, r, p)
            p.shader = null
        } else {
            p.shader = null
            p.color = Theme.alpha(Theme.accent, 0x33)
            cv.drawCircle(w / 2f, h / 2f, r, p)
            p.color = Ui.TEXT
            p.textAlign = Paint.Align.CENTER
            p.textSize = r
            p.typeface = Theme.fonte(context, true, true)
            cv.drawText(nome.take(1).uppercase(), w / 2f, h / 2f + r * 0.36f, p)
        }
        anel.strokeWidth = esp
        anel.shader = if (cores != null) android.graphics.LinearGradient(0f, 0f, w, h, cores[0], cores[1], Shader.TileMode.CLAMP) else null
        if (cores == null) anel.color = Theme.alpha(Ui.TEXT, 0x33)
        cv.drawCircle(w / 2f, h / 2f, r + esp / 2f, anel)
    }
}

/** tela das moedas: nível, missões da semana, dias seguidos, molduras e foto do rank */
class ContaScreen(a: MainActivity) : Screen(a) {
    override val titulo = "Moedas e missões"
    private var carregando = false
    private var erro = false

    override fun key(): String = "${Conta.versao}|$carregando|$erro"

    override fun aoMostrar() { super.aoMostrar(); carregar() }

    private fun carregar() {
        if (carregando) return
        carregando = true; erro = false
        val app = act.applicationContext
        Bg.run({ Conta.atualizar(app) }, 20_000) { j -> carregando = false; erro = j == null; redesenha() }
    }

    private fun barra(c: Context, prog: Float): View {
        val fundo = android.widget.FrameLayout(c)
        fundo.background = Ui.shape(c, Theme.alpha(Ui.TEXT, 0x18), 99)
        val cheio = View(c)
        cheio.background = Ui.shape(c, Theme.luz1(), 99)
        fundo.addView(cheio, android.widget.FrameLayout.LayoutParams(0, Ui.dp(c, 6)))
        fundo.addOnLayoutChangeListener { v, l, _, r, _, _, _, _, _ ->
            val lp = cheio.layoutParams
            val alvo = ((r - l) * prog.coerceIn(0f, 1f)).toInt()
            if (lp.width != alvo) { lp.width = alvo; v.post { cheio.layoutParams = lp } }
        }
        return fundo
    }

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "Ganhe moedas abrindo o app, cumprindo as missões da semana e jogando dias seguidos. Use pra pegar molduras pro rank.")
        val e = Conta.estado
        if (e == null) {
            add(if (erro) Ui.dica(c, "Sem internet agora. Toque pra tentar de novo.", Ui.Dica.AVISO).also { v -> Ui.clique(v) { carregar() } }
                else Ui.dica(c, "Carregando...", Ui.Dica.INFO), 14)
            return
        }
        // topo: moedas, nível e selo
        val k = Ui.card(c, forte = true, ligado = true)
        k.addView(Ui.text(c, "MOEDAS NOCRY", 10.5f, Ui.MUTED, true, mono = true))
        k.addView(Ui.gradTexto(c, "${e.optInt("moedas")}", 34f), Ui.lp(top = 2, c = c))
        val nv = e.optInt("nivel", 1)
        val x0 = e.optInt("xp_nivel"); val x1 = e.optInt("xp_prox", 1); val xp = e.optInt("xp")
        k.addView(Ui.text(c, "Nível $nv · ${xp - x0} de ${x1 - x0} pro nível ${nv + 1}", 12f, Ui.TEXT, true), Ui.lp(top = 10, c = c))
        k.addView(barra(c, if (x1 > x0) (xp - x0).toFloat() / (x1 - x0) else 0f), Ui.lp(top = 6, c = c))
        Conta.selo(e.optInt("vet"))?.let { k.addView(Ui.text(c, "★ $it", 12f, Theme.luz1(), true), Ui.lp(top = 10, c = c)) }
        add(k, 14)

        // missões da semana
        add(Ui.secao(c, "missões da semana"), 22)
        add(Ui.text(c, "Mudam toda segunda-feira. Cada uma dá moedas uma vez.", 10.5f, Ui.MUTED), 4)
        val ms = e.optJSONArray("missoes")
        val sem = e.optString("semana")
        for (i in 0 until (ms?.length() ?: 0)) {
            val m = ms!!.optJSONObject(i) ?: continue
            val meta = m.optInt("meta", 1)
            val prog = Conta.progresso(m.optString("tipo")).toInt()
            val pego = m.optBoolean("pego")
            val card = Ui.card(c, ligado = !pego && prog >= meta)
            val l = Ui.hbox(c); l.gravity = Gravity.CENTER_VERTICAL
            val col = Ui.vbox(c)
            col.addView(Ui.text(c, m.optString("nome"), 13f, Ui.TEXT, true))
            col.addView(Ui.text(c, (if (pego) "feita ✓" else "${minOf(prog, meta)} de $meta") + " · +${m.optInt("moedas")} moedas", 10.5f, Ui.MUTED), Ui.lp(top = 2, c = c))
            l.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (!pego && prog >= meta) l.addView(Ui.button(c, "pegar", Ui.Kind.PRIMARY) { pegar("m_${sem}_${m.optString("id")}", JSONObject().put("prog", prog)) })
            card.addView(l)
            if (!pego) card.addView(barra(c, prog.toFloat() / meta), Ui.lp(top = 8, c = c))
            add(card, 8)
        }

        // dias seguidos
        add(Ui.secao(c, "dias seguidos"), 22)
        val seq = Conquistas.diasSeguidos()
        val pr = e.optJSONObject("premios")
        add(Ui.text(c, "Você está com $seq ${if (seq == 1) "dia" else "dias"} seguidos abrindo o app.", 12f, Ui.TEXT), 6)
        fun premioSeq(nome: String, dias: Int, id: String, pego: Boolean, moedas: Int) {
            val l = Ui.hbox(c); l.gravity = Gravity.CENTER_VERTICAL
            l.addView(Ui.text(c, "$nome · +$moedas moedas" + if (pego) " · pego ✓" else if (seq < dias) " · faltam ${dias - seq}" else "", 12f, if (pego) Ui.MUTED else Ui.TEXT, true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (!pego && seq >= dias) l.addView(Ui.button(c, "pegar", Ui.Kind.PRIMARY) { pegar(id, JSONObject().put("seq", seq)) })
            add(Ui.card(c).also { it.addView(l) }, 8)
        }
        premioSeq("7 dias seguidos", 7, "seq7_$sem", e.optBoolean("seq7_pego"), pr?.optInt("seq7") ?: 40)
        premioSeq("30 dias seguidos", 30, "seq30_" + e.optString("hoje").take(6), e.optBoolean("seq30_pego"), pr?.optInt("seq30") ?: 150)

        // molduras
        add(Ui.secao(c, "molduras do rank"), 22)
        add(Ui.text(c, "A moldura aparece em volta da sua foto no rank.", 10.5f, Ui.MUTED), 4)
        val tem = e.optJSONArray("molduras")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet()
        val usando = e.optString("moldura")
        val precos = e.optJSONObject("precos")
        val itens = ArrayList<View>()
        for ((id, nome) in Conta.NOMES_MOLDURA) {
            val preco = precos?.optInt(id) ?: 0
            val valor = when { id == usando -> "usando"; id in tem -> "usar"; else -> "$preco" }
            itens.add(Ui.item(c, nome, when { id == usando -> "toque pra tirar"; id in tem -> "você já tem"; else -> "$preco moedas" }, R.drawable.ic_crown, valor) {
                if (id == usando) muda("") else if (id in tem) muda(id)
                else Ui.dialogConfirma(act, "PEGAR MOLDURA $nome".uppercase(), "Custa $preco moedas. Você tem ${e.optInt("moedas")}.", "PEGAR") { muda(id) }
            })
        }
        add(Ui.grupo(c, null, itens), 8)

        // foto
        add(Ui.secao(c, "foto no rank"), 22)
        val temFoto = e.optLong("foto_t") > 0
        add(Ui.text(c, if (temFoto) "Sua foto aparece no rank pra todo mundo." else "Sua foto do perfil (a do Estúdio) pode aparecer no rank.", 11f, Ui.MUTED), 4)
        add(Ui.chips(c,
            Ui.button(c, if (temFoto) "trocar pela foto do perfil" else "mostrar minha foto no rank", Ui.Kind.PRIMARY) { foto(true) },
            *(if (temFoto) arrayOf<View>(Ui.button(c, "tirar", Ui.Kind.GHOST) { foto(false) }) else emptyArray<View>())
        ), 8)
        add(Ui.text(c, "Foto com nudez, violência ou de outra pessoa é tirada pela staff.", 10f, Ui.MUTED), 8)
    }

    private fun pegar(id: String, extra: JSONObject) {
        val app = act.applicationContext
        Bg.run({ Conta.pegar(app, id, extra) }) { (m, motivo) ->
            Ui.toast(act, when {
                m > 0 -> "+$m moedas!"
                motivo == "ja_pegou" -> "Você já pegou esse prêmio"
                motivo == "net" -> "Sem internet agora. Tente de novo."
                else -> "Esse prêmio ainda não dá pra pegar"
            })
            redesenha()
        }
    }

    private fun muda(id: String) {
        val app = act.applicationContext
        Bg.run({ Conta.mudaMoldura(app, id) }) { r ->
            Ui.toast(act, when (r) { "ok" -> if (id.isEmpty()) "Moldura tirada" else "Moldura no rank!"; "sem_moedas" -> "Moedas não dão ainda"; "net" -> "Sem internet agora"; else -> "Não deu certo" })
            redesenha()
        }
    }

    private fun foto(mandar: Boolean) {
        val app = act.applicationContext
        Ui.toast(act, "enviando...")
        Bg.run({ if (mandar) Conta.mandarFoto(app) else Conta.tirarFoto(app) }) { r ->
            Ui.toast(act, when (r) { "ok" -> if (mandar) "Foto no rank!" else "Foto tirada do rank"; "sem_foto" -> "Escolha uma foto no seu perfil primeiro (toque na sua foto no início)"; "net" -> "Sem internet agora"; else -> "Não deu certo" })
            redesenha()
        }
    }
}
