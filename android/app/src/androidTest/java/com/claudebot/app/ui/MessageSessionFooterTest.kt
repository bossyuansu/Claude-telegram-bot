package com.claudebot.app.ui

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.claudebot.app.ChatViewModel
import com.claudebot.app.data.AppDatabase
import com.claudebot.app.data.MessageEntity
import com.claudebot.app.ui.screens.ChatScreen
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test

class MessageSessionFooterTest {
    @get:Rule val rule = createComposeRule()

    @Test fun startupShowsSessionAtEndOfLatestSavedReply() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = AppDatabase.get(app)
        val store = ViewModelStore()
        val olderSession = "Earlier session"
        val latestSession = "Latest session"
        val now = System.currentTimeMillis()
        runBlocking {
            db.messageDao().insert(MessageEntity(messageId = 31001, text = "Previous prompt",
                isFromBot = false, session = olderSession, timestamp = now - 1_000))
            db.messageDao().insert(MessageEntity(messageId = 31002,
                text = (1..100).joinToString("\n") { "Line $it of a long saved reply" },
                isFromBot = true, session = latestSession, timestamp = now))
        }

        try {
            lateinit var viewModel: ChatViewModel
            rule.runOnUiThread {
                viewModel = ChatViewModel(app)
                store.put("footer", viewModel)
            }
            rule.setContent { ChatScreen(viewModel) }
            val labels = rule.onAllNodesWithText(latestSession)
            rule.waitUntil(10_000) { labels.fetchSemanticsNodes().size >= 2 }
            labels[1].assertIsDisplayed()
        } finally {
            rule.runOnUiThread { store.clear() }
            db.openHelper.writableDatabase.execSQL(
                "DELETE FROM messages WHERE messageId IN (31001, 31002)"
            )
        }
    }
}
