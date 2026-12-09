package com.nocry.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean

/** Base de toda tela: monta uma coluna rolavel e redesenha so quando o estado muda. */
abstract class Screen(val act: MainActivity) {
    abstract val titulo: String
    lateinit var root: LinearLayout
    private var rolagem: android.widget.ScrollView? = null
    private var ultimo = "\u0000"

    /** a tela inicial desenha o proprio cabecalho */
    open val semBarra: Boolean = false

    /** numero da aba da barra de baixo quando esta tela e a raiz de uma aba (-1 = nenhuma) */
    open val aba: Int = -1

    open fun criar(): View {
        val sv = android.widget.ScrollView(act)
        sv.isVerticalScrollBarEnabled = false
        sv.overScrollMode = View.OVER_SCROLL_NEVER
        sv.isVerticalFadingEdgeEnabled = true
        sv.setFadingEdgeLength(Ui.dp(act, 26))
        rolagem = sv
        root = Ui.vbox(act)
        val p = Ui.dp(act, 16)
        root.setPadding(p, if (semBarra) Ui.dp(act, 14) else Ui.dp(act, 6), p, Ui.dp(act, 28))
        sv.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        ultimo = key()
        desenhar()
        return sv
    }

    abstract fun render()

    /** monta a tela; no build de prévia mede quanto tempo levou (o teste de estresse junta isso por tela) */
    private fun desenhar() {
        if (!BuildConfig.PREVIEW) { render(); return }
        val t0 = android.os.SystemClock.elapsedRealtimeNanos()
        render()
        android.util.Log.i("NocryTempo", "${javaClass.simpleName} ${(android.os.SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000}")
    }

    /** onde a tela estava rolada (pra voltar no mesmo ponto quando o visual muda) */
    fun rolagemY(): Int = rolagem?.scrollY ?: 0

    fun restauraY(y: Int) {
        val s = rolagem ?: return
        if (y <= 0) return
        s.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or2: Int, ob: Int) {
                if (s.height > 0 && (s.getChildAt(0)?.height ?: 0) > 0) {
                    s.removeOnLayoutChangeListener(this)
                    s.scrollTo(0, y)
                }
            }
        })
    }

    /** assinatura do estado: se mudar, a tela e redesenhada */
    open fun key(): String = ""

    fun tick() {
        val t0 = if (BuildConfig.PREVIEW) android.os.SystemClock.elapsedRealtimeNanos() else 0L
        val k = key()
        if (BuildConfig.PREVIEW) {
            val ms = (android.os.SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000
            if (ms >= 4) android.util.Log.i("NocryKey", "${javaClass.simpleName} $ms")
        }
        if (k != ultimo) { ultimo = k; desenhar() } else leve()
    }

    /**
     * a cada volta do ciclo, quando nada importante mudou: troca só textos pequenos (hora, contadores),
     * sem montar a tela de novo. Montar a tela inteira toda hora era o que deixava o app pesado.
     */
    open fun leve() {}

    fun redesenha() { ultimo = key(); desenhar() }

    /** chamado ao voltar pra esta tela */
    open fun aoMostrar() { redesenha() }

    protected fun add(v: View, top: Int = 10) { root.addView(v, Ui.lp(top = top, c = act)) }
    protected fun limpa() { root.removeAllViews() }

    /**
     * subtitulo da tela. O titulo ja aparece na barra de cima (em degrade) - repetir ele gigante aqui
     * embaixo deixava toda tela com o nome duplicado; o parametro fica so pra nao mexer nas chamadas.
     */
    @Suppress("UNUSED_PARAMETER")
    /** explicação do topo da tela, no balãozinho (igual à Conexão) */
    protected fun cabecalho(titulo: String, subtitulo: String) {
        add(Ui.dica(act, subtitulo, Ui.Dica.INFO), 0)
    }
}

class MainActivity : Activity() {
    /** true so enquanto o app esta na frente (as telas param de se redesenhar em segundo plano) */
    @Volatile var naFrente = false
        private set
    private class Aba(val nome: String, val icone: Int)

    private val abas = listOf(
        Aba("Início", R.drawable.ic_home),
        Aba("Conexão", R.drawable.ic_wifi),
        Aba("Estúdio", R.drawable.ic_brush),
        Aba("Logs", R.drawable.ic_log),
        Aba("Sobre", R.drawable.ic_info)
    )

    private val pilha = ArrayList<Screen>()
    private val views = ArrayList<View>()
    private lateinit var raiz: FrameLayout
    private lateinit var bg: BgView
    private lateinit var coluna: LinearLayout
    private lateinit var topo: View
    private lateinit var barra: TextView
    private lateinit var voltar: View
    private lateinit var marcaTopo: View
    private lateinit var conteudo: FrameLayout
    private lateinit var nav: LinearLayout
    /** a IA como bolinha na barra de baixo. O dono escolheu a "A" (o rosto dela, a foto de perfil, saindo da barra, 1.0.157).
     *  Na prévia dá pra ver as outras: "B" bolha colorida saltada, "C" rosto na barra, "D" bolha na barra */
    private var bolaIA = "A"
    private var bolaDemo = false
    private val h = Handler(Looper.getMainLooper())
    private val conectando = AtomicBoolean(false)
    private var gate = false
    private var intro: IntroView? = null
    private var gateAtualizacaoTag: String? = null

    /** quem pediu uma tela do sistema (escolher video/imagem) recebe a resposta aqui */
    var aoResultado: ((Int, Int, Intent?) -> Unit)? = null
    /** resposta de um pedido de permissão (ex.: microfone da IA): código do pedido e se liberou */
    var aoPermissao: ((Int, Boolean) -> Unit)? = null

    private val ciclo = object : Runnable {
        override fun run() {
            // confere a atualizacao obrigatoria tambem aqui (consulta so o cache local, instantaneo) -
            // sem isso, quem fica com o app aberto sem sair nunca via o aviso ate minimizar e voltar.
            // vale tambem com a tela da key aberta (a atualizacao tem prioridade sobre ela)
            val updPendente = if (gateAtualizacaoTag == null) Update.pendente(applicationContext) else null
            if (updPendente != null) mostraUpdateGate(updPendente)
            // durante a intro nao abre a key por baixo (ela so aparece quando a intro termina)
            else if (intro == null && !gate && !License.valid()) mostraGate()
            else if (!gate) { atual()?.tick(); try { Sorteio.talvezMostrar(this@MainActivity) } catch (_: Throwable) {} }
            else if (Prefs.licBloqueio == "manutencao") Bg.io { License.tick(applicationContext) }   // na tela de manutenção segue conferindo pra voltar sozinho
            h.postDelayed(this, 1200)
        }
    }

    // busca de verdade no github (a cada 1.2s so compara com o cache - isso aqui e quem atualiza o
    // cache de tempos em tempos pra quem fica com o app aberto sem nunca minimizar tambem perceber)
    private val cicloUpdate = object : Runnable {
        override fun run() {
            if (gateAtualizacaoTag == null) {
                Bg.io {
                    Update.atualizarCache(applicationContext)
                    val i = Update.pendente(applicationContext)
                    if (i != null) Bg.ui { mostraUpdateGate(i) }
                }
            }
            // avisa o painel da staff que o app continua aberto (no maximo 1 vez por minuto)
            Presenca.ping(applicationContext)
            h.postDelayed(this, 20_000)
        }
    }

    /** mostra a tela de atualizacao obrigatoria, bloqueando tudo (tem prioridade sobre a tela da key) */
    fun mostraUpdateGate(info: Update.Info) {
        if (BuildConfig.PREVIEW) return
        // ja esta mostrando essa mesma atualizacao: nao reconstroi (perderia o progresso/mensagem do download em andamento)
        if (gate && gateAtualizacaoTag == info.tag) return
        gateAtualizacaoTag = info.tag
        gate = true
        topo.visibility = View.GONE
        nav.removeAllViews()
        conteudo.removeAllViews()
        conteudo.addView(AtualizarGate(this, info).criar(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** tocou "deixar pra depois": tira a tela de atualizacao e volta pra onde estava (ou pra key/inicio) */
    fun fechaUpdateGate() {
        if (gateAtualizacaoTag == null) return
        gateAtualizacaoTag = null
        gate = false
        when {
            !License.valid() -> mostraGate()
            pilha.isNotEmpty() && views.isNotEmpty() -> { mostra(false); atual()?.aoMostrar() }
            else -> abreInicial()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        mostraBarras()

        raiz = FrameLayout(this)
        raiz.setBackgroundColor(Theme.base)
        bg = BgView(this)
        raiz.addView(bg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        coluna = LinearLayout(this)
        coluna.orientation = LinearLayout.VERTICAL
        coluna.fitsSystemWindows = true
        raiz.addView(coluna, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(raiz)

        License.saiu = { mostraGate() }
        License.voltou = { entrou() }
        montaChrome()
        UpdateJob.agenda(applicationContext)
        val updJaConhecida = if (BuildConfig.PREVIEW) null else Update.pendente(applicationContext)
        // intro de abertura: so quando o app abre do zero (nunca ao recriar a tela) e nunca no lugar do
        // bloqueio de atualizacao. A key (ou o inicio) so aparece DEPOIS que a intro termina.
        val comIntro = !BuildConfig.PREVIEW && savedInstanceState == null && updJaConhecida == null && Intro.deveTocar(this)
        if (updJaConhecida != null) mostraUpdateGate(updJaConhecida)
        else if (comIntro) tocaIntro { abreInicial() }
        else abreInicial()

        // confere no github agora mesmo se saiu versao nova
        if (!BuildConfig.PREVIEW) Bg.io {
            Update.atualizarCache(applicationContext, forcar = true)
            val i = Update.pendente(applicationContext)
            if (i != null) Bg.ui { mostraUpdateGate(i) }
        }
    }

    /** primeira tela depois da abertura: o inicio, ou a tela da key se nao tiver key valida */
    private fun abreInicial() {
        if (gate || pilha.isNotEmpty()) return
        if (License.valid()) {
            // prévia (prints do CI): dá pra pedir uma fonte, pra conferir o app com o visual que o dono usa
            if (BuildConfig.PREVIEW) intent?.getStringExtra("fonte")?.let { if (Packs.existe(it)) Prefs.fonte = it }
            if (BuildConfig.PREVIEW) {
                Prefs.extraTxt("inicio_estilo", intent?.getStringExtra("inicio") ?: "")
                Ui.estiloBt = intent?.getStringExtra("estilo") ?: ""
                IaPrevia.estilo = intent?.getStringExtra("ia") ?: ""
                bolaIA = intent?.getStringExtra("bola")?.takeIf { it in listOf("A", "B", "C", "D") } ?: "A"
                bolaDemo = intent?.getBooleanExtra("bolademo", false) == true
                IntroTop1.lento = intent?.getStringExtra("lento")?.toFloatOrNull() ?: 1f
                intent?.getStringExtra("tema")?.let { Temas.aplica(Temas.get(it)); bg.aplica() }
                intent?.getStringExtra("perfil")?.let { Rank.estilo = it }
                intent?.getStringExtra("cor")?.let { h -> runCatching { Prefs.accent = (0xFF000000 or h.toLong(16)).toInt(); Prefs.accent2 = Prefs.accent } }
            }
            abre(HomeScreen(this))
            if (BuildConfig.PREVIEW) { abrirPrevia(intent); return }
            avisoAtividade()
            avisoAtualizou()
            if (intent?.getStringExtra("abrir") == "sniper") abre(SniperScreen(this))
            else abreExtra(intent?.getStringExtra("abrir"))
            if (intent?.getBooleanExtra("ia_ouvir", false) == true) iaOuvir()
        } else mostraGate()
    }

    private var avisoAberto = false

    /**
     * quem ja tinha key antes da 1.0.39 nunca viu que o app agora manda a atividade pro painel:
     * mostra uma vez so (quem entra pela tela da key ja ve isso na lista e marca "Li e concordo")
     */
    private fun avisoAtividade() {
        if (BuildConfig.PREVIEW) return
        if (avisoAberto || gate || intro != null || Prefs.avisoAtividade || !License.valid()) return
        avisoAberto = true
        Ui.dialogAviso(this, "Novidade no NOCRY",
            "A partir desta versão o app também envia para o painel da staff: quando o app está aberto ou rodando, " +
                "que horas você entrou e o que você liga nele (bypass e modos), com horário.\n\n" +
                "Continua sem enviar telefone, localização, contatos, mensagens ou a lista de apps.",
            "Entendi") {
            avisoAberto = false
            Prefs.avisoAtividade = true
            Presenca.ping(applicationContext, forcar = true)
        }
    }

    /**
     * primeira vez que abre depois de atualizar: avisa (uma vez por versão) que as atualizações seguidas
     * são pra corrigir bugs. Quem instalou agora (nunca atualizou) não vê.
     */
    private fun avisoAtualizou() {
        if (BuildConfig.PREVIEW) return
        if (avisoAberto || gate || intro != null || !License.valid()) return
        val atual = Update.versaoInstalada(this)
        val vista = Prefs.versaoVista
        if (vista == atual) return
        // antes desta versão nada era guardado: vale se o app já tinha sido atualizado alguma vez
        val atualizou = vista.isNotEmpty() || try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            pi.lastUpdateTime > pi.firstInstallTime + 1000
        } catch (_: Throwable) { false }
        Prefs.versaoVista = atual
        if (!atualizou) return
        avisoAberto = true
        val novidades = Const.NOVIDADES + Const.NOVIDADES_BOT
        Ui.novidades(this, atual, novidades, Const.AVISO_ATUALIZACOES) {
            avisoAberto = false
        }
    }

    // ------------------------------------------------------------------ intro
    /** toca a intro por cima do app, em tela cheia (nao da pra pular). Tambem usada pelo botao "assistir agora". */
    fun tocaIntro(depois: (() -> Unit)? = null) {
        if (intro != null) return
        val v = IntroView(this) {
            intro = null
            mostraBarras()
            depois?.invoke()
        }
        intro = v
        escondeBarras()
        raiz.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    @Suppress("DEPRECATION")
    private val uiBase = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION

    @Suppress("DEPRECATION")
    private fun mostraBarras() { window.decorView.systemUiVisibility = uiBase }

    @Suppress("DEPRECATION")
    private fun escondeBarras() {
        window.decorView.systemUiVisibility = uiBase or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    // ------------------------------------------------------------------ moldura (barra de cima e de baixo)
    private fun montaChrome() {
        coluna.removeAllViews()
        topo = criaTopo()
        coluna.addView(topo, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        conteudo = FrameLayout(this)
        coluna.addView(conteudo, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        nav = LinearLayout(this)
        nav.orientation = LinearLayout.VERTICAL
        coluna.addView(nav, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun criaTopo(): View {
        val t = LinearLayout(this)
        t.orientation = LinearLayout.HORIZONTAL
        t.gravity = Gravity.CENTER_VERTICAL
        t.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 4))

        val v = FrameLayout(this)
        v.background = Ui.ripple(this, Botao(this, "ico"), Botao(this, "ico", mascara = true))
        v.addView(Ui.icone(this, R.drawable.ic_back, Theme.mix(Ui.TEXT, Theme.accent, 0.35f), 20), FrameLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20), Gravity.CENTER))
        v.contentDescription = "Voltar"
        Ui.clique(v) { onBackPressed() }
        voltar = v
        val vp = LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40))
        vp.rightMargin = Ui.dp(this, 12)
        t.addView(v, vp)

        // losango em degrade antes do titulo (aparece nas abas, onde nao tem botao de voltar). Era uma barrinha
        // em pe, que no tema claro/prata parecia a letra "I" grudada no titulo ("I CONEXÃO")
        // ícone da tela antes do título (combina com o assunto: wi-fi na conexão, pincel no estúdio...)
        val marca = Ui.icone(this, R.drawable.ic_home, Theme.mix(Theme.accent, Color.WHITE, 0.2f), 20)
        marcaTopo = marca
        val mp = LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20))
        mp.rightMargin = Ui.dp(this, 10)
        mp.leftMargin = Ui.dp(this, 4)
        t.addView(marca, mp)

        barra = Ui.text(this, "NOCRY", 22f, Ui.TEXT, true)
        barra.maxLines = 1
        barra.ellipsize = android.text.TextUtils.TruncateAt.END
        t.addView(barra, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return t
    }

    /** barra de baixo: pilula de vidro flutuante; a aba ativa vira um botao em degrade com o nome */
    private fun preencheNav() {
        nav.removeAllViews()
        if (gate) return
        val ativa = pilha.firstOrNull()?.aba ?: 0
        val m = Ui.dp(this, 14)
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        r.gravity = Gravity.CENTER_VERTICAL
        // o canto da barra acompanha o tema: tema reto ganha uma doca reta, tema redondo continua pílula
        r.background = Painel(this, "vidro", true, false, if (Theme.redondo) 40 else minOf(28, Prefs.raio + 12))
        r.elevation = Ui.dp(this, 10).toFloat()
        r.setPadding(Ui.dp(this, 7), Ui.dp(this, 7), Ui.dp(this, 7), Ui.dp(this, 7))
        // com "nome em todos" ligado (ESTUDIO > efeitos), cada botao mostra o icone e o nome embaixo
        val todosNomes = Prefs.navNomes
        // a bolinha da IA fica SEMPRE no meio (1.0.159): as abas se dividem em duas metades do mesmo tamanho
        // (Início e Conexão de um lado, Estúdio, Logs e Sobre do outro) e a aba ligada cresce só dentro da metade dela.
        // Antes a aba ligada crescia na barra toda e empurrava a bolinha pro lado ao abrir Logs ou Estúdio.
        val comBola = bolaIA.isNotEmpty()
        val esq = if (comBola) LinearLayout(this).also { it.gravity = Gravity.CENTER_VERTICAL } else r
        val dir = if (comBola) LinearLayout(this).also { it.gravity = Gravity.CENTER_VERTICAL } else r
        for ((i, a) in abas.withIndex()) {
            val on = i == ativa
            val grupo = if (i <= 1) esq else dir
            val primeiro = grupo.childCount == 0
            val item = LinearLayout(this)
            item.orientation = if (todosNomes) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            item.gravity = Gravity.CENTER
            item.contentDescription = a.nome
            if (on) item.background = Botao(this, "grad", minOf(22, Prefs.raio + 8))
            val cor = if (on) Theme.sobreGrad() else Ui.MUTED
            if (todosNomes) {
                item.addView(Ui.icone(this, a.icone, cor, 19))
                val tx = Ui.text(this, a.nome, 9f, cor, true, mono = true)
                tx.maxLines = 1
                tx.ellipsize = android.text.TextUtils.TruncateAt.END
                tx.gravity = Gravity.CENTER
                item.addView(tx, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = Ui.dp(this, 2) })
                Ui.clique(item) { irAba(i) }
                grupo.addView(item, LinearLayout.LayoutParams(0, Ui.dp(this, 50), 1f).also { if (!primeiro) it.leftMargin = Ui.dp(this, 3) })
                continue
            }
            item.addView(Ui.icone(this, a.icone, cor, 21))
            if (on) {
                val tx = Ui.text(this, a.nome, 11.5f, cor, true, mono = true)
                tx.maxLines = 1
                tx.ellipsize = android.text.TextUtils.TruncateAt.END
                val tp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                tp.leftMargin = Ui.dp(this, 6)
                item.addView(tx, tp)
            }
            Ui.clique(item) { irAba(i) }
            grupo.addView(item, LinearLayout.LayoutParams(0, Ui.dp(this, 46), if (on) (if (comBola) 3f else 2.3f) else 1f))
        }
        if (comBola) {
            r.addView(esq, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(bolaNav(), LinearLayout.LayoutParams(Ui.dp(this, if (bolaSaltada()) 76 else 54), Ui.dp(this, if (todosNomes) 50 else 46)))
            r.addView(dir, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        // bolinha saltada: sobra espaço em cima pra ela sair da barra
        lp.setMargins(m, Ui.dp(this, if (bolaSaltada()) 27 else 4), m, Ui.dp(this, 10))
        if (bolaSaltada()) { r.clipChildren = false; r.clipToPadding = false; nav.clipChildren = false }
        nav.addView(r, lp)
        // a parte da bolinha que sai pra cima da barra também responde ao toque
        nav.touchDelegate = null
        bolaAtual?.let { b ->
            if (bolaSaltada()) nav.post {
                if (!b.isAttachedToWindow) return@post
                val ret = android.graphics.Rect()
                b.getDrawingRect(ret)
                try { nav.offsetDescendantRectToMyCoords(b, ret); nav.touchDelegate = android.view.TouchDelegate(ret, b) } catch (_: Throwable) {}
            }
        }
    }

    private var bolaAtual: View? = null

    private fun bolaSaltada() = bolaIA == "A" || bolaIA == "B"

    /** a bolinha da IA no meio da barra (depois da Conexão). Toque abre a IA, segurar = ela começa a ouvir */
    private fun bolaNav(): View {
        val slot = FrameLayout(this)
        slot.clipChildren = false
        val siri = bolaIA == "B" || bolaIA == "D"
        val b = IaBola(this, siri)
        b.demo = BuildConfig.PREVIEW && bolaDemo
        b.contentDescription = "IA: toque pra abrir, segure pra falar"
        bolaAtual = b
        // já está na tela da IA: não abre outra por cima
        Ui.clique(b) { if (pilha.lastOrNull() !is AssistenteScreen) abre(AssistenteScreen(this)) }
        b.setOnLongClickListener { SessaoIA.alternar(this) { abre(AssistenteScreen(this)) }; true }
        // um pouco maior a pedido do dono (1.0.158): 64 → 74
        val tam = Ui.dp(this, if (bolaSaltada()) 74 else 50)
        slot.addView(b, FrameLayout.LayoutParams(tam, tam, Gravity.CENTER).also { if (bolaSaltada()) it.bottomMargin = Ui.dp(this, 26) })
        return slot
    }

    /** troca de aba: volta pra raiz da aba escolhida */
    fun irAba(i: Int) {
        if (gate) return
        if (pilha.size == 1 && pilha[0].aba == i) return
        pilha.clear()
        views.clear()
        abre(when (i) {
            1 -> SetupScreen(this)
            2 -> EstudioScreen(this)
            3 -> LogScreen(this, null)
            4 -> SobreScreen(this)
            else -> HomeScreen(this)
        })
    }

    // ------------------------------------------------------------------ Key
    private fun mostraGate() {
        if (gate) return
        gate = true
        topo.visibility = View.GONE
        nav.removeAllViews()
        conteudo.removeAllViews()
        val g = KeyGate(this)
        conteudo.addView(g.criar(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** tocou na notificação do SNIPER com o app já aberto: vai pra tela dele */
    /** só na build de prévia (prints do CI): abre a tela pedida em "tela" e, no bot, a aba em "aba" */
    private fun abrirPrevia(i: android.content.Intent?) {
        if (!BuildConfig.PREVIEW || i == null) return
        if (i.getBooleanExtra("demo", false)) Sniper.demo()
        if (i.getBooleanExtra("glow", false)) android.os.Handler(mainLooper).postDelayed({ SessaoIA.demo(this) }, 1800)
        // telas que tem aba propria na barra de baixo: abre pela aba, pra barra marcar certo
        when (i.getStringExtra("tela") ?: "") {
            "conexao" -> { irAba(1); return }
            "estudio" -> { irAba(2); return }
            "log" -> { irAba(3); return }
            "sobre" -> { irAba(4); return }
        }
        val t: Screen = when (i.getStringExtra("tela") ?: "") {
            "conexao" -> SetupScreen(this)
            "comp" -> CompScreen(this)
            "ajustes" -> AjustesScreen(this)
            "testar" -> TestarScreen(this)
            "otm" -> OtmScreen(this)
            "otmver" -> OtmVerScreen(this)
            "otmproteger" -> OtmProtegerScreen(this)
            "otmmais" -> OtmMaisScreen(this)
            "log" -> LogScreen(this, null)
            "sobre" -> SobreScreen(this)
            "recursos" -> RecursosScreen(this)
            "bypass" -> BypassScreen(this)
            "estudio" -> EstudioScreen(this)
            "organizar" -> OrganizarScreen(this)
            "bot" -> SniperScreen(this).also { it.irPraAba(i.getIntExtra("aba", 0)) }
            "ajuda" -> AjudaScreen(this)
            "caderno" -> CadernoScreen(this)
            "partidas" -> PartidasScreen(this)
            "eventos" -> EventosScreen(this)
            "amigos" -> AmigosScreen(this)
            "rank" -> RankScreen(this)
            "retro" -> RetroScreen(this)
            "conta" -> ContaScreen(this)
            "loja" -> LojaScreen(this)
            "sorteio" -> SorteioScreen(this)
            "sala" -> WaBotScreen(this, 1)
            "wabot" -> WaBotScreen(this, i.getIntExtra("aba", 0))
            "densidade" -> ModoCargaScreen(this)
            "galeria" -> GaleriaScreen(this)
            "revenda" -> RevendaScreen(this)
            "guia" -> GuiaScreen(this)
            "historico" -> HistoricoScreen(this)
            "estilos" -> EstilosScreen(this) {}
            "catalogo" -> CatalogoBotoesScreen(this)
            "ia" -> AssistenteScreen(this).also { tela ->
                i.getStringExtra("pedido")?.let { pd -> android.os.Handler(mainLooper).postDelayed({ tela.enviar(pd) }, 1500) }
            }
            else -> return
        }
        abre(t)
    }

    override fun onNewIntent(i: android.content.Intent) {
        super.onNewIntent(i)
        if (i.getBooleanExtra("ia_ouvir", false) && !gate) { iaOuvir(); return }
        if (i.getStringExtra("abrir") == "sniper" && !gate && pilha.lastOrNull() !is SniperScreen) {
            abre(SniperScreen(this))
        } else if (!gate) abreExtra(i.getStringExtra("abrir"))
    }

    /** bloco "IA NOCRY" do menu do topo: abre já ouvindo (a luz aparece dentro do app) */
    private fun iaOuvir() {
        android.os.Handler(mainLooper).postDelayed({ if (!SessaoIA.ligada) SessaoIA.ligar(this) { abre(AssistenteScreen(this)) } }, 500)
    }

    /** notificação dos extras (staff respondeu, evento novo, amigo chamou, fim de partida) */
    private fun abreExtra(nome: String?) {
        // tocou na notificação "density trocada": volta ao normal na hora e mostra a tela do modo
        if (nome == "densidade_voltar") {
            Bg.run({ ModoCarga.voltarAoNormal(Sys.app, true) }) { ok ->
                Ui.toast(this, if (ok) "A DENSITY VOLTOU AO NORMAL" else "O ADB NÃO RESPONDEU. VOLTA SOZINHA QUANDO ELE VOLTAR")
            }
            if (pilha.lastOrNull() !is ModoCargaScreen) abre(ModoCargaScreen(this))
            return
        }
        val t: Screen = when (nome) {
            "ajuda" -> AjudaScreen(this)
            "eventos" -> EventosScreen(this)
            "amigos" -> AmigosScreen(this)
            "rank" -> RankScreen(this)
            "partidas" -> PartidasScreen(this)
            "retro" -> RetroScreen(this)
            "conta" -> ContaScreen(this)
            "loja" -> LojaScreen(this)
            "sorteio" -> SorteioScreen(this)
            "sala" -> WaBotScreen(this, 1)
            "wabot" -> WaBotScreen(this)
            "galeria" -> GaleriaScreen(this)
            "revenda" -> RevendaScreen(this)
            else -> return
        }
        if (pilha.lastOrNull()?.javaClass == t.javaClass) return
        abre(t)
    }

    /** abre uma tela pelo nome (botão "abrir" das novidades) */
    fun abreTela(nome: String) {
        when (nome) {
            "conexao" -> { irAba(1); return }
            "estudio" -> { irAba(2); return }
            "log" -> { irAba(3); return }
            "sobre" -> { irAba(4); return }
        }
        val t: Screen = when (nome) {
            "ajuda" -> AjudaScreen(this)
            "rank" -> RankScreen(this)
            "eventos" -> EventosScreen(this)
            "caderno" -> CadernoScreen(this)
            "partidas" -> PartidasScreen(this)
            "retro" -> RetroScreen(this)
            "conta" -> ContaScreen(this)
            "loja" -> LojaScreen(this)
            "sorteio" -> SorteioScreen(this)
            "sala" -> WaBotScreen(this, 1)
            "wabot" -> WaBotScreen(this)
            "galeria" -> GaleriaScreen(this)
            "revenda" -> RevendaScreen(this)
            "guia" -> GuiaScreen(this)
            "historico" -> HistoricoScreen(this)
            "bot" -> SniperScreen(this)
            "ia" -> AssistenteScreen(this)
            else -> return
        }
        abre(t)
    }

    /** a key valeu: abre o app */
    fun entrou() {
        if (!gate) return
        gate = false
        pilha.clear()
        views.clear()
        abre(HomeScreen(this))
        // o jeito do app salvo na key: celular novo (ou reinstalado) volta igual
        try { JeitoNaKey.aoEntrar(this) } catch (_: Throwable) {}
        // 1ª vez com a key e o ADB nunca conectou: abre o passo a passo
        try { Guia.talvezAbrir(this) } catch (_: Throwable) {}
        try { Conta.aoAbrir(this) } catch (_: Throwable) {}
        try { Vip.confere(this) } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------------ telas
    fun atual(): Screen? = pilha.lastOrNull()

    /** abre uma tela por cima da atual */
    fun abre(s: Screen) {
        val v = s.criar()
        pilha.add(s)
        views.add(v)
        mostra()
    }

    fun fecha() {
        if (pilha.size <= 1) return
        pilha.removeAt(pilha.size - 1)
        views.removeAt(views.size - 1)
        mostra()
        atual()?.aoMostrar()
    }

    private fun mostra(anima: Boolean = true) {
        conteudo.removeAllViews()
        val v = views.last()
        conteudo.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (anima && Prefs.anim) {
            v.alpha = 0f
            v.translationY = Ui.dp(this, 12).toFloat()
            v.animate().alpha(1f).translationY(0f).setDuration(220).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
        val s = pilha.last()
        Erros.telaAtual = s.titulo
        barra.text = s.titulo
        val str = if (Prefs.maiusc) s.titulo.uppercase() else s.titulo
        val w = barra.paint.measureText(str)
        barra.paint.shader = android.graphics.LinearGradient(0f, 0f, maxOf(w, 1f), 0f, Theme.accent, Theme.accent2, android.graphics.Shader.TileMode.CLAMP)
        barra.invalidate()
        voltar.visibility = if (pilha.size > 1) View.VISIBLE else View.GONE
        marcaTopo.visibility = if (pilha.size > 1) View.GONE else View.VISIBLE
        (marcaTopo as? android.widget.ImageView)?.setImageResource(Ui.iconeDe(s.titulo) ?: R.drawable.ic_home)
        topo.visibility = if (s.semBarra && pilha.size == 1) View.GONE else View.VISIBLE
        preencheNav()
    }

    /** o visual mudou (cor, fonte, fundo...): refaz moldura e todas as telas abertas, mantendo onde o usuario esta */
    fun reaplica() {
        raiz.setBackgroundColor(Theme.base)
        bg.aplica()
        val ys = pilha.map { it.rolagemY() }
        montaChrome()
        if (gate) {
            gate = false
            mostraGate()
            return
        }
        for (i in pilha.indices) views[i] = pilha[i].criar()
        if (pilha.isNotEmpty()) mostra(false)
        for (i in pilha.indices) pilha[i].restauraY(ys.getOrElse(i) { 0 })
    }

    /** so o fundo mudou (escurecer/desfocar ao arrastar) */
    fun refazFundo() { bg.aplica() }

    /** escurecer / desfocar ao vivo */
    fun ajustaFundo() { bg.ajustaEfeitos() }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        when {
            intro != null -> {}              // a intro nao da pra pular
            gate -> super.onBackPressed()
            pilha.size > 1 -> fecha()
            (pilha.firstOrNull()?.aba ?: 0) != 0 -> irAba(0)
            else -> super.onBackPressed()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        aoPermissao?.invoke(requestCode, grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        aoResultado?.invoke(requestCode, resultCode, data)
    }

    private var usoDesde = 0L

    override fun onResume() {
        super.onResume()
        usoDesde = android.os.SystemClock.elapsedRealtime()
        naFrente = true
        bg.retoma()
        try { Conquistas.marcaDia() } catch (_: Throwable) {}
        try { if (!gate && License.valid()) Retro.talvezAvisar(applicationContext) } catch (_: Throwable) {}
        // bot de criar sala: o dono voltou pro NOCRY = terminou de ensinar
        try { if (SalaBot.gravando) SalaBot.pararGravacao() } catch (_: Throwable) {}
        try { if (!gate) { val app = applicationContext; Bg.io { try { Conta.conferePassou(app) } catch (_: Throwable) {} } } } catch (_: Throwable) {}
        // IA: mostra a luz se ela está ouvindo; se o microfone ficou ligado da última vez, volta a ouvir sozinha
        try { if (!gate) SessaoIA.aoVoltar(this) } catch (_: Throwable) {}
        val updPendente = Update.pendente(applicationContext)
        if (updPendente != null) mostraUpdateGate(updPendente)
        else if (intro == null && !gate && !License.valid()) mostraGate()
        Engine.onChange = { if (!gate) atual()?.tick() }
        if (!gate) atual()?.aoMostrar()
        h.removeCallbacks(ciclo)
        h.postDelayed(ciclo, 1200)
        h.removeCallbacks(cicloUpdate)
        h.postDelayed(cicloUpdate, 30_000)
        // voltou pro app (estava em segundo plano): confere no github agora mesmo, sem esperar o intervalo,
        // pra atualizacao obrigatoria aparecer na hora - vale ate parado na tela da key
        Bg.io {
            Update.atualizarCache(applicationContext, forcar = true)
            val i = Update.pendente(applicationContext)
            if (i != null) Bg.ui { mostraUpdateGate(i) }
        }
        Presenca.naTela = true
        Presenca.ping(applicationContext, forcar = true)
        // instalacao que ficou na fila (o Android fechou o app no meio): continua
        InstalaService.retoma(applicationContext)
        // algo ativado mas o servico nao esta rodando (foi fechado a forca): religa
        if (Prefs.precisaServico() && License.valid() && !NocryService.rodando) NocryService.sync(applicationContext)
        avisoAtividade()
        if (!gate) {
            Bg.io { License.tick(applicationContext) }
            // tenta conectar sozinho (depuracao sem fio ja pareada)
            if (!Adb.connected && AdbAuto.pode()) AdbAuto.religar(this, "abriu o app")
            else if (!Adb.connected && conectando.compareAndSet(false, true)) {
                Bg.io {
                    try { Adb.connect(applicationContext, 5000) } finally { conectando.set(false) }
                    Bg.ui { atual()?.tick() }
                }
            }
        }
    }

    override fun onPause() {
        if (usoDesde > 0) { try { Rank.contaUso(android.os.SystemClock.elapsedRealtime() - usoDesde) } catch (_: Throwable) {}; usoDesde = 0 }
        naFrente = false
        // saiu da tela: no painel passa a aparecer "2º plano" (ou some, se nada estiver rodando)
        Presenca.naTela = false
        Presenca.ping(applicationContext, forcar = true)
        // saiu do app: se o jeito do app mudou, guarda na key (só manda quando mudou)
        if (!gate) { val app = applicationContext; Bg.io { JeitoNaKey.salvar(app) } }
        intro?.acabaJa()
        h.removeCallbacks(ciclo)
        h.removeCallbacks(cicloUpdate)
        Engine.onChange = null
        bg.pausa()
        super.onPause()
    }

    override fun onStop() {
        try { SessaoIA.aoSair(this) } catch (_: Throwable) {}
        super.onStop()
    }

    override fun onDestroy() {
        try { SessaoIA.soltar(this) } catch (_: Throwable) {}
        intro?.acabaJa()
        License.saiu = null
        License.voltou = null
        bg.encerra()
        super.onDestroy()
    }
}
