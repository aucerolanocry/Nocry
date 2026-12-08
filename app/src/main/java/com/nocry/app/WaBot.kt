package com.nocry.app

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Bot do WhatsApp (só dono, pra teste). Roda no Termux (Node + Baileys), conectado no WhatsApp do dono
 * como "aparelho conectado". Quando um ADM manda ".c" num grupo liberado, o bot pede aqui e o NOCRY cria a
 * sala com o SalaBot (os toques que o dono ensinou), e o bot responde no grupo com o ID e a senha.
 *
 * O NOCRY e o bot conversam só dentro do celular: um servidorzinho em 127.0.0.1:[PORTA] com uma senha
 * aleatória ([token]) que só o NOCRY e o bot conhecem. O NOCRY liga o bot pelo RUN_COMMAND do Termux e
 * religa sozinho se ele parar de responder.
 */
object WaBot {
    const val PORTA = 47180
    const val TERMUX = "com.termux"
    private const val PERM = "com.termux.permission.RUN_COMMAND"
    private const val PASTA = "/data/data/com.termux/files/home/nocry-wa"
    private const val ID_NOTIF = 7306

    @Volatile var versao = 0
    /** último estado que o bot mandou: instalando, instalado, ligando, codigo, conectado, reconectando, saiu, codigo_expirou, sem_numero, desligado, erro */
    @Volatile var estado = ""
    @Volatile var msg = ""
    @Volatile var codigo = ""
    @Volatile var ultimoContato = 0L
    @Volatile var ultimaSala = ""
    @Volatile private var ultimaPartida = 0L
    @Volatile private var ultimaBlindagem = 0L
    @Volatile private var ultimaTroca = 0L
    /** o dono ligou o bot agora: quando conectar no WhatsApp, avisa no celular que já pode mandar o .cs */
    @Volatile private var avisarPronto = 0L
    @Volatile private var versaoBot: String? = null

    /** "versão" do bot que veio nesta versão do NOCRY (sha1 do arquivo): o bot manda a dele em /config?v= */
    private fun versaoDoBot(): String = versaoBot ?: try {
        val h = MessageDigest.getInstance("SHA-1").digest(asset("wa_bot.mjs")).joinToString("") { "%02x".format(it) }
        h.also { versaoBot = it }
    } catch (_: Throwable) { "" }
    @Volatile private var blindouUmaVez = false
    @Volatile private var app: Context? = null
    @Volatile private var avisouPorta = false
    private var servidor: ServerSocket? = null
    private val trava = Any()

    var ligado: Boolean
        get() = Prefs.lerNum("wa_ligado", 0L) == 1L
        set(v) { Prefs.gravaNum("wa_ligado", if (v) 1L else 0L); versao++ }
    var instalado: Boolean
        get() = Prefs.lerNum("wa_instalado", 0L) == 1L
        set(v) { Prefs.gravaNum("wa_instalado", if (v) 1L else 0L); versao++ }
    var pareado: Boolean
        get() = Prefs.lerNum("wa_pareado", 0L) == 1L
        set(v) { Prefs.gravaNum("wa_pareado", if (v) 1L else 0L); versao++ }
    /** pediu pra desconectar do WhatsApp: o bot sai na próxima conferida */
    var sair: Boolean
        get() = Prefs.lerNum("wa_sair", 0L) == 1L
        set(v) { Prefs.gravaNum("wa_sair", if (v) 1L else 0L); versao++ }
    val numero: String get() = Prefs.extraTxt("wa_numero") ?: ""

    // ---------------------------------------------------------------- como as mensagens saem no grupo
    const val REGRAS_PADRAO = "⏱️ ROUND 6 MIN · ⚠️ W.O 10 MIN"
    /** a 1ª versão entendeu errado ("6 min · round 10"): quem ficou com ela passa pra certa */
    private const val REGRAS_ANTIGA = "⏱️ 6 MIN · 🔁 ROUND 10 · ⚠️ W.O"
    /** a linha das regras na mensagem da sala pronta (vazio = volta pro padrão; as partes separadas por "·" viram uma linha cada) */
    var regras: String
        get() = Prefs.extraTxt("wa_regras")?.takeIf { it != REGRAS_ANTIGA && it.isNotBlank() } ?: REGRAS_PADRAO
        set(v) { Prefs.extraTxt("wa_regras", v.take(200)); versao++ }
    /** sala pronta marca todo mundo do grupo */
    var marcarTodos: Boolean
        get() = Prefs.lerNum("wa_marcar_todos2", 0L) == 1L
        set(v) { Prefs.gravaNum("wa_marcar_todos2", if (v) 1L else 0L); versao++ }
    /** depois da mensagem da sala, manda o ID e a senha sozinhos (pra copiar) */
    var copiarSeparado: Boolean
        get() = Prefs.lerNum("wa_copiar2", 0L) == 1L
        set(v) { Prefs.gravaNum("wa_copiar2", if (v) 1L else 0L); versao++ }
    val eu: String get() = Prefs.extraTxt("wa_eu") ?: ""
    private val versaoNumero: Long get() = Prefs.lerNum("wa_num_v", 0L)

    private fun log(m: String) { try { NLog.add("whatsapp", m) } catch (_: Throwable) {} }

    /** senha só do NOCRY e do bot (fica no celular) */
    fun token(): String {
        Prefs.extraTxt("wa_token")?.takeIf { it.length >= 24 }?.let { return it }
        val b = ByteArray(18)
        SecureRandom().nextBytes(b)
        val t = b.joinToString("") { "%02x".format(it) }
        Prefs.extraTxt("wa_token", t)
        return t
    }

    /** o bot falou com o NOCRY nos últimos 30 s */
    fun vivo(): Boolean = System.currentTimeMillis() - ultimoContato < 30_000

    // ---------------------------------------------------------------- grupos
    fun grupos(): List<Pair<String, String>> = try {
        val a = JSONArray(Prefs.extraTxt("wa_grupos") ?: "[]")
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { it.optString("id") to it.optString("nome") } }
            .filter { it.first.isNotEmpty() }.sortedBy { it.second.lowercase() }
    } catch (_: Throwable) { emptyList() }

    fun gruposLigados(): Set<String> = try {
        val a = JSONArray(Prefs.extraTxt("wa_grupos_on") ?: "[]")
        (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() }.toSet()
    } catch (_: Throwable) { emptySet() }

    fun ligaGrupo(id: String, on: Boolean) {
        val s = gruposLigados().toMutableSet()
        if (on) s.add(id) else s.remove(id)
        Prefs.extraTxt("wa_grupos_on", JSONArray(s.toList()).toString())
        log((if (on) "liberei" else "tirei") + " o grupo ${nomeGrupo(id)}")
        versao++
    }

    private fun nomeGrupo(id: String): String = grupos().firstOrNull { it.first == id }?.second ?: "?"

    // ---------------------------------------------------------------- Termux
    fun termuxInstalado(c: Context): Boolean = try { c.packageManager.getPackageInfo(TERMUX, 0); true } catch (_: Throwable) { false }

    fun temPermissao(c: Context): Boolean = try { c.checkSelfPermission(PERM) == PackageManager.PERMISSION_GRANTED } catch (_: Throwable) { false }

    /** dá a permissão de ligar comandos no Termux pelo ADB (sem pedir nada pro dono) */
    fun permitir(c: Context): Boolean {
        if (temPermissao(c)) return true
        try { if (Adb.ensure(c)) Adb.exec("pm grant ${c.packageName} $PERM", 6000) } catch (_: Throwable) {}
        val ok = temPermissao(c)
        if (ok) log("o NOCRY já pode ligar o bot no Termux sozinho") else log("falta a permissão pra ligar o bot no Termux")
        versao++
        return ok
    }

    /** o comando que o dono cola no Termux (uma vez só) */
    fun comandoInstalar(): String =
        "yes | pkg upgrade -y; pkg install -y curl && curl -fsSL \"http://127.0.0.1:$PORTA/instalar?t=${token()}\" | bash"

    /** liga o bot no Termux (sem abrir a tela dele) */
    fun iniciar(c: Context, motivo: String): Boolean {
        ultimaPartida = System.currentTimeMillis()
        if (!termuxInstalado(c)) return false
        if (!temPermissao(c) && !permitir(c)) return false
        val i = Intent().setClassName(TERMUX, "com.termux.app.RunCommandService").setAction("com.termux.RUN_COMMAND")
            .putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
            .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("$PASTA/iniciar.sh"))
            .putExtra("com.termux.RUN_COMMAND_WORKDIR", PASTA)
            .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
        return try {
            c.startForegroundService(i)
            log("liguei o bot no Termux ($motivo)")
            true
        } catch (e: Throwable) {
            try { c.startService(i); log("liguei o bot no Termux ($motivo)"); true }
            catch (e2: Throwable) { log("não consegui ligar o bot no Termux: ${e2.message ?: e2}"); false }
        }
    }

    /**
     * deixa o Termux livre no fundo: o Android 12+ tem uma trava ("phantom process killer") que fecha os
     * programas que rodam dentro do Termux (o bot é um deles), e a economia de bateria/dados segura a internet
     * dele com o FF aberto. Tudo pelo ADB; repete de 10 em 10 min porque desativar o FULL devolve a trava
     */
    fun blindar(c: Context, forcar: Boolean = false) {
        val agora = System.currentTimeMillis()
        if (!forcar && agora - ultimaBlindagem < 10 * 60_000) return
        ultimaBlindagem = agora
        try {
            if (!Adb.ensure(c)) { ultimaBlindagem = agora - 9 * 60_000; return }   // sem ADB: tenta de novo em 1 min
            val r = Adb.exec(
                "cmd device_config put activity_manager max_phantom_processes 2147483647 </dev/null >/dev/null 2>&1; " +
                "settings put global settings_enable_monitor_phantom_procs false </dev/null >/dev/null 2>&1; " +
                "cmd deviceidle whitelist +$TERMUX </dev/null >/dev/null 2>&1; " +
                "cmd appops set $TERMUX RUN_IN_BACKGROUND allow </dev/null >/dev/null 2>&1; " +
                "cmd appops set $TERMUX RUN_ANY_IN_BACKGROUND allow </dev/null >/dev/null 2>&1; " +
                "am set-standby-bucket $TERMUX active </dev/null >/dev/null 2>&1; " +
                "u=\$(cmd package list packages -U </dev/null 2>/dev/null | grep -m1 '^package:$TERMUX uid:' | sed 's/.*uid://'); " +
                "[ -n \"\$u\" ] && cmd netpolicy add restrict-background-whitelist \$u </dev/null >/dev/null 2>&1; " +
                "echo \"TRAVA=\$(settings get global settings_enable_monitor_phantom_procs)\"", 20000)
            val ok = r.out.contains("TRAVA=false")
            if (SalaBot.toqueRapido && !ToqueRapido.pronto()) ToqueRapido.ligar(c)
            if (!blindouUmaVez || !ok) log(if (ok) "deixei o Termux livre no fundo (o Android não fecha mais o bot)" else "não consegui soltar o Termux no fundo: ${r.out.take(120)}")
            blindouUmaVez = true
        } catch (_: Throwable) {}
    }

    /** chamado pelo serviço do NOCRY a cada 5 s: deixa a porta aberta e religa o bot se ele sumiu */
    fun tick(c: Context) {
        if (!ligado) return
        garantir(c)
        val agora = System.currentTimeMillis()
        if (agora - ultimaBlindagem > 10 * 60_000) { ultimaBlindagem = agora; Bg.io { blindar(c, true) } }
        if (instalado && agora - ultimoContato > 90_000 && agora - ultimaPartida > 120_000) {
            ultimaPartida = agora
            val motivo = if (ultimoContato == 0L) "o NOCRY abriu" else "parou de responder"
            Bg.io { iniciar(c, motivo) }
        }
    }

    fun ligar(c: Context, on: Boolean) {
        ligado = on
        if (on) sair = false
        NocryService.sync(c)
        log(if (on) "bot ligado" else "bot desligado")
        // toques rápidos do bot de sala (acessibilidade "NOCRY Toques"): só existem com o bot ligado
        // o bot liga no Termux na hora; soltar o Termux no fundo e os toques rápidos (pelo ADB, podem demorar) vêm depois
        if (on) {
            avisarPronto = System.currentTimeMillis()
            Bg.io { garantir(c); iniciar(c, "você ligou"); blindar(c, true); if (SalaBot.toqueRapido && !ToqueRapido.pronto()) ToqueRapido.ligar(c) }
        } else { avisarPronto = 0L; Bg.io { ToqueRapido.desligar(c) } }
    }

    /** guarda o número e pede um código novo de 8 letras. Devolve o erro, ou null se deu certo */
    fun pedirCodigo(c: Context, digitado: String): String? {
        var d = digitado.filter { it.isDigit() }.trimStart('0')
        if (d.length == 10 || d.length == 11) d = "55$d"
        if (d.length !in 12..15) return "Número inválido. Coloque com DDD, ex.: 11 91234-5678"
        Prefs.extraTxt("wa_numero", d)
        Prefs.gravaNum("wa_num_v", versaoNumero + 1)
        codigo = ""; estado = "pedindo"; msg = ""
        sair = false
        ligado = true
        NocryService.sync(c)
        log("pedi um código pra conectar no WhatsApp")
        Bg.io { garantir(c); if (!vivo()) iniciar(c, "pedir o código") }
        return null
    }

    fun desconectar(c: Context) {
        sair = true
        codigo = ""
        log("pedi pro bot sair do WhatsApp")
        Bg.io { garantir(c); if (!vivo()) iniciar(c, "desconectar") }
    }

    fun codigoBonito(): String = if (codigo.length == 8) codigo.take(4) + "-" + codigo.drop(4) else codigo

    // ---------------------------------------------------------------- servidor (só dentro do celular)
    fun garantir(c: Context) {
        app = c.applicationContext
        synchronized(trava) {
            val s = servidor
            if (s != null && !s.isClosed) return
            try {
                val n = ServerSocket()
                n.reuseAddress = true
                n.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORTA), 16)
                servidor = n
                avisouPorta = false
                Thread({ aceitar(n) }, "nocry-wa").apply { isDaemon = true }.start()
            } catch (e: Throwable) {
                if (!avisouPorta) { avisouPorta = true; log("não consegui abrir a porta $PORTA: ${e.message ?: e}") }
            }
        }
    }

    private fun aceitar(s: ServerSocket) {
        while (!s.isClosed) {
            val k = try { s.accept() } catch (_: Throwable) { break }
            Thread({ atender(k) }, "nocry-wa-pedido").apply { isDaemon = true }.start()
        }
        synchronized(trava) { if (servidor === s) servidor = null }
    }

    private fun lerLinha(i: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val x = i.read()
            if (x < 0) return if (b.size() == 0) null else b.toString("UTF-8")
            if (x == '\n'.code) break
            if (x != '\r'.code) b.write(x)
            if (b.size() > 8192) break
        }
        return b.toString("UTF-8")
    }

    private fun atender(k: Socket) {
        try {
            k.soTimeout = 15_000
            val inp = BufferedInputStream(k.getInputStream())
            val primeira = lerLinha(inp) ?: return
            val partes = primeira.split(" ")
            if (partes.size < 2) return
            val cab = HashMap<String, String>()
            while (cab.size < 50) {
                val l = lerLinha(inp) ?: break
                if (l.isEmpty()) break
                val p = l.indexOf(':')
                if (p > 0) cab[l.substring(0, p).trim().lowercase()] = l.substring(p + 1).trim()
            }
            val tam = (cab["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 512 * 1024)
            val corpo = ByteArray(tam)
            var lido = 0
            while (lido < tam) { val r = inp.read(corpo, lido, tam - lido); if (r < 0) break; lido += r }

            val alvo = partes[1]
            val caminho = alvo.substringBefore('?')
            val senha = cab["x-nocry"] ?: alvo.substringAfter('?', "").split('&').firstOrNull { it.startsWith("t=") }?.substring(2) ?: ""
            if (!MessageDigest.isEqual(senha.toByteArray(), token().toByteArray())) { responder(k, 403, "text/plain", "nao".toByteArray()); return }
            ultimoContato = System.currentTimeMillis()
            val j = try { if (lido > 0) JSONObject(String(corpo, 0, lido, Charsets.UTF_8)) else JSONObject() } catch (_: Throwable) { JSONObject() }

            when (partes[0] + " " + caminho) {
                "GET /instalar" -> responder(k, 200, "text/plain; charset=utf-8", scriptInstalar())
                "GET /bot.mjs" -> responder(k, 200, "text/javascript; charset=utf-8", asset("wa_bot.mjs"))
                "GET /config" -> {
                    // o bot conta a cada 10 s se está conectado no WhatsApp (se o NOCRY reabriu, o status volta certo)
                    if (alvo.substringAfter('?', "").split('&').contains("a=1") && estado != "conectado") recebeEstado(JSONObject().put("estado", "conectado"))
                    json(k, JSONObject().put("ligado", ligado && !trocarBot(alvo)).put("numero", numero)
                    .put("grupos", JSONArray(gruposLigados().toList())).put("versao", versaoNumero).put("sair", sair)
                    .put("msg", JSONObject().put("regras", regras).put("marcarTodos", marcarTodos).put("copiar", copiarSeparado))
                    .put("pendentes", pendentes.size))
                }
                "POST /estado" -> { recebeEstado(j); json(k, JSONObject().put("ok", true)) }
                "POST /grupos" -> { recebeGrupos(j); json(k, JSONObject().put("ok", true)) }
                "POST /log" -> { j.optString("msg").takeIf { it.isNotBlank() }?.let { log(it.take(300)) }; json(k, JSONObject().put("ok", true)) }
                "POST /sala" -> { val r = sala(j.optString("grupo"), j.optString("modelo")); guardaPendente(j, r); json(k, r) }
                "GET /pendentes" -> json(k, JSONObject().put("lista", listaPendentes()))
                "POST /entregue" -> { pendentes.remove(j.optString("rid")); json(k, JSONObject().put("ok", true)) }
                else -> responder(k, 404, "text/plain", "?".toByteArray())
            }
        } catch (_: Throwable) {
        } finally {
            try { k.close() } catch (_: Throwable) {}
        }
    }

    /**
     * o bot que está rodando no Termux é de uma versão antiga do NOCRY (ou não manda versão): manda ele sair
     * (ligado=false) e liga de novo uns segundos depois. O iniciar.sh pega o bot.mjs novo antes de ligar.
     * No máximo uma troca a cada 3 min (se o arquivo novo não chegar, não fica reiniciando sem parar)
     */
    private fun trocarBot(alvo: String): Boolean {
        if (!ligado) return false
        val v = alvo.substringAfter('?', "").split('&').firstOrNull { it.startsWith("v=") }?.substring(2) ?: ""
        val minha = versaoDoBot()
        if (minha.isEmpty() || v == minha) return false
        val agora = System.currentTimeMillis()
        if (agora - ultimaTroca < 3 * 60_000) return false
        ultimaTroca = agora
        log("o bot estava numa versão antiga: reiniciando com a nova")
        val c = app ?: return true
        Bg.later(7000) { Bg.io { iniciar(c, "versão nova do bot") } }
        return true
    }

    private fun responder(k: Socket, cod: Int, tipo: String, corpo: ByteArray) {
        val o = k.getOutputStream()
        o.write(("HTTP/1.1 $cod " + (if (cod == 200) "OK" else "X") + "\r\nContent-Type: $tipo\r\nContent-Length: ${corpo.size}\r\nConnection: close\r\n\r\n").toByteArray())
        o.write(corpo)
        o.flush()
    }

    private fun json(k: Socket, j: JSONObject) = responder(k, 200, "application/json; charset=utf-8", j.toString().toByteArray(Charsets.UTF_8))

    private fun asset(nome: String): ByteArray = app?.assets?.open(nome)?.use { it.readBytes() } ?: ByteArray(0)

    private fun scriptInstalar(): ByteArray =
        String(asset("wa_instalar.sh"), Charsets.UTF_8).replace("@PORTA@", PORTA.toString()).replace("@TOKEN@", token()).toByteArray(Charsets.UTF_8)

    private fun recebeEstado(j: JSONObject) {
        val e = j.optString("estado")
        if (e.isEmpty()) return
        val antes = estado
        estado = e
        msg = j.optString("msg")
        val c = app
        if (e != "instalando" && e != "erro") instalado = true
        when (e) {
            "codigo" -> {
                codigo = j.optString("codigo")
                if (c != null) Comunidade.notifica(c, ID_NOTIF, "Código pro WhatsApp: ${codigoBonito()}",
                    "No WhatsApp: ⋮ › Aparelhos conectados › Conectar um aparelho › Conectar com número de telefone. Digite o código.", "wabot")
                log("código novo pra conectar no WhatsApp")
            }
            "conectado" -> {
                codigo = ""
                pareado = true
                j.optString("eu").takeIf { it.isNotEmpty() }?.let { Prefs.extraTxt("wa_eu", it) }
                apagaNotif()
                // o dono acabou de ligar: avisa que já pode mandar o .cs
                val desde = avisarPronto
                if (desde > 0 && System.currentTimeMillis() - desde < 5 * 60_000 && c != null) {
                    avisarPronto = 0L
                    Comunidade.notifica(c, ID_NOTIF, "Bot do WhatsApp pronto ✅", "Já pode mandar o .cs no grupo.", "wabot")
                }
            }
            "saiu" -> {
                codigo = ""
                pareado = false
                apagaNotif()
                if (j.optBoolean("saiu") || sair) {
                    sair = false
                    ligado = false
                    Prefs.extraTxt("wa_grupos", "[]")
                    c?.let { NocryService.sync(it) }
                    log("o bot saiu do WhatsApp e foi desligado")
                }
            }
            "instalado" -> {
                log("bot instalado no Termux")
                if (c != null) Bg.io { permitir(c); if (!vivo()) iniciar(c, "acabou de instalar") }
            }
            "erro" -> log("erro no bot: $msg")
            "codigo_expirou" -> {
                // ninguém digitou o código: desliga o bot até o dono pedir outro
                codigo = ""; apagaNotif()
                if (!pareado) { ligado = false; c?.let { NocryService.sync(it) } }
            }
        }
        if (e != antes && e !in setOf("codigo", "saiu", "instalado", "erro")) log("bot: ${textoEstado()}")
        versao++
    }

    private fun apagaNotif() {
        try { app?.getSystemService(NotificationManager::class.java)?.cancel(ID_NOTIF) } catch (_: Throwable) {}
    }

    private fun recebeGrupos(j: JSONObject) {
        val a = j.optJSONArray("grupos") ?: return
        val l = JSONArray()
        for (i in 0 until minOf(a.length(), 300)) {
            val g = a.optJSONObject(i) ?: continue
            l.put(JSONObject().put("id", g.optString("id")).put("nome", g.optString("nome").take(60)))
        }
        Prefs.extraTxt("wa_grupos", l.toString())
        versao++
    }

    // ---------------------------------------------------------------- salas que o bot ainda não mostrou no grupo
    /**
     * se o Game Turbo/limpeza fecha o Termux enquanto a sala está sendo criada, a resposta se perdia. Agora o NOCRY
     * guarda o resultado com a mensagem do grupo ("criando sua sala") e o bot, quando volta, edita ela com o ID
     */
    private val pendentes = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()

    private fun guardaPendente(j: JSONObject, r: JSONObject) {
        val rid = j.optString("rid")
        if (rid.isEmpty()) return
        val p = JSONObject(r.toString()).put("rid", rid).put("jid", j.optString("grupo")).put("quem", j.optString("quem"))
            .put("vant", j.optString("vant")).put("t", System.currentTimeMillis())
        j.optJSONObject("chave")?.let { p.put("chave", it) }
        pendentes[rid] = p
    }

    private fun listaPendentes(): JSONArray {
        val agora = System.currentTimeMillis()
        pendentes.entries.removeIf { agora - it.value.optLong("t") > 30 * 60_000 }
        return JSONArray(pendentes.values.toList())
    }

    // ---------------------------------------------------------------- criar a sala pedida no grupo
    private val umaSala = Any()

    private fun erro(m: String) = JSONObject().put("ok", false).put("erro", m)

    private fun sala(grupo: String, pedido: String): JSONObject {
        val c = app ?: return erro("o NOCRY não está pronto")
        if (!ligado) return erro("o bot está desligado no NOCRY")
        if (grupo !in gruposLigados()) return erro("este grupo não está liberado no NOCRY")
        val modelo = SalaBot.codigo(pedido) ?: return erro("código de vantagens errado")
        if (SalaBot.passos(modelo).isEmpty()) return erro(
            if (modelo.isEmpty()) "o NOCRY ainda não aprendeu a criar a sala"
            else "esse tipo de sala ainda não foi ensinado (${SalaBot.nomeModelo(modelo)})")
        synchronized(umaSala) {
            if (SalaBot.rodando || SalaBot.gravando) return erro("já tem uma sala sendo criada")
            log("pedido de sala (${SalaBot.nomeModelo(modelo)}) no grupo ${nomeGrupo(grupo)}")
            // tela apagada ou bloqueada: o bot não consegue tocar no FF
            try {
                if (Adb.ensure(c)) {
                    val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
                    if (!pm.isInteractive) { Adb.exec("input keyevent 224", 4000); Thread.sleep(800) }
                    val km = c.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                    if (km.isKeyguardLocked) { Adb.exec("wm dismiss-keyguard", 4000); Thread.sleep(1200) }
                    if (km.isKeyguardLocked) {
                        log("não criei: o celular está bloqueado")
                        return erro("o celular do dono está bloqueado. Desbloqueie e mande .c de novo")
                    }
                }
            } catch (_: Throwable) {}
            val fim = CountDownLatch(1)
            var res: JSONObject? = null
            SalaBot.criar(c, porAdb = true, modelo = modelo) { r -> res = r; fim.countDown() }
            if (!fim.await(230, TimeUnit.SECONDS)) {
                SalaBot.parar()
                log("não criei: demorou demais")
                return erro("demorou demais")
            }
            val r = res
            if (r != null && r.optString("id").isNotEmpty()) {
                ultimaSala = "ID ${r.optString("id")}" + (r.optString("senha").takeIf { it.isNotEmpty() }?.let { " · senha $it" } ?: "")
                log("sala criada pelo WhatsApp: $ultimaSala")
                versao++
                return JSONObject().put("ok", true).put("id", r.optString("id")).put("senha", r.optString("senha"))
                    .put("vantagens", if (modelo.isEmpty()) "" else SalaBot.nomeModelo(modelo))
            }
            val m = motivo(SalaBot.estado)
            log("não criei a sala: $m")
            return erro(m)
        }
    }

    private fun motivo(e: String): String = when {
        e.contains("ADB") -> "o ADB do celular do dono está desligado"
        e.contains("não instalado") -> "o Free Fire não está instalado"
        e.contains("bloqueou os toques") -> "o celular bloqueou os toques"
        e.contains("não ficou deitado") -> "o FF não abriu direito"
        e.contains("não chegou no lobby") -> "o FF não chegou no lobby"
        e.contains("saiu da tela") -> "o FF saiu da tela no meio e não voltou"
        e.contains("Não achei o ID") -> "os toques não chegaram na sala (o dono precisa conferir)"
        e.contains("internet", true) -> "sem internet pra ler o ID"
        e.contains("print") -> "não consegui ver a tela"
        e.startsWith("Parado") -> "o dono parou a criação"
        e.isBlank() -> "erro desconhecido"
        else -> e.take(90)
    }

    /** texto simples do estado pra tela */
    fun textoEstado(): String = when (estado) {
        "instalando" -> "Instalando no Termux" + (if (msg.isNotEmpty()) ": $msg" else "...")
        "instalado" -> "Instalado. Ligando o bot..."
        "ligando" -> "Abriu no Termux, conectando no WhatsApp..."
        "pedindo" -> "Pedindo o código pro WhatsApp (até 20 s)..."
        "codigo" -> "Código pronto. Digite no WhatsApp."
        "codigo_expirou" -> "O código venceu. Toque em gerar código de novo."
        "sem_numero" -> "Falta o seu número."
        "conectado" -> "Conectado no WhatsApp: pronto pro .cs."
        "reconectando" -> "Reconectando no WhatsApp..."
        "saiu" -> "O bot saiu do WhatsApp."
        "desligado" -> "Bot desligado."
        "erro" -> "Deu erro: $msg"
        else -> ""
    }
}

/**
 * tela do bot do WhatsApp (só dono): tudo num lugar só, em 3 abas.
 * Bot = ligar, conexão e grupos · Salas = os modelos (ensinar/testar) · Textos = como sai no grupo.
 * O que é raro (instalar de novo, desconectar, registro, toques gravados) fica no "mais" de cada aba.
 */
class WaBotScreen(a: MainActivity, abaInicial: Int = 0) : Screen(a) {
    override val titulo = "Bot do WhatsApp"
    private var abaVista = abaInicial.coerceIn(0, 2)
    private var digitado: String? = null
    /** o modelo de sala aberto na aba Salas ("" = normal) */
    private var modelo = ""
    private var mais = false

    override fun key(): String =
        "$abaVista|${WaBot.versao}|${WaBot.estado}|${WaBot.codigo}|${WaBot.vivo()}|${WaBot.temPermissao(act)}|${ToqueRapido.pronto()}|" +
            "${SalaBot.versao}|${SalaBot.rodando}|${SalaBot.gravando}|${SalaBot.estado}"

    override fun aoMostrar() {
        super.aoMostrar()
        // voltou pro NOCRY no meio da gravação de uma sala: termina de gravar
        if (SalaBot.gravando) SalaBot.pararGravacao()
        if (License.isOwner()) WaBot.garantir(act)
    }

    private fun irPra(n: Int) { abaVista = n; mais = false; redesenha() }

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "Um ADM manda .cs no grupo e o NOCRY cria a sala no FF e responde com o ID e a senha.")
        if (!License.isOwner() && !BuildConfig.PREVIEW) { add(Ui.dica(c, "Só o dono usa essa função.", Ui.Dica.AVISO), 14); return }
        val nomes = listOf("Bot", "Salas", "Textos")
        add(Ui.chips(c, *nomes.mapIndexed { i, n -> Ui.button(c, n, if (i == abaVista) Ui.Kind.PRIMARY else Ui.Kind.GHOST) { irPra(i) } }.toTypedArray()), 12)
        when (abaVista) {
            0 -> abaBot()
            1 -> abaSalas()
            else -> abaMensagens()
        }
    }

    /** linha "mais opções" que abre/fecha o que é raro */
    private fun botaoMais() {
        add(Ui.item(act, if (mais) "Menos opções" else "Mais opções", if (mais) "esconder" else "o que quase não se usa", R.drawable.ic_sliders) { mais = !mais; redesenha() }, 22)
    }

    // ================================================================ aba Bot
    private fun abaBot() {
        val c = act
        val demo = BuildConfig.PREVIEW && !WaBot.termuxInstalado(c)
        add(Ui.dica(c, "Vai contra as regras do WhatsApp e pode banir o número. Use num grupo de teste.", Ui.Dica.AVISO), 12)

        // 1ª vez: Termux e instalar o bot
        if (!WaBot.termuxInstalado(c) && !demo) {
            add(Ui.secao(c, "1. instalar o termux"), 20)
            add(Ui.text(c, "O bot roda dentro do app Termux. Baixe pelo F-Droid (a da Play Store é velha e não funciona).", 12f, Ui.MUTED), 6)
            add(Ui.button(c, "baixar o Termux", Ui.Kind.PRIMARY, R.drawable.ic_download) {
                try { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/com.termux/"))) } catch (_: Throwable) {}
            }, 10)
            return
        }
        if (!WaBot.instalado && !demo) {
            add(Ui.secao(c, "1. instalar o bot (uma vez só)"), 20)
            add(Ui.text(c, "Toque no botão: o comando é copiado e o Termux abre. Lá, segure na tela › Colar › Enter. Leva de 2 a 5 minutos. Quando aparecer PRONTO, volte pro NOCRY.", 12f, Ui.MUTED), 6)
            add(Ui.button(c, "copiar o comando e abrir o Termux", Ui.Kind.PRIMARY, R.drawable.ic_copy) { copiarEAbrir() }, 10)
            if (WaBot.estado == "instalando" || WaBot.estado == "erro") add(Ui.dica(c, WaBot.textoEstado(), if (WaBot.estado == "erro") Ui.Dica.AVISO else Ui.Dica.INFO), 12)
            return
        }

        val pareado = WaBot.pareado || demo
        val st = when {
            demo -> "Ligado e conectado no WhatsApp."
            pareado && WaBot.ligado && WaBot.vivo() && WaBot.estado == "conectado" ->
                "Pronto: conectado no WhatsApp" + (if (WaBot.eu.isNotEmpty()) " (${WaBot.eu})" else "") + ". Já pode mandar o .cs."
            pareado && WaBot.ligado && WaBot.vivo() -> "Conectando no WhatsApp... espere aparecer \"Pronto\" pra mandar o .cs."
            pareado && WaBot.ligado -> "Ligando o bot no Termux..."
            pareado -> "Bot desligado."
            else -> WaBot.textoEstado().ifEmpty { "Falta conectar no seu WhatsApp." }
        }
        add(Ui.dica(c, st, if (pareado && ((WaBot.vivo() && WaBot.estado == "conectado") || demo)) Ui.Dica.OK else if (WaBot.estado == "erro") Ui.Dica.AVISO else Ui.Dica.INFO), 14)
        if (!WaBot.temPermissao(c) && !demo)
            add(Ui.row(c, "Deixar o NOCRY ligar o bot", "ele liga e religa o bot sozinho, sem abrir o Termux", R.drawable.ic_key) { pedirPermissao() }, 10)

        if (!pareado) {
            add(Ui.secao(c, "conectar no seu whatsapp"), 20)
            if (WaBot.codigo.isNotEmpty()) {
                val k = Ui.card(c, forte = true)
                val t = Ui.text(c, WaBot.codigoBonito(), 32f, Ui.TEXT, bold = true, mono = true)
                t.gravity = Gravity.CENTER
                t.letterSpacing = 0.12f
                k.addView(t)
                add(k, 10)
                add(Ui.text(c, "No WhatsApp: ⋮ › Aparelhos conectados › Conectar um aparelho › Conectar com número de telefone. Digite esse código.", 11.5f, Ui.MUTED), 8)
                add(Ui.chips(c,
                    Ui.button(c, "copiar código", Ui.Kind.GHOST, R.drawable.ic_copy) { Loja.copiar(c, "Código do WhatsApp", WaBot.codigo) },
                    Ui.button(c, "abrir o WhatsApp", Ui.Kind.GHOST, R.drawable.ic_play) { abrirWhatsApp() }
                ), 8)
            }
            add(Ui.text(c, "Seu número do WhatsApp (o deste celular), com DDD:", 12f, Ui.MUTED), 14)
            val campo = Ui.field(c, "ex.: 11 91234-5678", true)
            campo.setText(digitado ?: WaBot.numero.removePrefix("55"))
            campo.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
                override fun afterTextChanged(s: Editable?) { digitado = s?.toString() ?: "" }
            })
            add(campo, 6)
            add(Ui.button(c, if (WaBot.codigo.isEmpty()) "gerar código" else "gerar código de novo", Ui.Kind.PRIMARY, R.drawable.ic_key) {
                val erro = WaBot.pedirCodigo(c, campo.text.toString())
                if (erro != null) Ui.toast(act, erro) else { digitado = null; Ui.toast(act, "Pedindo o código...") }
            }, 10)
        } else {
            add(Ui.toggle(c, "Bot ligado", "responde o .cs dos ADMs nos grupos liberados", WaBot.ligado || demo) { v -> WaBot.ligar(c, v) }, 14)
            if (SalaBot.passos().isEmpty())
                add(Ui.row(c, "Falta ensinar a sala", "toque aqui pra ir na aba Salas", R.drawable.ic_warn) { irPra(1) }, 10)

            add(Ui.secao(c, "grupos"), 22)
            val gs = if (demo) listOf("g1" to "Grupo de teste", "g2" to "Salas 4x4") else WaBot.grupos()
            if (gs.isEmpty()) add(Ui.text(c, "Os grupos aparecem aqui uns segundos depois do bot conectar.", 12f, Ui.MUTED), 6)
            else {
                val on = if (demo) setOf("g1") else WaBot.gruposLigados()
                for ((id, nome) in gs) add(Ui.toggle(c, nome, if (id in on) "o bot responde aqui" else "desligado", id in on) { v -> WaBot.ligaGrupo(id, v) }, 8)
            }
        }

        botaoMais()
        if (mais) {
            val itens = ArrayList<View>()
            itens.add(Ui.item(c, "Instalar o bot de novo", "copia o comando e abre o Termux", R.drawable.ic_download) { copiarEAbrir() })
            if (pareado) itens.add(Ui.item(c, "Desconectar do WhatsApp", "o bot sai do seu WhatsApp e desliga", R.drawable.ic_logout) {
                Ui.dialogConfirma(act, "DESCONECTAR?", "O bot sai dos Aparelhos conectados do seu WhatsApp e desliga. Pra usar de novo, gera outro código.", "DESCONECTAR") { WaBot.desconectar(c) }
            })
            add(Ui.grupo(c, null, itens), 8)
            add(Ui.secao(c, "registro"), 18)
            add(Ui.text(c, NLog.text("whatsapp").lines().takeLast(8).joinToString("\n"), 10.5f, Ui.MUTED, mono = true), 6)
        }
    }

    // ================================================================ aba Salas
    private fun abaSalas() {
        val c = act
        // o leitor de texto do celular (lê o ID da sala sem internet): se o modelo não estiver no celular, o Google Play baixa agora
        if (License.isOwner()) SalaBot.prepararLeitor()
        if (SalaBot.estado.isNotEmpty()) add(Ui.dica(c, SalaBot.estado, if (SalaBot.gravando || SalaBot.rodando) Ui.Dica.INFO else Ui.Dica.OK), 4)

        // os modelos: cada tipo de vantagem é uma gravação (no grupo: .cs = Normal, .cscp3cl4 = com vantagens)
        val modelos = SalaBot.modelos()
        if (modelo !in modelos) modelo = ""
        add(Ui.secao(c, "modelos de sala"), 16)
        val botoes = modelos.map { m ->
            Ui.button(c, SalaBot.nomeModelo(m), if (m == modelo) Ui.Kind.PRIMARY else Ui.Kind.GHOST) { modelo = m; mais = false; redesenha() }
        } + Ui.button(c, "+ modelo novo", Ui.Kind.GHOST) { modeloNovo() }
        botoes.chunked(2).forEachIndexed { i, par -> add(Ui.chips(c, *par.toTypedArray()), if (i == 0) 8 else 6) }
        add(Ui.text(c, if (modelo.isEmpty()) "No grupo: .cs (sala normal)" else "No grupo: .cs$modelo (a ordem das vantagens não importa)", 11f, Ui.MUTED), 8)
        if (SalaBot.passos(modelo).isNotEmpty()) add(Ui.text(c,
            if (SalaBot.temLobby(modelo)) "✓ Foto do lobby guardada: começa assim que o FF chega no lobby."
            else "Sem foto do lobby ainda: espera um tempo fixo e aprende na 1ª sala que der certo.", 11f, if (SalaBot.temLobby(modelo)) Ui.OK else Ui.MUTED), 4)

        val ps = SalaBot.passos(modelo)
        add(when {
            SalaBot.rodando -> Ui.button(c, "parar", Ui.Kind.GHOST, R.drawable.ic_stop) { SalaBot.parar() }
            ps.isEmpty() -> Ui.button(c, "ensinar ${SalaBot.nomeModelo(modelo)} (gravar os toques)", Ui.Kind.PRIMARY, R.drawable.ic_play) { ensinar() }
            else -> Ui.button(c, "testar: criar sala ${SalaBot.nomeModelo(modelo)}", Ui.Kind.PRIMARY, R.drawable.ic_play) {
                SalaBot.criar(act, modelo = modelo) { r -> if (r != null) Ui.toast(act, "Sala criada! ID copiado") }
            }
        }, 12)

        Prefs.extraTxt("sala_ultima")?.let { u ->
            try {
                val j = JSONObject(u)
                add(Ui.chips(c,
                    Ui.button(c, "copiar ID ${j.optString("id")}", Ui.Kind.GHOST, R.drawable.ic_copy) { Loja.copiar(c, "ID da sala", j.optString("id")) },
                    *(if (j.optString("senha").isNotEmpty()) arrayOf<View>(Ui.button(c, "copiar senha", Ui.Kind.GHOST, R.drawable.ic_copy) { Loja.copiar(c, "Senha", j.optString("senha")) }) else emptyArray<View>())
                ), 8)
            } catch (_: Throwable) {}
        }
        if (!SalaBot.rodando && !SalaBot.gravando) printFim()

        add(Ui.secao(c, "ajustes"), 22)
        add(Ui.grupo(c, null, listOf(
            Ui.item(c, "Senha da sala", "a que o app digita nos passos marcados", R.drawable.ic_key, SalaBot.senha.ifEmpty { "nenhuma" }) {
                Ui.dialogTexto(act, "SENHA DA SALA", "ex.: 55", SalaBot.senha) { s -> SalaBot.senha = s.trim() }
            },
            Ui.item(c, "Toques rápidos", if (ToqueRapido.pronto()) "ligados: toca e tira print sem o ADB" else "ligam sozinhos com o bot do WhatsApp ligado",
                R.drawable.ic_bolt, if (SalaBot.toqueRapido) "sim" else "não") {
                SalaBot.toqueRapido = !SalaBot.toqueRapido
                if (SalaBot.toqueRapido && WaBot.ligado) Bg.io { ToqueRapido.ligar(c) } else if (!SalaBot.toqueRapido) Bg.io { ToqueRapido.desligar(c) }
            },
            Ui.item(c, "Velocidade dos toques", "se o FF não acompanhar, deixe mais devagar", R.drawable.ic_sliders, SalaBot.nomesVelocidade[SalaBot.velocidade]) {
                Ui.dialogEscolha(act, "VELOCIDADE DOS TOQUES", listOf(
                    "Igual à gravação · no seu ritmo, o mais seguro",
                    "Rápida · espera só o necessário entre os toques",
                    "Turbo · o mais rápido (pode errar se o FF demorar)")) { i -> SalaBot.velocidade = i }
            },
            Ui.item(c, "Espera pro FF abrir", "FF fechado e sem foto do lobby ainda", R.drawable.ic_sliders, "${SalaBot.esperaAbrir} s") {
                Ui.dialogEscolha(act, "ESPERA PRO FF ABRIR", listOf("15 s", "20 s", "25 s", "35 s", "45 s")) { i -> SalaBot.esperaAbrir = listOf(15, 20, 25, 35, 45)[i] }
            }
        )), 8)

        botaoMais()
        if (mais) {
            val itens = ArrayList<View>()
            if (ps.isNotEmpty()) itens.add(Ui.item(c, "Ensinar de novo (${SalaBot.nomeModelo(modelo)})", "apaga os toques deste modelo e grava outra vez", R.drawable.ic_brush) { ensinar() })
            if (modelo.isNotEmpty()) itens.add(Ui.item(c, "Apagar o modelo ${SalaBot.nomeModelo(modelo)}", "o bot para de aceitar .cs$modelo", R.drawable.ic_trash) {
                Ui.dialogConfirma(act, "APAGAR O MODELO?", "Apaga a gravação do modelo ${SalaBot.nomeModelo(modelo)}.", "APAGAR") { SalaBot.apagarModelo(modelo); modelo = ""; redesenha() }
            })
            if (itens.isNotEmpty()) add(Ui.grupo(c, null, itens), 8)
            if (ps.isNotEmpty()) {
                add(Ui.secao(c, "toques gravados · ${SalaBot.nomeModelo(modelo)} (${ps.size})"), 18)
                add(Ui.text(c, "Toque num passo pra marcar \"digitar a senha\" depois dele, ou pra apagar um passo que sobrou.", 10.5f, Ui.MUTED), 4)
                add(Ui.grupo(c, null, ps.mapIndexed { i, p ->
                    val onde = "${(p.x1 * 100).toInt()}%, ${(p.y1 * 100).toInt()}%"
                    Ui.item(c, "${i + 1}. " + (if (p.arrasta) "arrasta de $onde" else "toque em $onde"),
                        "espera ${"%.1f".format(p.espera / 1000.0)} s" + if (p.texto.isNotEmpty()) " · depois digita a senha" else "", R.drawable.ic_check) { editar(i) }
                }), 8)
            }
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
        Ui.dialogConfirma(act, "ENSINAR · ${SalaBot.nomeModelo(m).uppercase()}", "Deixe o Free Fire no lobby (a tela com o botão de jogar). Ele vai abrir: espere uns 3 segundos no lobby (o NOCRY tira a foto dele) e crie $oque com o dedo, sem pausas. Quando aparecer o ID da sala, volte pro NOCRY: a gravação para sozinha.", "COMEÇAR") {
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

    // ================================================================ aba Mensagens
    private fun abaMensagens() {
        val c = act
        add(Ui.secao(c, "como sai no grupo"), 16)
        add(Ui.grupo(c, null, listOf(
            // o texto vai embaixo do título (como valor à direita ele espremia o título numa coluna fininha)
            Ui.item(c, "Linha das regras", WaBot.regras.ifEmpty { "nenhuma (toque pra escrever)" }, R.drawable.ic_brush) {
                Ui.dialogTexto(act, "LINHA DAS REGRAS", "separe as regras com · (vazio = volta pro padrão)", WaBot.regras) { t -> WaBot.regras = t.trim() }
            }
        )), 8)
        add(Ui.toggle(c, "Marcar todos", "todo mundo do grupo recebe o aviso quando alguém pede sala", WaBot.marcarTodos) { v -> WaBot.marcarTodos = v }, 8)
        add(Ui.toggle(c, "ID e senha separados", "além da mensagem, manda o ID e a senha sozinhos (mais mensagens)", WaBot.copiarSeparado) { v -> WaBot.copiarSeparado = v }, 8)

        add(Ui.secao(c, "como usar"), 22)
        val mods = SalaBot.modelos().filter { it.isNotEmpty() }
        add(Ui.text(c, "• .cs → sala normal\n" +
            "• .cscp3cl4 → sala com vantagens\n" +
            "• Só ADM. Deixe o FF no lobby. Uma sala por vez (fila até 3).", 12f, Ui.MUTED), 6)
        add(Ui.text(c, "Modelos ensinados: Normal" + mods.joinToString("") { " · .cs$it" }, 11f, Ui.MUTED), 8)
    }

    private fun copiarEAbrir() {
        WaBot.garantir(act)
        Loja.copiar(act, "Comando do bot", WaBot.comandoInstalar())
        val i = act.packageManager.getLaunchIntentForPackage(WaBot.TERMUX)
        if (i == null) { Ui.toast(act, "Abra o Termux e cole o comando"); return }
        try { act.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {}
    }

    private fun abrirWhatsApp() {
        val i = listOf("com.whatsapp", "com.whatsapp.w4b").firstNotNullOfOrNull { act.packageManager.getLaunchIntentForPackage(it) }
        if (i == null) { Ui.toast(act, "Abra o WhatsApp"); return }
        try { act.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {}
    }

    private fun pedirPermissao() {
        Bg.run({ WaBot.permitir(act) }) { ok ->
            if (ok == true) { Ui.toast(act, "Pronto"); return@run }
            try { act.requestPermissions(arrayOf("com.termux.permission.RUN_COMMAND"), 7306) } catch (_: Throwable) {}
        }
    }
}
