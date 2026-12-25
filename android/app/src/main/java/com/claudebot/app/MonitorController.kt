package com.claudebot.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class Monitor(
    val id: String,
    val name: String,
    val kind: String,
    val schedule: String,
    val state: String,
    val running: Boolean = false,
    val lastRun: Long? = null,
    val lastResult: String? = null,
    val nextRun: Long? = null,
    val startedAt: Long? = null,
) {
    val canControl get() = state in setOf("active", "paused", "failed")
    val active get() = state == "active"

    companion object {
        fun parse(json: JSONObject): Monitor {
            fun timestamp(key: String) = json.optLong(key).takeIf { it > 0 }
            val id = json.getString("id")
            val kind = json.getString("kind")
            require(id.matches(Regex("[a-zA-Z][a-zA-Z0-9_-]{0,95}")) && kind in setOf("timer", "pm2"))
            return Monitor(
                id, json.getString("name"), kind, json.getString("schedule"), json.getString("state"),
                json.optBoolean("running"), timestamp("last_run"),
                json.optString("last_result").takeIf { it == "success" || it == "failed" },
                timestamp("next_run"), timestamp("started_at")
            )
        }
    }
}

data class MonitorState(
    val items: List<Monitor> = emptyList(),
    val loading: Boolean = true,
    val changing: String? = null,
    val error: String? = null,
    val stale: Boolean = false,
)

/** Requests run in the view model so dismissing the sheet cannot interrupt a state change. */
class MonitorController(
    private val scope: CoroutineScope,
    client: OkHttpClient,
    private val request: () -> Request.Builder,
) {
    private val http = client.newBuilder().callTimeout(45, TimeUnit.SECONDS).build()
    var state by mutableStateOf(MonitorState())
        private set
    private var refreshing = false

    private class RequestError(val reason: String) : IOException()

    private suspend fun execute(target: Monitor?): String = withContext(Dispatchers.IO) {
        val builder = request()
        if (target != null) {
            val action = if (target.active) "pause" else "resume"
            val url = builder.build().url.newBuilder().addPathSegment(target.id).build()
            builder.url(url).post(
                JSONObject().put("action", action).toString().toRequestBody("application/json".toMediaType())
            )
        }
        http.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw RequestError(when (response.code) {
                401, 403 -> "Monitor access denied. Check your connection settings."
                404 -> "Monitor unavailable. Refresh or check the bot version."
                409 -> "Work is in progress. Wait for it to finish, then try again."
                else -> "Couldn’t verify the monitor status. Refresh to try again."
            })
            response.body?.string() ?: throw IOException()
        }
    }

    fun refresh() {
        if (refreshing || state.changing != null) return
        refreshing = true
        state = state.copy(loading = true)
        scope.launch {
            try {
                val array = JSONArray(execute(null))
                val items = List(array.length()) { Monitor.parse(array.getJSONObject(it)) }
                require(items.distinctBy { it.id }.size == items.size)
                state = MonitorState(items = items, loading = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(loading = false, stale = true,
                    error = (e as? RequestError)?.reason ?: "Couldn’t refresh monitors. Check your connection.")
            } finally {
                refreshing = false
            }
        }
    }

    fun change(target: Monitor) {
        if (refreshing || state.changing != null || state.stale || !target.canControl ||
            state.items.none { it.id == target.id && it.state == target.state }) return
        state = state.copy(changing = target.id, error = null)
        scope.launch {
            try {
                val updated = Monitor.parse(JSONObject(execute(target)))
                val expected = if (target.active) "paused" else "active"
                require(updated.id == target.id && updated.kind == target.kind && updated.state == expected)
                state = state.copy(changing = null, items = state.items.map {
                    if (it.id == target.id) updated else it
                })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(changing = null, stale = true,
                    error = (e as? RequestError)?.reason ?: "Change unconfirmed. Refresh to check the monitor.")
            }
        }
    }
}
