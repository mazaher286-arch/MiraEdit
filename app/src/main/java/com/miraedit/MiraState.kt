package com.miraedit

import java.util.concurrent.CopyOnWriteArrayList

const val CAPCUT_PACKAGE = "com.lemon.lvoverseas"
const val VN_PACKAGE = "com.frontrow.vlog"

val MIRA_FX_NAMES = listOf("Speed Ramp", "Beat Zoom", "Transitions", "Color Match", "Auto Captions", "SFX")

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
    @Volatile var goalText = ""
    @Volatile var goalRunning = false
    @Volatile var goalStep = 0
    @Volatile var goalTotal = 0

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
    }    @JvmName("setHintValue")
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

    fun startGoal(text: String, totalSteps: Int) {
        goalText = text
        goalRunning = true
        goalStep = 0
        goalTotal = totalSteps
        paused = false
        pauseReason = ""
        hint = ""
        action = "Goal samajh gayi — $totalSteps-step plan ready hai"
        notifyChanged()
    }

    fun setGoalStep(step: Int, totalSteps: Int, text: String) {
        goalStep = step.coerceIn(0, maxOf(0, totalSteps))
        goalTotal = totalSteps
        action = text
        notifyChanged()
    }

    fun finishGoal(actionText: String, hintText: String = "") {
        goalRunning = false
        goalStep = goalTotal
        action = actionText
        hint = hintText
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
        goalRunning = false
        goalStep = 0
        goalText = ""
        action = actionText
        notifyChanged()
    }
}
