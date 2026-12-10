package com.example.gardefou

import android.accessibilityservice.AccessibilityService
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import java.util.Calendar

// Apps système où l'on pourrait désinstaller / désactiver Garde-Fou (surveillées en mode strict).
private val GUARDED = setOf(
    "com.android.settings",
    "com.google.android.packageinstaller",
    "com.android.packageinstaller",
    "com.samsung.android.packageinstaller",
    "com.android.vending"
)

class GuardService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private val store by lazy { Store(this) }
    private var current: String? = null
    private var lastBounce = 0L

    private val ticker = object : Runnable {
        override fun run() {
            current?.let { enforce(it) }
            handler.postDelayed(this, 5000)
        }
    }

    override fun onServiceConnected() {
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val pkg = e.packageName?.toString() ?: return

        // Mode strict : on empêche d'ouvrir les écrans qui parlent de Garde-Fou dans Réglages / installateur.
        if (store.strict && pkg in GUARDED && mentionsGuard(rootInActiveWindow, 0)) {
            bounce(null)
            return
        }

        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (pkg == "com.android.systemui" || pkg in imes()) return
        current = pkg
        enforce(pkg)
    }

    private fun enforce(pkg: String) {
        if (pkg == packageName) return
        if (pkg in store.blockedApps) {
            bounce("« ${label(pkg)} » est bloquée.")
            return
        }
        val limit = store.limits[pkg] ?: return
        if (usedTodayMs(pkg) >= limit * 60_000L) {
            bounce("Limite de $limit min atteinte aujourd'hui pour « ${label(pkg)} ».")
        }
    }

    private fun bounce(message: String?) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBounce < 1500) return
        lastBounce = now
        performGlobalAction(GLOBAL_ACTION_HOME)
        if (message != null) {
            startActivity(
                Intent(this, BlockActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra("msg", message)
            )
        }
    }

    private fun mentionsGuard(n: AccessibilityNodeInfo?, depth: Int): Boolean {
        if (n == null || depth > 25) return false
        if (n.text?.contains("Garde-Fou", ignoreCase = true) == true) return true
        for (i in 0 until n.childCount) if (mentionsGuard(n.getChild(i), depth + 1)) return true
        return false
    }

    private fun label(pkg: String): String = try {
        packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager).toString()
    } catch (e: Exception) {
        pkg
    }

    private fun imes(): Set<String> =
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .enabledInputMethodList.map { it.packageName }.toSet()

    /** Temps passé aujourd'hui dans l'app, y compris la session en cours. */
    private fun usedTodayMs(pkg: String): Long {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val start = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(start, now)
        val ev = UsageEvents.Event()
        var total = 0L
        var resumedAt = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            if (ev.packageName != pkg) continue
            when (ev.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> resumedAt = ev.timeStamp
                UsageEvents.Event.ACTIVITY_PAUSED -> if (resumedAt > 0) {
                    total += ev.timeStamp - resumedAt
                    resumedAt = 0
                }
            }
        }
        if (resumedAt > 0) total += now - resumedAt
        return total
    }
}
