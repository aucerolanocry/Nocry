package com.nocry.app

import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Histórico de versões: o que mudou em cada versão (das páginas de lançamento do GitHub). A key de dono vê também as de teste. */
class HistoricoScreen(a: MainActivity) : Screen(a) {
    override val titulo = "O que mudou"
    private class Versao(val tag: String, val data: String, val notas: String, val teste: Boolean)
    private var lista: List<Versao>? = null
    private var erro = false
    private var buscando = false

    override fun key(): String = "${lista?.size}|$erro|$buscando"

    override fun aoMostrar() { super.aoMostrar(); if (lista == null && !buscando) busca() }

    private fun busca() {
        buscando = true; erro = false
        val dono = License.isOwner()
        Bg.run({
            try {
                val u = URL("https://api.github.com/repos/" + Const.REPO + "/releases?per_page=40")
                val r = u.openConnection() as HttpURLConnection
                r.connectTimeout = 12000; r.readTimeout = 15000
                r.setRequestProperty("Accept", "application/vnd.github+json")
                val txt = r.inputStream.bufferedReader().use { it.readText() }
                val a = JSONArray(txt)
                val ent = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).also { it.timeZone = TimeZone.getTimeZone("UTC") }
                val sai = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "BR"))
                (0 until a.length()).mapNotNull { i ->
                    val o = a.optJSONObject(i) ?: return@mapNotNull null
                    if (o.optBoolean("draft")) return@mapNotNull null
                    val teste = o.optBoolean("prerelease")
                    if (teste && !dono) return@mapNotNull null
                    val data = try { sai.format(ent.parse(o.optString("published_at"))!!) } catch (_: Throwable) { "" }
                    Versao(o.optString("tag_name"), data, o.optString("body").trim(), teste)
                }.sortedByDescending { v -> v.tag.removePrefix("v").split('.').map { it.toIntOrNull() ?: 0 }.fold(0L) { acc, n -> acc * 1000 + n } }
            } catch (_: Throwable) { null }
        }, 25_000) { l ->
            buscando = false
            if (l == null) erro = true else lista = l
            redesenha()
        }
    }

    override fun render() {
        limpa()
        val c = act
        cabecalho(titulo, "As novidades e consertos de cada versão do NOCRY. Você está na v${License.versao(c)}.")
        val l = lista
        when {
            buscando && l == null -> add(Ui.dica(c, "Carregando...", Ui.Dica.INFO), 14)
            erro -> {
                add(Ui.dica(c, "Sem internet agora. Tente de novo.", Ui.Dica.AVISO), 14)
                add(Ui.button(c, "tentar de novo", Ui.Kind.GHOST) { busca() }, 10)
            }
            l != null && l.isEmpty() -> add(Ui.dica(c, "Nenhuma versão encontrada.", Ui.Dica.INFO), 14)
            l != null -> for ((i, v) in l.withIndex()) {
                val k = Ui.card(c, ligado = i == 0)
                val atual = v.tag.removePrefix("v") == License.versao(c)
                k.addView(Ui.text(c, v.tag + (if (v.teste) " · teste só dono" else "") + (if (atual) " · a sua" else "") + (if (v.data.isNotEmpty()) " · ${v.data}" else ""),
                    10.5f, if (atual) Theme.luz1() else Ui.MUTED, true, mono = true))
                k.addView(Ui.text(c, v.notas.ifBlank { "Correções e melhorias." }, 13f, Ui.TEXT).also { it.setLineSpacing(0f, 1.12f) }, Ui.lp(top = 6, c = c))
                add(k, if (i == 0) 14 else 8)
            }
        }
    }
}
