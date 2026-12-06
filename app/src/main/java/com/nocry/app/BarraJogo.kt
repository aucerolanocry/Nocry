package com.nocry.app

import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * Barrinha por cima do Free Fire: FPS de verdade, ping e calor, atualizando a cada segundo.
 * - Aparece só com o FF na frente e se a pessoa ligou (tela Partidas). Some quando sai do jogo.
 * - Usa a janela da ACESSIBILIDADE do NOCRY (não precisa da permissão "sobrepor a outros apps").
 *   Não pega toque: o toque passa direto pro jogo.
 * - FPS: conta os quadros que o FF entregou na tela no último segundo (SurfaceFlinger, pelo ADB do app).
 *   Sem ADB conectado, mostra só o ping e o calor.
 * - Ping: até o servidor da partida (o endereço que o FF está usando agora); se o servidor não responde,
 *   mede até a internet (8.8.8.8) e mostra "net".
 * - Guarda a média e o mínimo de FPS e de ping pra o resumo da partida.
 */
object BarraJogo {
    private const val CHAVE = "barra_jogo"
    private val main = Handler(Looper.getMainLooper())

    fun ligada(): Boolean = Prefs.lerNum(CHAVE, 0L) == 1L

    fun liga(v: Boolean) {
        Prefs.gravaNum(CHAVE, if (v) 1L else 0L)
        if (!v) oculta()      // ligando: aparece na próxima vez que o FF vier pra frente
    }

    private var view: TextView? = null
    @Volatile private var rodando = false
    @Volatile private var geracao = 0
    @Volatile private var pacote = ""
    @Volatile private var fps = -1
    @Volatile private var ping = -1
    @Volatile private var pingNet = false
    @Volatile private var temp = 0f
    private var camada: String? = null
    private var uidJogo: String? = null
    private var ipJogo: String? = null
    private var ultimoPing = 0L
    private var ultimoIp = 0L

    // pra o resumo da partida
    @Volatile private var somaFps = 0L
    @Volatile private var nFps = 0
    @Volatile private var minFps = Int.MAX_VALUE
    @Volatile private var somaPing = 0L
    @Volatile private var nPing = 0
    @Volatile private var maxPing = 0
    // FPS baixo (os 5% piores segundos) e quedas: o mínimo sozinho engana (tela de carregar dá 0)
    private val histFps = IntArray(241)
    @Volatile private var quedas = 0
    private var emQueda = false
    // ping: variação (quanto pula de uma medida pra outra) e perda (medidas sem resposta)
    private val ultimosPings = java.util.ArrayDeque<Int>()
    @Volatile private var somaVar = 0L
    @Volatile private var nVar = 0
    @Volatile private var pingTent = 0
    @Volatile private var pingFalha = 0
    private var ultimoOk = -1
    @Volatile private var avisouCalor = false

    // o que já foi pro log nesta partida (cada motivo uma vez só, pra dar pra saber por que a barra/FPS não funcionou)
    private val avisado = HashSet<String>()
    private fun logUmaVez(chave: String, texto: String) { if (synchronized(avisado) { avisado.add(chave) }) NLog.add("barra", texto) }

    /** partida nova: zera as contas */
    fun inicia() {
        somaFps = 0; nFps = 0; minFps = Int.MAX_VALUE
        somaPing = 0; nPing = 0; maxPing = 0
        synchronized(histFps) { histFps.fill(0) }
        quedas = 0; emQueda = false
        synchronized(ultimosPings) { ultimosPings.clear() }
        somaVar = 0; nVar = 0; pingTent = 0; pingFalha = 0; ultimoOk = -1
        avisouCalor = false
        camada = null; uidJogo = null; ipJogo = null
        synchronized(avisado) { avisado.clear() }
        camadasRuins.clear()
    }

    /**
     * da partida (−1 = não mediu): [0] FPS médio, [1] mínimo, [2] ping médio, [3] pico, [4] FPS baixo (5% piores segundos),
     * [5] quedas de FPS, [6] variação média do ping (ms), [7] perda (%)
     */
    fun resumo(): IntArray = intArrayOf(
        if (nFps > 0) (somaFps / nFps).toInt() else -1,
        if (nFps > 0) minFps else -1,
        if (nPing > 0) (somaPing / nPing).toInt() else -1,
        if (nPing > 0) maxPing else -1,
        fpsBaixo(),
        if (nFps > 0) quedas else -1,
        if (nVar > 0) (somaVar / nVar).toInt() else -1,
        if (pingTent >= 5) pingFalha * 100 / pingTent else -1)

    /** o FPS que ficou abaixo em só 5% do tempo (ignora a tela de carregar, que dá 0) */
    private fun fpsBaixo(): Int = synchronized(histFps) {
        val total = histFps.sum()
        if (total < 10) return -1
        var acc = 0
        for (f in histFps.indices) { acc += histFps[f]; if (acc * 20 >= total) return f }
        -1
    }

    /** o FF veio pra frente */
    fun mostra(pkg: String) {
        if (!ligada() || pkg.isEmpty()) return
        if (KeyService.inst == null) { logUmaVez("sem-acc", "não apareceu: a acessibilidade não está rodando"); Sys.vigiaAcessibilidade("barra no jogo"); return }
        main.post {
            if (pacote != pkg) { pacote = pkg; camada = null; uidJogo = null; ipJogo = null }
            if (view == null) poe()
            if (!rodando) {
                rodando = true
                val g = ++geracao
                Thread({ laco(g) }, "nocry-barra").apply { isDaemon = true }.start()
            }
        }
    }

    /** saiu do jogo (ou desligou): tira da tela e para de medir */
    fun oculta() {
        rodando = false
        main.post {
            val v = view ?: return@post
            view = null
            try { KeyService.inst?.getSystemService(WindowManager::class.java)?.removeView(v) } catch (_: Throwable) {}
        }
    }

    private fun poe() {
        val svc = KeyService.inst ?: return
        val wm = svc.getSystemService(WindowManager::class.java) ?: return
        val d = svc.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val tv = TextView(svc).apply {
            textSize = 10.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = GradientDrawable().apply { setColor(0x8C000000.toInt()); cornerRadius = 10 * d }
            text = "NOCRY · medindo…"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(6); y = dp(2)
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        try { wm.addView(tv, lp); view = tv; logUmaVez("abriu", "apareceu no jogo") } catch (t: Throwable) { NLog.add("barra", "não abriu: " + t.javaClass.simpleName) }
    }

    private fun laco(g: Int) {
        while (rodando && g == geracao) {
            val t0 = System.currentTimeMillis()
            try {
                temp = calor()
                val adb = try { Adb.connected } catch (_: Throwable) { false }
                if (!adb) logUmaVez("sem-adb", "sem a conexão do NOCRY (ADB): mostra só ping e calor")
                if (adb) {
                    fps = medeFps() ?: -1
                    if (fps >= 0) {
                        somaFps += fps; nFps++; if (fps < minFps) minFps = fps
                        if (fps > 0) synchronized(histFps) { histFps[minOf(fps, 240)]++ }
                        // queda: caiu pra menos de 70% da média da partida (conta uma vez até voltar)
                        if (nFps >= 20) {
                            val media = somaFps / nFps
                            if (!emQueda && fps < media * 0.7) { emQueda = true; quedas++ }
                            else if (emQueda && fps >= media * 0.85) emQueda = false
                        }
                    }
                    if (t0 - ultimoPing >= 3000) { ultimoPing = t0; medePing() }
                } else fps = -1
            } catch (t: Throwable) { NLog.add("barra", t.javaClass.simpleName) }
            main.post { escreve() }
            val falta = 1000 - (System.currentTimeMillis() - t0)
            if (falta > 0) try { Thread.sleep(falta) } catch (_: InterruptedException) {}
        }
    }

    private fun escreve() {
        val v = view ?: return
        val p = ArrayList<String>(3)
        p.add(if (fps >= 0) "$fps FPS" else "-- FPS")
        // ping das últimas ~30 s: variação (±) e perda
        val ult = synchronized(ultimosPings) { ultimosPings.toList() }
        val oks = ult.filter { it >= 0 }
        val varRec = if (oks.size >= 3) oks.zipWithNext { a, b -> Math.abs(a - b) }.average().toInt() else 0
        val perdaRec = if (ult.size >= 5) ult.count { it < 0 } * 100 / ult.size else 0
        if (ping >= 0) p.add("$ping ms" + (if (varRec >= 5) " ±$varRec" else "") + (if (pingNet) " net" else ""))
        if (perdaRec > 0) p.add("perda $perdaRec%")
        if (temp > 0) p.add("${temp.toInt()}°C" + if (temp >= 45) " QUENTE" else "")
        v.text = p.joinToString("  ")
        if (temp >= 45 && !avisouCalor) {
            avisouCalor = true
            NLog.add("barra", "celular quente: ${temp.toInt()}°C")
            try { android.widget.Toast.makeText(Sys.app, "NOCRY: celular quente (${temp.toInt()}°C). Tire a capinha ou dê uma pausa, senão o FPS cai.", android.widget.Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
        }
        v.setTextColor(when {
            temp >= 45 || (ping >= 120) || perdaRec >= 20 -> 0xFFFF6B6B.toInt()
            temp >= 42 || (ping >= 80) || (fps in 0..44) || varRec >= 30 || perdaRec > 0 -> 0xFFFFC857.toInt()
            else -> Color.WHITE
        })
    }

    private fun calor(): Float = try {
        val i = Sys.app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
    } catch (_: Throwable) { 0f }

    /** camadas do FF que não deram os tempos nesta partida (tenta as outras) */
    private val camadasRuins = java.util.Collections.synchronizedSet(HashSet<String>())
    private val reCamada = Regex("^RequestedLayerState\\{(.+?#[0-9]+)(?=[ }])")
    /** o nome da camada como o "--latency" entende (tira o "RequestedLayerState{...}" do Android 15/16) */
    private fun nomeCamada(linha: String): String {
        val t = linha.trim()
        return reCamada.find(t)?.groupValues?.get(1) ?: t
    }

    /** quadros que o FF mostrou no último segundo, pela lista de tempos do SurfaceFlinger */
    private fun medeFps(): Int? {
        var l = camada
        if (l == null) {
            val r = Adb.exec("dumpsys SurfaceFlinger --list </dev/null", 4000).out
            // Android 15/16 lista como "RequestedLayerState{<nome>#<n> parentId=...}": o --latency quer só o <nome>#<n>
            // (antes ia a linha inteira e o celular não dava os tempos: "o celular não deu os tempos da camada", log de 04/12)
            val cands = r.lines().map { nomeCamada(it) }.filter { it.contains(pacote) && it !in camadasRuins }
            fun boa(n: String) = n.contains("SurfaceView") && !n.startsWith("Background for") && !n.startsWith("Bounds for")
            l = cands.firstOrNull { boa(it) && it.contains("BLAST") }
                ?: cands.firstOrNull { boa(it) }
                ?: cands.lastOrNull()
            if (l == null) {
                logUmaVez("sem-camada", "FPS: não achei o FF na lista da tela (${r.lines().size} linhas, ${if (r.isBlank()) "resposta vazia" else "nenhuma com $pacote"})")
                return null
            }
            camada = l
        }
        val agora = System.nanoTime()
        val out = Adb.exec("dumpsys SurfaceFlinger --latency '" + l.replace("'", "'\\''") + "' </dev/null", 4000).out
        val linhas = out.lines().drop(1).map { it.trim().split(Regex("\\s+")) }.filter { it.size >= 3 }
        fun coluna(i: Int) = linhas.mapNotNull { it[i].toLongOrNull() }.filter { it in 1 until Long.MAX_VALUE }
        val tempos = coluna(1).takeIf { it.size >= 2 } ?: coluna(0)      // alguns aparelhos não preenchem a 2ª coluna
        if (tempos.size < 2) {      // camada mudou (troca de tela do jogo): procura de novo
            logUmaVez("sem-tempos", "FPS: o celular não deu os tempos da camada ${l.take(90)} (${out.lines().size} linhas)")
            if (camadasRuins.size < 40) camadasRuins.add(l)      // na próxima, tenta outra camada do FF
            camada = null; return null
        }
        logUmaVez("mediu", "FPS medindo pela camada ${l.take(90)}")
        val fim = maxOf(tempos.maxOrNull() ?: return null, agora - 300_000_000L)
        return tempos.count { it > fim - 1_000_000_000L && it <= fim }.coerceAtMost(240)
    }

    private fun medePing() {
        val agora = System.currentTimeMillis()
        if (ipJogo == null || agora - ultimoIp > 30_000) { ultimoIp = agora; ipJogo = ipServidor() ?: ipJogo }
        val ip = ipJogo
        var ms = if (ip != null) pingUm(ip) else -1
        pingNet = false
        if (ms < 0) { ms = pingUm("8.8.8.8"); pingNet = ms >= 0 }
        ping = ms
        if (ms >= 0) { somaPing += ms; nPing++; if (ms > maxPing) maxPing = ms }
        pingTent++
        if (ms < 0) pingFalha++
        if (ms >= 0 && ultimoOk >= 0) { somaVar += Math.abs(ms - ultimoOk); nVar++ }
        if (ms >= 0) ultimoOk = ms
        synchronized(ultimosPings) { ultimosPings.addLast(ms); while (ultimosPings.size > 10) ultimosPings.removeFirst() }
    }

    private fun pingUm(ip: String): Int {
        val r = Adb.exec("ping -c 1 -W 1 $ip </dev/null 2>/dev/null", 2500).out
        val m = Regex("time[=<]([0-9.]+)").find(r) ?: return -1
        return m.groupValues[1].toDoubleOrNull()?.let { Math.round(it).toInt() } ?: -1
    }

    /** o endereço do servidor que o FF está usando agora (a conexão UDP do jogo com mais tráfego) */
    private fun ipServidor(): String? {
        var uid = uidJogo
        if (uid == null) {
            val r = Adb.exec("cmd package list packages -U $pacote </dev/null", 4000).out
            uid = Regex("package:" + Regex.escape(pacote) + " uid:([0-9]+)").find(r)?.groupValues?.get(1) ?: return null
            uidJogo = uid
        }
        val r = Adb.exec("cat /proc/net/udp /proc/net/udp6 </dev/null 2>/dev/null", 4000).out
        val ips = HashMap<String, Int>()
        for (linha in r.lines()) {
            val c = linha.trim().split(Regex("\\s+"))
            if (c.size < 8 || c[7] != uid) continue
            val rem = c[2].substringBefore(':')
            val porta = c[2].substringAfter(':').toIntOrNull(16) ?: 0
            if (porta == 0 || porta == 53) continue
            val ip = hexIp(rem) ?: continue
            if (privado(ip)) continue
            val fila = (c[4].substringBefore(':').toLongOrNull(16) ?: 0L) + (c[4].substringAfter(':').toLongOrNull(16) ?: 0L)
            ips[ip] = (ips[ip] ?: 0) + 1 + (fila.coerceAtMost(1000)).toInt()
        }
        return ips.maxByOrNull { it.value }?.key
    }

    private fun hexIp(h: String): String? {
        val v4 = when (h.length) {
            8 -> h
            32 -> if (h.substring(0, 24).uppercase() == "0000000000000000FFFF0000") h.substring(24) else return null
            else -> return null
        }
        val b = (0 until 4).map { v4.substring(it * 2, it * 2 + 2).toIntOrNull(16) ?: return null }
        return "${b[3]}.${b[2]}.${b[1]}.${b[0]}"
    }

    private fun privado(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return true
        return p[0] == 10 || p[0] == 127 || p[0] == 0 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) ||
            (p[0] == 100 && p[1] in 64..127) || (p[0] == 169 && p[1] == 254)
    }
}
