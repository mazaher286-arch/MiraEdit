package com.miraedit

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * MiraBrain bridges the Compose UI / foreground service with the autonomous agent core.
 * It owns the single background worker, wakes the persistent memory, routes JARVIS-style
 * milestone speech through MiraSpeaker and keeps UI updates on the main thread.
 */
object MiraBrain {
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val runSeq = AtomicLong(0L)
    private val activeRun = AtomicLong(0L)

    fun init(context: Context) {
        MiraMemory.init(context.applicationContext)
    }

    /** Emergency stop / new goal cancellation. Active workers stop at their next checkpoint. */
    fun cancelActive() {
        val previous = activeRun.getAndSet(0L)
        if (previous != 0L && MiraState.goalRunning) {
            MiraState.finishGoal("Goal cancel ho gaya")
        }
    }

    fun isRunning(): Boolean = activeRun.get() != 0L

    fun learnFromText(context: Context, text: String): List<String> {
        init(context)
        return MiraMemory.rememberFromText(text)
    }

    fun isGoalPhrase(text: String): Boolean {
        val low = text.lowercase()
        val objects = Regex("""\b(edit|reel|video|clip|clips|project|render|auto[- ]?render|capcut|vn|movie|vlog|short)\b""")
            .containsMatchIn(low)
        val actions = Regex("""\b(bana|banao|banaao|bana\s+do|banado|karo|kar\s+do|kardo|chalao|chala\s+do|kholo|khol\s+do|open|launch|render|create|make|start)\b""")
            .containsMatchIn(low)
        return objects && actions
    }

    fun defaultGoal(target: String): String = when (target) {
        "CapCut" -> "CapCut me is reel jaisa viral cinematic edit bana do"
        "VN" -> "VN me is reel jaisa viral cinematic edit bana do"
        else -> "Is reel jaisa viral cinematic edit bana do"
    }

    /**
     * Runs the full 6-step autonomous goal (inspect → analyze → strategy → execute → verify → report).
     * Callbacks are always delivered on the main thread; stale runs are silenced.
     */
    fun executeGoal(
        context: Context,
        goalText: String,
        targetHint: String,
        request: RenderRequest,
        onStatus: (String) -> Unit,
        onLog: (String) -> Unit,
        onFinished: (GoalResult) -> Unit,
    ): Long {
        init(context)
        val app = context.applicationContext
        val id = runSeq.incrementAndGet()
        activeRun.set(id)
        val goal = goalText.trim().ifBlank { "Mere clips ko viral cinematic edit bana do" }

        executor.execute {
            val result = try {
                val listener = object : MiraMind.Listener {
                    override fun onStatus(text: String) {
                        main.post { if (activeRun.get() == id) onStatus(text) }
                    }

                    override fun onProgress(
                        step: GoalStep,
                        index: Int,
                        total: Int,
                        detail: String,
                        status: StepStatus,
                    ) {
                        main.post {
                            if (activeRun.get() == id) {
                                onLog("[STEP $index/$total] ${step.title}: $status — $detail")
                            }
                        }
                    }

                    override fun onLog(line: String) {
                        main.post { if (activeRun.get() == id) onLog(line) }
                    }

                    override fun onMilestone(say: String, bubble: String) {
                        main.post {
                            if (activeRun.get() == id) {
                                onStatus(bubble)
                                onLog("[MIRA] $say")
                                MiraSpeaker.say(app, say)
                            }
                        }
                    }

                    override fun onMemoryChanged() {
                        main.post { if (activeRun.get() == id) onLog("[MEMORY] Long-term memory updated") }
                    }
                }
                MiraMind(app, listener).run(GoalRequest(goal, targetHint, request)) { activeRun.get() == id }
            } catch (t: Throwable) {
                GoalResult(
                    goalText = goal,
                    target = targetHint,
                    success = false,
                    blocked = false,
                    message = "Boss, goal run beech mein fail ho gaya: ${t.message ?: "unknown error"}",
                )
            }

            main.post {
                if (activeRun.compareAndSet(id, 0L)) {
                    if (MiraState.goalRunning) {
                        MiraState.finishGoal(result.message, result.suggestions.firstOrNull().orEmpty())
                    }
                    onStatus(result.message)
                    val verdict = when {
                        result.success -> "DONE"
                        result.blocked -> "BLOCKED"
                        result.cancelled -> "CANCELLED"
                        else -> "FAILED"
                    }
                    onLog("[GOAL] $verdict — ${result.message}")
                    onFinished(result)
                }
            }
        }
        return id
    }
}
