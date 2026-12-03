package com.nocry.app

import android.content.Context
import org.json.JSONObject

/**
 * O jeito que a pessoa deixou o app (tema, cores, letras, fundo, arrumação do início, intro, sons, meus temas e
 * os ajustes das funções) fica guardado na KEY, no servidor. Trocou de celular ou reinstalou: volta tudo igual.
 *  - Só vão os ajustes desta lista. Nunca vai key, token, cofre, coisa do bot, nem foto/vídeo/música do celular.
 *  - Salva sozinho quando a pessoa sai do app (se algo mudou).
 *  - Num celular que nunca sincronizou, ao entrar com a key, busca o que estava salvo e aplica.
 */
object JeitoNaKey {
    /** ajustes do arquivo "nocry" que contam como "o jeito do app" */
    private val CHAVES = setOf(
        // visual
        "tema", "accent", "accent2", "base_cor", "angulo", "cartao", "cartao_zero", "fonte", "fonte_texto", "raio", "borda", "brilho",
        "vidro", "visual_vidro", "bg_preset", "bg_escuro", "bg_blur", "scanner", "particulas", "pulso", "maiusc", "escala", "anim",
        "tema_salvo_1", "tema_salvo_2", "tema_salvo_3",
        // arrumação e jeito
        "nav_nomes", "ordem", "ocultos", "jogar_ff", "intro_modo", "intro_som", "intro_inicio", "som_clique", "vibrar", "vibrar_avisos", "apelido",
        // ajustes das funções (não o "ligado/desligado" de agora)
        "bypass_tipo", "bypass_gatilho", "bypass_cliques", "bypass_ff", "carga_gatilho", "carga_rep", "long_on", "multi_on",
        "clicks_down", "clicks_up", "mc_cycles", "mc_dens", "mc_ff", "otm_auto", "otm_nivel", "otm_perf", "otm_comp", "otm_msg",
    )
    /** extras (guardados com "x_" na frente) */
    private val CHAVES_X = setOf("x_efeito_cartao", "x_efeito_forca", "x_ia_fonte2", "x_ia_fundo", "x_ia_nome2", "x_ia_falar", "x_partida_notif", "x_pausa_aviso", "x_ia_memoria", "x_favoritos")

    private const val PREFS = "nocry"
    private const val SINC = "x_cfg_sinc"        // 1 = este celular já sincronizou com a key
    private const val HASH = "x_cfg_hash"        // o que foi salvo da última vez (pra não mandar igual)
    private const val QUANDO = "x_cfg_quando"    // quando salvou na key (ms)

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** o jeito de agora, só com as chaves da lista */
    fun pacote(c: Context): JSONObject {
        val j = JSONObject()
        for ((k, v) in sp(c).all) {
            if (k !in CHAVES && k !in CHAVES_X) continue
            // fundo de foto/vídeo do celular: o arquivo não vai junto, então não leva esse tipo
            if (k == "bg_tipo") continue
            val t = when (v) { is Int -> "i"; is Long -> "l"; is Boolean -> "b"; is Float -> "f"; is String -> "s"; else -> null } ?: continue
            j.put(k, JSONObject().put("t", t).put("v", v))
        }
        return j
    }

    /** aplica um jeito salvo. Volta quantos ajustes mudaram (0 = nada). */
    fun aplicar(c: Context, j: JSONObject): Int {
        val e = sp(c).edit()
        var n = 0
        for (k in j.keys()) {
            if (k !in CHAVES && k !in CHAVES_X) continue
            val o = j.optJSONObject(k) ?: continue
            try {
                when (o.optString("t")) {
                    "i" -> e.putInt(k, o.getInt("v"))
                    "l" -> e.putLong(k, o.getLong("v"))
                    "b" -> e.putBoolean(k, o.getBoolean("v"))
                    "f" -> e.putFloat(k, o.getDouble("v").toFloat())
                    "s" -> e.putString(k, o.getString("v"))
                    else -> continue
                }
                n++
            } catch (_: Throwable) {}
        }
        e.apply()
        return n
    }

    fun quandoSalvou(c: Context): Long = try { sp(c).getLong(QUANDO, 0L) } catch (_: Throwable) { 0L }

    /** salva na key se algo mudou (chame fora da tela). true = salvou ou já estava igual */
    fun salvar(c: Context, forcar: Boolean = false): Boolean {
        if (BuildConfig.PREVIEW || Prefs.licKey == null) return false
        val dados = pacote(c).toString()
        val h = dados.hashCode().toLong()
        val p = sp(c)
        if (!forcar && p.getLong(HASH, 0L) == h && p.getLong(SINC, 0L) == 1L) return true
        val r = Comunidade.x(c, "cfg_salvar", JSONObject().put("dados", dados)) ?: return false
        if (!r.optBoolean("ok")) return false
        p.edit().putLong(HASH, h).putLong(SINC, 1L).putLong(QUANDO, System.currentTimeMillis()).apply()
        return true
    }

    /**
     * busca o que está salvo na key e aplica (chame fora da tela).
     * Volta: null = sem internet; 0 = não tinha nada salvo; >0 = quantos ajustes voltaram.
     */
    fun restaurar(c: Context): Int? {
        if (BuildConfig.PREVIEW || Prefs.licKey == null) return null
        val r = Comunidade.x(c, "cfg_pegar") ?: return null
        if (!r.optBoolean("ok")) return null
        val dados = r.optString("dados", "")
        val p = sp(c)
        if (dados.isBlank() || dados == "null") {
            p.edit().putLong(SINC, 1L).apply()
            return 0
        }
        val j = try { JSONObject(dados) } catch (_: Throwable) { return 0 }
        val n = aplicar(c, j)
        p.edit().putLong(SINC, 1L).putLong(HASH, pacote(c).toString().hashCode().toLong())
            .putLong(QUANDO, r.optLong("t", System.currentTimeMillis())).apply()
        return n
    }

    /** ao entrar com a key: celular que nunca sincronizou busca o jeito salvo; quem já sincronizou só salva se mudou */
    fun aoEntrar(act: MainActivity) {
        val app = act.applicationContext
        val jaSinc = try { sp(app).getLong(SINC, 0L) == 1L } catch (_: Throwable) { false }
        Bg.run({
            if (jaSinc) { salvar(app); -1 } else {
                val n = restaurar(app)
                // nada salvo ainda nessa key: guarda o jeito deste celular
                if (n == 0) salvar(app, forcar = true)
                n ?: -1
            }
        }) { n ->
            if (n > 0) {
                act.reaplica()
                Ui.toast(act, "Seu jeito do app voltou (estava salvo na sua key)")
            }
        }
    }
}
