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
    const val REGRAS_PADRAO = "⏱️ 6 MIN · 🔁 ROUND 10 · ⚠️ W.O"
    /** a linha das regras na mensagem da sala pronta (vazio = sem a linha) */
    var regras: String
        get() = Prefs.extraTxt("wa_regras") ?: REGRAS_PADRAO
        set(v) { Prefs.extraTxt("wa_regras", v.take(200)); versao++ }
    /** sala pronta marca todo mundo do grupo */
    var marcarTodos: Boolean
        get() = Prefs.lerNum("wa_marcar_todos", 1L) == 1L
        set(v) { Prefs.gravaNum("wa_marcar_todos", if (v) 1L else 0L); versao++ }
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
        if (on) Bg.io { garantir(c); blindar(c, true); iniciar(c, "você ligou") }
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
                "GET /config" -> json(k, JSONObject().put("ligado", ligado).put("numero", numero)
                    .put("grupos", JSONArray(gruposLigados().toList())).put("versao", versaoNumero).put("sair", sair)
                    .put("msg", JSONObject().put("regras", regras).put("marcarTodos", marcarTodos).put("copiar", copiarSeparado)))
                "POST /estado" -> { recebeEstado(j); json(k, JSONObject().put("ok", true)) }
                "POST /grupos" -> { recebeGrupos(j); json(k, JSONObject().put("ok", true)) }
                "POST /log" -> { j.optString("msg").takeIf { it.isNotBlank() }?.let { log(it.take(300)) }; json(k, JSONObject().put("ok", true)) }
                "POST /sala" -> json(k, sala(j.optString("grupo"), j.optString("modelo")))
                else -> responder(k, 404, "text/plain", "?".toByteArray())
            }
        } catch (_: Throwable) {
        } finally {
            try { k.close() } catch (_: Throwable) {}
        }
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
                if (!pareado) log("conectado no WhatsApp")
                pareado = true
                j.optString("eu").takeIf { it.isNotEmpty() }?.let { Prefs.extraTxt("wa_eu", it) }
                apagaNotif()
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
        if (e != antes && e !in setOf("codigo", "conectado", "saiu", "instalado", "erro", "ligando")) log("bot: ${textoEstado()}")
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
        "ligando" -> "Ligando o bot..."
        "pedindo" -> "Pedindo o código pro WhatsApp (até 20 s)..."
        "codigo" -> "Código pronto. Digite no WhatsApp."
        "codigo_expirou" -> "O código venceu. Toque em gerar código de novo."
        "sem_numero" -> "Falta o seu número."
        "conectado" -> "Conectado no WhatsApp."
        "reconectando" -> "Reconectando no WhatsApp..."
        "saiu" -> "O bot saiu do WhatsApp."
        "desligado" -> "Bot desligado."
        "erro" -> "Deu erro: $msg"
        else -> ""
    }
}

/** tela do bot do WhatsApp (só dono) */
class WaBotScreen(a: MainActivity) : Screen(a) {
    override val titulo = "Bot do WhatsApp"
    private var digitado: String? = null

    override fun key(): String =
        "${WaBot.versao}|${WaBot.estado}|${WaBot.codigo}|${WaBot.vivo()}|${WaBot.temPermissao(act)}|${SalaBot.rodando}|${SalaBot.versao}"

    override fun aoMostrar() {
        super.aoMostrar()
        if (License.isOwner()) WaBot.garantir(act)
    }

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "Quando um ADM manda .c num grupo que você liberou, o NOCRY cria a sala no FF e responde no grupo com o ID e a senha.")
        if (!License.isOwner() && !BuildConfig.PREVIEW) { add(Ui.dica(c, "Só o dono usa essa função.", Ui.Dica.AVISO), 14); return }
        val demo = BuildConfig.PREVIEW && !WaBot.termuxInstalado(c)
        add(Ui.dica(c, "Isso vai contra as regras do WhatsApp e pode banir o número. Use só pra testar, num grupo de teste.", Ui.Dica.AVISO), 12)

        // 1. Termux
        if (!WaBot.termuxInstalado(c) && !demo) {
            add(Ui.secao(c, "1. instalar o termux"), 20)
            add(Ui.text(c, "O bot roda dentro do app Termux. Baixe pelo F-Droid: a versão da Play Store é velha e não funciona.", 12f, Ui.MUTED), 6)
            add(Ui.button(c, "baixar o Termux", Ui.Kind.PRIMARY, R.drawable.ic_download) {
                try { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/com.termux/"))) } catch (_: Throwable) {}
            }, 10)
            return
        }

        // 2. instalar o bot no Termux
        if (!WaBot.instalado && !demo) {
            add(Ui.secao(c, "1. instalar o bot (uma vez só)"), 20)
            add(Ui.text(c, "Toque no botão: o comando é copiado e o Termux abre. Lá, segure na tela, toque em Colar e depois em Enter (↵). Leva de 2 a 5 minutos. Quando aparecer PRONTO, volte pro NOCRY.", 12f, Ui.MUTED), 6)
            add(Ui.button(c, "copiar o comando e abrir o Termux", Ui.Kind.PRIMARY, R.drawable.ic_copy) { copiarEAbrir() }, 10)
            if (WaBot.estado == "instalando" || WaBot.estado == "erro") add(Ui.dica(c, WaBot.textoEstado(), if (WaBot.estado == "erro") Ui.Dica.AVISO else Ui.Dica.INFO), 12)
            return
        }

        val pareado = WaBot.pareado || demo
        val st = when {
            demo -> "Conectado no WhatsApp."
            pareado && WaBot.ligado && WaBot.vivo() -> "Ligado e conectado no WhatsApp" + (if (WaBot.eu.isNotEmpty()) " (${WaBot.eu})" else "") + "."
            pareado && WaBot.ligado -> "Ligando o bot no Termux..."
            pareado -> "Bot desligado."
            else -> WaBot.textoEstado().ifEmpty { "Falta conectar no seu WhatsApp." }
        }
        add(Ui.dica(c, st, if (pareado && (WaBot.vivo() || demo)) Ui.Dica.OK else if (WaBot.estado == "erro") Ui.Dica.AVISO else Ui.Dica.INFO), 14)

        if (!WaBot.temPermissao(c) && !demo) {
            add(Ui.row(c, "Deixar o NOCRY ligar o bot", "assim ele liga e religa o bot sozinho, sem você abrir o Termux", R.drawable.ic_key) { pedirPermissao() }, 10)
        }

        if (!pareado) {
            add(Ui.secao(c, "2. conectar no seu WhatsApp"), 20)
            if (WaBot.codigo.isNotEmpty()) {
                val k = Ui.card(c, forte = true)
                val t = Ui.text(c, WaBot.codigoBonito(), 32f, Ui.TEXT, bold = true, mono = true)
                t.gravity = Gravity.CENTER
                t.letterSpacing = 0.12f
                k.addView(t)
                add(k, 10)
                add(Ui.text(c, "No WhatsApp: toque nos 3 pontinhos › Aparelhos conectados › Conectar um aparelho › Conectar com número de telefone. Digite esse código. Se ele vencer, toque em gerar código de novo.", 11.5f, Ui.MUTED), 8)
                add(Ui.chips(c,
                    Ui.button(c, "copiar código", Ui.Kind.GHOST, R.drawable.ic_copy) { Loja.copiar(c, "Código do WhatsApp", WaBot.codigo) },
                    Ui.button(c, "abrir o WhatsApp", Ui.Kind.GHOST, R.drawable.ic_play) { abrirWhatsApp() }
                ), 8)
            }
            add(Ui.text(c, "Seu número do WhatsApp (o mesmo deste celular), com DDD:", 12f, Ui.MUTED), 14)
            val campo = Ui.field(c, "ex.: 11 91234-5678", true)
            val atual = digitado ?: WaBot.numero.removePrefix("55")
            campo.setText(atual)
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
            add(Ui.toggle(c, "Bot ligado", "responde o .c dos ADMs nos grupos liberados", WaBot.ligado || demo) { v -> WaBot.ligar(c, v) }, 14)
            if (SalaBot.passos().isEmpty()) add(Ui.dica(c, "Antes, ensine o NOCRY a criar a sala em \"Criar sala no FF\" (tela anterior).", Ui.Dica.AVISO), 10)

            add(Ui.secao(c, "grupos"), 22)
            val gs = if (demo) listOf("g1" to "Grupo de teste", "g2" to "Salas 4x4") else WaBot.grupos()
            if (gs.isEmpty()) add(Ui.text(c, "Os grupos aparecem aqui uns segundos depois do bot conectar.", 12f, Ui.MUTED), 6)
            else {
                add(Ui.text(c, "Ligue só os grupos onde o bot pode responder. Nos outros ele fica quieto.", 11.5f, Ui.MUTED), 4)
                val on = if (demo) setOf("g1") else WaBot.gruposLigados()
                for ((id, nome) in gs) add(Ui.toggle(c, nome, if (id in on) "o bot responde aqui" else "desligado", id in on) { v -> WaBot.ligaGrupo(id, v) }, 8)
            }

            add(Ui.secao(c, "mensagens no grupo"), 22)
            add(Ui.grupo(c, null, listOf(
                // o texto vai embaixo do título (como valor à direita ele espremia o título numa coluna fininha)
                Ui.item(c, "Linha das regras", WaBot.regras.ifEmpty { "nenhuma (toque pra escrever)" }, R.drawable.ic_brush) {
                    Ui.dialogTexto(act, "LINHA DAS REGRAS", "ex.: ${WaBot.REGRAS_PADRAO} (vazio = sem a linha)") { t -> WaBot.regras = t.trim() }
                }
            )), 8)
            add(Ui.toggle(c, "Marcar todos quando a sala ficar pronta", "todo mundo do grupo recebe o aviso (sem encher a mensagem de @)", WaBot.marcarTodos) { v -> WaBot.marcarTodos = v }, 8)
            add(Ui.toggle(c, "ID e senha separados pra copiar", "além da mensagem da sala, manda o ID e a senha sozinhos (mais mensagens no grupo)", WaBot.copiarSeparado) { v -> WaBot.copiarSeparado = v }, 8)

            add(Ui.secao(c, "como funciona"), 22)
            val mods = SalaBot.modelos().filter { it.isNotEmpty() }
            add(Ui.text(c, "• Mande .cs (ou .c) no grupo pra sala normal. Com vantagens, junte o código: .cscp3cl4 (a ordem não importa). Só ADM consegue; dos outros o bot ignora calado.\n" +
                "• Modelos ensinados: Normal" + (if (mods.isEmpty()) " (ensine outros em Criar sala no FF)" else mods.joinToString("") { " · .cs$it" }) + "\n" +
                "• É uma mensagem só: \"criando sua sala\" vira a sala pronta com ID e senha quando termina.\n" +
                "• Deixe o FF no lobby antes do .c. Uma conta do FF fica numa sala por vez: com uma sala aberta, outro .c não dá certo.\n" +
                "• Se pedirem outra sala enquanto uma está sendo criada, entra na fila (até 3).\n" +
                "• Enquanto o bot cria a sala, o FF abre na sua tela: não mexa no celular nessa hora.\n" +
                "• Com o celular bloqueado por senha, ele responde pedindo pra desbloquear.", 12f, Ui.MUTED), 6)
            if (WaBot.ultimaSala.isNotEmpty()) add(Ui.text(c, "Última sala pelo WhatsApp: ${WaBot.ultimaSala}", 12f, Ui.OK), 8)
        }

        add(Ui.secao(c, "mais"), 22)
        val itens = ArrayList<android.view.View>()
        itens.add(Ui.item(c, "Instalar o bot de novo", "copia o comando e abre o Termux", R.drawable.ic_download) { copiarEAbrir() })
        if (pareado) itens.add(Ui.item(c, "Desconectar do WhatsApp", "o bot sai do seu WhatsApp e desliga", R.drawable.ic_logout) {
            Ui.dialogConfirma(act, "DESCONECTAR?", "O bot sai dos Aparelhos conectados do seu WhatsApp e desliga. Pra usar de novo, gera outro código.", "DESCONECTAR") {
                WaBot.desconectar(c)
            }
        })
        add(Ui.grupo(c, null, itens), 8)

        val linhas = NLog.text("whatsapp").lines().takeLast(8).joinToString("\n")
        add(Ui.secao(c, "registro"), 22)
        add(Ui.text(c, linhas, 10.5f, Ui.MUTED, mono = true), 6)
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
