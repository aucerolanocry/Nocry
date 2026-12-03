package com.nocry.app

/**
 * Acha o ID e a senha da sala do Free Fire no chat da sala do bot de fila.
 *
 * Os jeitos que as orgs mandam (tirados dos registros de verdade):
 *  - com nome:   "**ID:** `319564109`" e "**SENHA:** `55`" (senha pode ter só 1 ou 2 números)
 *  - sem nome:   uma mensagem só com "325106979" e logo depois outra só com "89"
 *  - no card:    campo "ID" e campo "Senha" (o card vira "ID: 325106979" / "Senha: 89")
 *  - juntos:     "ID e senha: 325106979 / 89"
 *
 * Não usa nada do Android (dá pra testar fora do celular).
 */
object IdSenha {
    /** uma mensagem do chat, na ordem em que chegou. [peso]: 3 = ADM, 2 = bot da org, 1 = não se sabe, -1 = você ou jogador (ignora) */
    class Msg(val autor: String, val texto: String, val peso: Int)

    class Achado(val id: String?, val senha: String?)

    private val EMOJI_DISCORD = Regex("<a?:\\w+:\\d+>")
    private val EMOJI_NOME = Regex(":[A-Za-z_][A-Za-z0-9_]*:")
    private val MARCAS = Regex("[*`~|>]+|(?<![A-Za-z0-9])_+|_+(?![A-Za-z0-9])")
    private val SEP = "\\s*[:=#\\-–—]?\\s*"

    private val RX_JUNTOS = Regex("(?i)\\bid\\s*(?:e|/|&|\\+)\\s*senha\\b(?:\\s*da\\s+sala)?$SEP(\\d{6,12})\\s*(?:[/|,;\\-–—]|\\s|senha\\s*[:=]?)+\\s*([A-Za-z0-9]{1,12})\\b")
    private val RX_ID = Regex("(?i)(?:\\b(?:id|c[oó]d(?:igo)?)\\b(?:\\s*(?:da\\s+sala|do\\s+jogo|sala))?|\\bsala\\b)$SEP(\\d{6,12})\\b")
    private val RX_SENHA = Regex("(?i)\\bsenha\\b(?:\\s*da\\s+sala)?$SEP([A-Za-z0-9]{1,12})\\b")
    private val SO_ID = Regex("^\\d{6,10}$")
    private val SO_SENHA = Regex("^[A-Za-z0-9]{1,8}$")

    /** tira emoji e marcação do Discord (negrito, código, spoiler, citação) sem estragar os números */
    fun limpa(t: String): String = t.replace(EMOJI_DISCORD, " ").replace(EMOJI_NOME, " ").replace(MARCAS, " ")

    private fun temNumero(s: String) = s.any { it.isDigit() }

    private fun linhas(t: String): List<String> = limpa(t).lines().map { it.trim() }.filter { it.isNotEmpty() }

    /** o que tem com nome escrito numa mensagem só (ID: ... / Senha: ...). Mensagem só com o número do ID também conta. */
    fun rotulados(t: String): Achado {
        val l = limpa(t)
        RX_JUNTOS.find(l)?.let { m ->
            val s = m.groupValues[2]
            return Achado(m.groupValues[1], s.takeIf { temNumero(it) })
        }
        val id = RX_ID.find(l)?.groupValues?.get(1)
        val senha = RX_SENHA.findAll(l).map { it.groupValues[1] }.firstOrNull { temNumero(it) && it != id }
        if (id != null || senha != null) return Achado(id, senha)
        val ls = linhas(t)
        if (ls.size == 1 && SO_ID.matches(ls[0])) return Achado(ls[0], null)
        if (ls.size == 2 && SO_ID.matches(ls[0]) && SO_SENHA.matches(ls[1]) && temNumero(ls[1])) return Achado(ls[0], ls[1])
        return Achado(null, null)
    }

    /** acha o ID e a senha mais novos da sala. Bot da org e ADM valem mais; quem não se sabe só entra se ninguém mandou. */
    fun achar(msgs: List<Msg>): Achado {
        for (minimo in intArrayOf(2, 1)) {
            val r = acharCom(msgs, minimo)
            if (r.id != null || r.senha != null) return r
        }
        return Achado(null, null)
    }

    private fun acharCom(msgs: List<Msg>, minimo: Int): Achado {
        var senhaSolta: String? = null
        for (i in msgs.indices.reversed()) {
            val m = msgs[i]
            if (m.peso < minimo) continue
            val ls = linhas(m.texto)
            val r = rotulados(m.texto)
            // número sozinho (sem "ID:") só vale de bot da org ou ADM: jogador manda o ID da conta dele assim
            val soNumero = ls.size in 1..2 && SO_ID.matches(ls[0]) && RX_ID.find(limpa(m.texto)) == null
            if (soNumero && m.peso < 2) continue
            if (r.id != null) {
                val senha = r.senha
                    ?: senhaLogoDepois(msgs, i)
                    ?: senhaSolta
                    ?: senhaPerto(msgs, i, minimo)
                return Achado(r.id, senha)
            }
            if (r.senha != null && senhaSolta == null) senhaSolta = r.senha
        }
        return Achado(null, senhaSolta)
    }

    /** "325106979" e na mensagem seguinte do mesmo autor só "89": é a senha */
    private fun senhaLogoDepois(msgs: List<Msg>, i: Int): String? {
        val autor = msgs[i].autor
        for (j in i + 1 until minOf(msgs.size, i + 4)) {
            if (msgs[j].autor != autor) continue
            val ls = linhas(msgs[j].texto)
            if (ls.size == 1 && SO_SENHA.matches(ls[0]) && temNumero(ls[0]) && !SO_ID.matches(ls[0])) return ls[0]
            return null
        }
        return null
    }

    /** senha com nome numa mensagem um pouco antes do ID (alguns mandam a senha primeiro) */
    private fun senhaPerto(msgs: List<Msg>, i: Int, minimo: Int): String? {
        for (j in i - 1 downTo maxOf(0, i - 4)) {
            if (msgs[j].peso < minimo) continue
            val r = rotulados(msgs[j].texto)
            if (r.id != null) return null
            if (r.senha != null) return r.senha
        }
        return null
    }
}
