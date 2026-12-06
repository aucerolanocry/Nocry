package com.nocry.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import java.io.File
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
    /**
     * um passo gravado. Posição guardada em fração da tela de toque (0..1, celular em pé), assim serve
     * em qualquer giro: na hora de repetir o app vê como a tela está girada e converte.
     * x2 < 0 = toque; senão é arrastar de (x1,y1) até (x2,y2) em dur ms
     */
    class Passo(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val dur: Long, val espera: Long, val texto: String) {
        val arrasta: Boolean get() = x2 >= 0f
        fun comTexto(t: String) = Passo(x1, y1, x2, y2, dur, espera, t)
    }

    @Volatile var gravando = false
        private set
    @Volatile var rodando = false
        private set
    @Volatile var estado = ""
    @Volatile var versao = 0
    @Volatile private var stream: AdbStream? = null
    @Volatile private var ouvindoDesde = 0L
    @Volatile private var parandoEm = 0L
    @Volatile private var devToque = ""
    private const val ID_NOTIF = 7305

    // ---------------------------------------------------------------- modelos de sala
    /**
     * cada tipo de sala (as vantagens: cp3, cl4...) é uma gravação própria. "" = sala normal (a gravação
     * antiga continua sendo ela). Código em ordem e sem espaço: "cp3 cl4", "cl4cp3" e "CP3CL4" viram "cl4cp3".
     * Devolve null se não for letras+número (ex.: "go")
     */
    fun codigo(s: String): String? {
        val t = s.lowercase().replace(Regex("[^a-z0-9]"), "")
        if (t.isEmpty()) return ""
        val partes = Regex("[a-z]+[0-9]+").findAll(t).map { it.value }.toList()
        if (partes.joinToString("") != t) return null
        return partes.distinct().sorted().joinToString("")
    }

    /** "cl4cp3" → "CL4 · CP3"; "" → "Normal" */
    fun nomeModelo(cod: String): String =
        if (cod.isEmpty()) "Normal" else Regex("[a-z]+[0-9]+").findAll(cod).joinToString(" · ") { it.value.uppercase() }

    private fun chave(modelo: String) = if (modelo.isEmpty()) "sala_passos2" else "sala_m_$modelo"

    /** os modelos que têm gravação (o normal sempre primeiro) */
    fun modelos(): List<String> {
        val l = try { val a = JSONArray(Prefs.extraTxt("sala_modelos") ?: "[]"); (0 until a.length()).map { a.optString(it) } } catch (_: Throwable) { emptyList() }
        return listOf("") + l.filter { it.isNotEmpty() && passos(it).isNotEmpty() }.distinct().sorted()
    }

    fun apagarModelo(modelo: String) {
        if (modelo.isEmpty()) return
        Prefs.extraTxt(chave(modelo), null)
        val resto = modelos().filter { it.isNotEmpty() && it != modelo }
        Prefs.extraTxt("sala_modelos", JSONArray(resto).toString())
        versao++
    }

    fun passos(modelo: String = ""): List<Passo> = try {
        val a = JSONArray(Prefs.extraTxt(chave(modelo)) ?: "[]")
        (0 until a.length()).mapNotNull { i ->
            a.optJSONObject(i)?.let {
                Passo(it.optDouble("x1").toFloat(), it.optDouble("y1").toFloat(), it.optDouble("x2", -1.0).toFloat(), it.optDouble("y2", -1.0).toFloat(),
                    it.optLong("d"), it.optLong("e"), it.optString("tx"))
            }
        }
    } catch (_: Throwable) { emptyList() }

    fun salvar(l: List<Passo>, modelo: String = "") {
        val a = JSONArray()
        for (p in l) a.put(JSONObject().put("x1", p.x1.toDouble()).put("y1", p.y1.toDouble()).put("x2", p.x2.toDouble()).put("y2", p.y2.toDouble())
            .put("d", p.dur).put("e", p.espera).put("tx", p.texto))
        Prefs.extraTxt(chave(modelo), a.toString())
        if (modelo.isNotEmpty()) {
            val lista = (modelos().filter { it.isNotEmpty() } + modelo).distinct()
            Prefs.extraTxt("sala_modelos", JSONArray(lista).toString())
        }
        versao++
    }

    var senha: String
        get() = Prefs.extraTxt("sala_senha") ?: ""
        set(v) { Prefs.extraTxt("sala_senha", v.take(20)); versao++ }

    /** quanto espera o FF abrir antes do 1º toque (s) */
    var esperaAbrir: Int
        get() = Prefs.lerNum("sala_espera", 12L).toInt()
        set(v) { Prefs.gravaNum("sala_espera", v.toLong().coerceIn(4, 60)); versao++ }

    fun ff(c: Context): String? = listOf(Const.FF_NORMAL, Const.FF_MAX).firstOrNull { c.packageManager.getLaunchIntentForPackage(it) != null }

    /**
     * [porAdb]: abre pelo ADB (o bot do WhatsApp pede a sala com o NOCRY em segundo plano, e o Android
     * não deixa um app em segundo plano abrir outro sozinho)
     */
    private fun abrirFF(c: Context, porAdb: Boolean = false): Boolean {
        val p = ff(c) ?: return false
        if (porAdb && Adb.exec("monkey -p $p -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; echo FEITO", 8000).out.contains("FEITO")) return true
        return try { c.startActivity(c.packageManager.getLaunchIntentForPackage(p)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (_: Throwable) { false }
    }

    private fun log(m: String) { try { NLog.add("sala", m) } catch (_: Throwable) {} }

    // ---------------------------------------------------------------- tela do aparelho
    private class Toque(val dev: String, val nome: String, val maxX: Int, val maxY: Int)

    /**
     * acha a tela de toque no getevent: o aparelho que tem ABS_MT_POSITION_X (ou ABS_X).
     * Se tiver mais de um, prefere o que é "direto" (INPUT_PROP_DIRECT = tela de toque de verdade)
     */
    private fun acharToque(): Toque? {
        val r = Adb.exec("getevent -lp </dev/null 2>/dev/null", 10000)
        if (!r.ok) return null
        class Cand(val dev: String) { var nome = ""; var mx = -1; var my = -1; var sx = -1; var sy = -1; var direto = false }
        val cands = ArrayList<Cand>()
        var atual: Cand? = null
        fun max(l: String) = Regex("max (\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        for (l in r.out.lines()) {
            when {
                l.startsWith("add device") -> atual = Cand(l.substringAfter(": ", "").trim()).also { cands.add(it) }
                l.trim().startsWith("name:") -> atual?.nome = l.substringAfter("\"").substringBefore("\"")
                l.contains("ABS_MT_POSITION_X") -> atual?.mx = max(l)
                l.contains("ABS_MT_POSITION_Y") -> atual?.my = max(l)
                Regex("\\bABS_X\\b").containsMatchIn(l) -> atual?.sx = max(l)
                Regex("\\bABS_Y\\b").containsMatchIn(l) -> atual?.sy = max(l)
                l.contains("INPUT_PROP_DIRECT") -> atual?.direto = true
            }
        }
        val c = cands.filter { it.mx > 0 && it.my > 0 }.sortedByDescending { it.direto }.firstOrNull()
            ?: cands.filter { it.sx > 0 && it.sy > 0 && it.direto }.firstOrNull()
            ?: return null
        return if (c.mx > 0) Toque(c.dev, c.nome, c.mx, c.my) else Toque(c.dev, c.nome, c.sx, c.sy)
    }

    /** tamanho natural da tela (em pé): largura, altura */
    private fun tamanho(): Pair<Int, Int> {
        val tam = Adb.exec("wm size", 5000).out
        val m = Regex("Physical size: (\\d+)x(\\d+)").find(tam)
        val w = m?.groupValues?.get(1)?.toIntOrNull() ?: 1080
        val h = m?.groupValues?.get(2)?.toIntOrNull() ?: 2400
        return minOf(w, h) to maxOf(w, h)
    }

    /** como a tela está girada agora (0 em pé, 1 = 90°, 2 = 180°, 3 = 270°) */
    private fun rotacao(): Int {
        val o = Adb.exec("dumpsys input | grep -E 'Viewport INTERNAL|SurfaceOrientation' | head -4", 8000).out
        Regex("Viewport INTERNAL[^\\n]*orientation=(\\d)").find(o)?.let { return it.groupValues[1].toInt() }
        Regex("SurfaceOrientation:\\s*(\\d)").find(o)?.let { return it.groupValues[1].toInt() }
        val w = Adb.exec("dumpsys window displays | grep -m2 -E 'mRotation|mCurrentRotation|rotation='", 8000).out
        Regex("ROTATION_(\\d+)").find(w)?.let { return (it.groupValues[1].toInt() / 90) % 4 }
        Regex("(?:mRotation|mCurrentRotation|rotation)=(\\d)").find(w)?.let { return it.groupValues[1].toInt() }
        return 0
    }

    /**
     * tamanho (em pé) e giro da tela AGORA, direto do Android. Antes lia do "dumpsys" pelo ADB, e no Android 16
     * isso às vezes dizia "em pé" com o FF deitado: todos os toques caíam no lugar errado.
     * O tamanho é o que o "input tap" usa (respeita a resolução escolhida nos ajustes do celular)
     */
    private class Tela(val w: Int, val h: Int, val rot: Int) { val deitada: Boolean get() = rot == 1 || rot == 3 }

    private fun tela(c: Context): Tela {
        try {
            val d = c.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            if (d != null) {
                val p = Point()
                @Suppress("DEPRECATION") d.getRealSize(p)
                if (p.x > 0 && p.y > 0) return Tela(minOf(p.x, p.y), maxOf(p.x, p.y), d.rotation)
            }
        } catch (_: Throwable) {}
        val (w, h) = tamanho()
        return Tela(w, h, rotacao())
    }

    /** o Free Fire está na frente agora? (pelo ADB) */
    private fun ffNaFrente(): Boolean {
        val o = Adb.exec("{ dumpsys window | grep -m1 'mCurrentFocus'; dumpsys activity activities | grep -m1 -E 'topResumedActivity|ResumedActivity'; } 2>/dev/null", 8000).out
        return o.contains("com.dts.freefire")
    }

    /** bolinha vermelha onde o toque caiu (pela acessibilidade do NOCRY), pra ver se está acertando */
    private fun marca(x: Int, y: Int) {
        val svc = KeyService.inst ?: return
        val main = Handler(Looper.getMainLooper())
        main.post {
            try {
                val wm = svc.getSystemService(WindowManager::class.java) ?: return@post
                val d = svc.resources.displayMetrics.density
                val tam = (34 * d).toInt()
                val v = View(svc).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(0x99FF1744.toInt())
                        setStroke((2 * d).toInt(), Color.WHITE)
                    }
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                val lp = WindowManager.LayoutParams(tam, tam, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT).apply {
                    gravity = Gravity.TOP or Gravity.START
                    this.x = x - tam / 2
                    this.y = y - tam / 2
                    if (Build.VERSION.SDK_INT >= 30) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                wm.addView(v, lp)
                main.postDelayed({ try { wm.removeView(v) } catch (_: Throwable) {} }, 900)
            } catch (_: Throwable) {}
        }
    }

    /** print de como a tela ficou no fim da última tentativa (o dono vê onde parou) */
    fun printFim(c: Context): File = File(c.filesDir, "sala_fim.jpg")

    /** fração da tela de toque (em pé) → ponto que o "input" entende com a tela girada */
    private fun ponto(fx: Float, fy: Float, w: Int, h: Int, rot: Int): Pair<Int, Int> {
        val px = (fx * w).toInt().coerceIn(1, w - 1)
        val py = (fy * h).toInt().coerceIn(1, h - 1)
        return when (rot) {
            1 -> py to (w - px)
            2 -> (w - px) to (h - py)
            3 -> (h - py) to px
            else -> px to py
        }
    }

    // ---------------------------------------------------------------- ensinar
    fun ensinar(c: Context, modelo: String = "") {
        if (gravando || rodando) return
        val app = c.applicationContext
        gravando = true; ouvindoDesde = 0L; parandoEm = 0L; estado = "preparando..."; versao++
        Thread {
            var linhas = 0
            val amostra = ArrayList<String>()
            try {
                if (!Adb.ensure(app)) { estado = "O ADB não está ligado. Ligue na Conexão primeiro."; return@Thread }
                val t = acharToque() ?: run { estado = "Não achei a tela de toque deste celular no ADB."; log("getevent -lp não mostrou tela de toque"); return@Thread }
                devToque = t.dev
                log("tela de toque: ${t.nome} (${t.dev}) max ${t.maxX}x${t.maxY}")
                // -t: cada sinal vem com a hora certa (o ritmo dos toques não depende de quando o texto chega aqui)
                val s = Adb.stream("getevent -lt ${t.dev}") ?: run { estado = "Não consegui ouvir os toques."; return@Thread }
                stream = s
                if (!abrirFF(app)) { estado = "Free Fire não instalado."; try { s.close() } catch (_: Throwable) {}; return@Thread }
                ouvindoDesde = android.os.SystemClock.uptimeMillis()
                estado = "gravando: crie a sala no FF e volte pro NOCRY quando o ID aparecer"; versao++
                Comunidade.notifica(app, ID_NOTIF, "Gravando os toques", "Crie a sala no Free Fire. Quando o ID aparecer, volte pro NOCRY.", "sala")

                val re = Regex("""\[\s*(\d+)\.(\d+)\]\s+(\w+)\s+(\w+)\s+(\S+)""")
                val fx = (t.maxX + 1).toFloat(); val fy = (t.maxY + 1).toFloat()
                val novos = ArrayList<Passo>()
                var slot = 0
                var x = -1; var y = -1; var x0 = -1; var y0 = -1
                var desceu = -1L; var fimAnterior = -1L
                var sistema = 0
                fun desce(tm: Long) { if (desceu < 0) { desceu = tm; x0 = -1; y0 = -1 } }
                fun sobe(tm: Long) {
                    if (desceu < 0) return
                    if (x0 < 0) { x0 = x; y0 = y }
                    if (x0 >= 0 && y0 >= 0 && x >= 0 && y >= 0) {
                        val a1 = x0 / fx; val b1 = y0 / fy; val a2 = x / fx; val b2 = y / fy
                        val dist = Math.hypot((a2 - a1).toDouble(), (b2 - b1).toDouble())
                        val espera = if (fimAnterior < 0) 0L else (desceu - fimAnterior).coerceIn(250, 20_000)
                        // arrastar que começa colado na borda é gesto do sistema (voltar, início): não entra
                        val borda = minOf(a1, 1f - a1, b1, 1f - b1) < 0.035f
                        when {
                            dist < 0.025 -> novos.add(Passo(a1, b1, -1f, -1f, 0, espera, ""))
                            borda -> sistema++
                            else -> novos.add(Passo(a1, b1, a2, b2, (tm - desceu).coerceIn(80, 3000), espera, ""))
                        }
                        fimAnterior = tm
                        estado = "gravando: ${novos.size} passos"; versao++
                    }
                    desceu = -1L
                }
                val leitor = java.io.BufferedReader(java.io.InputStreamReader(s.openInputStream()))
                while (true) {
                    val l = try { leitor.readLine() } catch (_: Throwable) { null } ?: break
                    val m = re.find(l) ?: continue
                    linhas++
                    if (amostra.size < 12 && !l.contains("SYN_REPORT")) amostra.add(l.trim())
                    val tm = m.groupValues[1].toLong() * 1000 + m.groupValues[2].toLong() / 1000
                    if (parandoEm > 0 && tm > parandoEm) continue     // já tinha voltado pro NOCRY
                    val cod = m.groupValues[4]
                    val txt = m.groupValues[5]
                    val v = when (txt) { "DOWN" -> 1L; "UP" -> 0L; else -> txt.toLongOrNull(16) ?: continue }
                    when (cod) {
                        "ABS_MT_SLOT" -> slot = v.toInt()
                        "ABS_MT_TRACKING_ID" -> if (slot == 0) { if (v == 0xffffffffL || v == -1L) sobe(tm) else desce(tm) }
                        "BTN_TOUCH" -> if (v == 1L) desce(tm) else sobe(tm)
                        "ABS_MT_POSITION_X", "ABS_X" -> if (slot == 0) x = v.toInt()
                        "ABS_MT_POSITION_Y", "ABS_Y" -> if (slot == 0) y = v.toInt()
                        "SYN_REPORT" -> if (desceu >= 0 && x0 < 0 && x >= 0 && y >= 0) { x0 = x; y0 = y }
                    }
                }
                log("gravação: $linhas sinais, ${novos.size} passos, $sistema gestos do sistema ignorados")
                if (linhas == 0) log("nenhum sinal chegou do getevent")
                for (a in amostra) log("  $a")
                when {
                    novos.isNotEmpty() -> {
                        salvar(novos, modelo)
                        estado = "Gravei ${novos.size} passos do modelo ${nomeModelo(modelo)}. Confira a lista e marque onde digita a senha."
                    }
                    linhas == 0 -> estado = "O celular não mandou nenhum toque pro app. Tente de novo; se repetir, me mande a tela de Registros (aba sala)."
                    else -> estado = "Chegaram $linhas sinais da tela, mas não achei nenhum toque. Me mande a tela de Registros (aba sala)."
                }
            } catch (e: Throwable) {
                estado = "Deu erro gravando: ${e.message ?: "?"}"
                log("erro gravando: $e")
            } finally {
                gravando = false; stream = null; ouvindoDesde = 0L; versao++
            }
        }.also { it.isDaemon = true }.start()
    }

    /**
     * o dono voltou pro NOCRY: termina de gravar. Antes de fechar, manda uns sinais vazios pra tela de toque:
     * em alguns celulares o getevent só entrega o texto de pacote em pacote, e sem isso os últimos toques sumiam
     */
    fun pararGravacao() {
        val desde = ouvindoDesde
        if (!gravando || desde == 0L || parandoEm > 0) return
        if (android.os.SystemClock.uptimeMillis() - desde < 3000) return   // o FF ainda estava abrindo
        parandoEm = android.os.SystemClock.uptimeMillis()
        estado = "terminando a gravação..."; versao++
        val dev = devToque
        Thread {
            try { if (dev.isNotEmpty()) Adb.exec("for i in \$(seq 1 160); do sendevent $dev 0 0 0; done 2>/dev/null", 15000) } catch (_: Throwable) {}
            try { Thread.sleep(2000) } catch (_: Throwable) {}
            try { stream?.close() } catch (_: Throwable) {}
        }.also { it.isDaemon = true }.start()
    }

    // ---------------------------------------------------------------- criar
    fun criar(c: Context, porAdb: Boolean = false, modelo: String = "", pronto: (JSONObject?) -> Unit) {
        if (gravando || rodando) return
        val l = passos(modelo)
        if (l.isEmpty()) { estado = "Ensine primeiro o modelo ${nomeModelo(modelo)}."; versao++; return }
        val app = c.applicationContext
        rodando = true; estado = "abrindo o Free Fire..."; versao++
        Thread {
            var res: JSONObject? = null
            try {
                if (!Adb.ensure(app)) { estado = "O ADB não está ligado. Ligue na Conexão primeiro."; return@Thread }
                if (!abrirFF(app, porAdb)) { estado = "Free Fire não instalado."; return@Thread }
                Thread.sleep(esperaAbrir * 1000L)
                // só começa com o FF aberto de verdade: na frente e deitado (até 25 s a mais)
                estado = "esperando o FF abrir..."; versao++
                var t = tela(app)
                var frente = ffNaFrente()
                val limite = SystemClock.uptimeMillis() + 25_000
                while ((!t.deitada || !frente) && rodando && SystemClock.uptimeMillis() < limite) {
                    Thread.sleep(1000)
                    t = tela(app); frente = ffNaFrente()
                }
                val fisica = Adb.exec("wm size", 5000).out.lines().filter { it.contains("size") }.joinToString(" · ") { it.trim() }
                log("criar sala (${nomeModelo(modelo)}): tela ${t.w}x${t.h}, giro ${t.rot}, FF na frente: ${if (frente) "sim" else "não"}, ${l.size} passos ($fisica)")
                if (!rodando) { estado = "Parado."; return@Thread }
                if (!t.deitada) { estado = "O FF não ficou deitado na tela. Deixe o FF aberto no lobby e tente de novo."; return@Thread }
                for ((i, p) in l.withIndex()) {
                    if (!rodando) { estado = "Parado."; return@Thread }
                    if (i > 0) Thread.sleep((p.espera * 12 / 10).coerceIn(700, 15_000))
                    estado = "passo ${i + 1} de ${l.size}"; versao++
                    // lê de novo a cada passo: se o celular virou pro outro lado, o toque acompanha
                    val agora = tela(app)
                    if (agora.deitada) t = agora
                    val (ax, ay) = ponto(p.x1, p.y1, t.w, t.h, t.rot)
                    marca(ax, ay)
                    val r = if (p.arrasta) {
                        val (bx, by) = ponto(p.x2, p.y2, t.w, t.h, t.rot)
                        marca(bx, by)
                        Adb.exec("input swipe $ax $ay $bx $by ${p.dur.coerceIn(80, 3000)}", 8000)
                    } else Adb.exec("input tap $ax $ay", 5000)
                    // Xiaomi/Poco/Redmi: sem "Depuração USB (configurações de segurança)" o Android não deixa tocar na tela
                    if (r.out.contains("INJECT_EVENTS") || r.out.contains("SecurityException")) {
                        estado = "O celular bloqueou os toques. Nas Opções do desenvolvedor, ligue \"Depuração USB (configurações de segurança)\" e tente de novo."
                        log("input bloqueado: ${r.out.take(160)}")
                        return@Thread
                    }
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
                try { printFim(app).writeBytes(Base64.decode(img, Base64.DEFAULT)); Prefs.gravaNum("sala_fim_t", System.currentTimeMillis()) } catch (_: Throwable) {}
                val j = Comunidade.x(app, "sala_ler", JSONObject().put("img", img))
                if (j == null) { estado = "Sem internet pra ler o ID."; return@Thread }
                if (!j.optBoolean("ok")) { estado = "Não achei o ID da sala no print: os toques não chegaram na sala. Veja abaixo como a tela ficou."; return@Thread }
                val senhaLida = j.optString("senha").ifEmpty { senha }
                res = JSONObject().put("id", j.optString("id")).put("senha", senhaLida)
                // copiar mostra um aviso na tela: só pode na linha da tela (aqui travava e a notificação não saía)
                val idLido = j.optString("id")
                Bg.ui { Loja.copiar(app, "ID da sala", idLido) }
                Comunidade.notifica(app, ID_NOTIF, "Sala criada · ID ${j.optString("id")}", if (senhaLida.isNotEmpty()) "Senha: $senhaLida · o ID já foi copiado" else "O ID já foi copiado", "sala")
                Prefs.extraTxt("sala_ultima", res.toString())
                estado = "Sala criada: ID ${j.optString("id")}" + if (senhaLida.isNotEmpty()) " · senha $senhaLida" else ""
            } catch (e: Throwable) {
                estado = "Deu erro: ${e.message ?: "?"}"
                log("erro criando: $e")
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
    /** o modelo de sala que está aberto na tela ("" = normal) */
    private var modelo = ""

    override fun key(): String = "${SalaBot.versao}|${SalaBot.gravando}|${SalaBot.rodando}|${SalaBot.estado}"

    override fun aoMostrar() {
        super.aoMostrar()
        // voltou pro NOCRY no meio da gravação: termina de gravar
        if (SalaBot.gravando) SalaBot.pararGravacao()
    }

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "Use uma conta do FF que você deixa só pra isso. Ensine uma vez criando a sala com o dedo, começando do lobby do FF; depois o app repete os toques sozinho, lê o ID e a senha e te avisa.")
        if (!License.isOwner() && !BuildConfig.PREVIEW) { add(Ui.dica(c, "Só o dono usa essa função.", Ui.Dica.AVISO), 14); return }
        if (SalaBot.estado.isNotEmpty()) add(Ui.dica(c, SalaBot.estado, if (SalaBot.gravando || SalaBot.rodando) Ui.Dica.INFO else Ui.Dica.OK), 14)
        if (!SalaBot.rodando && !SalaBot.gravando) printFim()

        Prefs.extraTxt("sala_ultima")?.let { u ->
            try {
                val j = JSONObject(u)
                add(Ui.chips(c,
                    Ui.button(c, "copiar ID ${j.optString("id")}", Ui.Kind.GHOST, R.drawable.ic_copy) { Loja.copiar(c, "ID da sala", j.optString("id")) },
                    *(if (j.optString("senha").isNotEmpty()) arrayOf<View>(Ui.button(c, "copiar senha", Ui.Kind.GHOST, R.drawable.ic_copy) { Loja.copiar(c, "Senha", j.optString("senha")) }) else emptyArray<View>())
                ), 10)
            } catch (_: Throwable) {}
        }

        // modelos de sala: cada tipo de vantagem é uma gravação (o bot do WhatsApp usa pelo código: .cscp3cl4)
        val modelos = SalaBot.modelos()
        if (modelo !in modelos) modelo = ""
        add(Ui.secao(c, "modelos de sala"), 18)
        // de 2 em 2 por linha (numa linha só, com muitos modelos os botões ficavam espremidos)
        val botoes = modelos.map { m ->
            Ui.button(c, SalaBot.nomeModelo(m), if (m == modelo) Ui.Kind.PRIMARY else Ui.Kind.GHOST) { modelo = m; redesenha() }
        } + Ui.button(c, "+ modelo novo", Ui.Kind.GHOST) { modeloNovo() }
        botoes.chunked(2).forEachIndexed { i, par -> add(Ui.chips(c, *par.toTypedArray()), if (i == 0) 8 else 6) }
        add(Ui.text(c, if (modelo.isEmpty()) "No WhatsApp: .c ou .cs cria este (sala normal)."
            else "No WhatsApp: .cs$modelo cria este (a ordem das vantagens não importa).", 10.5f, Ui.MUTED), 6)

        val ps = SalaBot.passos(modelo)
        add(when {
            SalaBot.rodando -> Ui.button(c, "parar", Ui.Kind.GHOST, R.drawable.ic_stop) { SalaBot.parar() }
            ps.isEmpty() -> Ui.button(c, "ensinar (gravar os toques)", Ui.Kind.PRIMARY, R.drawable.ic_play) { ensinar() }
            else -> Ui.button(c, "criar sala agora (${SalaBot.nomeModelo(modelo)})", Ui.Kind.PRIMARY, R.drawable.ic_play) {
                SalaBot.criar(act, modelo = modelo) { r -> if (r != null) Ui.toast(act, "Sala criada! ID copiado") }
            }
        }, 12)

        add(Ui.row(c, "Bot do WhatsApp", if (WaBot.ligado) "ligado: ADM manda .c no grupo e o NOCRY cria a sala" else "ADM manda .c no grupo e o NOCRY cria a sala e responde", R.drawable.ic_bolt) { act.abre(WaBotScreen(act)) }, 16)

        add(Ui.secao(c, "ajustes"), 22)
        add(Ui.grupo(c, null, listOf(
            Ui.item(c, "Senha da sala", "a que o app digita nos passos marcados", R.drawable.ic_key, SalaBot.senha.ifEmpty { "nenhuma" }) {
                Ui.dialogTexto(act, "SENHA DA SALA", "ex.: 55") { s -> SalaBot.senha = s.trim() }
            },
            Ui.item(c, "Espera pro FF abrir", "antes do 1º toque", R.drawable.ic_sliders, "${SalaBot.esperaAbrir} s") {
                Ui.dialogEscolha(act, "ESPERA PRO FF ABRIR", listOf("8 s", "12 s", "20 s", "30 s")) { i -> SalaBot.esperaAbrir = listOf(8, 12, 20, 30)[i] }
            },
            Ui.item(c, "Ensinar de novo (${SalaBot.nomeModelo(modelo)})", "apaga os toques deste modelo e grava outra vez", R.drawable.ic_brush) { ensinar() },
            *(if (modelo.isNotEmpty()) arrayOf(Ui.item(c, "Apagar o modelo ${SalaBot.nomeModelo(modelo)}", "o bot para de aceitar .cs$modelo", R.drawable.ic_trash) {
                Ui.dialogConfirma(act, "APAGAR O MODELO?", "Apaga a gravação do modelo ${SalaBot.nomeModelo(modelo)}.", "APAGAR") { SalaBot.apagarModelo(modelo); modelo = ""; redesenha() }
            }) else emptyArray())
        )), 8)

        if (ps.isNotEmpty()) {
            add(Ui.secao(c, "toques gravados · ${SalaBot.nomeModelo(modelo)} (${ps.size})"), 22)
            add(Ui.text(c, "Toque num passo pra marcar \"digitar a senha\" depois dele, ou pra apagar um passo que sobrou.", 10.5f, Ui.MUTED), 4)
            val itens = ps.mapIndexed { i, p ->
                val onde = "${(p.x1 * 100).toInt()}%, ${(p.y1 * 100).toInt()}%"
                Ui.item(c, "${i + 1}. " + (if (p.arrasta) "arrasta de $onde" else "toque em $onde"),
                    "espera ${"%.1f".format(p.espera / 1000.0)} s" + if (p.texto.isNotEmpty()) " · depois digita a senha" else "", R.drawable.ic_check) { editar(i) }
            }
            add(Ui.grupo(c, null, itens), 8)
        }
    }

    /** como a tela ficou no fim da última tentativa (pra ver onde os toques pararam) */
    private fun printFim() {
        val f = SalaBot.printFim(act)
        if (!f.exists() || f.length() < 1000) return
        val b = try { BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 2 }) } catch (_: Throwable) { null } ?: return
        val quando = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US).format(java.util.Date(Prefs.lerNum("sala_fim_t", f.lastModified())))
        add(Ui.text(act, "Como a tela ficou no fim da última tentativa ($quando):", 11f, Ui.MUTED), 12)
        val iv = ImageView(act)
        iv.setImageBitmap(b)
        iv.adjustViewBounds = true
        iv.scaleType = ImageView.ScaleType.FIT_CENTER
        add(iv, 6)
    }

    private fun ensinar(m: String = modelo) {
        val oque = if (m.isEmpty()) "uma sala normal" else "a sala já com ${SalaBot.nomeModelo(m)}"
        Ui.dialogConfirma(act, "ENSINAR · ${SalaBot.nomeModelo(m).uppercase()}", "Deixe o Free Fire no lobby (a tela com o botão de jogar). Ele vai abrir: crie $oque com o dedo, devagar. Quando aparecer o ID da sala, volte pro NOCRY: a gravação para sozinha.", "COMEÇAR") {
            modelo = m
            SalaBot.ensinar(act, m)
        }
    }

    /** modelo novo: o dono digita as vantagens (cp3cl4) e grava a criação da sala com elas */
    private fun modeloNovo() {
        Ui.dialogTexto(act, "VANTAGENS DO MODELO", "ex.: cp3cl4 (letras e número)") { t ->
            val m = SalaBot.codigo(t)
            when {
                m == null -> Ui.toast(act, "Use letras e número, ex.: cp3cl4")
                m.isEmpty() -> Ui.toast(act, "Digite as vantagens, ex.: cp3cl4")
                else -> ensinar(m)
            }
        }
    }

    private fun editar(i: Int) {
        val l = SalaBot.passos(modelo).toMutableList()
        val p = l.getOrNull(i) ?: return
        Ui.dialogEscolha(act, "PASSO ${i + 1}", listOf(if (p.texto.isEmpty()) "Depois dele, digitar a senha" else "Não digitar nada", "Apagar esse passo")) { o ->
            if (o == 0) l[i] = p.comTexto(if (p.texto.isEmpty()) "{senha}" else "")
            else l.removeAt(i)
            SalaBot.salvar(l, modelo)
        }
    }
}
