package com.nocry.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants

/**
 * Primeiro uso guiado: um passo por vez, com letra grande, ensinando o caminho certo pra marca do celular.
 * Cada passo se confere sozinho (quando a pessoa volta das configurações, o app já vê que deu certo e pula).
 * Usa o mesmo que a Conexão usa por baixo (parear pela notificação, conectar, liberar permissões).
 */
object Guia {
    /** abre sozinho na 1ª vez que entra com a key, se o ADB nunca conectou */
    fun talvezAbrir(act: MainActivity) {
        if (Prefs.adbJaConectou || Prefs.lerNum("guia_visto") == 1L) return
        Prefs.gravaNum("guia_visto", 1L)
        act.abre(GuiaScreen(act))
    }

    private val marca: String get() = (Build.MANUFACTURER ?: "").lowercase()
    val xiaomi: Boolean get() = marca.contains("xiaomi") || marca.contains("redmi") || marca.contains("poco")
    val samsung: Boolean get() = marca.contains("samsung")

    fun devLigado(c: android.content.Context): Boolean =
        try { Settings.Global.getInt(c.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1 } catch (_: Throwable) { false }

    fun depuracaoSemFio(c: android.content.Context): Boolean =
        try { Settings.Global.getInt(c.contentResolver, "adb_wifi_enabled", 0) == 1 } catch (_: Throwable) { false }

    fun noWifi(c: android.content.Context): Boolean = try {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } catch (_: Throwable) { false }

    /** onde fica o "toque 7 vezes" em cada marca */
    fun passoDev(): List<String> = when {
        xiaomi -> listOf(
            "Abra Configurações › Sobre o telefone",
            "Toque 7 vezes seguidas em \"Versão do SO\" (HyperOS) ou \"Versão MIUI\"",
            "Se pedir, digite a senha do celular",
        )
        samsung -> listOf(
            "Abra Configurações › Sobre o telefone › Informações do software",
            "Toque 7 vezes seguidas em \"Número de compilação\"",
            "Se pedir, digite a senha do celular",
        )
        else -> listOf(
            "Abra Configurações › Sobre o telefone",
            "Toque 7 vezes seguidas em \"Número da versão\" (ou \"Número de compilação\")",
            "Se pedir, digite a senha do celular",
        )
    }

    /** onde fica a "Depuração sem fio" em cada marca */
    fun ondeDepuracao(): String = when {
        xiaomi -> "Configurações › Configurações adicionais › Opções do desenvolvedor › Depuração sem fio"
        samsung -> "Configurações › Opções do desenvolvedor (lá no fim) › Depuração sem fio"
        else -> "Configurações › Sistema › Opções do desenvolvedor › Depuração sem fio"
    }
}

class GuiaScreen(a: MainActivity) : Screen(a) {
    override val titulo = "Passo a passo"
    private var comecou = false
    private var ocupado = false
    private var ultimoPasso = -1

    private fun temNotif(): Boolean =
        Build.VERSION.SDK_INT < 33 || act.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** 0 boas-vindas · 1 opções do desenvolvedor · 2 depuração sem fio · 3 parear · 4 liberar o app · 5 pronto */
    private val abriu = System.currentTimeMillis()
    private val proximoPasso = Runnable { if (root.isAttachedToWindow && act.atual() === this) redesenha() }

    private fun passo(): Int {
        // prévia (vídeo das novidades): passa sozinho por todos os passos, um a cada 4 s
        if (BuildConfig.PREVIEW) return (((System.currentTimeMillis() - abriu) / 4000L) % 6).toInt()
        if (!comecou && !Adb.connected) return 0
        return when {
            Adb.connected && Sys.hasWriteSecure() -> 5
            Adb.connected -> 4
            !Guia.devLigado(act) -> 1
            !Guia.depuracaoSemFio(act) || !Guia.noWifi(act) -> 2
            else -> 3
        }
    }

    override fun key(): String = listOf(passo(), ocupado, temNotif(), Guia.noWifi(act)).joinToString("|")

    override fun render() {
        limpa()
        val c = act
        val p = passo()
        // prévia: troca de passo sozinha (pro vídeo das novidades). Um agendamento só: antes cada desenho
        // marcava mais um e eles iam se somando até travar o app no teste de estresse
        if (BuildConfig.PREVIEW) { root.removeCallbacks(proximoPasso); root.postDelayed(proximoPasso, 4000) }
        // passo novo: vibra de leve (a pessoa voltou das configurações e já deu certo)
        if (ultimoPasso in 0 until p) try { root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) } catch (_: Throwable) {}
        ultimoPasso = p
        if (p in 1..4) add(Ui.text(c, "PASSO $p DE 4", 11f, Ui.MUTED, true, mono = true), 4)
        when (p) {
            0 -> {
                add(Ui.gradTexto(c, "Vamos ligar o NOCRY no seu celular", 26f), 8)
                add(Ui.text(c, "Leva uns 3 minutos e só precisa fazer uma vez. Cada passo se confere sozinho: quando você voltar pro app, ele já pula pro próximo.", 15f, Ui.TEXT), 14)
                add(Ui.dica(c, "Fique conectado num Wi-Fi durante o passo a passo.", Ui.Dica.INFO), 16)
                add(Ui.button(c, "começar", Ui.Kind.PRIMARY) { comecou = true; redesenha() }, 20)
                add(Ui.button(c, "agora não", Ui.Kind.GHOST) { act.fecha() }, 8)
            }
            1 -> {
                titulo2("Ligar as Opções do desenvolvedor")
                add(Ui.lista(c, Guia.passoDev()), 14)
                add(Ui.dica(c, "Vai aparecer \"Você agora é um desenvolvedor\". Depois volte pro NOCRY.", Ui.Dica.INFO), 14)
                add(Ui.button(c, "abrir Sobre o telefone", Ui.Kind.PRIMARY) {
                    abre(Settings.ACTION_DEVICE_INFO_SETTINGS)
                }, 18)
            }
            2 -> {
                titulo2("Ligar a Depuração sem fio")
                if (!Guia.noWifi(c)) add(Ui.dica(c, "Você está fora do Wi-Fi. Conecte num Wi-Fi primeiro: a depuração sem fio só liga nele.", Ui.Dica.AVISO), 12)
                add(Ui.text(c, Guia.ondeDepuracao(), 15f, Ui.TEXT, true), 14)
                add(Ui.lista(c, listOf("Ligue \"Depuração sem fio\"", "Se perguntar, toque em \"Permitir\" (pode marcar \"sempre permitir nesta rede\")")), 10)
                add(Ui.button(c, "abrir opções do desenvolvedor", Ui.Kind.PRIMARY) {
                    abre(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                }, 18)
            }
            3 -> {
                titulo2("Parear com o NOCRY")
                if (!temNotif()) {
                    add(Ui.text(c, "Primeiro, deixe o NOCRY mandar notificação: o código do pareamento é digitado por ela.", 15f, Ui.TEXT), 14)
                    add(Ui.button(c, "permitir notificações", Ui.Kind.PRIMARY) {
                        if (Build.VERSION.SDK_INT >= 33) act.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 11)
                    }, 18)
                } else {
                    add(Ui.lista(c, listOf(
                        "Toque em \"parear agora\" aqui embaixo",
                        "No Android, toque em Depuração sem fio › \"Parear o dispositivo com código\"",
                        "Desça a barra de notificações: na do NOCRY, toque em DIGITAR CÓDIGO",
                        "Escreva os 6 números que aparecem na tela do Android",
                    )), 14)
                    add(Ui.dica(c, "Deixe a tela com o código aberta enquanto digita. O NOCRY conecta sozinho logo depois.", Ui.Dica.INFO), 14)
                    add(Ui.button(c, "parear agora", Ui.Kind.PRIMARY) {
                        Pairing.iniciar(act)
                        Ui.toast(act, "Agora abra: Depuração sem fio › Parear com código")
                        abre(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    }, 18)
                    add(Ui.button(c, "já pareei antes: só conectar", Ui.Kind.GHOST) {
                        if (ocupado) return@button
                        ocupado = true; redesenha()
                        Bg.run({ Adb.connect(act.applicationContext, 9000) }) { ok ->
                            ocupado = false
                            Ui.toast(act, if (ok) "CONECTADO" else "Ainda não conectou: faça o pareamento")
                            redesenha()
                        }
                    }, 8)
                }
            }
            4 -> {
                titulo2("Liberar o NOCRY")
                add(Ui.text(c, "Conectou! Falta só o app se dar a permissão de mudar o toque e sair da economia de bateria.", 15f, Ui.TEXT), 14)
                add(Ui.button(c, if (ocupado) "liberando..." else "liberar agora", Ui.Kind.PRIMARY) {
                    if (ocupado) return@button
                    ocupado = true; redesenha()
                    Bg.run({ Sys.darPermissoes() }) { ok ->
                        ocupado = false
                        if (!ok) Ui.toast(act, "O celular não aceitou. Tente de novo.")
                        redesenha()
                    }
                }, 18)
            }
            else -> {
                add(Ui.gradTexto(c, "Pronto!", 30f), 8)
                add(Ui.text(c, "O NOCRY já está ligado no seu celular. Quando trocar de Wi-Fi ou reiniciar, ele religa sozinho.", 15f, Ui.TEXT), 14)
                add(Ui.dica(c, "Se algo parar, toque em Ajuda no início: o app testa tudo com 1 toque.", Ui.Dica.OK), 14)
                add(Ui.button(c, "ir pro início", Ui.Kind.PRIMARY) { act.fecha() }, 20)
            }
        }
        if (p in 1..4) add(Ui.button(c, "fazer pela tela de Conexão", Ui.Kind.GHOST) { act.irAba(1) }, 22)
    }

    private fun titulo2(t: String) {
        add(Ui.gradTexto(act, t, 24f).also { it.gravity = Gravity.START }, 6)
    }

    private fun abre(acao: String) {
        try { act.startActivity(Intent(acao).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { try { act.startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {} }
    }
}
