package com.nocry.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import java.io.File

/** Ajustes do aparelho: configuracoes seguras, density e permissoes. */
object Sys {
    lateinit var app: Context

    fun init(c: Context) {
        app = c.applicationContext
        aplicarVideoPadrao()
    }

    /** nome do video de fundo padrao dentro de assets/bg/ (embutido no APK) */
    private const val ASSET_VIDEO_PADRAO = "bg/padrao.mp4"

    /**
     * Na primeira vez que o app roda (ou enquanto o usuario nao escolheu nenhum fundo),
     * copia o video padrao dos assets pra pasta interna e liga como fundo, sem precisar
     * o usuario ir em Personalizar escolher nada. So faz isso uma vez (bgPadraoAplicado)
     * e nunca mexe se o usuario ja tiver algum fundo (video/imagem) escolhido.
     */
    private fun aplicarVideoPadrao() {
        trocarPadraoPorMudo()
        if (Prefs.bgPadraoAplicado) return
        Prefs.bgPadraoAplicado = true
        if (Prefs.bgArquivo != null) return
        try {
            val nome = "bg_padrao.mp4"
            val destino = File(app.filesDir, nome)
            app.assets.open(ASSET_VIDEO_PADRAO).use { ins ->
                destino.outputStream().use { outs -> ins.copyTo(outs) }
            }
            Prefs.bgArquivo = nome
            Prefs.bgTipo = "video"
        } catch (_: Exception) {
            // sem asset embutido ainda (ou falhou copiar): fica no fundo animado normal
        }
    }

    /**
     * O video padrao antigo tinha som. Quem ja tinha ele copiado (bg_padrao.mp4) ganha a versao nova,
     * sem audio, uma vez so. Video que o usuario escolheu da galeria nao e mexido.
     */
    private fun trocarPadraoPorMudo() {
        try {
            val sp = app.getSharedPreferences("nocry_bg", Context.MODE_PRIVATE)
            if (sp.getBoolean("padrao_mudo", false)) return
            val f = File(app.filesDir, "bg_padrao.mp4")
            if (f.isFile) {
                val tmp = File(app.filesDir, "bg_padrao.tmp")
                app.assets.open(ASSET_VIDEO_PADRAO).use { ins -> tmp.outputStream().use { outs -> ins.copyTo(outs) } }
                if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            }
            sp.edit().putBoolean("padrao_mudo", true).apply()
        } catch (_: Exception) {}
    }

    private val nomeOk = Regex("[a-z_]+")
    private val valorOk = Regex("[0-9]{1,6}")

    // ---------------- permissao propria ----------------
    fun hasWriteSecure(): Boolean =
        app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    // ---------------- configuracoes seguras ----------------
    /** valor atual (null = a chave nao existe) */
    fun getSecure(name: String): String? = try {
        Settings.Secure.getString(app.contentResolver, name)
    } catch (_: Exception) { null }

    /** poe e CONFERE lendo de volta. Usa a permissao propria; se nao tiver, tenta pelo ADB */
    fun putSecure(name: String, value: String): Boolean {
        if (!nomeOk.matches(name) || !valorOk.matches(value)) return false
        if (getSecure(name) == value) return true
        if (hasWriteSecure()) {
            try { Settings.Secure.putString(app.contentResolver, name, value) } catch (_: Exception) {}
        }
        if (getSecure(name) != value && Adb.connected) {
            Adb.exec(
                "settings put secure $name $value </dev/null >/dev/null 2>&1 || " +
                    "content insert --uri content://settings/secure --bind name:s:$name --bind value:s:$value </dev/null >/dev/null 2>&1",
                8000
            )
        }
        return getSecure(name) == value
    }

    /** apaga a chave (volta ao padrao do sistema) e confere */
    fun delSecure(name: String): Boolean {
        if (!nomeOk.matches(name)) return false
        if (getSecure(name) == null) return true
        if (Adb.connected) {
            Adb.exec(
                "settings delete secure $name </dev/null >/dev/null 2>&1 || " +
                    "content delete --uri content://settings/secure --where \"name='$name'\" </dev/null >/dev/null 2>&1",
                8000
            )
        }
        if (getSecure(name) != null && hasWriteSecure()) {
            try { Settings.Secure.putString(app.contentResolver, name, null) } catch (_: Exception) {}
        }
        return getSecure(name) == null
    }

    // ---------------- density (precisa de ADB) ----------------
    class Dens(val fisica: String?, val forcada: String?)

    fun densInfo(): Dens? {
        val r = Adb.exec("wm density </dev/null", 6000)
        if (!r.ok || !r.out.contains("Physical")) return null
        var f: String? = null
        var o: String? = null
        for (l in r.out.lines()) {
            val t = l.trim()
            if (t.startsWith("Physical density:")) f = t.substringAfter(":").trim()
            if (t.startsWith("Override density:")) o = t.substringAfter(":").trim()
        }
        return Dens(f, o)
    }

    /** density em uso agora (a forcada, se tiver; senao a fisica) */
    fun densAgora(): String? {
        val d = densInfo() ?: return null
        return d.forcada ?: d.fisica
    }

    /** density de ANTES: o numero (se havia uma forcada) ou "reset" (se era a do aparelho). null = ADB nao respondeu */
    fun densAntes(): String? {
        val d = densInfo() ?: return null
        return d.forcada ?: "reset"
    }

    /** poe a density e confere ("reset" = a do aparelho) */
    fun densPoe(v: String): Boolean {
        if (v != "reset" && !Regex("[0-9]{3,4}").matches(v)) return false
        if (v == "reset") {
            Adb.exec("wm density reset </dev/null >/dev/null 2>&1", 8000)
            Thread.sleep(1000)
            return densAntes() == "reset"
        }
        Adb.exec("wm density $v </dev/null >/dev/null 2>&1", 8000)
        Thread.sleep(1000)
        return densAgora() == v
    }

    // ---------------- permissoes que o app da a si mesmo pelo ADB ----------------
    /** pm grant WRITE_SECURE_SETTINGS (+ notificacoes) e tira o app da economia de bateria. Precisa de ADB */
    fun darPermissoes(): Boolean {
        if (!Adb.connected) return false
        val p = Const.PKG
        Adb.exec("pm grant $p android.permission.WRITE_SECURE_SETTINGS </dev/null 2>&1", 10000)
        Adb.exec("pm grant $p android.permission.POST_NOTIFICATIONS </dev/null 2>&1", 8000)
        Adb.exec("cmd appops set $p RUN_IN_BACKGROUND allow </dev/null >/dev/null 2>&1; cmd appops set $p RUN_ANY_IN_BACKGROUND allow </dev/null >/dev/null 2>&1; cmd deviceidle whitelist +$p </dev/null >/dev/null 2>&1", 10000)
        NLog.add("setup", "permissoes pedidas pelo ADB; WRITE_SECURE_SETTINGS=" + hasWriteSecure())
        return hasWriteSecure()
    }

    // ---------------- acessibilidade (escuta do volume) ----------------
    private fun servico(): String = ComponentName(app, KeyService::class.java).flattenToString()

    fun acessibilidadeLigada(): Boolean {
        val l = getSecureStr(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val s = servico()
        return l.split(':').any { it.equals(s, ignoreCase = true) }
    }

    private fun getSecureStr(name: String): String? = try {
        Settings.Secure.getString(app.contentResolver, name)
    } catch (_: Exception) { null }

    /** liga o servico de volume sozinho: pela permissao propria se tiver, senao pelo ADB (se estiver conectado) */
    fun ligarAcessibilidade(): Boolean {
        if (acessibilidadeLigada()) return true
        val atual = getSecureStr(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val novo = if (atual.isEmpty()) servico() else atual + ":" + servico()
        if (hasWriteSecure()) {
            try {
                Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, novo)
                Settings.Secure.putString(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
            } catch (t: Exception) {
                NLog.add("setup", "nao consegui ligar a acessibilidade pela permissao: $t")
            }
        }
        if (!acessibilidadeLigada() && Adb.connected) {
            Adb.exec(
                "settings put secure enabled_accessibility_services '$novo' </dev/null >/dev/null 2>&1; " +
                    "settings put secure accessibility_enabled 1 </dev/null >/dev/null 2>&1",
                8000
            )
        }
        val ok = acessibilidadeLigada()
        NLog.add("setup", if (ok) "acessibilidade ligada" else "nao consegui ligar a acessibilidade")
        return ok
    }

    // A acessibilidade (escuta do volume, FF abrindo, barra no jogo) às vezes não volta sozinha depois de reiniciar
    // o celular ou atualizar o app (log de um Poco X7 Pro, HyperOS: nenhum "conectado" depois do reinício das 11:09).
    // Se a pessoa usa (já conectou antes e não desligou pelo app), o app religa: tira da lista e põe de novo.
    private var ultimaTentativaAcc = 0L
    private var tentativasAcc = 0
    @Volatile private var religandoAcc = false

    /** confere de tempos em tempos: devia estar ligada e não está rodando? religa (no máximo 4 vezes por abertura do app) */
    fun vigiaAcessibilidade(motivo: String) {
        if (KeyService.ativo) { tentativasAcc = 0; return }
        // quem já usava antes desta versão: está na lista do Android, ou ligou a barra no jogo / bypass pelo volume
        if (Prefs.lerNum("acc_quer", -1L) == -1L)
            Prefs.gravaNum("acc_quer", if (acessibilidadeLigada() || BarraJogo.ligada() || Prefs.bypassVolAtivo) 1L else 0L)
        if (Prefs.lerNum("acc_quer", 0L) != 1L || religandoAcc) return
        val agora = android.os.SystemClock.elapsedRealtime()
        // o app acabou de abrir: o Android ainda pode estar ligando ela sozinho
        if (agora - android.os.Process.getStartElapsedRealtime() < 20_000) return
        if (tentativasAcc >= 4 || agora - ultimaTentativaAcc < 120_000) return
        ultimaTentativaAcc = agora
        tentativasAcc++
        religandoAcc = true
        Bg.io { try { religarAcessibilidade(motivo) } finally { religandoAcc = false } }
    }

    /** força o Android a ligar a acessibilidade de novo: tira o NOCRY da lista e põe de volta. Devolve se voltou */
    fun religarAcessibilidade(motivo: String): Boolean {
        val svc = servico()
        val atual = getSecureStr(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val sem = atual.split(':').filter { it.isNotBlank() && !it.equals(svc, ignoreCase = true) }.joinToString(":")
        val com = if (sem.isEmpty()) svc else "$sem:$svc"
        var feito = false
        if (hasWriteSecure()) {
            try {
                Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, sem)
                Thread.sleep(500)
                Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, com)
                Settings.Secure.putString(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
                feito = true
            } catch (_: Exception) {}
        }
        if (!feito && Adb.connected) {
            Adb.exec(
                "settings put secure enabled_accessibility_services '$sem' </dev/null >/dev/null 2>&1; sleep 0.5; " +
                    "settings put secure enabled_accessibility_services '$com' </dev/null >/dev/null 2>&1; " +
                    "settings put secure accessibility_enabled 1 </dev/null >/dev/null 2>&1",
                8000
            )
            feito = true
        }
        if (!feito) { NLog.add("acessibilidade", "caiu e não deu pra religar sozinha ($motivo): falta a permissão ou o ADB"); return false }
        for (i in 1..10) { if (KeyService.ativo) break; try { Thread.sleep(500) } catch (_: InterruptedException) { break } }
        val ok = KeyService.ativo
        NLog.add("acessibilidade", if (ok) "tinha caído, religuei sozinha ($motivo)" else "tinha caído, tentei religar ($motivo) e não voltou")
        return ok
    }

    fun desligarAcessibilidade() {
        Prefs.gravaNum("acc_quer", 0L)      // a pessoa desligou: a vigia não religa
        if (!hasWriteSecure()) return
        try {
            val atual = getSecureStr(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return
            val s = servico()
            val novo = atual.split(':').filter { it.isNotEmpty() && !it.equals(s, ignoreCase = true) }.joinToString(":")
            Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, novo)
        } catch (_: Exception) {
        }
    }

    // ---------------- abrir o Free Fire ----------------
    fun abrirFf(pkg: String): Boolean {
        if (!Regex("[A-Za-z0-9_.]+").matches(pkg)) return false
        val r = Adb.exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1 </dev/null 2>&1", 10000)
        return r.ok && !r.out.contains("No activities found")
    }

    fun appInstalado(pkg: String): Boolean = try {
        app.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: Exception) { false }
}
