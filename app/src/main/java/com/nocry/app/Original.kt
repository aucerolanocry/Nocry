package com.nocry.app

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.security.MessageDigest

/**
 * Proteção contra app pirata: confere se este APK foi assinado com a chave oficial do NOCRY.
 * Quem mexe no APK (pra burlar a key) tem que assinar de novo com outra chave, e aí o certificado muda.
 *  - No celular: certificado diferente = o app não entra (aviso "APP MODIFICADO").
 *  - No servidor: o app manda o certificado na hora da key, e o servidor recusa o que não for oficial.
 * Build sem a chave fixa (prévia, teste local) não confere nada.
 */
object Original {
    @Volatile private var cache: Set<String>? = null

    /** sha-256 dos certificados que assinaram este APK (minúsculo, sem dois-pontos) */
    fun certificados(c: Context): Set<String> {
        cache?.let { return it }
        val r = try {
            val pm = c.packageManager
            val sigs = if (Build.VERSION.SDK_INT >= 28) {
                val si = pm.getPackageInfo(c.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                when {
                    si == null -> emptyArray<Signature>()
                    si.hasMultipleSigners() -> si.apkContentsSigners
                    else -> si.signingCertificateHistory
                }
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(c.packageName, PackageManager.GET_SIGNATURES).signatures
            }
            (sigs ?: emptyArray<Signature>()).map { s ->
                MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
            }.toSet()
        } catch (_: Throwable) { emptySet() }
        cache = r
        return r
    }

    /** o que vai pro servidor: o certificado atual ("erro" se o Android não deixou ler) */
    fun certificado(c: Context): String = certificados(c).firstOrNull() ?: "erro"

    /** true = app oficial (ou build sem chave fixa, que não confere) */
    fun oficial(c: Context): Boolean {
        val esperado = BuildConfig.CERT_SHA256.trim().lowercase()
        if (esperado.isEmpty() || BuildConfig.PREVIEW) return true
        val achados = certificados(c)
        // se o Android não deixou ler (raro), não trava quem é de verdade: o servidor confere de novo
        if (achados.isEmpty()) return true
        return esperado in achados
    }
}
