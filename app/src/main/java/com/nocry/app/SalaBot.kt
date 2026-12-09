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
    /** hora (relógio do getevent = uptimeMillis) do 1º toque da gravação */
    @Volatile private var primeiroToque = -1L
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
        Prefs.extraTxt(chaveLobby(modelo), null)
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
        get() = Prefs.lerNum("sala_espera", 25L).toInt()
        set(v) { Prefs.gravaNum("sala_espera", v.toLong().coerceIn(4, 90)); versao++ }

    // ---------------------------------------------------------------- foto do lobby
    /**
     * as cores de 48 pontos da tela (8 colunas x 6 linhas), lidas no próprio celular pelo ADB: tira o print cru
     * (sem PNG) num arquivo e lê só os 3 bytes de cada ponto. Rápido e sem mandar a tela inteira pro app
     */
    private val AMOSTRA_SH = ("f=/data/local/tmp/nocry_lobby.raw; screencap §f 2>/dev/null || { echo SEMPRINT; exit 0; }; " +
        "set -- §(od -An -tu4 -N8 §f); w=§1; h=§2; sz=§(stat -c %s §f); hd=§((sz - w*h*4)); out=''; " +
        "for j in 0 1 2 3 4 5; do for i in 0 1 2 3 4 5 6 7; do x=§(( (2*i+1)*w/16 )); y=§(( (2*j+1)*h/12 )); " +
        "out=\"§out §(od -An -tu1 -j §(( hd + (y*w + x)*4 )) -N3 §f | tr -s ' ' ',')\"; done; done; rm -f §f; echo \"AMOSTRA §w §h§out\"")
        .replace('§', '$')
    private const val PONTOS = 48

    /** as mesmas 48 posições (8x6, linha por linha) lidas de um print já na mão */
    private fun amostraDe(b: Bitmap): IntArray {
        val out = IntArray(PONTOS * 3)
        var k = 0
        for (j in 0 until 6) for (i in 0 until 8) {
            val c = b.getPixel(((2 * i + 1) * b.width / 16).coerceIn(0, b.width - 1), ((2 * j + 1) * b.height / 12).coerceIn(0, b.height - 1))
            out[k * 3] = Color.red(c); out[k * 3 + 1] = Color.green(c); out[k * 3 + 2] = Color.blue(c)
            k++
        }
        return out
    }

    private fun amostra(): IntArray? {
        ToqueRapido.print()?.let { return amostraDe(it) }
        val linha = Adb.exec(AMOSTRA_SH, 15000).out.lines().firstOrNull { it.startsWith("AMOSTRA ") } ?: return null
        val n = linha.substringAfter("AMOSTRA ").split(Regex("[ ,]+")).filter { it.isNotEmpty() }.mapNotNull { it.toIntOrNull() }
        if (n.size < 2 + PONTOS * 3) return null
        return n.drop(2).take(PONTOS * 3).toIntArray()
    }

    /** os pontos da borda da tela: os botões do lobby, que ficam parados (no meio o personagem e os banners se mexem) */
    private val BORDA = (0 until PONTOS).filter { val i = it % 8; val j = it / 8; i == 0 || i == 7 || j == 0 || j == 5 }
    private val TODOS = (0 until PONTOS).toList()

    /** quanto a tela parece com o lobby (0..1): fração dos pontos com a cor parecida. Testa também virada 180° */
    private fun parecido(a: IntArray, ref: IntArray, pontos: List<Int> = TODOS): Float {
        fun frac(inv: Boolean): Float {
            var ok = 0
            for (k in pontos) {
                val m = if (inv) PONTOS - 1 - k else k
                val d = (Math.abs(a[k * 3] - ref[m * 3]) + Math.abs(a[k * 3 + 1] - ref[m * 3 + 1]) + Math.abs(a[k * 3 + 2] - ref[m * 3 + 2])) / 3
                if (d < 40) ok++
            }
            return ok / pontos.size.toFloat()
        }
        return maxOf(frac(false), frac(true))
    }
    /** é o lobby: a tela toda bate 60%, ou os botões da borda batem 60% e a tela toda pelo menos 40% (o meio animado) */
    private const val LOBBY_OK = 0.6f
    private const val LOBBY_TUDO_MIN = 0.4f
    private fun ehLobby(borda: Float, tudo: Float) = tudo >= LOBBY_OK || (borda >= LOBBY_OK && tudo >= LOBBY_TUDO_MIN)

    private fun chaveLobby(m: String) = "sala_lobby_$m"
    private fun lobby(m: String): IntArray? = Prefs.extraTxt(chaveLobby(m))?.split(',')?.mapNotNull { it.toIntOrNull() }
        ?.takeIf { it.size == PONTOS * 3 }?.toIntArray()
    fun temLobby(m: String): Boolean = lobby(m) != null
    private fun guardarLobby(m: String, a: IntArray) { Prefs.extraTxt(chaveLobby(m), a.joinToString(",")); versao++ }

    /** o FF estava rodando (mesmo no fundo)? Se não, ele vai carregar do zero */
    private fun ffRodando(pkg: String): Boolean = Adb.exec("pidof $pkg", 5000).out.trim().isNotEmpty()

    /** o que está na frente agora (pro log, quando não dá pra começar) */
    private fun foco(): String = Adb.exec("dumpsys window | grep -m1 'mCurrentFocus'", 8000).out.trim().take(140)

    /** tocar pela acessibilidade "NOCRY Toques" (quase na hora) em vez do ADB (~0,5 s por toque). Só com o bot do WhatsApp ligado */
    var toqueRapido: Boolean
        get() = Prefs.lerNum("sala_toque_rapido", 1L) == 1L
        set(v) { Prefs.gravaNum("sala_toque_rapido", if (v) 1L else 0L); versao++ }

    /** velocidade dos toques: 0 = igual à gravação, 1 = rápida (padrão), 2 = turbo */
    var velocidade: Int
        get() = Prefs.lerNum("sala_vel", 1L).toInt().coerceIn(0, 2)
        set(v) { Prefs.gravaNum("sala_vel", v.toLong().coerceIn(0, 2)); versao++ }
    val nomesVelocidade = listOf("Igual à gravação", "Rápida", "Turbo")

    /** quanto espera antes de um toque: a gravação tem as pausas do dono (pensando, olhando); aqui só o necessário */
    private fun espera(gravada: Long): Long = when (velocidade) {
        0 -> gravada.coerceIn(700, 15_000)
        2 -> (gravada * 35 / 100).coerceIn(300, 6_000)
        else -> (gravada * 60 / 100).coerceIn(450, 9_000)
    }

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

    /**
     * o FF saiu da frente no meio da sala (o dono foi pro WhatsApp, abriu outro app...): abre ele de novo e espera
     * voltar deitado. Devolve se voltou
     */
    private fun trazerFF(c: Context, porAdb: Boolean, esperaMs: Long = 6000): Boolean {
        abrirFF(c, porAdb)
        val fim = SystemClock.uptimeMillis() + esperaMs
        while (rodando && SystemClock.uptimeMillis() < fim) {
            try { Thread.sleep(300) } catch (_: Throwable) {}
            if (tela(c).deitada) return true
        }
        return tela(c).deitada
    }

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

    private fun guardaPrintFim(c: Context) {
        val img = print() ?: return
        try { printFim(c).writeBytes(Base64.decode(img, Base64.DEFAULT)); Prefs.gravaNum("sala_fim_t", System.currentTimeMillis()) } catch (_: Throwable) {}
    }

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
                // density trocada pelo modo carregador: os toques são gravados e repetidos na normal, volta antes
                if (ModoCarga.trocada()) log(if (ModoCarga.voltarAoNormal(app, desligarModo = false)) "voltei a density ao normal antes da sala" else "não consegui voltar a density ao normal antes da sala")
                val t = acharToque() ?: run { estado = "Não achei a tela de toque deste celular no ADB."; log("getevent -lp não mostrou tela de toque"); return@Thread }
                devToque = t.dev
                log("tela de toque: ${t.nome} (${t.dev}) max ${t.maxX}x${t.maxY}")
                // -t: cada sinal vem com a hora certa (o ritmo dos toques não depende de quando o texto chega aqui)
                val s = Adb.stream("getevent -lt ${t.dev}") ?: run { estado = "Não consegui ouvir os toques."; return@Thread }
                stream = s
                if (!abrirFF(app)) { estado = "Free Fire não instalado."; try { s.close() } catch (_: Throwable) {}; return@Thread }
                ouvindoDesde = android.os.SystemClock.uptimeMillis()
                // foto do lobby: lê a tela de tempos em tempos até o 1º toque (a última de antes do toque = o lobby)
                val fotos = java.util.Collections.synchronizedList(ArrayList<Pair<Long, IntArray>>())
                Thread {
                    while (gravando && primeiroToque < 0 && fotos.size < 60) {
                        val ini = android.os.SystemClock.uptimeMillis()
                        amostra()?.let { fotos.add(ini to it) }
                        try { Thread.sleep(if (ToqueRapido.pronto()) 250 else 800) } catch (_: Throwable) {}
                    }
                }.also { it.isDaemon = true }.start()
                estado = "gravando: crie a sala no FF e volte pro NOCRY quando o ID aparecer"; versao++
                Comunidade.notifica(app, ID_NOTIF, "Gravando os toques", "Crie a sala no Free Fire. Quando o ID aparecer, volte pro NOCRY.", "sala")

                val re = Regex("""\[\s*(\d+)\.(\d+)\]\s+(\w+)\s+(\w+)\s+(\S+)""")
                val fx = (t.maxX + 1).toFloat(); val fy = (t.maxY + 1).toFloat()
                val novos = ArrayList<Passo>()
                var slot = 0
                var x = -1; var y = -1; var x0 = -1; var y0 = -1
                var desceu = -1L; var fimAnterior = -1L
                primeiroToque = -1L
                var sistema = 0
                fun desce(tm: Long) { if (desceu < 0) { desceu = tm; x0 = -1; y0 = -1; if (primeiroToque < 0) primeiroToque = tm } }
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
                        // o horário do getevent é o mesmo relógio do uptimeMillis: pega a foto tirada antes do 1º toque
                        val antes = synchronized(fotos) { fotos.lastOrNull { primeiroToque > 0 && it.first < primeiroToque - 300 } }
                        if (antes != null) { guardarLobby(modelo, antes.second); log("guardei a foto do lobby (${fotos.size} fotos)") }
                        else {
                            Prefs.extraTxt(chaveLobby(modelo), null)
                            val prim = synchronized(fotos) { fotos.firstOrNull()?.first }
                            log("sem foto do lobby nesta gravação (fotos: ${fotos.size}${if (prim != null && primeiroToque > 0) ", 1ª foto ${(prim - primeiroToque) / 1000.0} s do 1º toque" else ""}, toques rápidos: ${ToqueRapido.pronto()}) · aprende na 1ª sala que der certo")
                        }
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
                // density trocada pelo modo carregador: os toques são gravados e repetidos na normal, volta antes
                if (ModoCarga.trocada()) log(if (ModoCarga.voltarAoNormal(app, desligarModo = false)) "voltei a density ao normal antes da sala" else "não consegui voltar a density ao normal antes da sala")
                // toques e print rápidos (acessibilidade "NOCRY Toques"): só com o bot do WhatsApp ligado
                // se caiu (ex.: o celular reiniciou), liga por trás enquanto o FF abre: não atrasa a sala
                if (toqueRapido && WaBot.ligado && !ToqueRapido.pronto()) Thread { try { ToqueRapido.ligar(app) } catch (_: Throwable) {} }.also { it.isDaemon = true }.start()
                var rapido = toqueRapido && ToqueRapido.pronto()
                // FF fechado = vai carregar do zero (o do dono leva ~20 s até o lobby); aberto no fundo = volta rápido
                val pkg = ff(app) ?: run { estado = "Free Fire não instalado."; return@Thread }
                val rodava = ffRodando(pkg)
                val jaNaFrente = rodava && ffNaFrente() && tela(app).deitada
                if (!abrirFF(app, porAdb)) { estado = "Free Fire não instalado."; return@Thread }
                val ref = lobby(modelo)
                var t = tela(app)
                var frente = false
                var antesDosToques: IntArray? = null
                val t0 = SystemClock.uptimeMillis()
                if (ref != null) {
                    // tem a foto do lobby: começa assim que a tela bater com ela (2 vezes seguidas, pra não pegar transição)
                    estado = "esperando o lobby do FF..."; versao++
                    var limite = t0 + if (rodava) 30_000 else 90_000
                    var seguidas = 0
                    var melhor = 0f
                    var foraDesde = 0L       // desde quando o FF não está na tela (deitado)
                    var ultimaVolta = 0L
                    var voltas = 0
                    val linhaDoTempo = StringBuilder()   // borda/tudo em % a cada olhada: no registro dá pra ver por que demorou
                    while (rodando && SystemClock.uptimeMillis() < limite) {
                        t = tela(app)
                        if (!t.deitada) {
                            val agora = SystemClock.uptimeMillis()
                            if (foraDesde == 0L) foraDesde = agora
                            if (agora - foraDesde >= 2500 && agora - ultimaVolta >= 4000) {
                                ultimaVolta = agora; voltas++
                                if (voltas == 1) log("o FF saiu da tela esperando o lobby: trouxe de volta")
                                abrirFF(app, porAdb)
                                limite = minOf(maxOf(limite, agora + 20_000), t0 + 120_000)
                            }
                        } else foraDesde = 0L
                        val a = if (t.deitada) amostra() else null
                        val pb = if (a != null) parecido(a, ref, BORDA) else 0f
                        val pt = if (a != null) parecido(a, ref) else 0f
                        if (pt > melhor) melhor = pt
                        if (linhaDoTempo.length < 400) linhaDoTempo.append(if (a == null) " -" else " ${(pb * 100).toInt()}/${(pt * 100).toInt()}")
                        if (a != null && ehLobby(pb, pt)) { seguidas++; antesDosToques = a } else seguidas = 0
                        if (seguidas >= 2) break
                        // com os toques rápidos o print sai na hora: olha a tela ~3x por segundo
                        Thread.sleep(if (ToqueRapido.pronto()) 250 else 800)
                    }
                    frente = seguidas >= 2
                    if (!rodando) { estado = "Parado."; return@Thread }
                    log("lobby (borda/tudo %):$linhaDoTempo")
                    if (!frente) {
                        log("lobby não apareceu em ${(SystemClock.uptimeMillis() - t0) / 1000} s (parecido no máximo ${(melhor * 100).toInt()}%) · FF rodava: $rodava · ${foco()}")
                        guardaPrintFim(app)
                        estado = "O FF não chegou no lobby. Veja abaixo como a tela ficou. Se o lobby mudou (evento novo), ensine de novo."
                        return@Thread
                    }
                } else {
                    // sem a foto do lobby ainda: espera fixa (aprende a foto na 1ª sala que der certo)
                    Thread.sleep(if (jaNaFrente) 800L else if (rodava) 3000L else esperaAbrir * 1000L)
                    estado = "esperando o FF abrir..."; versao++
                    t = tela(app); frente = ffNaFrente()
                    val limite = SystemClock.uptimeMillis() + 25_000
                    var foraVezes = 0
                    while ((!t.deitada || !frente) && rodando && SystemClock.uptimeMillis() < limite) {
                        Thread.sleep(1000)
                        t = tela(app); frente = ffNaFrente()
                        // 3 s sem o FF na frente: abre ele de novo
                        if (!t.deitada || !frente) { if (++foraVezes % 3 == 0) abrirFF(app, porAdb) } else foraVezes = 0
                    }
                    if (!rodando) { estado = "Parado."; return@Thread }
                    if (!t.deitada) {
                        log("FF não ficou deitado · FF rodava: $rodava · ${foco()}")
                        guardaPrintFim(app)
                        estado = "O FF não ficou deitado na tela. Deixe o FF aberto no lobby e tente de novo."
                        return@Thread
                    }
                    antesDosToques = amostra()
                }
                if (!rapido && toqueRapido && ToqueRapido.pronto()) rapido = true   // ligou enquanto o FF abria
                val fisica = Adb.exec("wm size", 5000).out.lines().filter { it.contains("size") }.joinToString(" · ") { it.trim() }
                val tToques = SystemClock.uptimeMillis()
                log("criar sala (${nomeModelo(modelo)}): toques ${if (rapido) "rápidos" else "pelo ADB"}, esperou ${(SystemClock.uptimeMillis() - t0) / 1000} s (${if (ref != null) "pela foto do lobby" else "tempo fixo"}, FF ${if (jaNaFrente) "na frente" else if (rodava) "no fundo" else "fechado"}), tela ${t.w}x${t.h}, giro ${t.rot}, ${l.size} passos ($fisica)")
                for ((i, p) in l.withIndex()) {
                    if (!rodando) { estado = "Parado."; return@Thread }
                    if (i > 0) Thread.sleep(espera(p.espera))
                    estado = "passo ${i + 1} de ${l.size}"; versao++
                    // lê de novo a cada passo: se o celular virou pro outro lado, o toque acompanha
                    var agora = tela(app)
                    if (!agora.deitada) {
                        // o FF saiu da tela: traz de volta antes de tocar (senão o toque cai no WhatsApp ou em outro app)
                        log("o FF saiu da tela no passo ${i + 1}: trouxe de volta antes de tocar")
                        estado = "o FF saiu da tela: trazendo de volta..."; versao++
                        var voltou = false
                        for (tent in 1..3) { if (trazerFF(app, porAdb)) { voltou = true; break } }
                        if (!rodando) { estado = "Parado."; return@Thread }
                        if (!voltou) {
                            log("o FF não voltou pra tela · ${foco()}")
                            guardaPrintFim(app)
                            estado = "O FF saiu da tela no meio dos toques e não voltou. Deixe o FF na frente enquanto a sala é criada."
                            return@Thread
                        }
                        Thread.sleep(1500)   // o FF redesenha a tela antes do toque
                        agora = tela(app)
                        estado = "passo ${i + 1} de ${l.size}"; versao++
                    }
                    if (agora.deitada) t = agora
                    val (ax, ay) = ponto(p.x1, p.y1, t.w, t.h, t.rot)
                    marca(ax, ay)
                    val (bx, by) = if (p.arrasta) ponto(p.x2, p.y2, t.w, t.h, t.rot) else (ax to ay)
                    if (p.arrasta) marca(bx, by)
                    // 1º pela acessibilidade (na hora); se o Android não fizer, vai pelo ADB dali pra frente
                    val foi = rapido && (if (p.arrasta) ToqueRapido.gesto(ax, ay, bx, by, p.dur.coerceIn(80, 3000)) else ToqueRapido.gesto(ax, ay))
                    if (rapido && !foi) { rapido = false; log("o toque rápido não foi no passo ${i + 1}: sigo pelo ADB") }
                    val r = if (foi) Adb.Res(true, "") else if (p.arrasta) Adb.exec("input swipe $ax $ay $bx $by ${p.dur.coerceIn(80, 3000)}", 8000)
                        else Adb.exec("input tap $ax $ay", 5000)
                    // Xiaomi/Poco/Redmi: sem "Depuração USB (configurações de segurança)" o Android não deixa tocar na tela
                    if (r.out.contains("INJECT_EVENTS") || r.out.contains("SecurityException")) {
                        estado = "O celular bloqueou os toques. Nas Opções do desenvolvedor, ligue \"Depuração USB (configurações de segurança)\" e tente de novo."
                        log("input bloqueado: ${r.out.take(160)}")
                        return@Thread
                    }
                    val tx = if (p.texto == "{senha}") senha else p.texto
                    if (tx.isNotEmpty()) {
                        Thread.sleep(if (velocidade == 0) 900 else 600)
                        Adb.exec("input text '" + tx.replace("'", "").replace(" ", "%s") + "'", 5000)
                        Thread.sleep(if (velocidade == 0) 400 else 250)
                        Adb.exec("input keyevent 66", 3000)   // enter: fecha o teclado
                    }
                }
                log("toques: ${(SystemClock.uptimeMillis() - tToques) / 100 / 10.0} s")
                // começa a ler logo: olha a tela até o mesmo ID aparecer em 2 prints seguidos (a tela parou na sala)
                // e o pedaço do ID, aumentado, confirmar o número. Só chama a IA do servidor se não der
                Thread.sleep(if (velocidade == 0) 2500 else 900)
                estado = "lendo o ID na tela..."; versao++
                val tp = SystemClock.uptimeMillis()
                var limiteLer = tp + if (velocidade == 0) 8000 else 6000
                var voltasLer = 0
                var pr: Print? = null
                var anterior: String? = null
                var visto: String? = null      // o último número que o leitor achou (mesmo sem confirmar)
                var confirmado: String? = null
                var prints = 0
                while (rodando) {
                    if (!tela(app).deitada && voltasLer < 2) {
                        voltasLer++
                        log("o FF saiu da tela na hora de ler o ID: trouxe de volta")
                        if (trazerFF(app, porAdb)) { Thread.sleep(800); limiteLer = maxOf(limiteLer, SystemClock.uptimeMillis() + 4000) }
                        anterior = null
                        continue
                    }
                    val p = printTela() ?: break
                    pr = p; prints++
                    val l = lerIdNoCelular(p.cheio)
                    if (l != null) {
                        visto = l.id
                        if (l.id == anterior && confereId(p.cheio, l)) { confirmado = l.id; break }
                    }
                    anterior = l?.id
                    if (SystemClock.uptimeMillis() >= limiteLer) break
                    Thread.sleep(250)
                }
                if (!rodando) { estado = "Parado."; return@Thread }
                val prFim = pr ?: run { estado = "Não consegui tirar o print."; return@Thread }
                val img = prFim.b64
                try { printFim(app).writeBytes(Base64.decode(img, Base64.DEFAULT)); Prefs.gravaNum("sala_fim_t", System.currentTimeMillis()) } catch (_: Throwable) {}
                val msLer = SystemClock.uptimeMillis() - tp
                var idLido: String
                var senhaLida = senha
                if (confirmado != null) {
                    idLido = confirmado
                    log("li o ID no celular em $msLer ms ($prints prints, conferi com o pedaço aumentado)")
                    // nas primeiras vezes ainda confere com a IA do servidor, por trás (não atrasa a sala)
                    if (acertosLeitor < 3) {
                        val lido = confirmado
                        Thread {
                            try {
                                val j = Comunidade.x(app, "sala_ler", JSONObject().put("img", img))
                                val srv = j?.takeIf { it.optBoolean("ok") }?.optString("id")
                                when {
                                    srv.isNullOrEmpty() -> {}
                                    srv == lido -> { acertosLeitor = acertosLeitor + 1; log("o servidor leu o mesmo ID ($acertosLeitor de 3)") }
                                    else -> { acertosLeitor = 0; log("ATENÇÃO: o celular leu $lido e o servidor $srv") }
                                }
                            } catch (_: Throwable) {}
                        }.also { it.isDaemon = true }.start()
                    }
                } else {
                    val j = Comunidade.x(app, "sala_ler", JSONObject().put("img", img))
                    val local = visto
                    if (j == null) {
                        if (local == null) { estado = "Sem internet pra ler o ID."; return@Thread }
                        idLido = local
                    } else if (!j.optBoolean("ok")) {
                        if (local == null) { estado = "Não achei o ID da sala no print: os toques não chegaram na sala. Veja abaixo como a tela ficou."; return@Thread }
                        idLido = local
                    } else {
                        idLido = j.optString("id")
                        j.optString("senha").takeIf { it.isNotEmpty() }?.let { senhaLida = it }
                        when {
                            local == null -> log("o leitor do celular não achou o ID em $msLer ms ($prints prints): usei a IA do servidor")
                            local == idLido -> log("o leitor do celular achou $local mas não confirmou em $msLer ms: usei a IA do servidor")
                            else -> { acertosLeitor = 0; log("leitor do celular leu $local e o servidor $idLido: fico com o servidor") }
                        }
                    }
                }
                res = JSONObject().put("id", idLido).put("senha", senhaLida)
                // copiar mostra um aviso na tela: só pode na linha da tela (aqui travava e a notificação não saía)
                Bg.ui { Loja.copiar(app, "ID da sala", idLido) }
                Comunidade.notifica(app, ID_NOTIF, "Sala criada · ID $idLido", if (senhaLida.isNotEmpty()) "Senha: $senhaLida · o ID já foi copiado" else "O ID já foi copiado", "sala")
                Prefs.extraTxt("sala_ultima", res.toString())
                // deu certo: a tela de antes dos toques era o lobby. Guarda (ou atualiza, se o lobby mudou aos poucos)
                antesDosToques?.let { a -> if (ref == null) log("aprendi a foto do lobby (${nomeModelo(modelo)})"); guardarLobby(modelo, a) }
                estado = "Sala criada: ID $idLido" + if (senhaLida.isNotEmpty()) " · senha $senhaLida" else ""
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
    private class Print(val bmp: Bitmap, val cheio: Bitmap, fazB64: () -> String) {
        /** JPEG pequeno em base64 (pro servidor e pro print do fim): só é feito se alguém pedir */
        val b64: String by lazy(fazB64)
    }
    /** null = ainda não sabe; o screencap deste celular salva em JPEG? (o PNG da tela inteira é bem maior e demora pra chegar) */
    @Volatile private var jpegOk: Boolean? = null

    /** print da tela pelo ADB, pequeno: imagem (pro leitor do celular) + JPEG em base64 (pro servidor) */
    private fun printTela(): Print? {
        ToqueRapido.print()?.let { b ->
            return try {
                val maior = maxOf(b.width, b.height)
                val esc = if (maior > 1600) 1600f / maior else 1f
                val peq = if (esc < 1f) Bitmap.createScaledBitmap(b, (b.width * esc).toInt(), (b.height * esc).toInt(), true) else b
                Print(peq, b) {
                    val out = java.io.ByteArrayOutputStream()
                    peq.compress(Bitmap.CompressFormat.JPEG, 80, out)
                    Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                }
            } catch (_: Throwable) { null }
        }
        var bytes: ByteArray? = null
        if (jpegOk != false) {
            val arq = "/data/local/tmp/nocry_sala.jpg"
            val r = Adb.exec("screencap -j $arq </dev/null >/dev/null 2>&1 && [ -s $arq ] && base64 $arq; rm -f $arq", 30000)
            val b = try { Base64.decode(r.out.replace(Regex("\\s"), ""), Base64.DEFAULT) } catch (_: Throwable) { null }
            if (b != null && b.size > 1000 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) { bytes = b; jpegOk = true }
            else { if (jpegOk == null) log("este celular não tira print em JPEG pelo ADB: uso PNG"); jpegOk = false }
        }
        if (bytes == null) {
            val arq = "/data/local/tmp/nocry_sala.png"
            Adb.exec("screencap -p $arq", 10000)
            val r = Adb.exec("base64 $arq; rm -f $arq", 30000)
            if (!r.ok) return null
            bytes = try { Base64.decode(r.out.replace(Regex("\\s"), ""), Base64.DEFAULT) } catch (_: Throwable) { null } ?: return null
        }
        return try {
            val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val maior = maxOf(b.width, b.height)
            val esc = if (maior > 1600) 1600f / maior else 1f
            val peq = if (esc < 1f) Bitmap.createScaledBitmap(b, (b.width * esc).toInt(), (b.height * esc).toInt(), true) else b
            Print(peq, b) {
                val out = java.io.ByteArrayOutputStream()
                peq.compress(Bitmap.CompressFormat.JPEG, 80, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            }
        } catch (_: Throwable) { null }
    }

    private fun print(): String? = printTela()?.b64

    // ---------------------------------------------------------------- ler o ID no próprio celular
    /**
     * leitor de texto do Google (roda no celular, sem internet). Acha o número grande (6 a 12 dígitos) na mesma
     * linha do "ID" ou logo ao lado/embaixo. Se não achar certinho (ou achar 2 números diferentes), devolve null
     * e quem chamou usa a IA do servidor, como antes
     */
    /** o número que o leitor achou e onde ele está na imagem */
    private class Lido(val id: String, val caixa: android.graphics.Rect?)
    private class Linha(val t: String, val r: android.graphics.Rect?)

    /** passa o leitor do Google numa imagem e devolve as linhas de texto (null = o leitor falhou) */
    private fun linhasDoLeitor(bmp: Bitmap): List<Linha>? {
        val rec = com.google.mlkit.vision.text.TextRecognition.getClient(com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val txt = com.google.android.gms.tasks.Tasks.await(rec.process(com.google.mlkit.vision.common.InputImage.fromBitmap(bmp, 0)), 8, java.util.concurrent.TimeUnit.SECONDS)
            txt.textBlocks.flatMap { b -> b.lines.map { Linha(it.text, it.boundingBox) } }
        } catch (e: Throwable) {
            log("leitor do celular: ${e.message ?: e.javaClass.simpleName}")
            null
        } finally {
            try { rec.close() } catch (_: Throwable) {}
        }
    }

    /** letras que o leitor confunde com número, só dentro de "palavras" que são quase só número */
    private fun numeros(t: String): List<String> = Regex("[0-9OoIl|]{6,14}").findAll(t).map { m ->
        m.value.replace('O', '0').replace('o', '0').replace('I', '1').replace('l', '1').replace('|', '1')
    }.filter { it.count { ch -> ch.isDigit() } == it.length && it.length in 6..12 }.toList()

    private fun lerIdNoCelular(bmp: Bitmap): Lido? {
        val linhas = linhasDoLeitor(bmp) ?: return null
        val achados = LinkedHashMap<String, android.graphics.Rect?>()
        for (l in linhas) {
            if (!Regex("\\bID\\b", RegexOption.IGNORE_CASE).containsMatchIn(l.t)) continue
            val naLinha = numeros(l.t)
            if (naLinha.isNotEmpty()) { naLinha.forEach { achados.putIfAbsent(it, l.r) }; continue }
            // número em outra linha: o mais perto, à direita ou logo embaixo do "ID"
            val r = l.r ?: continue
            linhas.filter { it !== l && it.r != null && numeros(it.t).isNotEmpty() }
                .minByOrNull { o -> val q = o.r!!; Math.abs(q.centerY() - r.centerY()) + Math.abs(q.left - r.right).coerceAtLeast(0) }
                ?.let { o -> val q = o.r!!; if (Math.abs(q.centerY() - r.centerY()) < r.height() * 3) numeros(o.t).forEach { achados.putIfAbsent(it, q) } }
        }
        return if (achados.size == 1) achados.entries.first().let { Lido(it.key, it.value) } else null
    }

    /**
     * confere o número: recorta o pedaço da tela em volta dele, aumenta 2x e lê de novo. O leitor erra mais
     * em letra pequena (ex.: comia o 1º dígito); no pedaço aumentado o mesmo número tem que aparecer inteiro
     */
    private fun confereId(bmp: Bitmap, l: Lido): Boolean {
        val r = l.caixa ?: return false
        return try {
            val mx = r.height() * 2
            val x0 = (r.left - mx).coerceIn(0, bmp.width - 1)
            val y0 = (r.top - r.height()).coerceIn(0, bmp.height - 1)
            val x1 = (r.right + mx).coerceIn(x0 + 1, bmp.width)
            val y1 = (r.bottom + r.height()).coerceIn(y0 + 1, bmp.height)
            val corte = Bitmap.createBitmap(bmp, x0, y0, x1 - x0, y1 - y0)
            val grande = Bitmap.createScaledBitmap(corte, corte.width * 2, corte.height * 2, true)
            val linhas = linhasDoLeitor(grande) ?: return false
            linhas.any { numeros(it.t).contains(l.id) }
        } catch (_: Throwable) { false }
    }

    @Volatile private var leitorPronto = false
    /** chama o leitor uma vez com uma imagem vazia: se o modelo ainda não está no celular, o Google Play baixa agora */
    fun prepararLeitor() {
        if (leitorPronto) return
        leitorPronto = true
        Thread {
            try { linhasDoLeitor(Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)) } catch (_: Throwable) {}
        }.also { it.isDaemon = true }.start()
    }

    /** o leitor do celular já acertou igual à IA do servidor essas vezes: depois de 3, confia só nele */
    private var acertosLeitor: Int
        get() = Prefs.lerNum("sala_ocr_ok", 0L).toInt()
        set(v) = Prefs.gravaNum("sala_ocr_ok", v.toLong())
}
