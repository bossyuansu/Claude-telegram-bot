package com.claudebot.app

import android.app.Application
import android.util.Log
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.viewModelScope
import com.claudebot.app.data.*
import com.claudebot.app.ui.AwaitingAnswer
import com.claudebot.app.ui.PendingAction
import com.claudebot.app.ui.PendingActions
import com.claudebot.app.ui.QuestionForm
import com.claudebot.app.ui.QuestionNotice
import com.claudebot.app.network.ConnectionState
import com.claudebot.app.network.WebSocketManager
import com.claudebot.app.network.WsMessage
import com.claudebot.app.network.createdOrNow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.Constraints
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ChatViewModel(application: Application) : AndroidViewModel(application) {

    val settings = SettingsRepository(application)
    val messages = mutableStateListOf<ChatMessage>()
    val connectionState = mutableStateOf(ConnectionState.DISCONNECTED)
    val currentSession = mutableStateOf("")
    val showSettings = mutableStateOf(!settings.isConfigured)

    /** Incremented on every new message or edit — UI observes this to trigger scroll. */
    val scrollTrigger = mutableStateOf(0)

    // Task status (from WS "status" events)
    data class TaskStatus(val mode: String = "", val phase: String = "", val step: Int = 0, val active: Boolean = false)
    val taskStatus = mutableStateOf(TaskStatus())
    val isBotBusy = mutableStateOf(false)

    // Mission Control: all active autonomous tasks across sessions
    data class ActiveTask(
        val mode: String,
        val session: String,
        val task: String,
        val phase: String,
        val step: Int,
        val started: Long,
        val paused: Boolean = false
    )
    val activeTasks = mutableStateMapOf<String, ActiveTask>()

    // Scheduled tasks
    data class ScheduledTask(
        val id: String,
        val cwd: String,
        val prompt: String,
        val scheduleType: String,  // "cron" | "once"
        val cronExpr: String?,
        val runAt: String?,
        val enabled: Boolean,
        val nextRun: Long?,        // epoch seconds
        val lastRun: Long?,
        val lastResult: String?,
        val runCount: Int,
    )
    val scheduledTasks = mutableStateListOf<ScheduledTask>()


    // Goal mode state
    data class GoalMilestone(
        val id: String,
        val title: String,
        val status: String,   // pending, in_progress, completed, failed, skipped
        val order: Int,
        val attempts: Int,
        val acceptanceCriteria: List<String> = emptyList()
    )
    data class GoalSummary(
        val id: String,
        val title: String,
        val status: String,   // active, paused, completed, failed, abandoned, planning
        val session: String,
        val milestonesTotal: Int,
        val milestonesDone: Int,
        val currentIteration: Int = 0,
        val learningsCount: Int = 0,
        val createdAt: String = "",
        val milestones: List<GoalMilestone> = emptyList(),
        val isRunning: Boolean = false,
        val isPaused: Boolean = false,
    )
    val goals = mutableStateListOf<GoalSummary>()

    /** True while a session-changing command (/switch, /new, /resume, /end, /delete) is in-flight. */
    val isSwitchingSession = mutableStateOf(false)

    /**
     * Questions and approvals still waiting for an answer, oldest first, across all sessions. The
     * sticky bar pages through the ones for the session being viewed and counts the rest. It used
     * to be a single slot; see [PendingActions] for what that broke.
     */
    val pendingActions = mutableStateListOf<PendingAction>()

    /** Sessions whose next typed message the bot will take as an answer, keyed by session name. */
    val awaitingAnswers = mutableStateMapOf<String, AwaitingAnswer>()

    /** Hide an entry whose bot-side window ran out; a newer entry for the session is kept. */
    fun expireAwaitingAnswer(session: String, expiresAt: Long) {
        if (awaitingAnswers[session]?.expiresAt == expiresAt) awaitingAnswers.remove(session)
    }

    /** The strip's cancel: tell the bot to stop waiting for typed text in this session. */
    fun cancelAwaitingAnswer(session: String) {
        val entry = awaitingAnswers.remove(session) ?: return
        if (entry.cancelData.isNotEmpty()) postCallback(entry.messageId, entry.cancelData)
    }

    private fun setPendingActions(next: List<PendingAction>) {
        if (next == pendingActions.toList()) return
        pendingActions.clear()
        pendingActions.addAll(next)
    }

    private fun unqueuePendingAction(messageId: Int) =
        setPendingActions(PendingActions.remove(pendingActions, messageId))

    /** Pick up questions SyncWorker stored while we were in the background; drop answered ones. */
    private suspend fun syncPendingActionsFromDb() {
        val since = System.currentTimeMillis() - PENDING_ACTION_MAX_AGE_MS
        val stored = withContext(Dispatchers.IO) { dao.getWithButtonsSince(since) }
            .map { it.toChatMessage() }
            .map { PendingAction(it.text, it.buttons, it.messageId, it.session, it.timestamp) }
        setPendingActions(PendingActions.syncWithStored(
            pendingActions, stored, pendingIncomingMessageIds.toSet(), settings.dismissedActionIds))
        if (isInForeground) getApplication<Application>().getSystemService(NotificationManager::class.java)
            .cancel(QuestionNotice.TAG, QuestionNotice.ID)
        fetchQuestionForms()
    }

    /** Open multi-part questions by message id, and what has been filled in so far by form id. */
    val questionForms = mutableStateMapOf<Int, QuestionForm>()
    val formDrafts = mutableStateMapOf<String, List<String>>()
    val submittingForms = mutableStateMapOf<String, Boolean>()
    val formErrors = mutableStateMapOf<String, String>()

    /**
     * Pulled rather than pushed: a form must also be there after a restart or a spell in the
     * background. If this fails, the bar simply keeps the one-part-at-a-time buttons.
     */
    private fun fetchQuestionForms() {
        if (!settings.isConfigured) return
        viewModelScope.launch {
            val forms = withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder().url("http://${settings.host}:${settings.port}/api/question-forms/0")
                    if (settings.token.isNotBlank()) req.header("Authorization", "Bearer ${settings.token}")
                    httpClient.newCall(req.build()).execute().use { res ->
                        if (!res.isSuccessful) null else parseQuestionForms(res.body?.string().orEmpty())
                    }
                } catch (_: Exception) { null }
            } ?: return@launch
            questionForms.clear()
            forms.forEach { questionForms[it.messageId] = it }
            val open = forms.map { it.id }.toSet()
            formDrafts.keys.filter { it !in open }.forEach { formDrafts.remove(it); formErrors.remove(it) }
        }
    }

    private fun parseQuestionForms(body: String): List<QuestionForm> {
        val forms = JSONObject(body).getJSONArray("forms")
        return (0 until forms.length()).map { i ->
            val form = forms.getJSONObject(i)
            val parts = form.getJSONArray("parts")
            QuestionForm(form.getString("id"), form.getInt("message_id"), form.optString("session"),
                (0 until parts.length()).map { j ->
                    val part = parts.getJSONObject(j)
                    val options = part.getJSONArray("options")
                    QuestionForm.Part(part.optString("header"), part.optString("question"),
                        (0 until options.length()).map { k ->
                            val o = options.getJSONObject(k)
                            QuestionForm.Option(o.optString("label"), o.optString("description"))
                        }, part.optString("answer"))
                })
        }
    }

    fun formAnswers(form: QuestionForm): List<String> = formDrafts[form.id] ?: form.parts.map { it.answer }

    fun setFormAnswer(form: QuestionForm, part: Int, answer: String) {
        formDrafts[form.id] = formAnswers(form).toMutableList().also { it[part] = answer }
    }

    fun submitForm(form: QuestionForm) {
        if (submittingForms[form.id] == true) return
        val answers = formAnswers(form)
        submittingForms[form.id] = true
        formErrors.remove(form.id)
        viewModelScope.launch {
            val code = withContext(Dispatchers.IO) {
                try {
                    val json = JSONObject().put("id", form.id).put("answers", org.json.JSONArray(answers)).toString()
                    val req = Request.Builder().url("http://${settings.host}:${settings.port}/api/question-forms")
                        .post(json.toRequestBody("application/json".toMediaType()))
                    if (settings.token.isNotBlank()) req.header("Authorization", "Bearer ${settings.token}")
                    httpClient.newCall(req.build()).execute().use { it.code }
                } catch (_: Exception) { 0 }
            }
            submittingForms.remove(form.id)
            when (code) {
                200, 410 -> {  // sent, or no longer open: either way nothing is left to answer
                    questionForms.remove(form.messageId)
                    formDrafts.remove(form.id)
                    unqueuePendingAction(form.messageId)
                    withContext(Dispatchers.IO) { dao.clearButtons(form.messageId) }
                    if (code == 410) android.widget.Toast.makeText(getApplication<Application>(),
                        "Not sent: this question expired or was already answered", android.widget.Toast.LENGTH_LONG).show()
                }
                else -> formErrors[form.id] = "Couldn't confirm it was sent. Your answers are kept; try again."
            }
        }
    }

    // Session list (from /api/sessions)
    data class SessionInfo(val name: String, val busy: Boolean, val isActive: Boolean, val lastCli: String, val queueCount: Int = 0, val sessionId: String = "")
    val sessionList = mutableStateListOf<SessionInfo>()

    // Session filter state
    val sessionFilter = mutableStateOf<String?>(null)
    val availableSessions = mutableStateListOf<String>()
    val hiddenSessions = mutableStateOf(settings.hiddenSessions)
    /** Sessions visible in the filter dropdown (availableSessions minus hidden). */
    val visibleSessions: List<String>
        get() = availableSessions.filter { it !in hiddenSessions.value }
    /** Incremented on every filter change; in-flight loads compare to detect staleness. */
    private var filterGeneration = 0

    /** The session the user is currently viewing (filter takes priority over active). */
    val effectiveSession: String
        get() = sessionFilter.value ?: currentSession.value

    /** True when the chat is filtered to a session that differs from the server-side active session. */
    val isViewingOtherSession: Boolean
        get() {
            val filter = sessionFilter.value ?: return false
            return filter != currentSession.value
        }

    /** Set filter from Mission Control tap — filters chat, does NOT switch the server session. */
    fun viewTaskSession(sessionName: String) {
        setSessionFilter(sessionName)
    }

    /** Switch server session to match the current filter, then clear the filter. */
    fun quickSwitchToFilteredSession() {
        val target = sessionFilter.value ?: return
        switchSession(target)
        setSessionFilter(null)
    }

    /** Clear the session filter and return to the normal (all-sessions) view. */
    fun clearSessionFilter() {
        setSessionFilter(null)
    }

    fun hideSession(name: String) {
        settings.hideSession(name)
        hiddenSessions.value = settings.hiddenSessions
        if (sessionFilter.value == name) setSessionFilter(null)
    }

    fun unhideSession(name: String) {
        settings.unhideSession(name)
        hiddenSessions.value = settings.hiddenSessions
    }

    // Paging state
    val isLoadingMore = mutableStateOf(false)
    val allLoaded = mutableStateOf(false)

    // Search state
    val searchQuery = mutableStateOf("")
    val searchResults = mutableStateListOf<ChatMessage>()
    val isSearching = mutableStateOf(false)
    val searchHasMore = mutableStateOf(false)
    private var searchOffset = 0

    private val dao = AppDatabase.get(application).messageDao()
    private val idToIndex = mutableMapOf<Int, Int>()
    private var localIdCounter = -1
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .callTimeout(6, TimeUnit.MINUTES)
        .build()
    private var dbOffset = 0 // How many messages loaded from DB so far
    private val sendExecutor = Executors.newSingleThreadExecutor() // Serialize outgoing HTTP requests
    @Volatile private var wsStateReady = false

    /** Message IDs being tracked via WS-native stream events (ignore legacy edit events for these). */
    private val streamingMessageIds = mutableSetOf<Int>()

    /**
     * Streams for sessions the current filter hides.
     *
     * "start" persists a row with text = "" for every session, but "append" used to return early
     * when the session was filtered out — so the DB row stayed empty while the message streamed on
     * the server. Switching TO that session then showed only the tail, because the reload found the
     * empty row and later appends built on it. Accumulating here keeps a complete copy to merge in
     * when the filter changes. Bounded by the number of concurrently streaming messages.
     */
    private val offscreenStreams = mutableMapOf<Int, OffscreenStream>()

    /**
     * A hidden stream's accumulating text.
     *
     * StringBuilder, not String: handleStreamEvent runs on the MAIN thread, so rebuilding the whole
     * message on every delta (`text = text + delta`) is O(total) per append — quadratic per stream,
     * multiplied by however many background sessions are streaming at once. That froze the UI.
     * Appending to a builder is O(delta); the full string is materialised only when persisted
     * (throttled, on IO) or when the filter changes to show it.
     */
    private class OffscreenStream(
        val session: String,
        val timestamp: Long,
        val isReplay: Boolean,
    ) {
        val text = StringBuilder()

        fun toChatMessage(messageId: Int) = ChatMessage(
            messageId = messageId, text = text.toString(), isFromBot = true,
            session = session, isReplay = isReplay, timestamp = timestamp
        )
    }
    /** Message IDs currently being inserted from WS replay; prevents duplicate races. */
    private val pendingIncomingMessageIds = mutableSetOf<Int>()
    /** Positive message IDs already persisted in local DB (used for replay dedupe without async races). */
    private val persistedMessageIds = mutableSetOf<Int>()
    /** Positive message IDs that already reached terminal state ("done"). */
    private val finalizedMessageIds = mutableSetOf<Int>()

    /** Debounce DB writes during streaming — track last persist time per message ID. */
    private val lastStreamPersist = mutableMapOf<Int, Long>()
    private val STREAM_PERSIST_INTERVAL_MS = 2000L

    /**
     * Last time each streaming message produced anything (start / append / tool).
     *
     * A stream is only ever forgotten on "done". If that "done" never arrives — the bot restarted
     * or hot-reloaded mid-turn, or a code path returned without emitting one — the id stays in
     * streamingMessageIds for the whole life of the app process. streamingSnapshot() then keeps
     * handing it to swapMessages on every foreground refresh and every filter switch, and
     * swapMessages re-appends it to the BOTTOM of the list because an old message is no longer in
     * the newest page. That is the "an older message keeps getting appended" symptom.
     *
     * The server already drops its own snapshot of such a stream after 30 minutes
     * (_ACTIVE_STREAM_MAX_AGE_MS); this is the client's half of that, which matters more because
     * the app process outlives bot restarts.
     */
    private val lastStreamActivity = mutableMapOf<Int, Long>()
    private val STREAM_STALE_AFTER_MS = 30 * 60 * 1000L

    companion object {
        private const val PAGE_SIZE = 50
        private const val SEARCH_PAGE_SIZE = 30
        private const val MSG_NOTIFICATION_ID = 100
        private const val MSG_CHANNEL_ID = "bot_messages"
        private const val NOTIFY_EVENT_ACTIONABLE = "actionable"
        private const val NOTIFY_EVENT_TERMINAL = "terminal"
    }

    // Track whether the app is in the foreground for notifications
    @Volatile private var isInForeground = true
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> {
                isInForeground = true
                WsConnectionGate.setForegroundActive(true)
                // Foreground owns WS and can preempt any background catch-up run.
                WsConnectionGate.acquireForeground()
                // Clear message notifications when app comes to foreground
                val nm = application.getSystemService(NotificationManager::class.java)
                nm.cancelAll()
                // Foreground owns the live WS. Stop background catch-up worker.
                if (settings.isConfigured) {
                    cancelSyncWorkers()
                    // Pick up anything SyncWorker persisted while backgrounded. It advanced the
                    // shared WS cursor, so the reconnect below will NOT replay those messages —
                    // without this they'd stay in the DB and never render. Runs before connect()
                    // so live traffic can't be clobbered by the list swap.
                    refreshMessagesFromDb()
                    if (wsStateReady) {
                        val (lastSeq, knownServerId) = settings.getWsState()
                        wsManager.restoreState(lastSeq, knownServerId)
                        connect()
                    }
                }
            }
            Lifecycle.Event.ON_STOP -> {
                isInForeground = false
                WsConnectionGate.setForegroundActive(false)
                // Background mode: release live WS and rely on periodic catch-up.
                if (settings.isConfigured) {
                    disconnect()
                    scheduleImmediateSyncWorker()
                    scheduleSyncWorker()
                }
            }
            else -> {}
        }
    }

    private val wsManager = WebSocketManager(
        onMessage = { msg -> handleWsMessage(msg) },
        onStateChange = { state ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                connectionState.value = state
                settings.wsLastState = state.name
                if (state == ConnectionState.CONNECTED) {
                    settings.wsLastError = ""
                    fetchActiveTasks()
                    fetchSessions()
                }
            }
        },
        onServerRestart = {
            // Server rebooted — clear stale busy/task state
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                isBotBusy.value = false
                taskStatus.value = TaskStatus()
                activeTasks.clear()
                isSwitchingSession.value = false
            }
        },
        onSeqUpdate = { seq, serverId ->
            settings.updateWsState(seq, serverId)
            if (settings.wsLastError.isNotBlank()) {
                settings.wsLastError = ""
            }
        },
        onError = { message ->
            settings.wsLastError = message
        }
    )

    init {
        android.util.Log.d("WS", "ChatViewModel init START")
        // Register lifecycle observer for foreground tracking
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        // Create notification channel for background messages
        createMessageNotificationChannel()
        // App starts in foreground: keep periodic worker cancelled.
        cancelSyncWorkers()
        // Load recent messages from DB
        viewModelScope.launch {
            try {
                android.util.Log.d("WS", "init: loading messages...")
                withContext(Dispatchers.IO) {
                    dao.deleteDuplicateMessageIds()
                    persistedMessageIds.clear()
                    persistedMessageIds.addAll(dao.getPersistedMessageIds())
                    finalizedMessageIds.clear()
                    finalizedMessageIds.addAll(dao.getFinalizedMessageIds("———"))
                }
                loadInitialMessages()
                syncPendingActionsFromDb()
                fetchLocalSessions()
                android.util.Log.d("WS", "init: loaded ${messages.size} messages, configured=${settings.isConfigured}")
                // Scroll to bottom after loading history
                if (messages.isNotEmpty()) scrollTrigger.value++
                if (settings.isConfigured) {
                    // Read seq/server_id atomically to avoid mismatched state on reconnect.
                    val (lastSeq, knownServerId) = settings.getWsState()
                    // Restore WS seq state so reconnect doesn't replay everything.
                    wsManager.restoreState(lastSeq, knownServerId)
                    wsStateReady = true
                    if (ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        connect()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("WS", "init FAILED", e)
            }
        }
    }

    private fun scheduleSyncWorker() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(getApplication())
            .enqueueUniquePeriodicWork(
                SyncWorker.WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
    }

    private fun scheduleImmediateSyncWorker() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints)
            .setInitialDelay(5, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(getApplication())
            .enqueueUniqueWork(
                SyncWorker.IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
    }

    private fun cancelSyncWorkers() {
        WorkManager.getInstance(getApplication())
            .cancelUniqueWork(SyncWorker.WORK_NAME)
        WorkManager.getInstance(getApplication())
            .cancelUniqueWork(SyncWorker.IMMEDIATE_WORK_NAME)
    }

    private fun createMessageNotificationChannel() {
        val channel = android.app.NotificationChannel(
            MSG_CHANNEL_ID,
            "Bot Messages",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Notifications for new bot messages"
        }
        getApplication<Application>().getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private suspend fun loadInitialMessages() {
        val entities = withContext(Dispatchers.IO) { dao.getPage(PAGE_SIZE, 0) }
        // getPage returns newest-first, reverse to get chronological order
        val chatMsgs = entities.reversed().map { it.toChatMessage() }
        messages.addAll(chatMsgs)
        rebuildIndex()
        dbOffset = entities.size
        if (entities.size < PAGE_SIZE) allLoaded.value = true
    }

    /** Called when user scrolls near the top — loads older messages. */
    fun loadMore() {
        if (isLoadingMore.value || allLoaded.value) return
        isLoadingMore.value = true
        val gen = filterGeneration
        val filter = sessionFilter.value
        val currentOffset = dbOffset
        viewModelScope.launch {
            val entities = withContext(Dispatchers.IO) {
                if (filter != null) dao.getPageBySession(filter, PAGE_SIZE, currentOffset)
                else dao.getPage(PAGE_SIZE, currentOffset)
            }
            // Discard if filter changed while we were loading
            if (gen != filterGeneration) {
                isLoadingMore.value = false
                return@launch
            }
            if (entities.isEmpty()) {
                allLoaded.value = true
            } else {
                val older = entities.reversed().map { it.toChatMessage() }
                messages.addAll(0, older)
                dbOffset += entities.size
                rebuildIndex()
                if (entities.size < PAGE_SIZE) allLoaded.value = true
            }
            isLoadingMore.value = false
        }
    }

    fun fetchLocalSessions() {
        viewModelScope.launch {
            val sessions = withContext(Dispatchers.IO) { dao.getDistinctSessions() }
            availableSessions.clear()
            availableSessions.addAll(sessions)
        }
    }

    fun setSessionFilter(session: String?) {
        sessionFilter.value = session
        // Update busy state to reflect the newly viewed session
        val viewing = session ?: currentSession.value
        isBotBusy.value = viewing.isNotEmpty() && activeTasks.containsKey(viewing)
        filterGeneration++
        val gen = filterGeneration
        // Carry in-flight streams across the reload. Snapshot BEFORE anything clears, and note the
        // list is NOT cleared synchronously any more: doing so left a window in which "append"
        // events arrived with an empty list, recreated the message from "" at index 0, and were
        // then shuffled behind the DB rows appended after them.
        val carry = streamingSnapshot()
        dbOffset = 0
        allLoaded.value = false
        isLoadingMore.value = false
        viewModelScope.launch {
            val entities = withContext(Dispatchers.IO) {
                if (session != null) dao.getPageBySession(session, PAGE_SIZE, 0)
                else dao.getPage(PAGE_SIZE, 0)
            }
            // Discard if another filter change happened while loading
            if (gen != filterGeneration) return@launch
            swapMessages(entities.reversed().map { it.toChatMessage() }, carry)
            dbOffset = entities.size
            if (entities.size < PAGE_SIZE) allLoaded.value = true
            if (messages.isNotEmpty()) scrollTrigger.value++
        }
    }

    /** Messages still mid-stream, as of now. Their newest text exists only in memory —
     *  both the ones on screen and the ones accumulating behind the current filter. */
    private fun streamingSnapshot(): List<ChatMessage> {
        expireStaleStreams()
        return messages.filter { it.messageId in streamingMessageIds } +
            offscreenStreams.map { (mid, s) -> s.toChatMessage(mid) }
    }

    /**
     * Forget streams that have been silent past STREAM_STALE_AFTER_MS.
     *
     * Their "done" is never coming, so without this they are carried forward forever and re-added
     * to the bottom of the list on every reload. Whatever text they did produce is already
     * checkpointed in the DB, so dropping the in-memory carry loses nothing — the message still
     * renders from disk, in its correct chronological place.
     */
    private fun expireStaleStreams() {
        if (streamingMessageIds.isEmpty() && offscreenStreams.isEmpty()) return
        val cutoff = System.currentTimeMillis() - STREAM_STALE_AFTER_MS
        val stale = (streamingMessageIds + offscreenStreams.keys).filter {
            (lastStreamActivity[it] ?: 0L) < cutoff
        }
        for (mid in stale) {
            streamingMessageIds.remove(mid)
            offscreenStreams.remove(mid)
            lastStreamActivity.remove(mid)
            lastStreamPersist.remove(mid)
        }
    }

    /**
     * Replace the visible list with `dbRows`, preserving any message that is still streaming.
     *
     * A streaming message is only checkpointed to the DB every STREAM_PERSIST_INTERVAL_MS (2s), so
     * reloading straight from disk either drops it — it may not be in the newest page at all — or
     * rewinds it to the last checkpoint. Either way the user watches live text vanish or jump
     * backwards mid-generation, which is what switching view filters used to do.
     */
    private fun swapMessages(dbRows: List<ChatMessage>, keepStreaming: List<ChatMessage>) {
        messages.clear()
        idToIndex.clear()
        messages.addAll(dbRows)
        for (s in keepStreaming) {
            // A stream from a session the new filter excludes must not be carried in.
            if (!matchesSessionFilter(s.session)) continue
            val existing = messages.indexOfLast { it.messageId == s.messageId }
            if (existing >= 0) {
                // In-memory text is fresher than the throttled DB copy; keep whichever is longer so
                // a terminal "———" row already persisted is never rewound either.
                if (s.text.length > messages[existing].text.length) messages[existing] = s
            } else {
                // Not in the newest page — so it is an OLD message. Appending it blindly puts it
                // below messages that came after it, which is how a stream the server never closed
                // showed up as "an older message stuck at the bottom". Place it by timestamp.
                val at = messages.indexOfFirst { it.timestamp > s.timestamp }
                if (at >= 0) messages.add(at, s) else messages.add(s)
            }
            // Now visible: the on-screen list owns it from here.
            offscreenStreams.remove(s.messageId)
        }
        rebuildIndex()
    }

    private fun matchesSessionFilter(session: String): Boolean {
        val filter = sessionFilter.value ?: return true
        return session == filter
    }

    /**
     * Rebuild the visible list from the DB, honouring the active filter.
     *
     * Needed on foreground: while backgrounded, SyncWorker writes new messages to the DB only —
     * it cannot touch this in-memory list — and it ADVANCES the shared WS cursor
     * (settings.updateWsState). ON_START then reconnects from that advanced cursor, so the server
     * replays nothing for those messages. Without a DB reload they stay on disk but off screen
     * until an app restart (or a filter change, previously the only reload path).
     */
    private fun refreshMessagesFromDb() {
        filterGeneration++
        val gen = filterGeneration
        val session = sessionFilter.value
        viewModelScope.launch {
            val entities = withContext(Dispatchers.IO) {
                persistedMessageIds.clear()
                persistedMessageIds.addAll(dao.getPersistedMessageIds())
                finalizedMessageIds.clear()
                finalizedMessageIds.addAll(dao.getFinalizedMessageIds("———"))
                if (session != null) dao.getPageBySession(session, PAGE_SIZE, 0)
                else dao.getPage(PAGE_SIZE, 0)
            }
            // Discard if a filter change raced this load.
            if (gen != filterGeneration) return@launch
            // Swap contents only after the IO completes, to minimise flicker. Snapshot streams
            // here rather than before the IO: a stream may have started while it was in flight.
            val carry = streamingSnapshot()
            swapMessages(entities.reversed().map { it.toChatMessage() }, carry)
            dbOffset = entities.size
            allLoaded.value = entities.size < PAGE_SIZE
            isLoadingMore.value = false
            if (messages.isNotEmpty()) scrollTrigger.value++
            // Questions that arrived while we were in the background exist only in the DB.
            syncPendingActionsFromDb()
        }
    }

    fun connect() {
        android.util.Log.d("WS", "ChatViewModel.connect() configured=${settings.isConfigured} url=${settings.wsUrl()}")
        if (!settings.isConfigured) return
        WsConnectionGate.acquireForeground()
        wsManager.connect(settings.wsUrl())
    }

    fun disconnect() {
        wsManager.disconnect()
        WsConnectionGate.release(WsConnectionGate.OWNER_FOREGROUND)
    }

    fun reconnect() {
        disconnect()
        connect()
    }

    fun sendMessage(text: String) {
        if (text.isBlank()) return
        val localId = localIdCounter--
        val targetSession = effectiveSession
        val trimmedText = text.trim()
        val clientRequestId = "android:${System.currentTimeMillis()}:$localId"
        val msg = ChatMessage(
            messageId = localId,
            text = trimmedText,
            isFromBot = false,
            session = targetSession,
            timestamp = System.currentTimeMillis()
        )
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val idx = messages.size
            messages.add(msg)
            if (localId != 0) idToIndex[localId] = idx
            scrollTrigger.value++
        }
        // Persist to DB
        viewModelScope.launch(Dispatchers.IO) {
            dao.insert(msg.toEntity())
            dbOffset++ // We added one more message that's already in-memory
        }
        // Detect session-changing commands
        val cmd = trimmedText.split(" ").first().lowercase()
        val isSessionCmd = cmd in setOf("/switch", "/new", "/resume", "/end", "/delete")
        val isCommandLike = trimmedText.startsWith("/") || trimmedText.startsWith("!")
        val maxAttempts = if (isCommandLike) 1 else 3
        if (isSessionCmd) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                isSwitchingSession.value = true
            }
        }

        // Send via HTTP API (serialized to preserve command order)
        sendExecutor.submit {
            var ok = false
            for (attempt in 1..maxAttempts) {
                try {
                    val json = JSONObject()
                        .put("text", trimmedText)
                        .put("session", targetSession)
                        .put("client_request_id", clientRequestId)
                        .toString()
                    val body = json.toRequestBody("application/json".toMediaType())
                    val url = "http://${settings.host}:${settings.port}/api/message-targeted"
                    val reqBuilder = Request.Builder().url(url).post(body)
                    if (settings.token.isNotBlank()) {
                        reqBuilder.header("Authorization", "Bearer ${settings.token}")
                    }
                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.isSuccessful) ok = true
                    }
                    if (ok) break
                } catch (_: Exception) {}
                if (!ok && attempt < maxAttempts) Thread.sleep(1000L * attempt)
            }
            if (!ok) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    val idx = idToIndex[localId]
                    if (idx != null && idx < messages.size && messages[idx].messageId == localId) {
                        messages[idx] = messages[idx].copy(sendFailed = true)
                    }
                }
            }
            if (isSessionCmd) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    isSwitchingSession.value = false
                }
            }
        }
    }

    fun retryMessage(index: Int) {
        val msg = messages.getOrNull(index) ?: return
        if (!msg.sendFailed) return
        // Clear failed state
        messages[index] = msg.copy(sendFailed = false)
        // Re-send the text
        val text = msg.text
        val targetSession = msg.session
        val localId = msg.messageId
        val trimmedText = text.trim()
        val clientRequestId = "android-retry:${System.currentTimeMillis()}:$localId"
        val isCommandLike = trimmedText.startsWith("/") || trimmedText.startsWith("!")
        val maxAttempts = if (isCommandLike) 1 else 3
        sendExecutor.submit {
            var ok = false
            for (attempt in 1..maxAttempts) {
                try {
                    val json = JSONObject()
                        .put("text", trimmedText)
                        .put("session", targetSession)
                        .put("client_request_id", clientRequestId)
                        .toString()
                    val body = json.toRequestBody("application/json".toMediaType())
                    val url = "http://${settings.host}:${settings.port}/api/message-targeted"
                    val reqBuilder = Request.Builder().url(url).post(body)
                    if (settings.token.isNotBlank()) {
                        reqBuilder.header("Authorization", "Bearer ${settings.token}")
                    }
                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.isSuccessful) ok = true
                    }
                    if (ok) break
                } catch (_: Exception) {}
                if (!ok && attempt < maxAttempts) Thread.sleep(1000L * attempt)
            }
            if (!ok) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    val idx = idToIndex[localId]
                    if (idx != null && idx < messages.size && messages[idx].messageId == localId) {
                        messages[idx] = messages[idx].copy(sendFailed = true)
                    }
                }
            }
        }
    }

    /** Hide one question from the bar without answering it. Its buttons stay on the message. */
    fun dismissPendingAction(messageId: Int) {
        settings.dismissAction(messageId)
        unqueuePendingAction(messageId)
    }

    fun pressButton(messageId: Int, button: InlineButton) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post {
            unqueuePendingAction(messageId)
            val idx = idToIndex[messageId]
            if (idx != null && idx < messages.size && messages[idx].messageId == messageId) {
                val cleared = messages[idx].copy(buttons = emptyList())
                messages[idx] = cleared
                // Update DB
                viewModelScope.launch(Dispatchers.IO) {
                    dao.upsertByMessageId(cleared.toEntity())
                }
            } else {
                // Answered from the bar while its message is not loaded (another session, or
                // older than the loaded page): clear the stored buttons so a DB sync can't requeue it.
                viewModelScope.launch(Dispatchers.IO) { dao.clearButtons(messageId) }
            }
        }
        postCallback(messageId, button.callbackData)
    }

    private fun postCallback(messageId: Int, callbackData: String) {
        sendExecutor.submit {
            try {
                val json = JSONObject()
                    .put("data", callbackData)
                    .put("message_id", messageId)
                    .put("chat_id", 0)
                    .toString()
                val body = json.toRequestBody("application/json".toMediaType())
                val url = "http://${settings.host}:${settings.port}/api/callback"
                val reqBuilder = Request.Builder().url(url).post(body)
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { /* ignore */ }
            } catch (_: Exception) {}
        }
    }

    // --- File download ---

    fun downloadFile(index: Int) {
        val msg = messages.getOrNull(index) ?: return
        if (msg.downloadPath.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val encodedPath = java.net.URLEncoder.encode(msg.downloadPath, "UTF-8")
                val url = "http://${settings.host}:${settings.port}/api/download?path=$encodedPath"
                val reqBuilder = Request.Builder().url(url).get()
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful) {
                        withContext(Dispatchers.Main) {
                            if (index < messages.size && messages[index].messageId == msg.messageId) {
                                messages[index] = msg.copy(text = msg.text + "\n_Download failed_")
                            }
                        }
                        return@use
                    }
                    val contentValues = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Downloads.DISPLAY_NAME, msg.fileName)
                        put(android.provider.MediaStore.Downloads.MIME_TYPE, msg.mimeType.ifBlank { "application/octet-stream" })
                    }
                    val resolver = getApplication<Application>().contentResolver
                    val uri = resolver.insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues
                    ) ?: return@use
                    resolver.openOutputStream(uri)?.use { out ->
                        response.body?.byteStream()?.copyTo(out)
                    }
                    val updated = msg.copy(localFilePath = uri.toString())
                    withContext(Dispatchers.Main) {
                        if (index < messages.size && messages[index].messageId == msg.messageId) {
                            messages[index] = updated
                        }
                    }
                    dao.upsertByMessageId(updated.toEntity())
                }
            } catch (e: Exception) {
                Log.e("VM", "Download failed: ${e.message}", e)
            }
        }
    }

    // --- Search ---

    fun search(query: String) {
        searchQuery.value = query
        if (query.isBlank()) {
            searchResults.clear()
            isSearching.value = false
            return
        }
        isSearching.value = true
        searchOffset = 0
        viewModelScope.launch {
            val entities = withContext(Dispatchers.IO) { dao.search(query, SEARCH_PAGE_SIZE, 0) }
            searchResults.clear()
            searchResults.addAll(entities.map { it.toChatMessage() })
            searchOffset = entities.size
            searchHasMore.value = entities.size >= SEARCH_PAGE_SIZE
            isSearching.value = false
        }
    }

    fun searchMore() {
        if (isSearching.value || !searchHasMore.value) return
        val query = searchQuery.value
        if (query.isBlank()) return
        isSearching.value = true
        viewModelScope.launch {
            val entities = withContext(Dispatchers.IO) { dao.search(query, SEARCH_PAGE_SIZE, searchOffset) }
            searchResults.addAll(entities.map { it.toChatMessage() })
            searchOffset += entities.size
            searchHasMore.value = entities.size >= SEARCH_PAGE_SIZE
            isSearching.value = false
        }
    }

    fun clearSearch() {
        searchQuery.value = ""
        searchResults.clear()
        isSearching.value = false
        searchHasMore.value = false
    }

    // --- Sessions ---

    fun fetchSessions() {
        Thread {
            try {
                val url = "http://${settings.host}:${settings.port}/api/sessions/0"
                val reqBuilder = Request.Builder().url(url).get()
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@Thread
                    val json = JSONObject(resp.body?.string() ?: return@Thread)
                    val arr = json.optJSONArray("sessions") ?: return@Thread
                    val list = mutableListOf<SessionInfo>()
                    for (i in 0 until arr.length()) {
                        val s = arr.getJSONObject(i)
                        list.add(SessionInfo(
                            name = s.optString("name", ""),
                            busy = s.optBoolean("busy", false),
                            isActive = s.optBoolean("is_active", false),
                            lastCli = s.optString("last_cli", ""),
                            queueCount = s.optInt("queue_count", 0),
                            sessionId = s.optString("id", ""),
                        ))
                    }
                    val activeSession = list.firstOrNull { it.isActive }?.name
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        sessionList.clear()
                        sessionList.addAll(list)
                        if (!activeSession.isNullOrEmpty()) {
                            currentSession.value = activeSession
                        }
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    fun switchSession(name: String) {
        sendMessage("/switch $name")
    }

    fun fetchActiveTasks() {
        Thread {
            try {
                val url = "http://${settings.host}:${settings.port}/api/active-tasks/0"
                val reqBuilder = Request.Builder().url(url).get()
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@Thread
                    val json = JSONObject(resp.body?.string() ?: return@Thread)
                    val arr = json.optJSONArray("tasks") ?: return@Thread
                    val tasks = mutableMapOf<String, ActiveTask>()
                    for (i in 0 until arr.length()) {
                        val t = arr.getJSONObject(i)
                        val session = t.optString("session", "")
                        if (session.isNotEmpty()) {
                            tasks[session] = ActiveTask(
                                mode = t.optString("mode", ""),
                                session = session,
                                task = t.optString("task", ""),
                                phase = t.optString("phase", ""),
                                step = t.optInt("step", 0),
                                started = t.optLong("started", 0),
                                paused = t.optBoolean("paused", false)
                            )
                        }
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        // Merge instead of clear+putAll to avoid overwriting
                        // more-recent WS updates that arrived during the HTTP call
                        val stale = activeTasks.keys - tasks.keys
                        stale.forEach { activeTasks.remove(it) }
                        activeTasks.putAll(tasks)
                        // Derive isBotBusy from active tasks for the session being viewed
                        val viewing = effectiveSession
                        isBotBusy.value = viewing.isNotEmpty() && tasks.containsKey(viewing)
                    }
                }
            } catch (e: Exception) {
                Log.w("ChatVM", "fetchActiveTasks failed: ${e.message}")
            }
        }.start()
    }

    fun fetchGoals() {
        Thread {
            try {
                val url = "http://${settings.host}:${settings.port}/api/goals/0"
                val reqBuilder = Request.Builder().url(url).get()
                if (settings.token.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${settings.token}")
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@Thread
                    val json = JSONObject(resp.body?.string() ?: return@Thread)
                    val arr = json.optJSONArray("goals") ?: return@Thread
                    val parsed = mutableListOf<GoalSummary>()
                    for (i in 0 until arr.length()) {
                        val g = arr.getJSONObject(i)
                        val ms = g.optJSONArray("milestones")
                        val milestones = mutableListOf<GoalMilestone>()
                        if (ms != null) {
                            for (j in 0 until ms.length()) {
                                val m = ms.getJSONObject(j)
                                val criteria = mutableListOf<String>()
                                val ca = m.optJSONArray("acceptance_criteria")
                                if (ca != null) for (k in 0 until ca.length()) criteria.add(ca.getString(k))
                                milestones.add(GoalMilestone(
                                    id = m.optString("id", ""),
                                    title = m.optString("title", ""),
                                    status = m.optString("status", "pending"),
                                    order = m.optInt("order", 0),
                                    attempts = m.optInt("attempts", 0),
                                    acceptanceCriteria = criteria
                                ))
                            }
                        }
                        parsed.add(GoalSummary(
                            id = g.optString("id", ""),
                            title = g.optString("title", ""),
                            status = g.optString("status", ""),
                            session = g.optString("session", ""),
                            milestonesTotal = g.optInt("milestones_total", milestones.size),
                            milestonesDone = g.optInt("milestones_done", 0),
                            currentIteration = g.optInt("current_iteration", 0),
                            learningsCount = g.optInt("learnings_count", 0),
                            createdAt = g.optString("created_at", ""),
                            milestones = milestones,
                            isRunning = g.optBoolean("is_running", false),
                            isPaused = g.optBoolean("is_paused", false),
                        ))
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        goals.clear()
                        goals.addAll(parsed)
                    }
                }
            } catch (e: Exception) {
                Log.w("ChatVM", "fetchGoals failed: ${e.message}")
            }
        }.start()
    }

    fun pauseGoal(goalId: String) {
        // Optimistic update
        val idx = goals.indexOfFirst { it.id == goalId }
        if (idx >= 0) goals[idx] = goals[idx].copy(isPaused = true, status = "paused")
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/goal/$goalId/pause"
                val body = "{}".toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).post(body)
                if (settings.token.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${settings.token}")
                httpClient.newCall(reqBuilder.build()).execute().close()
            } catch (e: Exception) {
                Log.w("ChatVM", "pauseGoal failed: ${e.message}")
            }
        }
    }

    fun resumeGoal(goalId: String) {
        val idx = goals.indexOfFirst { it.id == goalId }
        if (idx >= 0) goals[idx] = goals[idx].copy(isPaused = false, status = "active", isRunning = true)
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/goal/$goalId/resume"
                val body = "{}".toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).post(body)
                if (settings.token.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${settings.token}")
                httpClient.newCall(reqBuilder.build()).execute().close()
            } catch (e: Exception) {
                Log.w("ChatVM", "resumeGoal failed: ${e.message}")
            }
        }
    }

    fun cancelGoal(goalId: String) {
        goals.removeAll { it.id == goalId }
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/goal/$goalId/cancel"
                val body = "{}".toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).post(body)
                if (settings.token.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${settings.token}")
                httpClient.newCall(reqBuilder.build()).execute().close()
            } catch (e: Exception) {
                Log.w("ChatVM", "cancelGoal failed: ${e.message}")
            }
        }
    }

    fun deleteGoal(goalId: String) {
        goals.removeAll { it.id == goalId }
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/goal/$goalId"
                val reqBuilder = Request.Builder().url(url).delete()
                if (settings.token.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${settings.token}")
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w("ChatVM", "deleteGoal failed: HTTP ${resp.code}")
                        fetchGoals()
                    }
                }
            } catch (e: Exception) {
                Log.w("ChatVM", "deleteGoal failed: ${e.message}")
                fetchGoals()
            }
        }
    }

    fun cancelTask(sessionName: String) {
        // Optimistic removal for immediate UI feedback
        activeTasks.remove(sessionName)
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/cancel-task"
                val json = JSONObject().put("session", sessionName).toString()
                val body = json.toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).post(body)
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { /* ignore */ }
            } catch (e: Exception) {
                Log.w("ChatVM", "cancelTask failed: ${e.message}")
            }
        }
    }

    fun pauseTask(sessionName: String) {
        // Optimistic update
        activeTasks[sessionName]?.let { activeTasks[sessionName] = it.copy(paused = true) }
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/pause-task"
                val json = JSONObject().put("session", sessionName).toString()
                val body = json.toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).post(body)
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { /* ignore */ }
            } catch (e: Exception) {
                Log.w("ChatVM", "pauseTask failed: ${e.message}")
            }
        }
    }

    fun resumeTask(sessionName: String) {
        // Optimistic update
        activeTasks[sessionName]?.let { activeTasks[sessionName] = it.copy(paused = false) }
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/resume-task"
                val json = JSONObject().put("session", sessionName).toString()
                val body = json.toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).post(body)
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { /* ignore */ }
            } catch (e: Exception) {
                Log.w("ChatVM", "resumeTask failed: ${e.message}")
            }
        }
    }

    val monitors = MonitorController(viewModelScope, httpClient) {
        Request.Builder().url("http://${settings.host}:${settings.port}/api/monitors/0").apply {
            if (settings.token.isNotBlank()) header("Authorization", "Bearer ${settings.token}")
        }
    }

    // --- Scheduled tasks ---

    fun fetchScheduledTasks() {
        Thread {
            try {
                val url = "http://${settings.host}:${settings.port}/api/scheduled-tasks/0"
                val reqBuilder = Request.Builder().url(url).get()
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@Thread
                    val arr = JSONArray(resp.body?.string() ?: return@Thread)
                    val tasks = mutableListOf<ScheduledTask>()
                    for (i in 0 until arr.length()) {
                        val t = arr.getJSONObject(i)
                        tasks.add(ScheduledTask(
                            id = t.optString("id"),
                            cwd = t.optString("cwd", ""),
                            prompt = t.optString("prompt"),
                            scheduleType = t.optString("schedule_type"),
                            cronExpr = if (t.has("cron_expr") && !t.isNull("cron_expr")) t.optString("cron_expr") else null,
                            runAt = if (t.has("run_at") && !t.isNull("run_at")) t.optString("run_at") else null,
                            enabled = t.optBoolean("enabled", true),
                            nextRun = if (t.has("next_run") && !t.isNull("next_run")) t.optLong("next_run") else null,
                            lastRun = if (t.has("last_run") && !t.isNull("last_run")) t.optLong("last_run") else null,
                            lastResult = if (t.has("last_result") && !t.isNull("last_result")) t.optString("last_result") else null,
                            runCount = t.optInt("run_count", 0),
                        ))
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        scheduledTasks.clear()
                        scheduledTasks.addAll(tasks)
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    // Queue management
    data class QueueItem(val index: Int, val text: String)
    val queueItems = mutableStateListOf<QueueItem>()
    val queueSessionId = mutableStateOf("")

    fun fetchQueue(sessionId: String) {
        queueSessionId.value = sessionId
        Thread {
            try {
                val url = "http://${settings.host}:${settings.port}/api/queue/$sessionId"
                val reqBuilder = Request.Builder().url(url).get()
                if (settings.token.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${settings.token}")
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@Thread
                    val obj = JSONObject(resp.body?.string() ?: return@Thread)
                    val arr = obj.getJSONArray("queue")
                    val items = mutableListOf<QueueItem>()
                    for (i in 0 until arr.length()) {
                        val q = arr.getJSONObject(i)
                        items.add(QueueItem(q.optInt("index"), q.optString("text")))
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        queueItems.clear()
                        queueItems.addAll(items)
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    fun editQueueItem(sessionId: String, index: Int, newText: String) {
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/queue/$sessionId/$index"
                val body = JSONObject().put("text", newText).toString()
                    .toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).put(body)
                if (settings.token.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${settings.token}")
                httpClient.newCall(reqBuilder.build()).execute().use { /* ignore */ }
                fetchQueue(sessionId)
                fetchLocalSessions()
            } catch (_: Exception) {}
        }
    }

    fun deleteQueueItem(sessionId: String, index: Int) {
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/queue/$sessionId/$index"
                val reqBuilder = Request.Builder().url(url).delete()
                if (settings.token.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${settings.token}")
                httpClient.newCall(reqBuilder.build()).execute().use { /* ignore */ }
                fetchQueue(sessionId)
                fetchLocalSessions()
            } catch (_: Exception) {}
        }
    }

    fun createScheduledTask(
        sessionName: String, prompt: String, scheduleType: String,
        cronExpr: String?, runAt: String?,
    ) {
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/schedule-task"
                val json = JSONObject().apply {
                    put("session_name", sessionName)
                    put("prompt", prompt)
                    put("schedule_type", scheduleType)
                    if (cronExpr != null) put("cron_expr", cronExpr)
                    if (runAt != null) put("run_at", runAt)
                }.toString()
                val body = json.toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).post(body)
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { /* re-fetch will come via WS */ }
            } catch (e: Exception) {
                Log.w("ChatVM", "createScheduledTask failed: ${e.message}")
            }
        }
    }

    fun toggleScheduledTask(taskId: String, enabled: Boolean) {
        // Optimistic update
        val idx = scheduledTasks.indexOfFirst { it.id == taskId }
        if (idx >= 0) scheduledTasks[idx] = scheduledTasks[idx].copy(enabled = enabled)
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/schedule-task/$taskId"
                val json = JSONObject().put("enabled", enabled).toString()
                val body = json.toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).put(body)
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { /* ignore */ }
            } catch (e: Exception) {
                Log.w("ChatVM", "toggleScheduledTask failed: ${e.message}")
            }
        }
    }

    fun updateScheduledTask(taskId: String, prompt: String?, cronExpr: String?, runAt: String?) {
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/schedule-task/$taskId"
                val json = JSONObject().apply {
                    if (prompt != null) put("prompt", prompt)
                    if (cronExpr != null) put("cron_expr", cronExpr)
                    if (runAt != null) put("run_at", runAt)
                }.toString()
                val body = json.toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).put(body)
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { /* WS will refresh */ }
            } catch (e: Exception) {
                Log.w("ChatVM", "updateScheduledTask failed: ${e.message}")
            }
        }
        // Re-fetch to get server-computed next_run
        fetchScheduledTasks()
    }

    fun triggerScheduledTask(taskId: String) {
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/schedule-task/$taskId/trigger"
                val body = "".toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).post(body)
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { /* WS will update state */ }
            } catch (e: Exception) {
                Log.w("ChatVM", "triggerScheduledTask failed: ${e.message}")
            }
        }
    }

    fun deleteScheduledTask(taskId: String) {
        // Optimistic removal
        scheduledTasks.removeAll { it.id == taskId }
        sendExecutor.submit {
            try {
                val url = "http://${settings.host}:${settings.port}/api/schedule-task/$taskId"
                val reqBuilder = Request.Builder().url(url).delete()
                if (settings.token.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { /* ignore */ }
            } catch (e: Exception) {
                Log.w("ChatVM", "deleteScheduledTask failed: ${e.message}")
            }
        }
    }

    private fun sessionNotificationTag(session: String): String {
        val key = session.ifBlank { "default" }.trim()
        return "claudebot.session.$key"
    }

    private fun notifyIfBackgrounded(
        text: String,
        session: String,
        eventType: String,
        buttons: List<List<InlineButton>> = emptyList(),
        messageId: Int = 0,
        isReplay: Boolean = false,
    ) {
        if (isInForeground || isReplay) return
        if (!settings.shouldNotifyEvent(session, messageId, eventType)) return
        val app = getApplication<Application>()
        val tapIntent = Intent(app, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tapPending = PendingIntent.getActivity(
            app, 0, tapIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val hasButtons = eventType == NOTIFY_EVENT_ACTIONABLE && buttons.flatten().isNotEmpty()
        if (hasButtons && postQuestionSummary(app, pendingActions.map { it.session }, tapPending)) return
        // Show full text for actionable messages (plan approval etc), truncate otherwise
        val preview = if (hasButtons) text else if (text.length > 120) text.take(120) + "..." else text
        val title = if (hasButtons) "Action Required" else session.ifEmpty { "Claude Bot" }
        val sessionTag = sessionNotificationTag(session)

        val builder = Notification.Builder(app, MSG_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(if (hasButtons) session.ifEmpty { "Claude Bot" } else preview)
            .setStyle(Notification.BigTextStyle().bigText(preview))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(tapPending)
            .setGroup(sessionTag)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)

        // Add button actions (flatten rows, max 3 per Android limit)
        var requestCode = 200
        for (btn in buttons.flatten().take(3)) {
            val actionIntent = Intent(app, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_CALLBACK
                putExtra(NotificationActionReceiver.EXTRA_CALLBACK_DATA, btn.callbackData)
                putExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID, messageId)
                putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, MSG_NOTIFICATION_ID)
                putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_TAG, sessionTag)
            }
            val actionPending = PendingIntent.getBroadcast(
                app, requestCode++, actionIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(Notification.Action.Builder(null, btn.text, actionPending).build())
        }

        app.getSystemService(NotificationManager::class.java)
            .notify(sessionTag, MSG_NOTIFICATION_ID, builder.build())
    }

    /** No-op — foreground service removed to avoid ForegroundServiceDidNotStartInTimeException. */
    @Suppress("UNUSED_PARAMETER")
    private fun updateKeepAlive(busy: Boolean) { /* no-op */ }

    // --- WS message handling ---

    private fun handleWsMessage(msg: WsMessage) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post {
            when (msg.type) {
                "stream" -> handleStreamEvent(msg)
                "message" -> {
                    val mid = msg.messageId ?: 0
                    // Skip legacy "message" events for stream-tracked messages
                    // (the initial "Thinking..." and continuation messages)
                    if (mid > 0 && mid in streamingMessageIds) return@post
                    // Skip if we already have this message in memory (replay dedup)
                    if (mid > 0 && findMessageIndex(mid) != null) return@post
                    // Skip if this replayed message is already persisted but not currently loaded.
                    if (mid > 0 && msg.isReplay && mid in persistedMessageIds) return@post
                    if (mid > 0 && mid in pendingIncomingMessageIds) return@post

                    val chatMsg = ChatMessage(
                        messageId = mid,
                        text = msg.text,
                        isFromBot = true,
                        session = msg.session,
                        isReplay = msg.isReplay,
                        timestamp = msg.createdOrNow,
                        buttons = msg.buttons
                    )

                    val showInUi = matchesSessionFilter(msg.session)
                    if (showInUi) {
                        val idx = messages.size
                        messages.add(chatMsg)
                        if (mid > 0) idToIndex[mid] = idx
                        scrollTrigger.value++
                    }
                    if (mid > 0) {
                        persistedMessageIds.add(mid)
                        pendingIncomingMessageIds.add(mid)
                    }
                    val actionable = msg.buttons.flatten().isNotEmpty()
                    if (actionable && mid > 0) {
                        // Queue it even when another session is in view; the bar counts those.
                        setPendingActions(PendingActions.add(pendingActions,
                            PendingAction(msg.text, msg.buttons, mid, msg.session, chatMsg.timestamp)))
                        fetchQuestionForms()
                    }
                    if (actionable && showInUi) {
                        notifyIfBackgrounded(
                            text = msg.text,
                            session = msg.session,
                            eventType = NOTIFY_EVENT_ACTIONABLE,
                            buttons = msg.buttons,
                            messageId = mid,
                            isReplay = msg.isReplay
                        )
                    }
                    if (msg.session.isNotEmpty() && msg.session !in availableSessions) {
                        availableSessions.add(msg.session)
                    }
                    viewModelScope.launch(Dispatchers.IO) {
                        try {
                            if (mid > 0) {
                                dao.upsertByMessageId(chatMsg.toEntity())
                            } else {
                                dao.insert(chatMsg.toEntity())
                            }
                            if (showInUi) dbOffset++
                        } finally {
                            if (mid > 0) {
                                withContext(Dispatchers.Main) { pendingIncomingMessageIds.remove(mid) }
                            }
                        }
                    }
                }
                "status" -> {
                    // Only show busy/cancel for the session being viewed
                    val isCurrentSession = msg.session.isEmpty() || msg.session == effectiveSession
                    if (msg.mode == "busy") {
                        if (isCurrentSession) {
                            isBotBusy.value = msg.active
                        }
                        updateKeepAlive(msg.active)
                        // Refresh MC data so CLI runs (Claude/Codex/Gemini) appear
                        fetchActiveTasks()
                    } else {
                        if (isCurrentSession) {
                            taskStatus.value = TaskStatus(
                                mode = msg.mode,
                                phase = msg.phase,
                                step = msg.step,
                                active = msg.active
                            )
                            isBotBusy.value = msg.active
                        }
                        updateKeepAlive(msg.active)
                        // Update Mission Control map
                        val sessionName = msg.session
                        if (sessionName.isNotEmpty() && msg.mode in setOf("omni", "justdoit", "deepreview", "ralph", "goal")) {
                            if (msg.active) {
                                val existing = activeTasks[sessionName]
                                activeTasks[sessionName] = ActiveTask(
                                    mode = msg.mode,
                                    session = sessionName,
                                    task = msg.task.ifEmpty { existing?.task ?: "" },
                                    phase = msg.phase,
                                    step = msg.step,
                                    started = if (msg.started > 0) msg.started else (existing?.started ?: 0),
                                    paused = msg.paused
                                )
                            } else {
                                activeTasks.remove(sessionName)
                            }
                        }
                    }
                }
                "active_session" -> {
                    if (msg.session.isNotEmpty()) {
                        currentSession.value = msg.session
                        // Follow the switch in the view too. This event only fires on an explicit
                        // user action — /new, /switch, or the session picker — and sends go to
                        // `sessionFilter ?: currentSession`, so leaving a stale filter in place
                        // means the message the user types next still goes to the session they
                        // just moved away from. Never widens a filter to "All"; only repoints it.
                        val filter = sessionFilter.value
                        if (filter != null && filter != msg.session) {
                            setSessionFilter(msg.session)
                        }
                    }
                }
                "schedule" -> {
                    fetchScheduledTasks()
                }
                "goal" -> {
                    // Update goal state from WS events
                    when (msg.goalEvent) {
                        "started" -> {
                            val idx = goals.indexOfFirst { it.id == msg.goalId }
                            if (idx >= 0) {
                                goals[idx] = goals[idx].copy(
                                    status = "active", isRunning = true, isPaused = false,
                                    title = msg.goalTitle.ifEmpty { goals[idx].title },
                                    milestonesTotal = if (msg.milestonesTotal > 0) msg.milestonesTotal else goals[idx].milestonesTotal,
                                    milestonesDone = msg.milestonesDone,
                                )
                            } else {
                                fetchGoals()
                            }
                        }
                        "milestone_completed" -> {
                            val idx = goals.indexOfFirst { it.id == msg.goalId }
                            if (idx >= 0) {
                                goals[idx] = goals[idx].copy(
                                    milestonesDone = msg.milestonesDone,
                                    milestonesTotal = if (msg.milestonesTotal > 0) msg.milestonesTotal else goals[idx].milestonesTotal,
                                    currentIteration = msg.iteration,
                                )
                            }
                        }
                        "iteration" -> {
                            val idx = goals.indexOfFirst { it.id == msg.goalId }
                            if (idx >= 0) {
                                goals[idx] = goals[idx].copy(currentIteration = msg.iteration)
                            }
                        }
                        "completed" -> {
                            val idx = goals.indexOfFirst { it.id == msg.goalId }
                            if (idx >= 0) {
                                goals[idx] = goals[idx].copy(
                                    status = "completed", isRunning = false, isPaused = false
                                )
                            }
                        }
                        "paused" -> {
                            val idx = goals.indexOfFirst { it.id == msg.goalId }
                            if (idx >= 0) {
                                goals[idx] = goals[idx].copy(status = "paused", isPaused = true)
                            }
                        }
                        "cancelled", "failed" -> {
                            val idx = goals.indexOfFirst { it.id == msg.goalId }
                            if (idx >= 0) {
                                goals[idx] = goals[idx].copy(
                                    status = if (msg.goalEvent == "cancelled") "abandoned" else "failed",
                                    isRunning = false, isPaused = false
                                )
                            }
                        }
                        "replan" -> {
                            val idx = goals.indexOfFirst { it.id == msg.goalId }
                            if (idx >= 0) {
                                goals[idx] = goals[idx].copy(
                                    milestonesTotal = if (msg.milestonesTotal > 0) msg.milestonesTotal else goals[idx].milestonesTotal
                                )
                            }
                        }
                        else -> fetchGoals()
                    }
                }
                "awaiting_answer" -> {
                    if (msg.active && msg.session.isNotEmpty()) {
                        awaitingAnswers[msg.session] = AwaitingAnswer(
                            msg.session, msg.question, msg.cancelData, msg.cancelLabel,
                            msg.messageId ?: 0, msg.expiresAt)
                    } else {
                        awaitingAnswers.remove(msg.session)
                    }
                }
                "reply_markup" -> {
                    val mid = msg.messageId ?: return@post
                    if (msg.buttons.isEmpty()) {
                        unqueuePendingAction(mid)
                        findMessageIndex(mid)?.let { idx ->
                            messages[idx] = messages[idx].copy(buttons = emptyList())
                        }
                        viewModelScope.launch {
                            // A fast answer/resolution can arrive before the question's insert.
                            while (mid in pendingIncomingMessageIds) delay(20)
                            withContext(Dispatchers.IO) { dao.clearButtons(mid) }
                        }
                    }
                }
                "edit" -> {
                    val mid = msg.messageId ?: return@post
                    // Skip legacy "edit" events for stream-tracked or finalized messages.
                    // Finalized messages got their authoritative text from the "done" event;
                    // a subsequent edit (e.g. TG final chunk with file ops) would overwrite it.
                    if (mid in streamingMessageIds || mid in finalizedMessageIds) return@post
                    val idx = findMessageIndex(mid)
                    if (idx != null) {
                        val updated = messages[idx].copy(
                            text = msg.text,
                            session = msg.session.ifEmpty { messages[idx].session },
                            isReplay = messages[idx].isReplay || msg.isReplay
                        )
                        messages[idx] = updated
                        if (idx == messages.lastIndex) scrollTrigger.value++
                        viewModelScope.launch(Dispatchers.IO) {
                            dao.upsertByMessageId(updated.toEntity())
                        }
                    } else {
                        // Replayed edit for an older, non-loaded message: keep DB as source of truth.
                        if (msg.isReplay && mid in persistedMessageIds) return@post

                        val chatMsg = ChatMessage(
                            messageId = mid,
                            text = msg.text,
                            isFromBot = true,
                            session = msg.session,
                            isReplay = msg.isReplay,
                            timestamp = msg.createdOrNow
                        )
                        persistedMessageIds.add(mid)
                        val editShowInUi = matchesSessionFilter(msg.session)
                        if (editShowInUi) {
                            val newIdx = messages.size
                            messages.add(chatMsg)
                            idToIndex[mid] = newIdx
                            scrollTrigger.value++
                        }
                        viewModelScope.launch(Dispatchers.IO) {
                            dao.upsertByMessageId(chatMsg.toEntity())
                            if (editShowInUi) dbOffset++
                        }
                    }
                }
                "file" -> {
                    val displayText = if (msg.isImage) {
                        "\uD83D\uDDBC ${msg.fileName}"
                    } else {
                        "\uD83D\uDCC4 ${msg.fileName} (${formatFileSize(msg.fileSize)})"
                    }
                    val chatMsg = ChatMessage(
                        messageId = localIdCounter--,
                        text = displayText,
                        isFromBot = true,
                        session = msg.session,
                        isReplay = msg.isReplay,
                        timestamp = msg.createdOrNow,
                        fileName = msg.fileName,
                        fileSize = msg.fileSize,
                        mimeType = msg.mimeType,
                        isImage = msg.isImage,
                        downloadPath = msg.downloadPath
                    )
                    if (matchesSessionFilter(msg.session)) {
                        messages.add(chatMsg)
                        scrollTrigger.value++
                    }
                    if (msg.session.isNotEmpty() && msg.session !in availableSessions) {
                        availableSessions.add(msg.session)
                    }
                    viewModelScope.launch(Dispatchers.IO) {
                        dao.insert(chatMsg.toEntity())
                        dbOffset++
                    }
                }
            }
        }
    }

    private fun handleStreamEvent(msg: WsMessage) {
        val mid = msg.messageId ?: return
        // Any event is proof the stream is alive; silence past STREAM_STALE_AFTER_MS is what marks
        // it abandoned. Tool events count — a long turn can go minutes between text deltas.
        if (msg.op != "done") lastStreamActivity[mid] = System.currentTimeMillis()
        when (msg.op) {
            "start" -> {
                // Mark this message for stream-based updates (skip legacy edit events)
                streamingMessageIds.add(mid)
                val existing = findMessageIndex(mid)
                if (existing != null) {
                    if (messages[existing].text.contains("———")) {
                        streamingMessageIds.remove(mid)
                        lastStreamActivity.remove(mid)
                        return  // Already finalized, skip
                    }
                    messages[existing] = messages[existing].copy(
                        text = "",
                        isReplay = messages[existing].isReplay || msg.isReplay
                    )
                    if (existing == messages.lastIndex) scrollTrigger.value++
                    return
                }

                // Already finalized from earlier replay/session; do not resurrect.
                if (msg.isReplay && mid in finalizedMessageIds) {
                    streamingMessageIds.remove(mid)
                    lastStreamActivity.remove(mid)
                    return
                }

                // New stream message
                val chatMsg = ChatMessage(
                    messageId = mid, text = "", isFromBot = true,
                    session = msg.session, isReplay = msg.isReplay, timestamp = msg.createdOrNow
                )
                persistedMessageIds.add(mid)
                if (msg.session.isNotEmpty() && msg.session !in availableSessions) {
                    availableSessions.add(msg.session)
                }
                if (matchesSessionFilter(msg.session)) {
                    val idx = messages.size
                    messages.add(chatMsg)
                    idToIndex[mid] = idx
                    scrollTrigger.value++
                } else {
                    // Hidden by the filter — track it so switching to this session shows the whole
                    // message rather than whatever arrived after the switch.
                    offscreenStreams[mid] = OffscreenStream(
                        msg.session, chatMsg.timestamp, msg.isReplay
                    )
                }
                viewModelScope.launch(Dispatchers.IO) {
                    dao.upsertByMessageId(chatMsg.toEntity())
                }
                lastStreamPersist[mid] = System.currentTimeMillis()
            }
            "skip" -> {
                // Server tells us to ignore this message ID (TG continuation message)
                streamingMessageIds.add(mid)
            }
            "append" -> {
                // If we missed the "start" (e.g. reconnect mid-stream), create the message
                var idx = findMessageIndex(mid)
                if (mid !in streamingMessageIds) {
                    streamingMessageIds.add(mid)
                }
                if (idx == null) {
                    // Replayed append for a finalized message we already have in DB: ignore.
                    if (msg.isReplay && mid in finalizedMessageIds) return
                    // Filtered-out session: keep accumulating off-screen instead of dropping the
                    // text. Returning here left the DB row on its empty "start" value, so switching
                    // to this session mid-stream lost everything generated before the switch.
                    if (!matchesSessionFilter(msg.session)) {
                        val cur = offscreenStreams.getOrPut(mid) {
                            OffscreenStream(msg.session, msg.createdOrNow, msg.isReplay)
                        }
                        cur.text.append(msg.text)          // O(delta), not O(total)
                        val nowOff = System.currentTimeMillis()
                        if (nowOff - (lastStreamPersist[mid] ?: 0L) >= STREAM_PERSIST_INTERVAL_MS) {
                            lastStreamPersist[mid] = nowOff
                            // Materialise once per throttle window, and only for the DB write.
                            val snapshot = cur.toChatMessage(mid)
                            viewModelScope.launch(Dispatchers.IO) {
                                dao.upsertByMessageId(snapshot.toEntity())
                            }
                        }
                        return
                    }
                    val chatMsg = ChatMessage(
                        messageId = mid, text = "", isFromBot = true,
                        session = msg.session, isReplay = msg.isReplay, timestamp = msg.createdOrNow
                    )
                    val newIdx = messages.size
                    messages.add(chatMsg)
                    idToIndex[mid] = newIdx
                    persistedMessageIds.add(mid)
                    // Persist new entry immediately
                    viewModelScope.launch(Dispatchers.IO) { dao.upsertByMessageId(chatMsg.toEntity()) }
                    lastStreamPersist[mid] = System.currentTimeMillis()
                    idx = newIdx
                }
                val appendIdx = idx
                if (messages[appendIdx].text.contains("———")) {
                    // Terminal text is authoritative; ignore late append replay/update.
                    streamingMessageIds.remove(mid)
                    lastStreamPersist.remove(mid)
                    lastStreamActivity.remove(mid)
                    finalizedMessageIds.add(mid)
                    return
                }
                // Strip tool status block if present before appending text
                val currentText = stripToolStatus(messages[appendIdx].text)
                val newText = currentText + msg.text
                messages[appendIdx] = messages[appendIdx].copy(
                    text = newText,
                    isReplay = messages[appendIdx].isReplay || msg.isReplay
                )
                if (appendIdx == messages.lastIndex) scrollTrigger.value++
                // Debounced DB persist — save accumulated text every 2s
                val now = System.currentTimeMillis()
                val lastPersist = lastStreamPersist[mid] ?: 0L
                if (now - lastPersist >= STREAM_PERSIST_INTERVAL_MS) {
                    lastStreamPersist[mid] = now
                    val session = messages[appendIdx].session
                    val timestamp = messages[appendIdx].timestamp
                    viewModelScope.launch(Dispatchers.IO) {
                        dao.upsertByMessageId(
                            MessageEntity(
                                messageId = mid, text = newText, isFromBot = true,
                                session = session, timestamp = timestamp
                            )
                        )
                    }
                }
            }
            "tool" -> {
                val idx = findMessageIndex(mid)
                if (idx != null) {
                    val currentText = stripToolStatus(messages[idx].text)
                    // Append tool status as a replaceable line (marked with zero-width space)
                    val toolLine = formatToolStatus(msg.tool, msg.path)
                    messages[idx] = messages[idx].copy(text = currentText + "\n" + toolLine + "\u200B")
                    if (idx == messages.lastIndex) scrollTrigger.value++
                }
            }
            "done" -> {
                streamingMessageIds.remove(mid)
                lastStreamPersist.remove(mid)
                lastStreamActivity.remove(mid)
                // The terminal event carries the authoritative full text, so any partial copy we
                // accumulated behind the filter is now redundant.
                offscreenStreams.remove(mid)
                val doneExisting = findMessageIndex(mid)
                // Skip if already finalized in memory (replay of completed message)
                if (doneExisting != null && messages[doneExisting].text.contains("———")) return
                val parsedChanges = msg.fileChanges.map { fc ->
                    FileChange(
                        type = fc["type"] ?: "",
                        path = fc["path"] ?: "",
                        old = fc["old"] ?: "",
                        new = fc["new"] ?: "",
                        content = fc["content"] ?: ""
                    )
                }
                val finalText = buildString {
                    append(msg.text)
                    append("\n\n———\n")
                    append(if (msg.cancelled) "⚠️ _cancelled_" else "✓ _complete_")
                }

                val idx = doneExisting
                if (idx != null) {
                    val updated = messages[idx].copy(
                        text = finalText,
                        session = msg.session.ifEmpty { messages[idx].session },
                        isReplay = messages[idx].isReplay || msg.isReplay,
                        fileChanges = parsedChanges,
                        timestamp = messages[idx].timestamp  // keep original creation time (set at stream start)
                    )
                    messages[idx] = updated
                    if (idx == messages.lastIndex) scrollTrigger.value++
                    notifyIfBackgrounded(
                        text = finalText,
                        session = updated.session,
                        eventType = NOTIFY_EVENT_TERMINAL,
                        messageId = mid,
                        isReplay = msg.isReplay
                    )
                    persistedMessageIds.add(mid)
                    finalizedMessageIds.add(mid)
                    viewModelScope.launch(Dispatchers.IO) {
                        dao.upsertByMessageId(updated.toEntity())
                    }
                } else {
                    // Replayed terminal event for an already finalized, non-loaded message.
                    if (msg.isReplay && mid in finalizedMessageIds) return

                    val chatMsg = ChatMessage(
                        messageId = mid,
                        text = finalText,
                        isFromBot = true,
                        session = msg.session,
                        isReplay = msg.isReplay,
                        timestamp = msg.createdOrNow,
                        fileChanges = parsedChanges
                    )
                    persistedMessageIds.add(mid)
                    finalizedMessageIds.add(mid)
                    if (msg.session.isNotEmpty() && msg.session !in availableSessions) {
                        availableSessions.add(msg.session)
                    }
                    if (matchesSessionFilter(msg.session)) {
                        val newIdx = messages.size
                        messages.add(chatMsg)
                        idToIndex[mid] = newIdx
                        scrollTrigger.value++
                    }
                    notifyIfBackgrounded(
                        text = finalText,
                        session = chatMsg.session,
                        eventType = NOTIFY_EVENT_TERMINAL,
                        messageId = mid,
                        isReplay = msg.isReplay
                    )
                    viewModelScope.launch(Dispatchers.IO) {
                        dao.upsertByMessageId(chatMsg.toEntity())
                    }
                }
            }
        }
    }

    /** Strip a tool status block (🔧/🔍 line + \u200B marker) from the end of text.
     *  Handles multi-line tool status by finding the \n before the tool emoji, not just
     *  the \n immediately before the \u200B marker. */
    private fun stripToolStatus(text: String): String {
        val markerIdx = text.lastIndexOf("\u200B")
        if (markerIdx < 0) return text
        // Find the tool emoji that starts the status block
        val toolStart = maxOf(
            text.lastIndexOf("\uD83D\uDD27", markerIdx),  // 🔧
            text.lastIndexOf("\uD83D\uDD0D", markerIdx)   // 🔍
        )
        if (toolStart >= 0) {
            // Remove from the newline before the emoji to the end
            val nlBefore = text.lastIndexOf('\n', toolStart - 1)
            return if (nlBefore >= 0) text.substring(0, nlBefore) else ""
        }
        // Fallback: remove from the newline before marker
        val lastNl = text.lastIndexOf('\n', markerIdx - 1)
        return if (lastNl >= 0) text.substring(0, lastNl) else ""
    }

    private fun formatToolStatus(tool: String, path: String): String {
        val cleanPath = path.replace('\n', ' ').replace('\r', ' ')
        val shortPath = if (cleanPath.length > 60) "..." + cleanPath.takeLast(57) else cleanPath
        return when (tool) {
            "bash" -> "\uD83D\uDD27 Running: `$shortPath`"
            "write" -> "\uD83D\uDD27 Writing: `$shortPath`"
            "edit" -> "\uD83D\uDD27 Editing: `$shortPath`"
            "read" -> "\uD83D\uDD27 Reading: `$shortPath`"
            "glob", "grep" -> "\uD83D\uDD0D Searching: `$shortPath`"
            else -> "\uD83D\uDD27 $tool: `$shortPath`"
        }
    }

    /** Validate fast map lookup and recover from stale indexes by linear fallback. */
    private fun findMessageIndex(messageId: Int): Int? {
        if (messageId == 0) return null
        val idx = idToIndex[messageId]
        if (idx != null && idx < messages.size && messages[idx].messageId == messageId) {
            return idx
        }
        val fallback = messages.indexOfLast { it.messageId == messageId }
        if (fallback >= 0) {
            idToIndex[messageId] = fallback
            return fallback
        }
        idToIndex.remove(messageId)
        return null
    }

    private fun rebuildIndex() {
        idToIndex.clear()
        messages.forEachIndexed { idx, msg ->
            if (msg.messageId != 0) idToIndex[msg.messageId] = idx
        }
    }

    override fun onCleared() {
        super.onCleared()
        wsManager.disconnect()
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
    }
}

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1024 -> "${bytes}B"
    bytes < 1024 * 1024 -> "${bytes / 1024}KB"
    else -> "${"%.1f".format(bytes / (1024.0 * 1024.0))}MB"
}

// --- Conversion helpers ---

private fun ChatMessage.toEntity() = MessageEntity(
    messageId = messageId,
    text = text,
    isFromBot = isFromBot,
    session = session,
    timestamp = timestamp,
    buttons = buttonsToJson(),
    fileName = fileName,
    fileSize = fileSize,
    mimeType = mimeType,
    downloadPath = downloadPath,
    localFilePath = localFilePath,
    fileChangesJson = fileChangesToJson()
)

fun ChatMessage.fileChangesToJson(): String {
    if (fileChanges.isEmpty()) return ""
    val arr = JSONArray()
    for (fc in fileChanges) {
        arr.put(JSONObject().apply {
            put("type", fc.type)
            put("path", fc.path)
            if (fc.old.isNotEmpty()) put("old", fc.old)
            if (fc.new.isNotEmpty()) put("new", fc.new)
            if (fc.content.isNotEmpty()) put("content", fc.content)
        })
    }
    return arr.toString()
}

fun ChatMessage.buttonsToJson(): String {
    if (buttons.isEmpty()) return ""
    val arr = JSONArray()
    for (row in buttons) {
        val rowArr = JSONArray()
        for (btn in row) {
            rowArr.put(JSONObject().put("text", btn.text).put("data", btn.callbackData))
        }
        arr.put(rowArr)
    }
    return arr.toString()
}

/** Unanswered questions older than this are not restored to the bar from the DB. */
internal const val PENDING_ACTION_MAX_AGE_MS = 3L * 24 * 60 * 60 * 1000

private fun MessageEntity.toChatMessage(): ChatMessage {
    val btns = if (buttons.isNotEmpty()) {
        try {
            val arr = JSONArray(buttons)
            (0 until arr.length()).map { r ->
                val row = arr.getJSONArray(r)
                (0 until row.length()).map { c ->
                    val obj = row.getJSONObject(c)
                    InlineButton(obj.optString("text", ""), obj.optString("data", ""))
                }
            }
        } catch (_: Exception) { emptyList() }
    } else emptyList()

    val fcs = if (fileChangesJson.isNotEmpty()) {
        try {
            val arr = JSONArray(fileChangesJson)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                FileChange(
                    type = obj.optString("type", ""),
                    path = obj.optString("path", ""),
                    old = obj.optString("old", ""),
                    new = obj.optString("new", ""),
                    content = obj.optString("content", "")
                )
            }
        } catch (_: Exception) { emptyList() }
    } else emptyList()

    return ChatMessage(
        messageId = messageId,
        text = text,
        isFromBot = isFromBot,
        session = session,
        timestamp = timestamp,
        buttons = btns,
        fileChanges = fcs,
        fileName = fileName,
        fileSize = fileSize,
        mimeType = mimeType,
        downloadPath = downloadPath,
        localFilePath = localFilePath
    )
}
