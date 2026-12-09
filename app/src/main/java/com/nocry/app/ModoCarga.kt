package com.nocry.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.DisplayMetrics
import android.widget.LinearLayout
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Modo carregador (voltou): ligou o carregador = troca a density e abre o FF; tirou = a density volta ao normal.
 * Faz isso 1 a 3 vezes e desliga sozinho. Precisa do ADB.
 *
 * Travas pra nunca deixar o celular com a tela estragada:
 * - só troca com o ADB respondendo na hora; guarda a density de antes e confere (se não pegou, desfaz);
 * - só troca com a tela ligada (carregar de noite não mexe em nada);
 * - a density trocada sem precisar (tirou o carregador, modo desligado, app fechou, ADB caiu) volta ao normal
 *   sozinha, tentando de novo até o ADB responder;
 * - enquanto estiver trocada fica uma notificação: tocar nela volta ao normal;
 * - o .cs do bot volta ao normal antes de criar a sala (os toques foram gravados na density normal).
 */
object ModoCarga {
    private const val ID_NOTIF = 7307
    private val fila = Executors.newSingleThreadExecutor { r -> Thread(r, "nocry-modo-carga").apply { isDaemon = true } }
    private val trabalhando = AtomicBoolean(false)
    /** o carregador no último ciclo (null = o app acabou de abrir) */
    @Volatile private var prevPlug: Boolean? = null
    @Volatile private var esperaAte = 0L
    @Volatile private var falhas = 0

    private fun log(m: String) { try { NLog.add("densidade", m) } catch (_: Throwable) {} }
    private fun avisa() { Bg.ui { Engine.onChange?.invoke() } }

    /** a density está trocada agora (pelo modo carregador) */
    fun trocada(): Boolean = Prefs.densOrig != null
    fun ocupado(): Boolean = trabalhando.get()
    /**
     * a density normal DELE (sem ADB): sem troca, é a de agora (pode ser uma que ele mesmo pôs); trocada, é a
     * guardada antes de trocar ("reset" = a de fábrica)
     */
    fun normal(c: Context): Int {
        val o = Prefs.densOrig
        return when {
            o == null -> agora(c)
            o == "reset" -> DisplayMetrics.DENSITY_DEVICE_STABLE
            else -> o.toIntOrNull() ?: DisplayMetrics.DENSITY_DEVICE_STABLE
        }
    }
    /** density em uso agora (sem ADB) */
    fun agora(c: Context): Int = try { c.applicationContext.resources.configuration.densityDpi } catch (_: Throwable) { DisplayMetrics.DENSITY_DEVICE_STABLE }

    /** troca na fila, uma de cada vez (não deixa duas mexerem na tela ao mesmo tempo) */
    private fun roda(b: () -> Unit) {
        if (!trabalhando.compareAndSet(false, true)) return
        avisa()
        try {
            fila.execute {
                try { b() } catch (t: Throwable) { log("erro: $t") }
                finally { trabalhando.set(false); avisa() }
            }
        } catch (_: Throwable) { trabalhando.set(false) }
    }

    private fun <T> esperando(b: () -> T): T = fila.submit<T> {
        trabalhando.set(true); avisa()
        try { b() } finally { trabalhando.set(false); avisa() }
    }.get()

    /** liga o modo. "" = ligou · "adb" = o ADB não respondeu (não liga sem ele) */
    fun ligar(c: Context): String {
        if (!Adb.ensure(c)) return "adb"
        Prefs.mcCycles = 0
        Prefs.mcVezAplicada = false
        prevPlug = Power.plugged(c)
        falhas = 0; esperaAte = 0L
        Prefs.mcAtivo = true
        log("modo carregador ligado: density ${Prefs.mcDens} · ${Prefs.mcCyclesTotal}x · FF ${Prefs.mcFf} (normal ${normal(c)})")
        NocryService.sync(c)
        avisa()
        return ""
    }

    /**
     * volta a density ao normal agora (espera a troca que estiver rodando). [desligarModo] = desliga o modo também
     * (botão, notificação, key saiu). O .cs do bot só volta a tela e deixa o modo como está. Nunca na thread da tela
     */
    fun voltarAoNormal(c: Context, desligarModo: Boolean = true): Boolean {
        if (desligarModo && Prefs.mcAtivo) {
            Prefs.mcAtivo = false
            Prefs.mcCycles = 0
            Prefs.mcVezAplicada = false
            log("modo carregador desligado")
            NocryService.sync(c)
        }
        val ok = esperando {
            !trocada() || (Adb.ensure(c) && MC.densOff()).also { if (it) log("density voltou ao normal (pedido)") }
        }
        if (ok) { falhas = 0; esperaAte = 0L; tiraNotif(c) }
        avisa()
        return ok
    }

    /** a cada 1 s, do serviço (só lê a bateria; o ADB só roda quando precisa trocar) */
    fun tick(c: Context) {
        if (!Prefs.mcAtivo && !trocada()) { prevPlug = null; return }
        if (trabalhando.get()) return          // tem troca rodando: confere de novo quando acabar
        val plug = Power.plugged(c)
        val p = prevPlug
        prevPlug = plug
        if (p == null) {
            // o app acabou de abrir (o celular fechou ou reiniciou): o carregador pode ter saído com o app fechado
            if (Prefs.mcAtivo && Prefs.mcVezAplicada && !plug) contaVez()
            if (trocada()) mostraNotif(c, Prefs.mcDens)
        } else if (Prefs.mcAtivo) {
            if (!p && plug) { ligouCarregador(c); return }
            if (p && !plug && Prefs.mcVezAplicada) contaVez()
        }
        // trocada sem precisar (tirou o carregador, modo desligado, app fechou, ADB caiu): volta ao normal
        val precisa = Prefs.mcAtivo && plug && Prefs.mcVezAplicada
        if (trocada() && !precisa && System.currentTimeMillis() >= esperaAte) voltarSozinho(c)
    }

    private fun ligouCarregador(c: Context) {
        val pm = c.getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isInteractive) {
            log("ligou o carregador com a tela desligada: não troquei (não conta a vez)")
            return
        }
        if (Prefs.mcVezAplicada && trocada()) return
        roda {
            if (!Adb.ensure(c)) {
                log("ligou o carregador, mas o ADB não respondeu: não mexi na density")
                Notif.evento(c, "DENSITY NÃO TROCADA", "O ADB não respondeu, então não mexi em nada. Ligue o ADB e tire e coloque o carregador de novo.", Notif.Efeito.FALHOU)
                return@roda
            }
            val v = Prefs.mcDens
            if (MC.densOn(v)) {
                Prefs.mcVezAplicada = true
                log("carregador ligado: density $v (vez ${Prefs.mcCycles + 1} de ${Prefs.mcCyclesTotal})")
                mostraNotif(c, v)
                abrirFF()
            } else {
                // densOn já tentou desfazer; se não deu, o tick volta ao normal sozinho
                log("o celular não aceitou a density $v: deixei normal (${Adb.lastError})")
                Notif.evento(c, "DENSITY NÃO TROCADA", "O celular não aceitou a density $v. Deixei a tela normal.", Notif.Efeito.FALHOU)
            }
        }
    }

    private fun voltarSozinho(c: Context) {
        roda {
            val ok = !trocada() || (Adb.ensure(c) && MC.densOff())
            if (ok) {
                if (falhas > 0) log("density voltou ao normal depois de $falhas tentativa(s)") else log("density voltou ao normal")
                falhas = 0; esperaAte = 0L
                tiraNotif(c)
            } else {
                falhas++
                esperaAte = System.currentTimeMillis() + minOf(3000L * falhas, 30_000L)
                if (falhas == 1 || falhas % 10 == 0) log("ainda não voltei a density (ADB: ${Adb.lastError}), tentativa $falhas: tento de novo sozinho")
                if (falhas == 1) Notif.evento(c, "DENSITY AINDA TROCADA", "O ADB não respondeu. Volto ao normal sozinho assim que ele voltar.", Notif.Efeito.FALHOU)
            }
        }
    }

    /** tirou o carregador depois de uma vez que trocou: conta. Chegou no total = desliga o modo */
    private fun contaVez() {
        Prefs.mcVezAplicada = false
        val feitas = Prefs.mcCycles + 1
        val total = Prefs.mcCyclesTotal
        if (feitas >= total) {
            Prefs.mcAtivo = false
            Prefs.mcCycles = 0
            log("modo carregador terminou ($total ${if (total == 1) "vez" else "vezes"}) e desligou")
            Notif.evento(Sys.app, "MODO CARREGADOR TERMINOU", "Fez ${if (total == 1) "a vez" else "as $total vezes"} e desligou sozinho. A density volta ao normal.", Notif.Efeito.DESLIGOU)
            NocryService.sync(Sys.app)
        } else {
            Prefs.mcCycles = feitas
            log("vez $feitas de $total feita")
        }
        avisa()
    }

    private fun abrirFF() {
        val pkg = if (Prefs.mcFf == "normal") Const.FF_NORMAL else Const.FF_MAX
        Adb.exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1", 8000)
    }

    /** enquanto a density estiver trocada: tocar volta ao normal (funciona mesmo com a tela difícil de usar) */
    private fun mostraNotif(c: Context, v: Int) {
        try {
            val nm = c.getSystemService(NotificationManager::class.java) ?: return
            val i = Intent(c, MainActivity::class.java).putExtra("abrir", "densidade_voltar")
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(c, ID_NOTIF, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = Notification.Builder(c, Notif.CH_EVENTO)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Density trocada ($v)")
                .setContentText("Toque aqui pra voltar ao normal. Tirar o carregador também volta.")
                .setContentIntent(pi)
                .setOngoing(true)
                .setAutoCancel(true)
                .build()
            nm.notify(ID_NOTIF, n)
        } catch (_: Throwable) {}
    }

    private fun tiraNotif(c: Context) {
        try { c.getSystemService(NotificationManager::class.java)?.cancel(ID_NOTIF) } catch (_: Throwable) {}
    }
}

/** Tela do modo carregador (aberta pelo Modo competitivo) */
class ModoCargaScreen(a: MainActivity) : Screen(a) {
    override val titulo = "Modo carregador"
    private var mexendo = false

    override fun key(): String = listOf(
        Prefs.mcAtivo, Prefs.mcDens, Prefs.mcCyclesTotal, Prefs.mcCycles, Prefs.mcFf, Prefs.mcVezAplicada,
        Prefs.densOrig, Adb.connected, ModoCarga.ocupado(), ModoCarga.agora(act), mexendo
    ).joinToString("|")

    private fun muda(v: Int) { Prefs.mcDens = v.coerceIn(200, 9999); redesenha() }

    private fun voltar() {
        if (mexendo) return
        mexendo = true
        redesenha()
        Bg.run({ ModoCarga.voltarAoNormal(Sys.app, true) }) { ok ->
            mexendo = false
            Ui.toast(act, if (ok) "A DENSITY VOLTOU AO NORMAL" else "O ADB NÃO RESPONDEU. VOLTA SOZINHA QUANDO ELE VOLTAR")
            redesenha()
        }
    }

    override fun render() {
        limpa()
        val c = act
        cabecalho("Modo carregador", "Ligou o carregador: troca a density e abre o Free Fire. Tirou: volta ao normal.")
        val ativo = Prefs.mcAtivo
        val trocada = ModoCarga.trocada()
        val normal = ModoCarga.normal(c)
        val agora = ModoCarga.agora(c)
        val total = Prefs.mcCyclesTotal
        val vez = (Prefs.mcCycles + 1).coerceAtMost(total)
        val hero = Ui.hero(c, R.drawable.ic_plug, "modo carregador", if (ativo) "Ativo" else "Desligado", ativo,
            when {
                ModoCarga.ocupado() -> "Mexendo na density... espera."
                ativo && trocada -> "Density ${Prefs.mcDens} ligada (vez $vez de $total). Tire o carregador pra voltar ao normal."
                ativo -> "Esperando você ligar o carregador (vez $vez de $total)."
                trocada -> "A density ficou trocada. Volta ao normal sozinha assim que o ADB responder."
                else -> "Escolha a density, quantas vezes e o Free Fire."
            })
        hero.addView(Ui.chips(c,
            Ui.chip(c, "ADB", if (Adb.connected) "OK" else "OFF", Adb.connected),
            Ui.chip(c, "NORMAL", "$normal", null),
            Ui.chip(c, "AGORA", "$agora", if (agora != normal) true else null)
        ), Ui.lp(top = 16, c = c))
        add(hero, 12)

        add(Ui.grupo(c, "density", listOf(
            Ui.item(c, "Density quando ligar o carregador", "toque pra digitar · o normal do seu celular é $normal", R.drawable.ic_sliders, Prefs.mcDens.toString()) {
                Ui.dialogNumero(act, "DENSITY", "200 a 9999", 200, 9999, Prefs.mcDens) { v -> muda(v) }
            }
        )), 20)
        val linha = Ui.hbox(c)
        linha.addView(Ui.button(c, "− 20", Ui.Kind.GHOST) { muda(Prefs.mcDens - 20) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        linha.addView(Ui.button(c, "+ 20", Ui.Kind.GHOST) { muda(Prefs.mcDens + 20) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).also { it.leftMargin = Ui.dp(c, 10) })
        add(linha, 10)
        if (Prefs.mcDens > normal * 2 || Prefs.mcDens < normal / 2)
            add(Ui.dica(c, "Esse número muda muito a tela. Ela volta ao normal quando você tirar o carregador, ou tocando na notificação.", Ui.Dica.AVISO), 8)

        add(Ui.secao(c, "quantas vezes"), 18)
        add(Ui.segmento(c, listOf("1 VEZ", "2 VEZES", "3 VEZES"), total - 1) { i ->
            Prefs.mcCyclesTotal = i + 1
            redesenha()
        }, 8)
        add(Ui.secao(c, "qual free fire abre"), 18)
        add(Ui.segmento(c, listOf("NORMAL", "MAX"), if (Prefs.mcFf == "normal") 0 else 1) { i ->
            Prefs.mcFf = if (i == 0) "normal" else "max"
            redesenha()
        }, 8)

        add(Ui.button(c, when { mexendo -> "aguarde..."; ativo -> "desligar o modo carregador"; else -> "ligar o modo carregador" },
            if (ativo) Ui.Kind.DANGER else Ui.Kind.PRIMARY, R.drawable.ic_plug) {
            if (mexendo) return@button
            if (ativo) { voltar(); return@button }
            mexendo = true
            redesenha()
            Bg.run({ ModoCarga.ligar(Sys.app) }) { r ->
                mexendo = false
                Ui.toast(act, when {
                    r == "adb" -> "CONECTE O ADB PRIMEIRO (TELA DE CONEXÃO)"
                    Power.plugged(act) -> "ATIVO — TIRE E COLOQUE O CARREGADOR PRA COMEÇAR"
                    else -> "ATIVO — LIGUE O CARREGADOR PRA COMEÇAR"
                })
                redesenha()
            }
        }, 18)
        if (trocada) add(Ui.button(c, "voltar ao normal agora", Ui.Kind.GHOST, R.drawable.ic_stop) { voltar() }, 10)

        add(Ui.dica(c, "Seguro: só troca com o ADB respondendo e com a tela ligada. Se o ADB cair ou o app fechar, a density volta ao normal sozinha assim que der. Enquanto estiver trocada, fica uma notificação: toque nela pra voltar. Se chegar um .cs do bot, volta ao normal antes de criar a sala.", Ui.Dica.INFO), 18)
    }
}
