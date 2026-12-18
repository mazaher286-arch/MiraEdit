package com.miraedit

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Path
import android.accessibilityservice.GestureDescription

class MiraAccessibilityService : AccessibilityService() {
    private var lastPauseAt = 0L
    private val paywallSignals = listOf("subscribe", "subscription", "free trial", "start trial", "purchase", "unlock pro", "go pro", "premium plan", "payment method")
    private var isEditorVisible = false

    override fun onServiceConnected() { super.onServiceConnected(); instance = this }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        isEditorVisible = event.packageName?.toString() in TARGET_PACKAGES
        if (!isEditorVisible) return
        val root = rootInActiveWindow ?: return
        val visibleText = collectText(root).joinToString(" ").lowercase()
        val hasPaywallSignal = paywallSignals.any { it in visibleText }
        val proContext = listOf("pro", "premium", "trial", "subscribe", "payment", "purchase").any { it in visibleText }
        if (hasPaywallSignal && proContext && System.currentTimeMillis() - lastPauseAt > 12_000) {
            lastPauseAt = System.currentTimeMillis()
            sendBroadcast(android.content.Intent(MiraForegroundService.ACTION_PAYWALL).setPackage(packageName))
        }
        root.recycle()
    }

    private fun collectText(node: AccessibilityNodeInfo): List<String> {
        val found = mutableListOf<String>()
        node.text?.toString()?.takeIf(String::isNotBlank)?.let(found::add)
        node.contentDescription?.toString()?.takeIf(String::isNotBlank)?.let(found::add)
        for (i in 0 until node.childCount) node.getChild(i)?.let { child -> found += collectText(child); child.recycle() }
        return found
    }

    /** User-triggered only. Text must match this safe allowlist exactly; purchases are never actionable. */
    fun tapSafeLabel(requested: String): Boolean {
        val label = requested.trim().lowercase()
        if (!isEditorVisible || label !in SAFE_LABELS) return false
        val root = rootInActiveWindow ?: return false
        return try {
            val match = findExactClickable(root, label) ?: return false
            try { match.performAction(AccessibilityNodeInfo.ACTION_CLICK) } finally { if (match !== root) match.recycle() }
        } finally { root.recycle() }
    }

    fun swipeUp(): Boolean {
        if (!isEditorVisible) return false
        val metrics = resources.displayMetrics
        val path = Path().apply { moveTo(metrics.widthPixels * .52f, metrics.heightPixels * .78f); lineTo(metrics.widthPixels * .52f, metrics.heightPixels * .36f) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 420)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun findExactClickable(node: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        val text = node.text?.toString()?.trim()?.lowercase()
        val description = node.contentDescription?.toString()?.trim()?.lowercase()
        if ((text == label || description == label) && node.isEnabled) {
            if (node.isClickable) return node
            node.parent?.let { parent -> if (parent.isClickable) return parent }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findExactClickable(child, label)
            if (result != null) { if (result !== child) child.recycle(); return result }
            child.recycle()
        }
        return null
    }

    override fun onInterrupt() {}
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }
    companion object {
        private val TARGET_PACKAGES = setOf("com.lemon.lvoverseas", "com.frontrow.vlog")
        private val SAFE_LABELS = setOf("new project", "create", "next", "done", "cancel", "back")
        @Volatile var instance: MiraAccessibilityService? = null
            private set
    }
}
