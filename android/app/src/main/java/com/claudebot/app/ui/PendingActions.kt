package com.claudebot.app.ui

import com.claudebot.app.data.InlineButton

/** A question or approval that is still waiting for an answer. */
data class PendingAction(
    val text: String,
    val buttons: List<List<InlineButton>>,
    val messageId: Int,
    val session: String = "",
    val timestamp: Long = 0L,
)

/**
 * A session whose next typed message will be taken as an answer (after "Other", or a question
 * that only takes free text). Comes from the bot's `awaiting_answer` event, for Claude and Codex
 * questions and for monitor/local-job choices alike.
 */
data class AwaitingAnswer(
    val session: String,
    val question: String,
    val cancelData: String = "",
    val cancelLabel: String = "",
    val messageId: Int = 0,
    val expiresAt: Long = 0L,  // epoch ms; 0 = no expiry
)

/** A request with several parts, which the app answers in one go. [id] is the bot's own key. */
data class QuestionForm(val id: String, val messageId: Int, val session: String, val parts: List<Part>) {
    data class Option(val label: String, val description: String = "")
    data class Part(val header: String, val question: String, val options: List<Option>, val answer: String = "")
}

/** One notification for several waiting questions, instead of one per session. */
object QuestionNotice {
    const val TAG = "claudebot.questions"
    const val ID = 102

    /** Title and text once more than one question waits; null means notify normally. */
    fun summary(sessions: List<String>): Pair<String, String>? {
        if (sessions.size < 2) return null
        val text = sessions.map { it.ifEmpty { "Claude Bot" } }.groupingBy { it }.eachCount()
            .entries.joinToString { (name, n) -> if (n > 1) "$name \u00D7$n" else name }
        return "${sessions.size} questions waiting" to text
    }
}

object AwaitingAnswers {
    /** What the strip above the input shows for the viewed session, if anything. */
    fun current(bySession: Map<String, AwaitingAnswer>, viewedSession: String, now: Long): AwaitingAnswer? {
        val entry = bySession[viewedSession] ?: return null
        return if (entry.expiresAt > 0 && now >= entry.expiresAt) null else entry
    }
}

/**
 * Ordering and filtering for the sticky question bar. Pure functions, so they are JVM-testable.
 *
 * Before 2026-12-25 the bar held a single action: each new question replaced the previous one,
 * and answering or dismissing it emptied the bar while other questions were still waiting.
 * Questions from other sessions and ones that arrived while the app was in the background
 * never reached it at all.
 */
object PendingActions {
    /** Oldest first. An action already queued (same messageId) is not added twice. */
    fun add(queue: List<PendingAction>, action: PendingAction): List<PendingAction> {
        if (action.buttons.flatten().isEmpty()) return queue
        if (queue.any { it.messageId == action.messageId }) return queue
        return (queue + action).sortedWith(compareBy({ it.timestamp }, { it.messageId }))
    }

    fun remove(queue: List<PendingAction>, messageId: Int): List<PendingAction> =
        queue.filterNot { it.messageId == messageId }

    /** The actions to page through for the session being viewed (null filter = all sessions). */
    fun visible(queue: List<PendingAction>, filter: String?): List<PendingAction> =
        if (filter == null) queue else queue.filter { it.session == filter }

    /** Waiting counts for the other sessions, oldest-waiting session first. Empty in the all-sessions view. */
    fun elsewhere(queue: List<PendingAction>, filter: String?): List<Pair<String, Int>> {
        if (filter == null) return emptyList()
        return queue.filter { it.session != filter && it.session.isNotEmpty() }
            .groupBy { it.session }
            .map { (session, items) -> session to items.size }
    }

    /**
     * Reconcile the queue with the messages DB, which holds what arrived while the app was in the
     * background. [stored] are recent bot messages that still have buttons. An in-memory action
     * missing from [stored] was answered or expired (its buttons were cleared), unless it is
     * still being written ([unsaved]).
     */
    fun syncWithStored(
        queue: List<PendingAction>,
        stored: List<PendingAction>,
        unsaved: Set<Int>,
        dismissed: Set<Int>,
    ): List<PendingAction> {
        val storedIds = stored.map { it.messageId }.toSet()
        var next = queue.filter { it.messageId in storedIds || it.messageId in unsaved }
        for (action in stored) {
            if (action.messageId !in dismissed) next = add(next, action)
        }
        return next
    }

    /**
     * Two short choices (Approve / Reject) sit side by side; anything else gets one full-width
     * row per button, because squeezing four Codex options plus "Other" into one row cut every
     * label down to a few characters.
     */
    fun sideBySide(buttons: List<List<InlineButton>>): Boolean {
        val flat = buttons.flatten()
        return flat.size <= 2 && flat.all { it.text.length <= 16 }
    }
}
