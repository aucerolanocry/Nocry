package com.nocry.app

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout

/**
 * Favoritos no início: a pessoa fixa até 4 funções que mais usa e elas aparecem numa fileira no topo do início.
 * Ninguém fixou nada = o início fica igual ao de sempre.
 */
object Favoritos {
    class F(val id: String, val ico: Int, val nome: String, val tela: String)

    const val MAX = 4
    private const val CHAVE = "favoritos"

    val todos: List<F> = listOf(
        F("comp", R.drawable.ic_gamepad, "Competitivo", "comp"),
        F("bot", R.drawable.ic_crown, "Bot de fila", "bot"),
        F("bypass", R.drawable.ic_shield, "Bypass", "bypass"),
        F("otm", R.drawable.ic_chip, "Otimização", "otm"),
        F("ia", R.drawable.ic_sparkle, "IA", "ia"),
        F("ajuda", R.drawable.ic_info, "Ajuda", "ajuda"),
        F("rank", R.drawable.ic_trofeu, "Rank", "rank"),
        F("caderno", R.drawable.ic_log, "Caderno", "caderno"),
        F("partidas", R.drawable.ic_gamepad, "Partidas", "partidas"),
        F("eventos", R.drawable.ic_sparkle, "Eventos", "eventos"),
        F("ajustes", R.drawable.ic_sliders, "Ajustes do toque", "ajustes"),
        F("recursos", R.drawable.ic_download, "Recursos", "recursos"),
        F("estudio", R.drawable.ic_brush, "Estúdio", "estudio"),
        F("conexao", R.drawable.ic_check, "Conexão", "conexao"),
        F("conta", R.drawable.ic_trofeu, "Moedas", "conta"),
        F("loja", R.drawable.ic_crown, "Loja", "loja"),
        F("galeria", R.drawable.ic_image, "Galeria", "galeria"),
        F("sorteio", R.drawable.ic_trofeu, "Sorteio", "sorteio"),
        F("amigos", R.drawable.ic_user, "Amigos", "amigos"),
    )

    fun ids(): List<String> = (Prefs.extraTxt(CHAVE) ?: "").split(',').map { it.trim() }.filter { id -> todos.any { it.id == id } }.distinct().take(MAX)

    fun lista(): List<F> = ids().mapNotNull { id -> todos.firstOrNull { it.id == id } }

    fun fixado(id: String) = id in ids()

    /** fixa ou tira; false = já tem 4 */
    fun alterna(id: String): Boolean {
        val l = ids().toMutableList()
        if (id in l) l.remove(id) else { if (l.size >= MAX) return false; l.add(id) }
        Prefs.extraTxt(CHAVE, l.joinToString(","))
        return true
    }

    /** a fileira do topo do início (null = ninguém fixou nada) */
    fun fileira(act: MainActivity): View? {
        val l = lista()
        if (l.isEmpty()) return null
        val c = act
        val linha = Ui.hbox(c)
        for ((j, f) in l.withIndex()) {
            val col = Ui.vbox(c)
            col.gravity = Gravity.CENTER
            col.background = Ui.ripple(c, Ui.fundoPeq(c, Ui.raioPeq(16), f.ico))
            col.setPadding(Ui.dp(c, 2), Ui.dp(c, 10), Ui.dp(c, 2), Ui.dp(c, 9))
            col.addView(Ui.icone(c, f.ico, Ui.corIconePeq(f.ico), 18), LinearLayout.LayoutParams(Ui.dp(c, 18), Ui.dp(c, 18)))
            val t = Ui.textoPeq(Ui.text(c, f.nome, 9f, Ui.TEXT, true))
            t.gravity = Gravity.CENTER
            Ui.umaLinha(t, 7)
            col.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = Ui.dp(c, 5) })
            col.contentDescription = f.nome
            Ui.clique(col) { abrir(act, f.tela) }
            linha.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also { if (j > 0) it.leftMargin = Ui.dp(c, 6) })
        }
        // menos de 4: completa com espaço vazio pra não ficar esticado
        for (k in l.size until MAX) linha.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f).also { it.leftMargin = Ui.dp(c, 6) })
        return linha
    }

    private fun abrir(act: MainActivity, tela: String) {
        when (tela) {
            "comp" -> act.abre(CompScreen(act))
            "bypass" -> act.abre(BypassScreen(act))
            "otm" -> act.abre(OtmScreen(act))
            "ajustes" -> act.abre(AjustesScreen(act))
            "recursos" -> act.abre(RecursosScreen(act))
            else -> act.abreTela(tela)
        }
    }
}
