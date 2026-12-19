package com.miraedit

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.max
import kotlin.math.min

class MiraAccessibilityService : AccessibilityService() {
    private enum class Phase { UNKNOWN, HOME, PICKER, TIMELINE }

    private data class TimelineStep(
        val kind: String,
        val label: String,
        val description: String,
    )

    private val handler = Handler(Looper.getMainLooper())
    private var loopRunning = false
    private var lastEventPkg: String? = null
    private var isEditorVisible = false
    private var lastManualPaywallCheck = 0L

    private var steps: List<TimelineStep> = emptyList()
    private var stepIndex = 0
    private var stepStage = 0
    private var stepVerifyTicks = 0
    private var attempts = 0
    private var lastPhase = Phase.UNKNOWN
    private var pendingVerify: String? = null
    private var verifyTicks = 0
    private var preActionSignature = ""
    private var openedSubmenu = false
    private var pendingBack = false
    private var pendingNudge = false
    private var timelineEntered = false
    private var timelinePrimed = false
    private var homeAnnounced = false
    private var pickerAnnounced = false
    private var unknownTicks = 0
    private var pausedByStep = false
    private var pausedSignature = ""
    private val selectedBounds = mutableSetOf<String>()

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!loopRunning) return
            val delay = try {
                tick()
            } catch (_: Throwable) {
                500L
            }
            if (loopRunning) handler.postDelayed(this, delay.coerceIn(350L, 600L))
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        if (MiraState.automationActive && MiraState.automationPlan != null) {
            handler.post { startLoop() }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        lastEventPkg = pkg
        isEditorVisible = pkg in TARGET_PACKAGES
        if (!isEditorVisible) return
        if (MiraState.automationActive && MiraState.automationPlan != null) {
            if (!loopRunning) handler.post { startLoop() }
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastManualPaywallCheck < 900) return
        lastManualPaywallCheck = now
        val root = rootInActiveWindow ?: return
        val visibleText = collectVisibleText(root)
        if (isPaywallVisible(visibleText)) {
            pauseForPaywall(pkg, root, visibleText)
        }
    }

    fun startAutomation() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startLoop()
        } else {
            handler.post { startLoop() }
        }
    }

    private fun startLoop() {
        val plan = MiraState.automationPlan ?: return
        if (!MiraState.automationActive) return
        resetAutomationFields()
        steps = buildSteps(plan)
        loopRunning = true
        MiraState.setAction(plan.packageName, "${plan.target}: Automation shuru — ${plan.cutCount} cuts, ${plan.beatCount} beats ka plan")
        handler.removeCallbacks(loopRunnable)
        handler.postDelayed(loopRunnable, 400L)
    }

    fun stopAutomation(reason: String = "") {
        val stop = {
            loopRunning = false
            handler.removeCallbacks(loopRunnable)
            pausedByStep = false
            MiraState.automationActive = false
            MiraState.automationDone = false
            MiraState.paused = false
            MiraState.pauseReason = ""
            MiraState.hint = ""
            if (reason.isNotBlank()) {
                MiraState.setAction(MiraState.currentPackage, reason)
            } else {
                MiraState.notifyChanged()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) stop() else handler.post(stop)
    }

    private fun resetAutomationFields() {
        handler.removeCallbacks(loopRunnable)
        stepIndex = 0
        stepStage = 0
        stepVerifyTicks = 0
        attempts = 0
        lastPhase = Phase.UNKNOWN
        pendingVerify = null
        verifyTicks = 0
        preActionSignature = ""
        openedSubmenu = false
        pendingBack = false
        pendingNudge = false
        timelineEntered = false
        timelinePrimed = false
        homeAnnounced = false
        pickerAnnounced = false
        unknownTicks = 0
        pausedByStep = false
        pausedSignature = ""
        selectedBounds.clear()
        steps = emptyList()
    }

    // ------------------------------------------------------------------
    // Observe -> Plan -> Act -> Verify loop
    // ------------------------------------------------------------------

    private fun tick(): Long {
        if (!loopRunning || !MiraState.automationActive) {
            loopRunning = false
            return 400L
        }
        val plan = MiraState.automationPlan ?: run {
            loopRunning = false
            return 400L
        }
        val root = rootInActiveWindow
        if (MiraState.paused) {
            handlePaused(root, plan)
            return 450L
        }
        if (pausedByStep) {
            // The user tapped Resume after a "step not found" pause; treat the manual tap as done.
            pausedByStep = false
            MiraState.hint = ""
            advanceStepAfterManual(plan)
            if (!loopRunning || !MiraState.automationActive) return 350L
            MiraState.setAction(plan.packageName, "${plan.target}: Resume mila — aage badh rahi hoon")
        } else if (MiraState.hint.isNotBlank() && MiraState.pauseReason.isBlank()) {
            MiraState.hint = ""
            MiraState.notifyChanged()
        }
        if (root == null) {
            MiraState.setAction(plan.packageName, "${plan.target}: Screen ka wait kar rahi hoon…")
            return 400L
        }
        val pkg = root.packageName?.toString() ?: lastEventPkg.orEmpty()
        if (pkg != plan.packageName) {
            MiraState.setAction(plan.packageName, "${plan.target}: ${plan.target} window ka wait kar rahi hoon…")
            return 450L
        }
        if (!MiraState.screenOn) {
            MiraState.setAction(pkg, "${plan.target}: Screen off — Mira ready hai")
            return 500L
        }
        val visibleText = collectVisibleText(root)
        if (isPaywallVisible(visibleText)) {
            pauseForPaywall(pkg, root, visibleText)
            return 500L
        }
        val phase = detectPhase(root)
        if (phase != lastPhase) handlePhaseChange(phase, plan)
        val verifierActive = timelineEntered && (stepStage >= 1 || pendingBack || pendingNudge) && phase != Phase.HOME
        if (verifierActive) return handleTimeline(root, pkg, plan, phase)
        return when (phase) {
            Phase.HOME -> handleHome(root, pkg, plan)
            Phase.PICKER -> handlePicker(root, pkg, plan)
            Phase.TIMELINE -> handleTimeline(root, pkg, plan, phase)
            Phase.UNKNOWN -> handleUnknown(root, pkg, plan)
        }
    }

    private fun handlePaused(root: AccessibilityNodeInfo?, plan: AutomationPlan) {
        if (!pausedByStep) return
        val sig = root?.let { textSignature(it) } ?: ""
        if (sig.isNotEmpty() && sig != pausedSignature) {
            // The user performed the missing step manually; automatically continue.
            MiraState.paused = false
            MiraState.pauseReason = ""
            MiraState.hint = ""
            pausedByStep = false
            MiraSpeaker.say(applicationContext, "Theek hai, step ho gaya. Main aage badh rahi hoon.")
            advanceStepAfterManual(plan)
            if (loopRunning && MiraState.automationActive) {
                MiraState.setAction(plan.packageName, "${plan.target}: Step complete ✓ — aage badh rahi hoon")
            }
        }
    }

    private fun handlePhaseChange(phase: Phase, plan: AutomationPlan) {
        lastPhase = phase
        when (phase) {
            Phase.HOME -> {
                attempts = 0
                pendingVerify = null
                verifyTicks = 0
                unknownTicks = 0
                if (!homeAnnounced) {
                    homeAnnounced = true
                    MiraSpeaker.say(applicationContext, "${plan.target} khul gaya. New project dhoondh rahi hoon.")
                }
                MiraState.setAction(plan.packageName, "${plan.target}: Home screen — New project ready")
            }
            Phase.PICKER -> {
                attempts = 0
                pendingVerify = null
                verifyTicks = 0
                unknownTicks = 0
                if (!pickerAnnounced) {
                    pickerAnnounced = true
                    MiraSpeaker.say(applicationContext, "Media picker mil gaya. Clips select kar rahi hoon.")
                }
                MiraState.setAction(plan.packageName, "${plan.target}: Media picker — clips select kar rahi hoon")
            }
            Phase.TIMELINE -> {
                if (!timelineEntered) {
                    timelineEntered = true
                    stepIndex = 0
                    stepStage = 0
                    stepVerifyTicks = 0
                    attempts = 0
                    unknownTicks = 0
                    pendingVerify = null
                    verifyTicks = 0
                    timelinePrimed = false
                    pendingBack = false
                    pendingNudge = false
                    openedSubmenu = false
                    steps = buildSteps(plan)
                    MiraSpeaker.say(applicationContext, "Timeline khul gaya. ${steps.size} editing steps shuru kar rahi hoon.")
                    MiraState.setAction(
                        plan.packageName,
                        "${plan.target}: Timeline ready — ${steps.size} steps (${plan.cutCount} cuts, ${plan.beatCount} beats)",
                    )
                }
            }
            Phase.UNKNOWN -> {
                // Keep retry counters and verification state across brief window-transition flickers.
                MiraState.setAction(plan.packageName, "${plan.target}: Screen transition ka wait…")
            }
        }
    }

    private fun handleHome(root: AccessibilityNodeInfo, pkg: String, plan: AutomationPlan): Long {
        val label = plan.target
        if (pendingVerify == "HOME") {
            verifyTicks++
            if (verifyTicks < 3) return 400L
            pendingVerify = null
            attempts++
            if (attempts >= MAX_RETRIES) {
                failStep(plan, homeLabel(plan), pkg, root)
                return 500L
            }
        }
        val node = findNewProjectNode(root)
        if (node == null || isForbiddenNode(node)) {
            MiraState.setAction(pkg, "$label: New project dhoondh rahi hoon…")
            attempts++
            if (attempts >= MAX_RETRIES) {
                failStep(plan, homeLabel(plan), pkg, root)
                return 500L
            }
            return 450L
        }
        val home = homeLabel(plan)
        MiraState.setAction(pkg, "$label: Tapping $home…")
        if (tapNode(node, root)) {
            attempts = 0
            pendingVerify = "HOME"
            verifyTicks = 0
            MiraState.setAction(pkg, "$label: $home tapped ✓")
            MiraSpeaker.say(applicationContext, "$label: $home tap kar diya.")
            return 550L
        }
        attempts++
        if (attempts >= MAX_RETRIES) failStep(plan, home, pkg, root)
        return 450L
    }

    private fun handlePicker(root: AccessibilityNodeInfo, pkg: String, plan: AutomationPlan): Long {
        val label = plan.target
        if (pendingVerify == "PICKER") {
            verifyTicks++
            if (verifyTicks < 3) return 400L
            pendingVerify = null
            attempts++
            if (attempts >= MAX_RETRIES) {
                failStep(plan, pickerConfirmHint(plan), pkg, root)
                return 500L
            }
        }
        val desired = plan.clipsToSelect.coerceIn(1, 12)
        val confirm = findPickerConfirmNode(root)
        val candidate = if (selectedBounds.size < desired) findClipCandidate(root) else null
        val confirmEnabled = confirm != null && confirm.isEnabled
        val shouldConfirm = confirmEnabled &&
            (selectedBounds.size >= desired || (selectedBounds.isNotEmpty() && candidate == null))
        val confirmLabel = if (plan.target == "VN") "Next" else "Add"
        if (shouldConfirm && confirm != null && !isForbiddenNode(confirm)) {
            MiraState.setAction(pkg, "$label: Tapping $confirmLabel…")
            if (tapNode(confirm, root)) {
                attempts = 0
                pendingVerify = "PICKER"
                verifyTicks = 0
                MiraState.setAction(pkg, "$label: $confirmLabel tapped ✓")
                return 550L
            }
        }
        if (candidate != null) {
            val nextNumber = selectedBounds.size + 1
            MiraState.setAction(pkg, "$label: Selecting clip $nextNumber/$desired…")
            val sig = boundsSigOfNode(candidate)
            if (tapNode(candidate, root)) {
                selectedBounds.add(sig)
                attempts = 0
                MiraState.setAction(pkg, "$label: Clip ${selectedBounds.size} selected ✓")
                MiraSpeaker.say(applicationContext, "Clip ${selectedBounds.size} select ho gaya.")
                return 480L
            }
        }
        attempts++
        MiraState.setAction(pkg, "$label: Media select kar rahi hoon…")
        if (attempts >= MAX_RETRIES) failStep(plan, pickerConfirmHint(plan), pkg, root)
        return 460L
    }

    private fun handleUnknown(root: AccessibilityNodeInfo, pkg: String, plan: AutomationPlan): Long {
        unknownTicks++
        MiraState.setAction(pkg, "${plan.target}: Screen dekh rahi hoon…")
        if (unknownTicks >= 12) {
            failStep(plan, "Next button / timeline screen", pkg, root)
            return 500L
        }
        return 450L
    }

    private fun handleTimeline(root: AccessibilityNodeInfo, pkg: String, plan: AutomationPlan, phase: Phase): Long {
        if (steps.isEmpty()) steps = buildSteps(plan)
        if (stepIndex >= steps.size) {
            finishAutomation(plan)
            return 500L
        }
        if (pendingBack) {
            val backNode = findBackNode(root)
            if (backNode != null) {
                tapNode(backNode, root)
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            pendingBack = false
            openedSubmenu = false
            MiraState.setAction(pkg, "${plan.target}: Timeline par wapas aa gayi")
            return 500L
        }
        if (pendingNudge) {
            swipeTimeline()
            pendingNudge = false
            MiraState.setAction(pkg, "${plan.target}: Timeline playhead aage badha rahi hoon…")
            return 520L
        }
        if (!timelinePrimed && phase == Phase.TIMELINE) {
            timelinePrimed = true
            if (findTimelineStepNode(root, TimelineStep("SPLIT", "Split", "Split")) == null) {
                val dm = resources.displayMetrics
                tapPoint(dm.widthPixels * 0.5f, dm.heightPixels * 0.78f)
                MiraState.setAction(pkg, "${plan.target}: Timeline ready — clip select kar rahi hoon…")
                return 500L
            }
        }
        val step = steps[stepIndex]
        if (stepStage == 0) {
            val node = findTimelineStepNode(root, step)
            if (node == null || isForbiddenNode(node)) {
                attempts++
                MiraState.setAction(pkg, "${plan.target}: ${step.description} dhoondh rahi hoon…")
                if (attempts >= MAX_RETRIES) {
                    failStep(plan, step.description, pkg, root)
                    return 500L
                }
                return 450L
            }
            MiraState.setAction(pkg, "${plan.target}: Tapping ${step.description}…")
            preActionSignature = textSignature(root)
            if (tapNode(node, root)) {
                attempts = 0
                stepStage = 1
                stepVerifyTicks = 0
                openedSubmenu = step.kind != "SPLIT"
                MiraState.setAction(pkg, "${plan.target}: ${step.description} tapped ✓ — verify")
                return 520L
            }
            attempts++
            if (attempts >= MAX_RETRIES) failStep(plan, step.description, pkg, root)
            return 450L
        }

        stepVerifyTicks++
        if (step.kind == "RATIO" && stepStage == 1) {
            val option = findRatioOptionNode(root, plan.aspectRatio)
            if (option != null && !isForbiddenNode(option) && tapNode(option, root)) {
                stepStage = 2
                stepVerifyTicks = 0
                attempts = 0
                MiraState.setAction(pkg, "${plan.target}: Ratio ${plan.aspectRatio} select ✓")
                MiraSpeaker.say(applicationContext, "Ratio ${plan.aspectRatio} set kar diya.")
                return 520L
            }
            val description = "Ratio ${plan.aspectRatio} option"
            MiraState.setAction(pkg, "${plan.target}: $description dhoondh rahi hoon…")
            if (stepVerifyTicks >= MAX_RETRIES) {
                failStep(plan, description, pkg, root)
                return 500L
            }
            return 430L
        }
        val changed = textSignature(root) != preActionSignature
        val verified = when (step.kind) {
            "SPLIT" -> stepVerifyTicks >= 1
            "RATIO" -> stepStage >= 2
            else -> changed
        }
        if (!verified) {
            if (stepVerifyTicks >= MAX_RETRIES) {
                stepStage = 0
                attempts++
                MiraState.setAction(pkg, "${plan.target}: ${step.description} verify nahi hua — retry")
                if (attempts >= MAX_RETRIES) {
                    failStep(plan, step.description, pkg, root)
                    return 500L
                }
            }
            return 420L
        }
        val wasSplit = step.kind == "SPLIT"
        MiraState.setAction(pkg, "${plan.target}: ${step.description} complete ✓")
        when (step.kind) {
            "SPLIT" -> MiraSpeaker.say(applicationContext, "${step.description} done.")
            "AUDIO" -> MiraSpeaker.say(applicationContext, "Audio panel khol diya.")
            "EFFECTS" -> MiraSpeaker.say(applicationContext, "Effects panel khol diya.")
            "RATIO" -> MiraSpeaker.say(applicationContext, "Ratio step complete.")
        }
        stepIndex++
        stepStage = 0
        stepVerifyTicks = 0
        attempts = 0
        preActionSignature = ""
        val next = steps.getOrNull(stepIndex)
        if (next == null) {
            if (openedSubmenu) {
                val backNode = findBackNode(root)
                if (backNode != null) tapNode(backNode, root) else performGlobalAction(GLOBAL_ACTION_BACK)
            }
            openedSubmenu = false
            finishAutomation(plan)
            return 520L
        }
        if (openedSubmenu) {
            pendingBack = true
            openedSubmenu = false
        }
        if (wasSplit && next.kind == "SPLIT") pendingNudge = true
        MiraState.setAction(pkg, "${plan.target}: Next step — ${next.description}")
        return 500L
    }

    private fun advanceStepAfterManual(plan: AutomationPlan) {
        if (steps.isEmpty()) steps = buildSteps(plan)
        if (!timelineEntered) {
            stepIndex = 0
            stepStage = 0
            stepVerifyTicks = 0
            attempts = 0
            pendingBack = false
            openedSubmenu = false
            pendingNudge = false
            pendingVerify = null
            unknownTicks = 0
            MiraState.setAction(plan.packageName, "${plan.target}: Manual step mila — screen check kar rahi hoon")
            return
        }
        val prev = steps.getOrNull(stepIndex)
        stepIndex++
        stepStage = 0
        stepVerifyTicks = 0
        attempts = 0
        pendingBack = false
        openedSubmenu = false
        pendingNudge = false
        pendingVerify = null
        if (stepIndex >= steps.size) {
            finishAutomation(plan)
            return
        }
        val next = steps[stepIndex]
        if (prev?.kind == "SPLIT" && next.kind == "SPLIT") pendingNudge = true
        MiraState.setAction(plan.packageName, "${plan.target}: Next step — ${next.description}")
    }

    private fun finishAutomation(plan: AutomationPlan) {
        loopRunning = false
        handler.removeCallbacks(loopRunnable)
        MiraState.automationActive = false
        MiraState.automationDone = true
        MiraState.paused = false
        MiraState.pauseReason = ""
        MiraState.hint = ""
        MiraState.setAction(plan.packageName, "${plan.target}: Auto-edit steps complete ✓")
        MiraSpeaker.say(
            applicationContext,
            "${plan.target} mein splits, audio, effects aur ratio steps complete ho gaye. Preview check kar lo.",
        )
    }

    private fun failStep(plan: AutomationPlan, description: String, pkg: String, root: AccessibilityNodeInfo) {
        val visible = visibleLabelsSummary(root)
        pausedSignature = textSignature(root)
        pausedByStep = true
        MiraState.paused = true
        MiraState.pauseReason = "step_missing"
        MiraState.hint = "Screen par dikh raha hai: $visible — Please \"$description\" step ek baar khud tap karo."
        MiraState.setAction(pkg, "${plan.target}: Step nahi mila — \"$description\"")
        MiraSpeaker.say(
            applicationContext,
            "Mujhe \"$description\" button nahi mila. Screen par ${visible.take(90)} dikh raha hai. " +
                "Aap ye step ek baar khud tap kar do, phir main aage badh jaungi.",
        )
    }

    private fun pauseForPaywall(pkg: String, root: AccessibilityNodeInfo?, visibleText: String? = null) {
        if (MiraState.paused && MiraState.pauseReason == "paywall") return
        val visible = visibleLabelsSummary(root)
        pausedByStep = false
        MiraState.paused = true
        MiraState.pauseReason = "paywall"
        MiraState.hint = if (visible.isNotBlank()) {
            "Paywall screen: ${visible.take(140)}"
        } else {
            "Pro/paywall screen detected — choose karke Resume dabao."
        }
        MiraState.setAction(pkg, "${MiraState.appLabel(pkg)}: Pro/paywall detected — paused")
        MiraSpeaker.say(
            applicationContext,
            "Yahan Pro paywall aa gaya hai, main ruk gayi hoon—aap choose karke Resume dabao.",
        )
    }

    private fun buildSteps(plan: AutomationPlan): List<TimelineStep> {
        val steps = mutableListOf<TimelineStep>()
        val splitCount = when {
            plan.cutCount > 1 -> (plan.cutCount - 1).coerceIn(1, 8)
            plan.beatCount > 1 -> max(1, min(6, plan.beatCount / 4))
            else -> 1
        }
        for (i in 1..splitCount) {
            val boundary = plan.cutTimes.getOrNull(i - 1)
            val at = if (boundary != null) " @ ${fmt2(boundary)}s" else ""
            steps.add(TimelineStep("SPLIT", "Split", "Split $i/$splitCount$at"))
        }
        steps.add(TimelineStep("AUDIO", "Audio", "Audio"))
        steps.add(TimelineStep("EFFECTS", "Effects", "Effects"))
        steps.add(TimelineStep("RATIO", "Ratio", "Ratio ${plan.aspectRatio}"))
        return steps
    }

    private fun homeLabel(plan: AutomationPlan): String = if (plan.target == "VN") "New Project" else "New project"

    private fun pickerConfirmHint(plan: AutomationPlan): String =
        if (plan.target == "VN") "Clips select + Next" else "Clips select + Add"

    // ------------------------------------------------------------------
    // Screen observation helpers
    // ------------------------------------------------------------------

    private val paywallPhrases = listOf(
        "free trial", "start trial", "start your free trial", "continue with trial",
        "restore purchase", "payment method", "per week", "per month", "per year",
        "billed", "annual plan", "weekly plan", "monthly plan", "pro plan", "premium plan",
        "subscribe now", "buy now", "unlock pro", "unlock vip", "upgrade to pro",
        "upgrade to vip", "go pro", "get pro", "join pro", "get vip", "purchase",
        "7-day free trial", "3-day free trial", "7 days free", "3 days free",
    )
    private val priceSignal = Regex(
        """\p{Sc}\s*\d|\d+\s*(?:/|per)\s*(?:week|month|year)|\d+\s*days?\s*free|free\s+trial|start\s+trial|billed""",
        RegexOption.IGNORE_CASE,
    )
    private val proWord = Regex("""\b(pro|premium|vip)\b""", RegexOption.IGNORE_CASE)
    private val purchaseWord = Regex(
        """\b(subscribe|subscription|purchase|unlock|upgrade|claim|join|continue|start|get)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val forbiddenWord = Regex(
        """\b(pro|vip|subscribe|subscription|purchase|buy|premium|unlock|trial|upgrade|payment|paywall|coins|coin|recharge|discount|offer|checkout|billing)\b""",
        RegexOption.IGNORE_CASE,
    )

    private fun isPaywallVisible(visibleText: String): Boolean {
        // Avoid false positives from an upsell banner on home: require a real purchase/trial
        // phrase, or a price combined with Pro/VIP/subscribe wording.
        if (paywallPhrases.any { it in visibleText }) return true
        val hasPrice = priceSignal.containsMatchIn(visibleText)
        if (!hasPrice) return false
        return proWord.containsMatchIn(visibleText) || purchaseWord.containsMatchIn(visibleText)
    }

    private fun isForbiddenText(text: String): Boolean =
        forbiddenWord.containsMatchIn(text.replace('_', ' ').replace('-', ' '))

    private fun isForbiddenNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 3) {
            val labels = listOfNotNull(
                current.text?.toString(),
                current.contentDescription?.toString(),
                current.viewIdResourceName?.substringAfterLast('/'),
            )
            if (labels.any { isForbiddenText(it) }) return true
            current = current.parent
            depth++
        }
        return false
    }

    private fun normalized(value: String?): String =
        (value ?: "").trim().lowercase().replace('_', ' ').replace('-', ' ').replace(Regex("""\s+"""), " ")

    private fun nodeIdShort(node: AccessibilityNodeInfo): String =
        node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()

    private fun matchesNode(node: AccessibilityNodeInfo, labels: List<String>, idHints: List<String>): Boolean {
        val id = nodeIdShort(node)
        if (id.isNotBlank() && idHints.any { it.isNotBlank() && id.contains(it.lowercase()) }) return true
        val texts = listOf(node.text?.toString(), node.contentDescription?.toString())
        for (raw in texts) {
            val text = normalized(raw)
            if (text.isNotEmpty() && labels.any { it == text }) return true
        }
        return false
    }

    private fun findNode(
        root: AccessibilityNodeInfo,
        depth: Int = 0,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (depth > 45) return null
        if (predicate(root)) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findNode(child, depth + 1, predicate)
            if (found != null) return found
        }
        return null
    }

    private fun collectTexts(root: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 45 || out.size > 500) return
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return out
    }

    private fun collectVisibleText(root: AccessibilityNodeInfo): String =
        collectTexts(root).joinToString(" ").lowercase()

    private fun visibleLabelsSummary(root: AccessibilityNodeInfo?): String {
        if (root == null) return "koi readable text nahi"
        val labels = collectTexts(root)
            .map { it.replace('\n', ' ').replace('\r', ' ').trim() }
            .filter { it.isNotEmpty() && it.length <= 42 }
            .distinct()
            .take(10)
        return labels.joinToString(" · ").ifBlank { "koi readable text nahi" }.take(190)
    }

    private fun textSignature(root: AccessibilityNodeInfo): String {
        val labels = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 45 || labels.size > 400) return
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(labels::add)
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(labels::add)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return "${labels.size}:${labels.joinToString("|").hashCode()}"
    }

    private fun detectPhase(root: AccessibilityNodeInfo): Phase {
        val namedNewProject = findNode(root) { node ->
            matchesNode(node, NEW_PROJECT_LABELS, NEW_PROJECT_IDS)
        } != null
        if (namedNewProject) return Phase.HOME

        val timelineLabels = mutableSetOf<String>()
        val timelineIds = mutableSetOf<String>()
        var strongTimelineLabel = false
        fun walkTimeline(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 45) return
            if (!isForbiddenNode(node)) {
                val id = nodeIdShort(node)
                if (id.isNotBlank() && TIMELINE_IDS.any { id.contains(it) }) timelineIds.add(id)
                for (raw in listOf(node.text?.toString(), node.contentDescription?.toString())) {
                    val text = normalized(raw)
                    if (text.isEmpty()) continue
                    if (text in TIMELINE_STRONG_LABELS) strongTimelineLabel = true
                    if (text in TIMELINE_LABELS) timelineLabels.add(text)
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walkTimeline(child, depth + 1)
            }
        }
        walkTimeline(root, 0)
        val looksLikeTimeline = strongTimelineLabel ||
            timelineLabels.size >= 2 ||
            (timelineLabels.isNotEmpty() && timelineIds.isNotEmpty()) ||
            timelineIds.size >= 2
        if (looksLikeTimeline) return Phase.TIMELINE

        val pickerConfirm = findNode(root) { node ->
            matchesNode(node, PICKER_CONFIRM_LABELS, PICKER_CONFIRM_IDS)
        } != null
        if (pickerConfirm) return Phase.PICKER

        val plus = findNode(root) { node ->
            listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
                .any { normalized(it) == "+" }
        } != null
        if (plus) return Phase.HOME
        return Phase.UNKNOWN
    }

    private fun findNewProjectNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        findNode(root) { node ->
            !isForbiddenNode(node) && matchesNode(node, NEW_PROJECT_LABELS, NEW_PROJECT_IDS)
        }?.let { return it }
        return findNode(root) { node ->
            val plus = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
                .any { normalized(it) == "+" }
            plus && !isForbiddenNode(node) && hasClickableAncestor(node)
        }
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo, maxDepth: Int = 4): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < maxDepth) {
            if (current.isClickable && current.isEnabled) return true
            current = current.parent
            depth++
        }
        return false
    }

    private fun findPickerConfirmNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        findNode(root) { node ->
            !isForbiddenNode(node) && matchesNode(node, PICKER_CONFIRM_LABELS, PICKER_CONFIRM_IDS)
        }

    private fun findTimelineStepNode(root: AccessibilityNodeInfo, step: TimelineStep): AccessibilityNodeInfo? {
        val (labels, ids) = when (step.kind) {
            "SPLIT" -> listOf("split", "split clip", "cut", "cut clip", "slice") to listOf("split", "cut")
            "AUDIO" -> listOf("audio", "music", "sounds", "sound", "add audio", "add music") to listOf("audio", "music", "sound")
            "EFFECTS" -> listOf("effects", "effect", "video effects", "filters", "filter") to listOf("effect", "filter")
            "RATIO" -> listOf("ratio", "aspect ratio", "canvas ratio", "format") to listOf("ratio", "aspect")
            else -> listOf(step.label.lowercase()) to listOf(step.label.lowercase())
        }
        return findNode(root) { node ->
            !isForbiddenNode(node) && matchesNode(node, labels, ids)
        }
    }

    private fun findRatioOptionNode(root: AccessibilityNodeInfo, aspectRatio: String): AccessibilityNodeInfo? {
        val ratio = aspectRatio.ifBlank { "9:16" }
        val labels = listOf(
            ratio.lowercase(),
            ratio.replace(":", " : ").lowercase(),
            ratio.replace(":", "x").lowercase(),
            ratio.replace(":", " ").lowercase(),
        ).distinct()
        val idHints = listOf(
            ratio.replace(":", "_").lowercase(),
            ratio.replace(":", "").lowercase(),
        )
        fun matchesRatioText(raw: String?): Boolean {
            val text = normalized(raw)
            if (text.isEmpty()) return false
            return labels.any { label ->
                text == label ||
                    text.startsWith("$label ") ||
                    text.endsWith(" $label") ||
                    text.contains(" $label ") ||
                    text.contains("$label(") ||
                    text.contains("$label·") ||
                    text.contains("$label (")
            }
        }
        return findNode(root) { node ->
            if (isForbiddenNode(node)) return@findNode false
            val id = nodeIdShort(node)
            if (id.isNotBlank() && idHints.any { it.isNotBlank() && id.contains(it) }) return@findNode true
            matchesRatioText(node.text?.toString()) || matchesRatioText(node.contentDescription?.toString())
        }
    }

    private fun findBackNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        findNode(root) { node ->
            !isForbiddenNode(node) &&
                matchesNode(node, BACK_LABELS, BACK_IDS)
        }

    private fun boundsSig(rect: Rect): String = "${rect.left},${rect.top},${rect.right},${rect.bottom}"

    private fun boundsSigOfNode(node: AccessibilityNodeInfo): String {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return boundsSig(rect)
    }

    private fun findClipCandidate(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.toDouble()
        val sh = dm.heightPixels.toDouble()
        val screenArea = sw * sh
        val found = LinkedHashMap<String, Pair<AccessibilityNodeInfo, Rect>>()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 45) return
            val target = when {
                node.isClickable && node.isEnabled -> node
                node.parent?.isClickable == true && node.parent?.isEnabled == true -> node.parent
                else -> null
            }
            if (target != null) {
                val rect = Rect()
                target.getBoundsInScreen(rect)
                val w = rect.width()
                val h = rect.height()
                val area = w.toDouble() * h.toDouble()
                val labelText = listOfNotNull(
                    target.text?.toString(),
                    target.contentDescription?.toString(),
                    node.contentDescription?.toString(),
                ).joinToString(" ")
                val norm = normalized(labelText)
                val inGrid = rect.top > sh * 0.10 && rect.bottom < sh * 0.86 && rect.left >= 0 && rect.right <= sw + 2
                val okSize = w >= sw * 0.10 && h >= sh * 0.05 && area >= screenArea * 0.005 && area <= screenArea * 0.30
                val badLabel = norm.isNotEmpty() && (
                    isForbiddenText(labelText) ||
                        PICKER_TOOLBAR_LABELS.any { it == norm } ||
                        norm.contains("album") || norm.contains("select all") || norm.contains("cancel")
                    )
                val sig = boundsSig(rect)
                if (inGrid && okSize && !badLabel && !selectedBounds.contains(sig) && !isForbiddenNode(target)) {
                    found.putIfAbsent(sig, target to rect)
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return found.values
            .sortedWith(compareBy({ it.second.top }, { it.second.left }))
            .firstOrNull()?.first
    }

    private fun tapNode(node: AccessibilityNodeInfo, @Suppress("UNUSED_PARAMETER") root: AccessibilityNodeInfo): Boolean {
        if (isForbiddenNode(node)) return false
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isEnabled && current.isClickable) {
                if (isForbiddenNode(current)) return false
                if (runCatching { current.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    return true
                }
                break
            }
            current = current.parent
            depth++
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
            return tapPoint(rect.exactCenterX(), rect.exactCenterY())
        }
        return false
    }

    private fun tapPoint(x: Float, y: Float): Boolean {
        val path = Path().apply {
            moveTo(x.coerceAtLeast(0f), y.coerceAtLeast(0f))
            lineTo(x.coerceAtLeast(0f) + 1f, y.coerceAtLeast(0f))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 45L)
        return runCatching {
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }.getOrDefault(false)
    }

    private fun swipeTimeline() {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val path = Path().apply {
            moveTo(w * 0.78f, h * 0.80f)
            lineTo(w * 0.42f, h * 0.80f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 380L)
        runCatching { dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null) }
    }

    // ------------------------------------------------------------------
    // Existing user-triggered safe helpers (kept for compatibility)
    // ------------------------------------------------------------------

    /** User-triggered only. Text must match this safe allowlist exactly; purchases are never actionable. */
    fun tapSafeLabel(requested: String): Boolean {
        val label = requested.trim().lowercase()
        if (!isEditorVisible || label !in SAFE_LABELS) return false
        val root = rootInActiveWindow ?: return false
        return try {
            val match = findExactClickable(root, label) ?: return false
            try { match.performAction(AccessibilityNodeInfo.ACTION_CLICK) } finally { if (match !== root) match.recycle() }
        } finally {
            root.recycle()
        }
    }

    fun swipeUp(): Boolean {
        if (!isEditorVisible) return false
        val metrics = resources.displayMetrics
        val path = Path().apply {
            moveTo(metrics.widthPixels * .52f, metrics.heightPixels * .78f)
            lineTo(metrics.widthPixels * .52f, metrics.heightPixels * .36f)
        }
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

    override fun onDestroy() {
        loopRunning = false
        handler.removeCallbacks(loopRunnable)
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val MAX_RETRIES = 3
        private val TARGET_PACKAGES = setOf(CAPCUT_PACKAGE, VN_PACKAGE)
        private val SAFE_LABELS = setOf("new project", "create", "next", "done", "cancel", "back")
        private val NEW_PROJECT_LABELS = listOf("new project", "create new project", "create project", "newproject")
        private val NEW_PROJECT_IDS = listOf("new_project", "newproject", "create_project", "add_project", "tv_new_project")
        private val PICKER_CONFIRM_LABELS = listOf("add", "next", "done", "continue", "→", "➜", "->")
        private val PICKER_CONFIRM_IDS = listOf("btn_add", "btn_next", "add_btn", "next_btn", "confirm", "tv_add", "tv_next", "picker_add", "picker_next")
        private val TIMELINE_LABELS = setOf(
            "split", "ratio", "effects", "effect", "audio", "music", "export", "filters", "filter",
            "speed", "volume", "trim", "transition", "format", "background", "canvas", "text",
            "sticker", "overlay", "undo", "redo",
        )
        private val TIMELINE_STRONG_LABELS = setOf("split", "split clip", "trim", "undo", "redo", "timeline", "export")
        private val TIMELINE_IDS = listOf(
            "split", "ratio", "effect", "audio", "export", "undo", "redo", "timeline",
            "filter", "speed", "trim",
        )
        private val PICKER_TOOLBAR_LABELS = listOf(
            "add", "next", "done", "cancel", "back", "select", "all", "videos", "photos",
            "gallery", "media", "recent", "camera", "search", "more", "close", "albums", "album",
            "→", "+", "➜",
        )
        private val BACK_LABELS = listOf("back", "close", "cancel", "done", "×", "✕", "x")
        private val BACK_IDS = listOf("back", "close", "cancel")

        @Volatile
        var instance: MiraAccessibilityService? = null
            private set
    }
}
