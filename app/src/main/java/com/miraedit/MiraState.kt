package com.miraedit

import java.util.concurrent.CopyOnWriteArrayList

const val CAPCUT_PACKAGE = "com.lemon.lvoverseas"
const val VN_PACKAGE = "com.frontrow.vlog"

data class AutomationPlan(
    val target: String,
    val packageName: String,
    val cutCount: Int,
    val beatCount: Int,
    val duration: Double,
    val aspectRatio: String,
    val cutTimes: List<Double>,
    val beats: List<Double>,
    val clipsToSelect: Int,
    val summary: String,
)

/** Shared in-process state between MiraEdit UI, foreground service and accessibility automation. */
object MiraState {
    interface Listener {
        fun onMiraStateChanged()
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile var serviceRunning = false
    @Volatile var paused = false
    @Volatile var pauseReason = ""
    @Volatile var screenOn = true
    @Volatile var currentPackage = ""
    @Volatile var currentApp = ""
    @Volatile var action = "Idle"
    @Volatile var hint = ""
    @Volatile var automationPlan: AutomationPlan? = null
    @Volatile var automationActive = false
    @Volatile var automationDone = false

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun notifyChanged() {
        for (listener in listeners) runCatching { listener.onMiraStateChanged() }
    }

    fun appLabel(pkg: String): String = when (pkg) {
        CAPCUT_PACKAGE -> "CapCut"
        VN_PACKAGE -> "VN"
        "com.miraedit" -> "MiraEdit"
        else -> if (pkg.isBlank()) "Mira" else pkg
    }

    fun setAction(pkg: String, text: String) {
        if (pkg.isNotBlank()) {
            currentPackage = pkg
            currentApp = appLabel(pkg)
        }
        action = text
        notifyChanged()
    }

    fun setHint(text: String) {
        hint = text
        notifyChanged()
    }

    fun setPaused(pausedValue: Boolean, reason: String = "") {
        paused = pausedValue
        pauseReason = if (pausedValue) reason else ""
        notifyChanged()
    }

    fun prepareAutomation(plan: AutomationPlan) {
        automationPlan = plan
        automationActive = true
        automationDone = false
        paused = false
        pauseReason = ""
        hint = ""
        currentPackage = plan.packageName
        currentApp = plan.target
        action = "${plan.target}: Plan ready (${plan.cutCount} cuts, ${plan.beatCount} beats)"
        notifyChanged()
    }

    fun stopAutomation(actionText: String = "Mira stopped") {
        automationActive = false
        automationDone = false
        automationPlan = null
        paused = false
        pauseReason = ""
        hint = ""
        currentPackage = ""
        currentApp = ""
        action = actionText
        notifyChanged()
    }
}
