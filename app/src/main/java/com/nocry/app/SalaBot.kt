package com.nocry.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.view.View
import io.github.muntashirakon.adb.AdbStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bot que cria sala no Free Fire (só o dono), numa conta que ele deixa só pra isso.
 * Ensinar: o dono cria uma sala uma vez com o dedo; o app grava onde ele tocou (getevent pelo ADB).
 * Criar: o app abre o FF, repete os toques no mesmo ritmo, digita a senha onde foi marcado,
 * tira um print e a IA do servidor lê o ID e a senha. Aí avisa e copia.
 * Não conversa com o servidor do FF nem usa token: é só o celular tocando sozinho na tela.
 */
object SalaBot {
    class Passo(val x: Int, val y: Int, val espera: Long, val texto: String)

    @Volatile var gravando = false
        private set
    @Volatile var rodando = false
        private set
    @Volatile var estado = ""
    @Volatile var versao = 0
    @Volatile private var stream: AdbStream? = null
    private const val ID_NOTIF = 7305

    fun passos(): List<Passo> = try {
        val a = JSONArray(Prefs.extraTxt("sala_passos") ?: "[]")
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { Passo(it.optInt("x"), it.optInt("y"), it.optLong("e"), it.optString("tx")) } }
    } catch (_: Throwable) { emptyList() }

    fun salvar(l: List<Passo>) {
        val a = JSONArray()
        for (p in l) a.put(JSONObject().put("x", p.x).put("y", p.y).put("e", p.espera).put("tx", p.texto))
        Prefs.extraTxt("sala_passos", a.toString()); versao++
    }

    var senha: String
        get() = Prefs.extraTxt("sala_senha") ?: ""
        set(v) { Prefs.extraTxt("sala_senha", v.take(20)); versao++ }

    /** quanto espera o FF abrir antes do 1º toque (s) */
    var esperaAbrir: Int
        get() = Prefs.lerNum("sala_espera", 12L).toInt()
        set(v) { Prefs.gravaNum("sala_espera", v.toLong().coerceIn(4, 60)); versao++ }

    fun ff(c: Context): String? = listOf(Const.FF_NORMAL, Const.FF_MAX).firstOrNull { c.packageManager.getLaunchIntentForPackage(it) != null }

    private fun abrirFF(c: Context): Boolean {
        val p = ff(c) ?: return false
        return try { c.startActivity(c.packageManager.getLaunchIntentForPackage(p)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (_: Throwable) { false }
    }

    // ---------------------------------------------------------------- tela do aparelho
    private class Toque(val dev: String, val maxX: Int, val maxY: Int)

    /** acha o "touchscreen" no getevent (o que tem ABS_MT_POSITION_X) e o máximo de X e Y */
    private fun acharToque(): Toque? {
        val r = Adb.exec("getevent -lp </dev/null 2>/dev/null", 10000)
        if (!r.ok) return null
        var dev = ""; var mx = -1; var my = -1
        var achado: Toque? = null
        for (l in r.out.lines()) {
            if (l.startsWith("add device")) {
                if (achado == null && dev.isNotEmpty() && mx > 0 && my > 0) achado = Toque(dev, mx, my)
                dev = l.substringAfter(": ", "").trim(); mx = -1; my = -1
            } else if (l.contains("ABS_MT_POSITION_X")) mx = Regex("max (\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            else if (l.contains("ABS_MT_POSITION_Y")) my = Regex("max (\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        }
        if (achado == null && dev.isNotEmpty() && mx > 0 && my > 0) achado = Toque(dev, mx, my)
        return achado
    }

    /** tamanho natural da tela (em pé) e o giro atual (0..3) */
    private fun tela(): Triple<Int, Int, Int> {
        val tam = Adb.exec("wm size", 5000).out
        val m = Regex("Physical size: (\\d+)x(\\d+)").find(tam)
        val w = m?.groupValues?.get(1)?.toIntOrNull() ?: 1080
        val h = m?.groupValues?.get(2)?.toIntOrNull() ?: 2400
        val inp = Adb.exec("dumpsys input | grep -m1 -E 'orientation=|SurfaceOrientation'", 8000).out
        val rot = Regex("orientation=(\\d)").find(inp)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("SurfaceOrientation: (\\d)").find(inp)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return Triple(minOf(w, h), maxOf(w, h), rot)
    }

    /** ponto cru do touchscreen → ponto que o "input tap" entende no giro atual */
    private fun converte(rx: Int, ry: Int, t: Toque, w: Int, h: Int, rot: Int): Pair<Int, Int> {
        val px = rx * w / (t.maxX + 1)
        val py = ry * h / (t.maxY + 1)
        return when (rot) {
            1 -> py to (w - px)
            2 -> (w - px) to (h - py)
            3 -> (h - py) to px
            else -> px to py
        }
    }

    // ---------------------------------------------------------------- ensinar
    fun ensinar(c: Context) {
        if (gravando || rodando) return
        val app = c.applicationContext
        gravando = true; estado = "preparando..."; versao++
        Thread {
            try {
                if (!Adb.ensure(app)) { estado = "O ADB não está ligado. Ligue na Conexão primeiro."; return@Thread }
                val t = acharToque() ?: run { estado = "Não achei a tela de toque deste celular no ADB."; return@Thread }
                if (!abrirFF(app)) { estado = "Free Fire não instalado."; return@Thread }
                Thread.sleep(2500)
                val (w, h, rot) = tela()
                val novos = ArrayList<Passo>()
                var x = -1; var y = -1; var desceu = false; var ultimo = System.currentTimeMillis()
                estado = "gravando: crie a sala no FF e volte pro NOCRY quando o ID aparecer"; versao++
                Comunidade.notifica(app, ID_NOTIF, "Gravando os toques", "Crie a sala no Free Fire. Quando o ID aparecer, volte pro NOCRY.", "sala")
                val s = Adb.stream("getevent -l ${t.dev}") ?: run { estado = "Não consegui ouvir os toques."; return@Thread }
                stream = s
                val leitor = java.io.BufferedReader(java.io.InputStreamReader(s.openInputStream()))
                while (gravando) {
                    val l = leitor.readLine() ?: break
                    when {
                        l.contains("ABS_MT_POSITION_X") -> x = l.trim().split(Regex("\\s+")).last().toLongOrNull(16)?.toInt() ?: x
                        l.contains("ABS_MT_POSITION_Y") -> y = l.trim().split(Regex("\\s+")).last().toLongOrNull(16)?.toInt() ?: y
                        l.contains("BTN_TOUCH") && l.contains("DOWN") -> desceu = true
                        l.contains("BTN_TOUCH") && l.contains("UP") && desceu -> {
                            desceu = false
                            if (x >= 0 && y >= 0) {
                                val agora = System.currentTimeMillis()
                                val (sx, sy) = converte(x, y, t, w, h, rot)
                                novos.add(Passo(sx, sy, (agora - ultimo).coerceIn(300, 15_000), ""))
                                ultimo = agora
                                estado = "gravando: ${novos.size} toques"; versao++
                            }
                        }
                    }
                }
                try { s.close() } catch (_: Throwable) {}
                // o último toque costuma ser o de voltar pro NOCRY (barra de navegação): o dono apaga na lista se for o caso
                if (novos.isNotEmpty()) { salvar(novos); estado = "Gravei ${novos.size} toques. Confira a lista e marque onde digita a senha." }
                else estado = "Nenhum toque gravado."
            } catch (e: Throwable) {
                estado = "Deu erro gravando: ${e.message ?: "?"}"
            } finally {
                gravando = false; stream = null; versao++
            }
        }.also { it.isDaemon = true }.start()
    }

    /** o dono voltou pro NOCRY: para de gravar */
    fun pararGravacao() {
        if (!gravando) return
        gravando = false
        try { stream?.close() } catch (_: Throwable) {}
    }

    // ---------------------------------------------------------------- criar
    fun criar(c: Context, pronto: (JSONObject?) -> Unit) {
        if (gravando || rodando) return
        val l = passos()
        if (l.isEmpty()) { estado = "Ensine primeiro."; versao++; return }
        val app = c.applicationContext
        rodando = true; estado = "abrindo o Free Fire..."; versao++
        Thread {
            var res: JSONObject? = null
            try {
                if (!Adb.ensure(app)) { estado = "O ADB não está ligado. Ligue na Conexão primeiro."; return@Thread }
                if (!abrirFF(app)) { estado = "Free Fire não instalado."; return@Thread }
                Thread.sleep(esperaAbrir * 1000L)
                for ((i, p) in l.withIndex()) {
                    if (!rodando) { estado = "Parado."; return@Thread }
                    if (i > 0) Thread.sleep((p.espera * 12 / 10).coerceIn(700, 12_000))
                    estado = "tocando ${i + 1} de ${l.size}"; versao++
                    Adb.exec("input tap ${p.x} ${p.y}", 5000)
                    val tx = if (p.texto == "{senha}") senha else p.texto
                    if (tx.isNotEmpty()) {
                        Thread.sleep(900)
                        Adb.exec("input text '" + tx.replace("'", "").replace(" ", "%s") + "'", 5000)
                        Thread.sleep(400)
                        Adb.exec("input keyevent 66", 3000)   // enter: fecha o teclado
                    }
                }
                Thread.sleep(3000)
                estado = "lendo o ID na tela..."; versao++
                val img = print() ?: run { estado = "Não consegui tirar o print."; return@Thread }
                val j = Comunidade.x(app, "sala_ler", JSONObject().put("img", img))
                if (j == null) { estado = "Sem internet pra ler o ID."; return@Thread }
                if (!j.optBoolean("ok")) { estado = "A sala foi feita, mas não achei o ID no print. Veja no FF."; return@Thread }
                val senhaLida = j.optString("senha").ifEmpty { senha }
                res = JSONObject().put("id", j.optString("id")).put("senha", senhaLida)
                Loja.copiar(app, "ID da sala", j.optString("id"))
                Comunidade.notifica(app, ID_NOTIF, "Sala criada · ID ${j.optString("id")}", if (senhaLida.isNotEmpty()) "Senha: $senhaLida · o ID já foi copiado" else "O ID já foi copiado", "sala")
                Prefs.extraTxt("sala_ultima", res.toString())
                estado = "Sala criada: ID ${j.optString("id")}" + if (senhaLida.isNotEmpty()) " · senha $senhaLida" else ""
            } catch (e: Throwable) {
                estado = "Deu erro: ${e.message ?: "?"}"
            } finally {
                rodando = false; versao++
                val r = res
                android.os.Handler(android.os.Looper.getMainLooper()).post { pronto(r) }
            }
        }.also { it.isDaemon = true }.start()
    }

    fun parar() { rodando = false }

    /** print da tela pelo ADB, pequeno (JPEG em base64) */
    private fun print(): String? {
        val arq = "/data/local/tmp/nocry_sala.png"
        Adb.exec("screencap -p $arq", 10000)
        val r = Adb.exec("base64 $arq; rm -f $arq", 30000)
        if (!r.ok) return null
        return try {
            val bytes = Base64.decode(r.out.replace(Regex("\\s"), ""), Base64.DEFAULT)
            val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val maior = maxOf(b.width, b.height)
            val esc = if (maior > 1600) 1600f / maior else 1f
            val peq = if (esc < 1f) Bitmap.createScaledBitmap(b, (b.width * esc).toInt(), (b.height * esc).toInt(), true) else b
            val out = java.io.ByteArrayOutputStream()
            peq.compress(Bitmap.CompressFormat.JPEG, 80, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Throwable) { null }
    }
}

/** tela do bot de criar sala (só dono) */
class SalaScreen(a: MainActivity) : Screen(a) {
    override val titulo = "Criar sala no FF"

    override fun key(): String = "${SalaBot.versao}|${SalaBot.gravando}|${SalaBot.rodando}|${SalaBot.estado}"

    override fun aoMostrar() {
        super.aoMostrar()
        // voltou pro NOCRY no meio da gravação: termina de gravar
        if (SalaBot.gravando) SalaBot.pararGravacao()
    }

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "Use uma conta do FF que você deixa só pra isso. Ensine uma vez criando a sala com o dedo; depois o app repete os toques sozinho, lê o ID e a senha e te avisa.")
        if (!License.isOwner() && !BuildConfig.PREVIEW) { add(Ui.dica(c, "Só o dono usa essa função.", Ui.Dica.AVISO), 14); return }
        if (SalaBot.estado.isNotEmpty()) add(Ui.dica(c, SalaBot.estado, if (SalaBot.gravando || SalaBot.rodando) Ui.Dica.INFO else Ui.Dica.OK), 14)

        Prefs.extraTxt("sala_ultima")?.let { u ->
            try {
                val j = JSONObject(u)
                add(Ui.chips(c,
                    Ui.button(c, "copiar ID ${j.optString("id")}", Ui.Kind.GHOST, R.drawable.ic_copy) { Loja.copiar(c, "ID da sala", j.optString("id")) },
                    *(if (j.optString("senha").isNotEmpty()) arrayOf<View>(Ui.button(c, "copiar senha", Ui.Kind.GHOST, R.drawable.ic_copy) { Loja.copiar(c, "Senha", j.optString("senha")) }) else emptyArray<View>())
                ), 10)
            } catch (_: Throwable) {}
        }

        val ps = SalaBot.passos()
        add(when {
            SalaBot.rodando -> Ui.button(c, "parar", Ui.Kind.GHOST, R.drawable.ic_stop) { SalaBot.parar() }
            ps.isEmpty() -> Ui.button(c, "ensinar (gravar os toques)", Ui.Kind.PRIMARY, R.drawable.ic_play) { ensinar() }
            else -> Ui.button(c, "criar sala agora", Ui.Kind.PRIMARY, R.drawable.ic_play) {
                SalaBot.criar(act) { r -> if (r != null) Ui.toast(act, "Sala criada! ID copiado") }
            }
        }, 14)

        add(Ui.secao(c, "ajustes"), 22)
        add(Ui.grupo(c, null, listOf(
            Ui.item(c, "Senha da sala", "a que o app digita nos passos marcados", R.drawable.ic_key, SalaBot.senha.ifEmpty { "nenhuma" }) {
                Ui.dialogTexto(act, "SENHA DA SALA", "ex.: 55") { s -> SalaBot.senha = s.trim() }
            },
            Ui.item(c, "Espera pro FF abrir", "antes do 1º toque", R.drawable.ic_sliders, "${SalaBot.esperaAbrir} s") {
                Ui.dialogEscolha(act, "ESPERA PRO FF ABRIR", listOf("8 s", "12 s", "20 s", "30 s")) { i -> SalaBot.esperaAbrir = listOf(8, 12, 20, 30)[i] }
            },
            Ui.item(c, "Ensinar de novo", "apaga os toques e grava outra vez", R.drawable.ic_brush) { ensinar() }
        )), 8)

        if (ps.isNotEmpty()) {
            add(Ui.secao(c, "toques gravados (${ps.size})"), 22)
            add(Ui.text(c, "Toque num passo pra marcar \"digitar a senha\" depois dele, ou pra apagar (o último costuma ser o de voltar pro NOCRY).", 10.5f, Ui.MUTED), 4)
            val itens = ps.mapIndexed { i, p ->
                Ui.item(c, "${i + 1}. toque em ${p.x}, ${p.y}", "espera ${p.espera / 1000.0} s" + if (p.texto.isNotEmpty()) " · depois digita a senha" else "", R.drawable.ic_check) { editar(i) }
            }
            add(Ui.grupo(c, null, itens), 8)
        }
    }

    private fun ensinar() {
        Ui.dialogConfirma(act, "ENSINAR O BOT", "O Free Fire vai abrir. Crie uma sala normal com o dedo, devagar. Quando aparecer o ID da sala, volte pro NOCRY: a gravação para sozinha.", "COMEÇAR") {
            SalaBot.ensinar(act)
        }
    }

    private fun editar(i: Int) {
        val l = SalaBot.passos().toMutableList()
        val p = l.getOrNull(i) ?: return
        Ui.dialogEscolha(act, "PASSO ${i + 1}", listOf(if (p.texto.isEmpty()) "Depois dele, digitar a senha" else "Não digitar nada", "Apagar esse passo")) { o ->
            if (o == 0) l[i] = SalaBot.Passo(p.x, p.y, p.espera, if (p.texto.isEmpty()) "{senha}" else "")
            else l.removeAt(i)
            SalaBot.salvar(l)
        }
    }
}
