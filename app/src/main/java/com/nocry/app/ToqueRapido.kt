package com.nocry.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Serviço de acessibilidade só do bot de sala (só no celular do dono, e só com o bot do WhatsApp ligado):
 * toca na tela e tira print direto, sem passar pelo ADB. Pelo ADB cada toque leva ~0,5 s só pra começar
 * (o "input" abre um programa a cada toque) e cada print 2 a 4 s; por aqui é quase na hora.
 * É separado do KeyService (o de todo mundo) pra quem não usa o bot não ver permissão de gesto/print.
 */
class ToqueService : AccessibilityService() {
    override fun onServiceConnected() { ToqueRapido.inst = this; NLog.add("sala", "toques rápidos ligados (acessibilidade NOCRY Toques)") }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onUnbind(intent: android.content.Intent?): Boolean { if (ToqueRapido.inst === this) ToqueRapido.inst = null; return super.onUnbind(intent) }
    override fun onDestroy() { if (ToqueRapido.inst === this) ToqueRapido.inst = null; super.onDestroy() }
}

object ToqueRapido {
    @Volatile var inst: ToqueService? = null
    private val fio by lazy { HandlerThread("nocry-toque").also { it.start() } }
    private val h by lazy { Handler(fio.looper) }
    @Volatile private var ultimoPrint = 0L

    private fun componente(c: Context) = ComponentName(c, ToqueService::class.java).flattenToString()

    fun pronto(): Boolean = inst != null

    /** liga o serviço pelo ADB (põe na lista de acessibilidade do Android sem tirar os outros) */
    fun ligar(c: Context) {
        if (inst != null) return
        try {
            if (!Adb.ensure(c)) return
            val svc = componente(c)
            val atual = Adb.exec("settings get secure enabled_accessibility_services", 5000).out.trim().let { if (it == "null") "" else it }
            if (atual.split(':').any { it.equals(svc, ignoreCase = true) }) {
                // está na lista mas não ligou (acontece depois de atualizar): tira e põe de novo
                val sem = atual.split(':').filter { it.isNotBlank() && !it.equals(svc, ignoreCase = true) }.joinToString(":")
                Adb.exec("settings put secure enabled_accessibility_services '$sem' </dev/null >/dev/null 2>&1; sleep 0.5; " +
                    "settings put secure enabled_accessibility_services '${if (sem.isEmpty()) svc else "$sem:$svc"}' </dev/null >/dev/null 2>&1; " +
                    "settings put secure accessibility_enabled 1 </dev/null >/dev/null 2>&1", 8000)
            } else {
                Adb.exec("settings put secure enabled_accessibility_services '${if (atual.isEmpty()) svc else "$atual:$svc"}' </dev/null >/dev/null 2>&1; " +
                    "settings put secure accessibility_enabled 1 </dev/null >/dev/null 2>&1", 8000)
            }
            for (i in 1..10) { if (inst != null) break; Thread.sleep(300) }
            if (inst == null) NLog.add("sala", "não consegui ligar os toques rápidos: vou pelo ADB (mais lento)")
        } catch (_: Throwable) {}
    }

    /** desliga (o bot do WhatsApp foi desligado): tira só ele da lista */
    fun desligar(c: Context) {
        try {
            if (!Adb.ensure(c)) return
            val svc = componente(c)
            val atual = Adb.exec("settings get secure enabled_accessibility_services", 5000).out.trim().let { if (it == "null") "" else it }
            if (!atual.split(':').any { it.equals(svc, ignoreCase = true) }) return
            val sem = atual.split(':').filter { it.isNotBlank() && !it.equals(svc, ignoreCase = true) }.joinToString(":")
            Adb.exec("settings put secure enabled_accessibility_services '$sem' </dev/null >/dev/null 2>&1", 6000)
            inst = null
        } catch (_: Throwable) {}
    }

    /** toque ou arrasto na tela (coordenadas da tela como está agora, iguais às do "input tap"). true se o Android fez */
    fun gesto(x1: Int, y1: Int, x2: Int = x1, y2: Int = y1, dur: Long = 50): Boolean {
        val s = inst ?: return false
        val p = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); if (x2 != x1 || y2 != y1) lineTo(x2.toFloat(), y2.toFloat()) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, dur.coerceIn(1, 3000))).build()
        val fim = CountDownLatch(1)
        var ok = false
        val mandou = try {
            s.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { ok = true; fim.countDown() }
                override fun onCancelled(d: GestureDescription?) { fim.countDown() }
            }, h)
        } catch (_: Throwable) { false }
        if (!mandou) return false
        fim.await(dur + 1500, TimeUnit.MILLISECONDS)
        return ok
    }

    /** print da tela em menos de meio segundo (Android 11+). null se não deu */
    fun print(): Bitmap? {
        val s = inst ?: return null
        if (Build.VERSION.SDK_INT < 30) return null
        // o Android recusa prints muito seguidos (menos de ~1/3 de segundo)
        val falta = 350 - (SystemClock.uptimeMillis() - ultimoPrint)
        if (falta > 0) Thread.sleep(falta)
        for (tentativa in 1..2) {
            val fim = CountDownLatch(1)
            var bmp: Bitmap? = null
            var erro = 0
            try {
                s.takeScreenshot(Display.DEFAULT_DISPLAY, { r -> h.post(r) }, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                        try {
                            val hw = r.hardwareBuffer
                            bmp = Bitmap.wrapHardwareBuffer(hw, r.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                            hw.close()
                        } catch (_: Throwable) {}
                        fim.countDown()
                    }
                    override fun onFailure(e: Int) { erro = e; fim.countDown() }
                })
            } catch (_: Throwable) { return null }
            fim.await(3, TimeUnit.SECONDS)
            ultimoPrint = SystemClock.uptimeMillis()
            if (bmp != null) return bmp
            if (erro != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return null
            Thread.sleep(400)
        }
        return null
    }
}
