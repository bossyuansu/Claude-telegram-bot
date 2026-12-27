package com.claudebot.app.ui

import com.claudebot.app.data.InlineButton
import org.junit.Assert.*
import org.junit.Test

/**
 * The sticky question bar used to hold one action: a second question replaced the first, and
 * answering one emptied the bar while others were still waiting (reported 2026-12-25).
 */
class PendingActionsTest {
    private fun q(id: Int, session: String = "s", ts: Long = id.toLong(), vararg labels: String = arrayOf("Yes", "No")) =
        PendingAction("Question $id?", labels.map { listOf(InlineButton(it, "cb_${id}_$it")) }, id, session, ts)

    @Test
    fun `several questions queue oldest first instead of replacing each other`() {
        var queue = emptyList<PendingAction>()
        queue = PendingActions.add(queue, q(3, ts = 30))
        queue = PendingActions.add(queue, q(1, ts = 10))
        queue = PendingActions.add(queue, q(2, ts = 20))
        assertEquals(listOf(1, 2, 3), queue.map { it.messageId })
    }

    @Test
    fun `answering one leaves the others waiting`() {
        val queue = listOf(q(1), q(2), q(3))
        assertEquals(listOf(1, 3), PendingActions.remove(queue, 2).map { it.messageId })
    }

    @Test
    fun `duplicates and button-less messages are not queued`() {
        val queue = PendingActions.add(listOf(q(1)), q(1))
        assertEquals(1, queue.size)
        val noButtons = PendingAction("done", emptyList(), 9, "s", 9)
        assertEquals(queue, PendingActions.add(queue, noButtons))
    }

    @Test
    fun `the bar pages the viewed session and counts the others`() {
        val queue = listOf(q(1, "lc (3)"), q(2, "dreamer"), q(3, "lc (3)"), q(4, "bot"))
        assertEquals(listOf(1, 3), PendingActions.visible(queue, "lc (3)").map { it.messageId })
        assertEquals(listOf("dreamer" to 1, "bot" to 1), PendingActions.elsewhere(queue, "lc (3)"))
        // All-sessions view shows everything and has nothing "elsewhere".
        assertEquals(4, PendingActions.visible(queue, null).size)
        assertTrue(PendingActions.elsewhere(queue, null).isEmpty())
    }

    @Test
    fun `db sync restores background questions and drops answered ones`() {
        val inMemory = listOf(q(1), q(2), q(5))
        // DB: 2 was answered (buttons cleared), 3 and 4 arrived while backgrounded, 4 was dismissed.
        val stored = listOf(q(1), q(3), q(4))
        val synced = PendingActions.syncWithStored(inMemory, stored, unsaved = setOf(5), dismissed = setOf(4))
        // 5 is still being written to the DB, so it must survive.
        assertEquals(listOf(1, 3, 5), synced.map { it.messageId })
    }

    @Test
    fun `two short choices sit side by side, longer or more options stack`() {
        assertTrue(PendingActions.sideBySide(q(1, labels = arrayOf("Approve", "Reject")).buttons))
        assertFalse(PendingActions.sideBySide(q(1, labels = arrayOf("A", "B", "C")).buttons))
        assertFalse(PendingActions.sideBySide(q(1, labels = arrayOf("Keep the original take", "No")).buttons))
    }

    @Test
    fun `answering strip shows only the viewed session and hides once expired`() {
        val waiting = mapOf(
            "dreamer" to AwaitingAnswer("dreamer", "Which take?", "cl_x_0_back", "Back to options"),
            "lc (3)" to AwaitingAnswer("lc (3)", "Deploy now?", "sqx:abc", "Dismiss", expiresAt = 1_000L),
        )
        assertEquals("Which take?", AwaitingAnswers.current(waiting, "dreamer", now = 5_000L)?.question)
        assertNull(AwaitingAnswers.current(waiting, "bot", now = 0L))
        assertEquals("Deploy now?", AwaitingAnswers.current(waiting, "lc (3)", now = 999L)?.question)
        assertNull(AwaitingAnswers.current(waiting, "lc (3)", now = 1_000L))
    }

    @Test
    fun `several waiting questions share one notification`() {
        assertNull(QuestionNotice.summary(listOf("dreamer")))
        assertEquals("3 questions waiting" to "dreamer \u00D72, Claude Bot",
            QuestionNotice.summary(listOf("dreamer", "", "dreamer")))
    }
}
