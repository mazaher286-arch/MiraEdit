package com.miraedit

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlin.math.abs

data class GoalRequest(
    val goalText: String,
    val targetHint: String,
    val request: RenderRequest,
)

enum class GoalStep(val title: String) {
    INSPECT_MEDIA("Inspect Media"),
    ANALYZE_REFERENCE("Analyze Reference"),
    BUILD_STRATEGY("Build Edit Strategy"),
    EXECUTE("Execute"),
    VERIFY_OUTPUT("Verify Output"),
    REPORT_POLISH("Report & Suggest Polish"),
}

enum class StepStatus { PENDING, RUNNING, DONE, BLOCKED, FAILED, SKIPPED }

data class StepRecord(
    val step: GoalStep,
    var status: StepStatus = StepStatus.PENDING,
    var detail: String = "",
)

data class GoalResult(
    val goalText: String,
    val target: String,
    val success: Boolean,
    val blocked: Boolean,
    val message: String,
    val steps: List<StepRecord> = emptyList(),
    val output: OutputVerification? = null,
    val cuts: Int = 0,
    val beats: Int = 0,
    val planDuration: Double = 0.0,
    val selfFixes: List<String> = emptyList(),
    val suggestions: List<String> = emptyList(),
    val outputUri: String? = null,
    val cancelled: Boolean = false,
)

/**
 * Autonomous agent core: plans a high-level editing goal into six explicit steps,
 * executes them one by one, verifies real output, self-corrects once on failures,
 * remembers preferences/history and reports in crisp JARVIS-style Hinglish.
 */
class MiraMind(private val context: Context, private val listener: Listener) {
    interface Listener {
        fun onStatus(text: String)
        fun onProgress(step: GoalStep, index: Int, total: Int, detail: String, status: StepStatus)
        fun onLog(line: String)
        fun onMilestone(say: String, bubble: String)
        fun onMemoryChanged()
    }

    private data class Strategy(
        val target: String,
        val request: RenderRequest,
        val effects: Set<String>,
    )

    private data class ExecutionOutcome(
        val ok: Boolean,
        val blocked: Boolean,
        val cancelled: Boolean,
        val summary: String,
        val renderOutcome: RenderOutcome? = null,
    )

    private val steps = GoalStep.values().map { StepRecord(it) }.toMutableList()
    private val selfFixes = mutableListOf<String>()
    private val suggestions = mutableListOf<String>()
    private var goalText = ""
    private var resolvedTarget = "Auto-Render"
    private var shouldContinue: () -> Boolean = { true }
    private var lastError = ""
    private var brightnessGap = 0.0

    private fun canContinue(): Boolean = runCatching { shouldContinue() }.getOrDefault(false)

    private fun log(line: String) {
        if (line.isNotBlank()) listener.onLog(line)
    }

    private fun addSelfFix(note: String) {
        if (note.isNotBlank() && selfFixes.none { it == note }) selfFixes.add(note)
    }

    private fun addSuggestion(text: String) {
        if (text.isNotBlank() && suggestions.none { it == text }) suggestions.add(text)
    }

    private fun markStep(index: Int, status: StepStatus, detail: String) {
        val record = steps.getOrNull(index) ?: return
        record.status = status
        record.detail = detail
        listener.onProgress(record.step, index + 1, steps.size, detail, status)
    }

    private fun updateBubble(index: Int, text: String) {
        if (!canContinue()) return
        MiraState.setGoalStep(index + 1, steps.size, text)
        listener.onStatus(text)
    }

    private fun enterStep(index: Int, detail: String, bubble: String) {
        markStep(index, StepStatus.RUNNING, detail)
        updateBubble(index, bubble)
    }

    private fun milestone(say: String, bubble: String? = null) {
        if (!canContinue()) return
        val text = bubble ?: MiraState.action
        if (bubble != null) {
            val step = MiraState.goalStep.coerceIn(1, maxOf(1, steps.size))
            MiraState.setGoalStep(step, steps.size, bubble)
            listener.onStatus(bubble)
        }
        listener.onMilestone(say, text)
    }

    private fun cancelledResult(): GoalResult = GoalResult(
        goalText = goalText,
        target = resolvedTarget,
        success = false,
        blocked = false,
        message = "Goal cancel ho gaya",
        steps = steps.map { it.copy() },
        selfFixes = selfFixes.toList(),
        suggestions = suggestions.toList(),
        cancelled = true,
    )

    private fun failGoal(message: String, blocked: Boolean = false): GoalResult {
        if (!canContinue()) return cancelledResult()
        for (record in steps) {
            if (record.status == StepStatus.PENDING || record.status == StepStatus.RUNNING) {
                record.status = StepStatus.SKIPPED
            }
        }
        MiraState.finishGoal(message, suggestions.firstOrNull().orEmpty())
        listener.onMilestone("Boss, goal complete nahi hua: ${message.take(180)}", message)
        return GoalResult(
            goalText = goalText,
            target = resolvedTarget,
            success = false,
            blocked = blocked,
            message = message,
            steps = steps.map { it.copy() },
            selfFixes = selfFixes.toList(),
            suggestions = suggestions.toList(),
        )
    }

    fun run(request: GoalRequest, shouldContinue: () -> Boolean = { true }): GoalResult {
        goalText = request.goalText.ifBlank { "Mere clips ko viral cinematic edit bana do" }
        this.shouldContinue = shouldContinue
        steps.clear()
        steps.addAll(GoalStep.values().map { StepRecord(it) })
        selfFixes.clear()
        suggestions.clear()
        lastError = ""
        brightnessGap = 0.0
        MiraMemory.init(context)

        if (!canContinue()) return cancelledResult()
        val renderer = MiraRenderer(context)
        val memory = MiraMemory.snapshot()
        resolvedTarget = resolveTarget(goalText, request.targetHint, memory.defaultTarget)
        if (MiraState.automationActive) {
            MiraAccessibilityService.instance?.stopAutomation("Naya goal start hua")
        }
        MiraState.startGoal(goalText, steps.size)
        listener.onStatus("Goal plan ready — ${steps.size} steps: ${GoalStep.values().joinToString(" → ") { it.title }}")
        milestone("Goal plan ready: inspect, analyze, strategy, execute, verify, report. Shuru kar rahi hoon.")

        val inspection = inspectStep(0, request, renderer) ?: return failGoal(lastError)
        if (!canContinue()) return cancelledResult()
        val effectiveRequest = request.request.copy(
            clipUris = inspection.usableClipUris,
            referenceUri = if (inspection.reference != null) request.request.referenceUri else null,
        )

        val plan = analyzeStep(1, effectiveRequest, inspection, renderer) ?: return failGoal(lastError)
        if (!canContinue()) return cancelledResult()

        val strategy = strategyStep(2, effectiveRequest, plan, inspection, memory)
            ?: return failGoal(lastError)
        resolvedTarget = strategy.target
        if (!canContinue()) return cancelledResult()

        val execution = executeStep(3, strategy, plan, inspection, renderer)
        if (!canContinue() || execution.cancelled) return cancelledResult()

        val verification: OutputVerification? = if (execution.ok) {
            verifyStep(4, strategy, execution, renderer)
        } else {
            markStep(4, if (execution.blocked) StepStatus.BLOCKED else StepStatus.FAILED, execution.summary)
            updateBubble(4, "MiraMind 5/6 · Verify skip — execution complete nahi hui")
            null
        }
        if (!canContinue()) return cancelledResult()

        val success = execution.ok && (strategy.target != "Auto-Render" || verification?.ok == true)
        recordHistory(strategy, plan, execution, verification, success)
        listener.onMemoryChanged()
        return reportStep(5, strategy, plan, execution, verification, success)
    }

    // ------------------------------------------------------------------
    // Step 1: Inspect Media
    // ------------------------------------------------------------------

    private fun inspectStep(index: Int, goalRequest: GoalRequest, renderer: MiraRenderer): MediaInspection? {
        enterStep(index, "Media inspect kar rahi hoon…", "MiraMind 1/6 · Media inspect kar rahi hoon…")
        val req = goalRequest.request
        if (req.clipUris.isEmpty() && req.referenceUri == null) {
            lastError = "Pehle reference video ya raw clips select karo."
            markStep(index, StepStatus.FAILED, lastError)
            return null
        }
        if (resolvedTarget == "Auto-Render" && req.clipUris.isEmpty()) {
            lastError = "Auto-Render ke liye kam se kam ek raw clip select karo."
            markStep(index, StepStatus.FAILED, lastError)
            return null
        }
        val inspection = try {
            renderer.inspectMedia(req) { line -> log(line) }
        } catch (e: Exception) {
            lastError = "Media inspect fail hua: ${e.message ?: "unknown error"}"
            markStep(index, StepStatus.FAILED, lastError)
            return null
        }
        if (resolvedTarget == "Auto-Render" && inspection.clips.isEmpty()) {
            lastError = "Koi readable raw clip nahi mila — doosri clips select karo."
            markStep(index, StepStatus.FAILED, lastError)
            return null
        }
        if (resolvedTarget != "Auto-Render" && inspection.clips.isEmpty() && inspection.reference == null) {
            lastError = "$resolvedTarget ke liye readable reference ya raw clip chahiye."
            markStep(index, StepStatus.FAILED, lastError)
            return null
        }
        if (inspection.clips.size == 1) {
            addSuggestion("Sirf 1 clip selected hai, kya main beat points pe cut karke zoom punches daal doon?")
        }
        if (inspection.reference == null) {
            addSuggestion("Reference video select karo to cuts, beats aur color match aur accurate honge.")
        }
        if (inspection.clips.isEmpty() && inspection.reference != null) {
            addSuggestion("Raw clip select karo to $resolvedTarget timeline properly bhar sake.")
        }
        val detail = "${inspection.clips.size} clip(s) · ${fmt2(inspection.totalClipDuration)}s" +
            (inspection.reference?.let { " · ref ${fmt2(it.duration)}s (${it.aspectRatio})" } ?: " · no reference")
        markStep(index, StepStatus.DONE, detail)
        updateBubble(index, "MiraMind 1/6 · Media ready — $detail")
        return inspection
    }

    // ------------------------------------------------------------------
    // Step 2: Analyze Reference (cuts / beats / color)
    // ------------------------------------------------------------------

    private fun analyzeStep(
        index: Int,
        effectiveRequest: RenderRequest,
        inspection: MediaInspection,
        renderer: MiraRenderer,
    ): EditPlan? {
        enterStep(index, "Reference analyze kar rahi hoon (cuts/beats/color)…", "MiraMind 2/6 · Reference analyze kar rahi hoon…")
        var plan: EditPlan? = null
        if (effectiveRequest.referenceUri != null) {
            val first = runCatching {
                renderer.analyzeOnly(effectiveRequest, { line -> log(line) }, Analyzer.SCENE_THRESHOLD)
            }
            if (first.isSuccess) {
                var p = first.getOrThrow()
                if (p.cuts.size <= 1 && p.totalDuration >= 3.5) {
                    val lower = 0.20
                    log(
                        "[SELF-CRITIQUE] Sirf ${p.cuts.size} cut mila (threshold ${fmt2(Analyzer.SCENE_THRESHOLD)}) — " +
                            "scene threshold ${fmt2(lower)} karke ek baar retry…",
                    )
                    val retry = runCatching {
                        renderer.analyzeOnly(effectiveRequest, { line -> log(line) }, lower)
                    }
                    if (retry.isSuccess) {
                        val retryPlan = retry.getOrThrow()
                        if (retryPlan.cuts.size > p.cuts.size) {
                            val fix = "0/single cut fix: scene threshold ${fmt2(Analyzer.SCENE_THRESHOLD)} → ${fmt2(lower)}, " +
                                "cuts ${p.cuts.size} → ${retryPlan.cuts.size}"
                            addSelfFix(fix)
                            log("[SELF-CRITIQUE] Fixed: $fix")
                            p = retryPlan
                        } else {
                            val fix = "Scene cuts kam the — beat/equal-grid splitting fallback use kar rahi hoon"
                            addSelfFix(fix)
                            log("[SELF-CRITIQUE] $fix")
                        }
                    } else {
                        val fix = "Scene threshold ${fmt2(lower)} par bhi cuts nahi mile — beat/equal-grid splitting fallback"
                        addSelfFix(fix)
                        log("[SELF-CRITIQUE] $fix")
                    }
                }
                plan = p
            } else {
                val err = first.exceptionOrNull()?.message ?: "unknown error"
                log("[SELF-CRITIQUE] Reference analysis fail hui: $err — raw clips fallback se ek baar retry")
                val fallbackReq = effectiveRequest.copy(referenceUri = null)
                val fallback = runCatching {
                    renderer.analyzeOnly(fallbackReq, { line -> log(line) }, Analyzer.SCENE_THRESHOLD)
                }
                if (fallback.isSuccess) {
                    plan = fallback.getOrThrow()
                    val fix = "Reference analysis fallback: raw clips se plan banaya"
                    addSelfFix(fix)
                    log("[SELF-CRITIQUE] Fixed: $fix")
                } else {
                    lastError = "Reference aur fallback analysis dono fail hue: ${fallback.exceptionOrNull()?.message ?: err}"
                    markStep(index, StepStatus.FAILED, lastError)
                    return null
                }
            }
        } else {
            val fallback = runCatching {
                renderer.analyzeOnly(effectiveRequest, { line -> log(line) }, Analyzer.SCENE_THRESHOLD)
            }
            if (fallback.isSuccess) {
                plan = fallback.getOrThrow()
            } else {
                lastError = "Clip analysis fail hua: ${fallback.exceptionOrNull()?.message ?: "unknown error"}"
                markStep(index, StepStatus.FAILED, lastError)
                return null
            }
        }
        val p = plan
        if (p == null) {
            lastError = "Edit plan nahi ban paya."
            markStep(index, StepStatus.FAILED, lastError)
            return null
        }
        val refStats = p.colorStats
        val srcStats = inspection.sourceColorStats
        if (refStats != null && srcStats != null) {
            brightnessGap = (refStats["brightness"] ?: 0.5) - (srcStats["brightness"] ?: 0.5)
            if (brightnessGap > 0.10) {
                addSuggestion("Boss, tumhari clip thodi dark hai reference se — color match + brightness auto-fix laga doon?")
                log(
                    "[PARTNER] Source clip reference se dark hai (brightness gap ${fmt2(brightnessGap)}) — " +
                        "Color Match + brightness fix suggest kar rahi hoon",
                )
            }
        }
        if (!canContinue()) return p
        val detail = "${p.cuts.size} cut(s) · ${p.beats.size} beat(s) · ${fmt2(p.totalDuration)}s · ${p.aspectRatio}"
        markStep(index, StepStatus.DONE, detail)
        updateBubble(index, "MiraMind 2/6 · Analyze complete — $detail")
        milestone("Analyze complete: ${p.cuts.size} cuts, ${p.beats.size} beats, ${fmt2(p.totalDuration)} second. Ab strategy bana rahi hoon.")
        return p
    }

    // ------------------------------------------------------------------
    // Step 3: Build Edit Strategy
    // ------------------------------------------------------------------

    private fun resolveTarget(goal: String, hint: String, memoryDefault: String): String {
        val low = goal.lowercase()
        val fromGoal = when {
            Regex("""\bcapcut\b""").containsMatchIn(low) -> "CapCut"
            Regex("""\bvn\b""").containsMatchIn(low) -> "VN"
            Regex("""\bauto[- ]?render\b""").containsMatchIn(low) -> "Auto-Render"
            else -> null
        }
        val candidate = fromGoal ?: hint.trim().takeIf { it in KNOWN_TARGETS } ?: memoryDefault
        return if (candidate in KNOWN_TARGETS) candidate else "Auto-Render"
    }

    private fun strategyStep(
        index: Int,
        effectiveRequest: RenderRequest,
        plan: EditPlan,
        inspection: MediaInspection,
        memory: MiraMemoryData,
    ): Strategy? {
        enterStep(index, "Edit strategy bana rahi hoon…", "MiraMind 3/6 · Edit strategy bana rahi hoon…")
        var target = resolvedTarget
        val packageName = when (target) {
            "CapCut" -> CAPCUT_PACKAGE
            "VN" -> VN_PACKAGE
            else -> ""
        }
        if (packageName.isNotEmpty() && context.packageManager.getLaunchIntentForPackage(packageName) == null) {
            val fix = "$target install nahi hai — Auto-Render par switch kiya"
            addSelfFix(fix)
            log("[SELF-CRITIQUE] $fix")
            target = "Auto-Render"
            resolvedTarget = target
        }
        if (target == "Auto-Render" && effectiveRequest.clipUris.isEmpty()) {
            lastError = "Auto-Render ke liye readable raw clip chahiye."
            markStep(index, StepStatus.FAILED, lastError)
            return null
        }
        if (target != "Auto-Render" && effectiveRequest.clipUris.isEmpty() && effectiveRequest.referenceUri == null) {
            lastError = "$target ke liye readable reference ya raw clip chahiye."
            markStep(index, StepStatus.FAILED, lastError)
            return null
        }

        val effects = effectiveRequest.effects.toMutableSet()
        val preferredFx = memory.preferredEffects.filter { it in MIRA_FX_NAMES }
        val dislikedFx = memory.dislikedEffects.filter { it in MIRA_FX_NAMES }
        effects.addAll(preferredFx)
        effects.removeAll(dislikedFx.toSet())

        val singleClip = inspection.clips.size == 1
        if (singleClip && "Beat Zoom" !in dislikedFx && effects.add("Beat Zoom")) {
            val fix = "Single clip ke liye Beat Zoom punches auto-enable kiye"
            addSelfFix(fix)
            log("[STRATEGY] $fix")
        }
        if (brightnessGap > 0.10 && "Color Match" !in dislikedFx && effects.add("Color Match")) {
            val fix = "Dark clip ke liye Color Match + brightness auto-fix enable kiya"
            addSelfFix(fix)
            log("[STRATEGY] $fix")
        }
        if (memory.preferredStyle == "fast") {
            if ("Speed Ramp" !in dislikedFx && effects.add("Speed Ramp")) {
                log("[STRATEGY] Fast style — Speed Ramp enable kiya")
            }
            if ("Beat Zoom" !in dislikedFx && effects.add("Beat Zoom")) {
                log("[STRATEGY] Fast style — Beat Zoom enable kiya")
            }
        }
        if (memory.glitchLevel <= 0.05) {
            log("[STRATEGY] Memory: glitch usage off rakha")
        } else if (memory.glitchLevel < 0.6) {
            log("[STRATEGY] Memory: glitch usage low (${Math.round(memory.glitchLevel * 100)}%) rakha")
        }
        if (memory.favoriteTransitions.isNotEmpty()) {
            log("[STRATEGY] Favorite transitions: ${memory.favoriteTransitions.joinToString(", ")}")
        }

        val colorPreset = ProFx.normalizeColorPreset(
            if (effectiveRequest.colorPreset.isBlank()) memory.colorPreset else effectiveRequest.colorPreset,
        )
        val captionStyle = ProFx.normalizeCaptionStyle(
            if (effectiveRequest.captionStyle.isBlank()) memory.captionStyle else effectiveRequest.captionStyle,
        )
        val strategyRequest = effectiveRequest.copy(
            effects = effects.toSet(),
            captionStyle = captionStyle,
            colorPreset = colorPreset,
            preferredStyle = memory.preferredStyle,
            glitchLevel = memory.glitchLevel,
            favoriteTransitions = memory.favoriteTransitions,
        )
        MiraMemory.rememberRunSettings(target, captionStyle, colorPreset)

        val detail = "$target · ${effects.size} effects · ${memory.preferredStyle} style · " +
            "glitch ${Math.round(memory.glitchLevel * 100)}%"
        markStep(index, StepStatus.DONE, detail)
        updateBubble(index, "MiraMind 3/6 · Strategy ready — $detail")
        milestone("Strategy ready: $target, ${effects.size} effects, ${memory.preferredStyle} style. ${plan.cuts.size} cuts aur ${plan.beats.size} beats ke saath execute kar rahi hoon.")
        return Strategy(target, strategyRequest, effects.toSet())
    }

    // ------------------------------------------------------------------
    // Step 4: Execute (Auto-Render or CapCut/VN)
    // ------------------------------------------------------------------

    private fun executeStep(
        index: Int,
        strategy: Strategy,
        plan: EditPlan,
        inspection: MediaInspection,
        renderer: MiraRenderer,
    ): ExecutionOutcome {
        if (strategy.target == "Auto-Render") {
            enterStep(index, "Auto-Render execute kar rahi hoon…", "MiraMind 4/6 · Auto-Render chal rahi hoon…")
            return try {
                val outcome = renderer.renderDetailed(strategy.request, { line -> log(line) }, plan)
                for (fix in outcome.selfFixes) addSelfFix(fix)
                markStep(
                    index,
                    StepStatus.DONE,
                    "Render output ready — ${fmt2(outcome.durationSeconds)}s, ${formatMb(outcome.sizeBytes)} MB",
                )
                updateBubble(index, "MiraMind 4/6 · Render complete — ab verify kar rahi hoon…")
                ExecutionOutcome(
                    ok = true,
                    blocked = false,
                    cancelled = false,
                    summary = "Render output ready",
                    renderOutcome = outcome,
                )
            } catch (e: Exception) {
                val err = e.message ?: "unknown error"
                markStep(index, StepStatus.FAILED, err)
                updateBubble(index, "MiraMind 4/6 · Render fail — $err")
                ExecutionOutcome(ok = false, blocked = false, cancelled = false, summary = err)
            }
        }

        enterStep(index, "${strategy.target} launch aur automation shuru kar rahi hoon…", "MiraMind 4/6 · ${strategy.target} execute kar rahi hoon…")
        val pkg = if (strategy.target == "VN") VN_PACKAGE else CAPCUT_PACKAGE
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
        if (launch == null) {
            val err = "${strategy.target} install nahi hai."
            markStep(index, StepStatus.FAILED, err)
            return ExecutionOutcome(ok = false, blocked = false, cancelled = false, summary = err)
        }
        val cuts = plan.cuts.dropLast(1).map { round3(it.end) }
            .filter { it > 0.0 && it < plan.totalDuration - 0.05 }
        val autoPlan = AutomationPlan(
            target = strategy.target,
            packageName = pkg,
            cutCount = plan.cuts.size,
            beatCount = plan.beats.size,
            duration = plan.totalDuration,
            aspectRatio = plan.aspectRatio.ifBlank { "9:16" },
            cutTimes = cuts,
            beats = plan.beats,
            clipsToSelect = inspection.clips.size.coerceAtLeast(1),
            summary = "${strategy.target} plan: ${plan.cuts.size} cut(s) · ${plan.beats.size} beat(s) · " +
                "${fmt2(plan.totalDuration)}s · ${plan.aspectRatio}",
        )
        MiraState.prepareAutomation(autoPlan)
        val svcIntent = Intent(context, MiraForegroundService::class.java)
            .setAction(MiraForegroundService.ACTION_START)
        runCatching { ContextCompat.startForegroundService(context, svcIntent) }
            .onFailure { log("[WARN] Foreground service start fail: ${it.message ?: "error"}") }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launchResult = runCatching { context.startActivity(launch) }
        if (launchResult.isFailure) {
            val err = "${strategy.target} launch nahi hua: ${launchResult.exceptionOrNull()?.message ?: "unknown error"}"
            markStep(index, StepStatus.FAILED, err)
            return ExecutionOutcome(ok = false, blocked = false, cancelled = false, summary = err)
        }
        log(autoPlan.summary)

        val access = MiraAccessibilityService.instance
        if (access == null) {
            val hint = "Settings mein MiraEdit screen assistant (Accessibility) on karo; plan ready hai aur automation khud shuru ho jayegi."
            addSuggestion(hint)
            markStep(index, StepStatus.BLOCKED, "Accessibility service on nahi hai")
            updateBubble(index, "MiraMind 4/6 · Accessibility on karo — ${strategy.target} plan ready hai")
            return ExecutionOutcome(
                ok = false,
                blocked = true,
                cancelled = false,
                summary = "Accessibility service on nahi hai. $hint",
            )
        }
        access.startAutomation()

        var pausedAnnouncedFor = ""
        val deadline = System.currentTimeMillis() + AUTOMATION_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (!canContinue()) {
                return ExecutionOutcome(ok = false, blocked = false, cancelled = true, summary = "Goal cancel ho gaya")
            }
            if (MiraState.automationDone) {
                markStep(index, StepStatus.DONE, "${strategy.target} UI steps complete ✓")
                updateBubble(index, "MiraMind 4/6 · ${strategy.target} UI steps complete — verify kar rahi hoon…")
                return ExecutionOutcome(
                    ok = true,
                    blocked = false,
                    cancelled = false,
                    summary = "${strategy.target} auto-edit steps complete",
                )
            }
            if (MiraState.paused) {
                val reason = MiraState.pauseReason.ifBlank { "paused" }
                val key = reason + "|" + MiraState.hint
                if (pausedAnnouncedFor != key) {
                    pausedAnnouncedFor = key
                    val say = when (reason) {
                        "paywall" -> "Pro paywall aa gaya hai — main ruk gayi hoon. Aap choose karke Resume dabao."
                        else -> "Screen par expected step nahi mila — aap ek baar manually tap kar do, phir main aage badh jaungi."
                    }
                    val hintText = MiraState.hint
                    log("[MIRA] $say" + if (hintText.isNotBlank()) " ($hintText)" else "")
                    if (hintText.isNotBlank()) addSuggestion("${strategy.target} hint: $hintText")
                    listener.onMilestone(say, MiraState.action)
                }
            } else {
                pausedAnnouncedFor = ""
            }
            if (!MiraState.automationActive && !MiraState.automationDone) {
                markStep(index, StepStatus.BLOCKED, "Automation ruk gayi")
                return ExecutionOutcome(
                    ok = false,
                    blocked = true,
                    cancelled = false,
                    summary = "Automation beech mein ruk gayi — screen badla ya stop ho gaya.",
                )
            }
            try {
                Thread.sleep(550L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return ExecutionOutcome(ok = false, blocked = false, cancelled = true, summary = "Goal interrupt ho gaya")
            }
        }
        markStep(index, StepStatus.BLOCKED, "Automation timeout")
        return ExecutionOutcome(
            ok = false,
            blocked = true,
            cancelled = false,
            summary = "${strategy.target} automation time out ho gayi — screen check karke Resume/Goal dobara try karo.",
        )
    }

    // ------------------------------------------------------------------
    // Step 5: Verify Output
    // ------------------------------------------------------------------

    private fun verifyStep(
        index: Int,
        strategy: Strategy,
        execution: ExecutionOutcome,
        renderer: MiraRenderer,
    ): OutputVerification? {
        enterStep(index, "Output probe kar rahi hoon (duration/streams/size)…", "MiraMind 5/6 · Output verify kar rahi hoon…")
        if (!execution.ok) return null
        if (strategy.target != "Auto-Render") {
            markStep(index, StepStatus.DONE, "${strategy.target} UI steps verified by accessibility")
            updateBubble(index, "MiraMind 5/6 · ${strategy.target} UI steps verified")
            return null
        }
        val outcome = execution.renderOutcome
        if (outcome == null) {
            val failed = OutputVerification(false, "", 0.0, 0L, false, false, 0, 0, "Render outcome missing")
            markStep(index, StepStatus.FAILED, failed.error)
            return failed
        }
        var verified = renderer.verifyPublished(outcome.outputUri)
        if (verified.ok) {
            val durationDrift = abs(verified.durationSeconds - outcome.durationSeconds)
            val planDrift = abs(verified.durationSeconds - outcome.plannedDuration)
            if (durationDrift > 0.6 || planDrift > 1.0) {
                verified = verified.copy(
                    ok = false,
                    error = "Probe mismatch: output ${fmt2(verified.durationSeconds)}s, expected ${fmt2(outcome.plannedDuration)}s",
                )
            }
        }
        if (!verified.ok) {
            val err = verified.error.ifBlank { "Output verification failed" }
            log("[VERIFY ERROR] $err")
            markStep(index, StepStatus.FAILED, err)
            updateBubble(index, "MiraMind 5/6 · Verify fail — $err")
            return verified
        }
        val detail = "${fmt2(verified.durationSeconds)}s · ${verified.width}x${verified.height} · " +
            "${formatMb(verified.sizeBytes)} MB · video+audio ✓"
        markStep(index, StepStatus.DONE, detail)
        updateBubble(index, "MiraMind 5/6 · Output verified — $detail")
        milestone(
            "Output verify ho gaya: ${fmt2(verified.durationSeconds)} second, ${formatMb(verified.sizeBytes)} MB, " +
                "video aur audio dono streams present.",
        )
        return verified
    }

    // ------------------------------------------------------------------
    // Memory + Step 6: Report & Suggest Polish
    // ------------------------------------------------------------------

    private fun recordHistory(
        strategy: Strategy,
        plan: EditPlan,
        execution: ExecutionOutcome,
        verification: OutputVerification?,
        success: Boolean,
    ) {
        if (!canContinue()) return
        val status = when {
            success -> "success"
            execution.blocked -> "blocked"
            else -> "failed"
        }
        val verifyError = if (!success) verification?.takeIf { !it.ok }?.error.orEmpty() else ""
        val summary = when {
            success && strategy.target == "Auto-Render" -> {
                val v = verification
                "Output verified: ${if (v != null) "${fmt2(v.durationSeconds)}s, ${formatMb(v.sizeBytes)} MB, video+audio" else "ready"}"
            }
            success -> "${strategy.target} UI steps verified by accessibility"
            verifyError.isNotBlank() -> "Verification failed: $verifyError"
            else -> execution.summary.ifBlank { lastError.ifBlank { "Goal complete nahi hua" } }
        }
        MiraMemory.recordEdit(
            EditHistoryEntry(
                id = UUID.randomUUID().toString(),
                timestamp = System.currentTimeMillis(),
                goal = goalText,
                target = strategy.target,
                status = status,
                summary = summary,
                cuts = plan.cuts.size,
                beats = plan.beats.size,
                plannedDuration = plan.totalDuration,
                outputDurationSeconds = verification?.durationSeconds ?: 0.0,
                outputSizeBytes = verification?.sizeBytes ?: 0L,
                effects = strategy.effects.toList(),
                colorPreset = strategy.request.colorPreset,
                captionStyle = strategy.request.captionStyle,
                style = strategy.request.preferredStyle,
                glitchLevel = strategy.request.glitchLevel.coerceIn(0.0, 1.0),
                favoriteTransitions = strategy.request.favoriteTransitions,
                selfFixes = selfFixes.toList(),
                suggestions = suggestions.toList(),
                outputUri = verification?.outputUri ?: execution.renderOutcome?.outputUri ?: "",
            ),
        )
    }

    private fun reportStep(
        index: Int,
        strategy: Strategy,
        plan: EditPlan,
        execution: ExecutionOutcome,
        verification: OutputVerification?,
        success: Boolean,
    ): GoalResult {
        val polish = suggestions.distinct()
        val message: String
        val spoken: String
        if (success) {
            if (strategy.target == "Auto-Render") {
                val v = verification
                val details = if (v != null) {
                    "${fmt2(v.durationSeconds)}s MP4, ${formatMb(v.sizeBytes)} MB, video+audio verified, ${v.width}x${v.height}"
                } else {
                    "MP4 ready"
                }
                val fixPart = if (selfFixes.isNotEmpty()) " Auto-fix: ${selfFixes.joinToString("; ")}." else ""
                val tipPart = if (polish.isNotEmpty()) " Polish: ${polish.first()}" else ""
                message = "Boss, kaam ho gaya. $details · ${plan.cuts.size} cuts / ${plan.beats.size} beats.$fixPart$tipPart"
                spoken = buildString {
                    if (v != null) {
                        append("Boss, edit ready hai. ${fmt2(v.durationSeconds)} second, ${formatMb(v.sizeBytes)} MB, video aur audio verified.")
                    } else {
                        append("Boss, edit ready hai.")
                    }
                    if (selfFixes.isNotEmpty()) append(" Auto-fix: ${selfFixes.first()}.")
                    if (polish.isNotEmpty()) append(" ${polish.first()}")
                }
            } else {
                val fixPart = if (selfFixes.isNotEmpty()) " Auto-fix: ${selfFixes.joinToString("; ")}." else ""
                val tipPart = if (polish.isNotEmpty()) " Polish: ${polish.first()}" else ""
                message = "Boss, ${strategy.target} ke saare UI steps complete aur verify ho gaye " +
                    "(${plan.cuts.size} cuts / ${plan.beats.size} beats plan). Preview check kar lo; final export tum confirm karo.$fixPart$tipPart"
                spoken = "${strategy.target} ke saare UI steps complete aur verify ho gaye. Preview check kar lo, final export tum confirm karo." +
                    (if (polish.isNotEmpty()) " ${polish.first()}" else "")
            }
        } else if (execution.blocked) {
            val reason = execution.summary.ifBlank { "Mira ko tumhare confirmation ka wait hai." }
            val hint = polish.firstOrNull() ?: MiraState.hint
            message = "Boss, main yahan ruk gayi hoon: $reason" + (if (hint.isNotBlank()) " Hint: $hint" else "")
            spoken = "Boss, main yahan ruk gayi hoon: ${reason.take(180)}"
        } else {
            val verifyError = verification?.takeIf { !it.ok }?.error.orEmpty()
            val err = when {
                verifyError.isNotBlank() -> "Output verification fail: $verifyError"
                execution.summary.isNotBlank() -> execution.summary
                else -> lastError.ifBlank { "unknown error" }
            }
            message = "Boss, edit complete nahi hua: $err. Original clips safe hain."
            spoken = "Boss, edit complete nahi hua. ${err.take(180)}"
        }
        val reportDetail = when {
            success -> "Report ready"
            execution.blocked -> "Blocked report ready"
            else -> "Failure report ready"
        }
        markStep(index, StepStatus.DONE, reportDetail)
        if (canContinue()) {
            val compactAction = if (message.length > 220) message.take(217) + "…" else message
            milestone(spoken, message)
            MiraState.finishGoal(compactAction, if (success) polish.firstOrNull().orEmpty() else "")
        }
        return GoalResult(
            goalText = goalText,
            target = strategy.target,
            success = success,
            blocked = !success && execution.blocked,
            message = message,
            steps = steps.map { it.copy() },
            output = verification,
            cuts = plan.cuts.size,
            beats = plan.beats.size,
            planDuration = plan.totalDuration,
            selfFixes = selfFixes.toList(),
            suggestions = polish,
            outputUri = verification?.outputUri ?: execution.renderOutcome?.outputUri,
        )
    }

    companion object {
        private val KNOWN_TARGETS = setOf("CapCut", "VN", "Auto-Render")
        private const val AUTOMATION_TIMEOUT_MS = 15 * 60 * 1000L
    }
}
