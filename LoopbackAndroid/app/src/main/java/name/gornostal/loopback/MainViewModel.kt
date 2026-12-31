package name.gornostal.loopback

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import name.gornostal.loopback.api.ApiException
import name.gornostal.loopback.api.LoopbackApi
import name.gornostal.loopback.api.LoopbackRequest
import name.gornostal.loopback.push.DeviceRegistrar
import name.gornostal.loopback.push.Notifications
import name.gornostal.loopback.push.PushEvents

/** Tabs in the bottom navigation bar. */
enum class HomeTab { Pending, History, Settings }

sealed interface Screen {
    /** The tabbed home shell; which tab is showing lives in [MainViewModel.tab]. */
    data object Home : Screen
    data class Request(val id: String) : Screen
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val settings = Settings(app)

    var screen: Screen by mutableStateOf(Screen.Home)
        private set
    var tab: HomeTab by mutableStateOf(if (settings.isConfigured) HomeTab.Pending else HomeTab.Settings)
        private set

    var pending: List<LoopbackRequest> by mutableStateOf(emptyList())
        private set
    var history: List<LoopbackRequest> by mutableStateOf(emptyList())
        private set
    var loading: Boolean by mutableStateOf(false)
        private set
    var error: String? by mutableStateOf(null)
        private set

    /** Request currently open in the detail screen (may be fetched on demand from a push). */
    var openRequest: LoopbackRequest? by mutableStateOf(null)
        private set
    var openLoading: Boolean by mutableStateOf(false)
        private set
    /** Why [openRequest] could not be loaded, when there is nothing to show instead. */
    var openError: String? by mutableStateOf(null)
        private set
    var markingAllRead: Boolean by mutableStateOf(false)
        private set
    var submitting: Boolean by mutableStateOf(false)
        private set

    private var refreshJob: Job? = null
    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            PushEvents.events.collect {
                refresh()
                val open = openRequest
                if (open != null && open.id == it) loadRequest(it)
            }
        }
        if (settings.isConfigured) {
            refresh()
            viewModelScope.launch { DeviceRegistrar.register(getApplication()) }
        }
    }

    private fun api(): LoopbackApi? =
        if (settings.isConfigured) LoopbackApi(settings.serverUrl, settings.apiKey) else null

    /** Back to the home shell on whatever tab was last selected. */
    fun showHome() {
        // A load finishing after the user left would mark a notification read that they never saw.
        loadJob?.cancel()
        openLoading = false
        openError = null
        screen = Screen.Home
        openRequest = null
    }

    fun showInbox() {
        tab = HomeTab.Pending
        showHome()
    }

    fun showSettings() {
        tab = HomeTab.Settings
        showHome()
    }

    fun selectTab(selected: HomeTab) {
        tab = selected
    }

    fun openRequest(id: String) {
        screen = Screen.Request(id)
        openRequest = (pending + history).firstOrNull { it.id == id }
        loadRequest(id)
    }

    fun refresh() {
        val api = api() ?: return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            loading = true
            error = null
            try {
                pending = api.listRequests("inbox")
                history = api.listRequests("all").filter { !it.needsAttention }
                loading = false
            } catch (e: CancellationException) {
                throw e // superseded by a newer refresh, which owns the state now
            } catch (e: Exception) {
                error = e.message ?: "Could not reach server"
                loading = false
            }
        }
    }

    /** Tries again after [openError]. */
    fun retryOpen() {
        (screen as? Screen.Request)?.let { loadRequest(it.id) }
    }

    private fun loadRequest(id: String) {
        loadJob?.cancel()
        openError = null
        val api = api()
        if (api == null) {
            openLoading = false
            openError = "Server not configured"
            return
        }
        openLoading = true
        loadJob = viewModelScope.launch {
            try {
                val request = fetchWithRetry(api, id)
                openRequest = request
                openLoading = false
                if (request.isUnread) launchMarkRead(api, id)
            } catch (e: CancellationException) {
                throw e // superseded by a newer load, which owns the state now
            } catch (e: Exception) {
                openLoading = false
                val message = e.message ?: "Could not reach server"
                // With a copy already on screen the failure only matters as a snackbar back in the inbox.
                if (openRequest?.id != id) openError = message else error = message
            }
        }
    }

    /**
     * A push can wake the phone before its network or VPN is back, so connection failures get a few tries,
     * all within [LOAD_TIMEOUT_MS] so a network that silently drops packets doesn't mean an endless spinner.
     */
    private suspend fun fetchWithRetry(api: LoopbackApi, id: String): LoopbackRequest {
        var lastFailure: IOException? = null
        val request = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
            for (wait in RETRY_DELAYS_MS) {
                try {
                    return@withTimeoutOrNull api.getRequest(id)
                } catch (e: ApiException) {
                    throw e // the server did answer
                } catch (e: IOException) {
                    lastFailure = e
                    delay(wait)
                }
            }
            api.getRequest(id)
        }
        return request ?: throw lastFailure ?: IOException("The server did not respond in time")
    }

    /** Marks all notifications read; pending questions stay. */
    fun markAllRead() {
        val api = api() ?: return
        if (markingAllRead) return
        markingAllRead = true
        viewModelScope.launch {
            try {
                api.markAllRead().forEach { Notifications.dismiss(getApplication(), it.id) }
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Could not mark notifications read"
            } finally {
                markingAllRead = false
            }
        }
    }

    /**
     * Opening a notification reads it: it leaves Pending and its system notification goes away.
     * Runs in its own job so that leaving the screen or opening another request doesn't abort it.
     */
    private fun launchMarkRead(api: LoopbackApi, id: String) {
        viewModelScope.launch {
            try {
                val read = api.markRead(id)
                if (openRequest?.id == id) openRequest = read
                Notifications.dismiss(getApplication(), id)
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Could not mark notification read"
            }
        }
    }

    /** Submits the answer; returns an error message or null on success. */
    suspend fun submitAnswer(id: String, selected: List<String>, text: String?): String? {
        val api = api() ?: return "Server not configured"
        submitting = true
        return try {
            val updated = api.answer(id, selected, text?.takeIf { it.isNotBlank() })
            if (openRequest?.id == id) openRequest = updated
            Notifications.dismiss(getApplication(), id)
            refresh()
            null
        } catch (e: Exception) {
            e.message ?: "Could not submit"
        } finally {
            submitting = false
        }
    }

    /** Persists settings and verifies them against the server. Returns an error or null. */
    suspend fun saveSettings(url: String, key: String): String? {
        settings.serverUrl = url
        settings.apiKey = key
        settings.registeredToken = null
        val api = api() ?: return "Fill in both fields"
        return try {
            api.ping()
            refresh()
            DeviceRegistrar.register(getApplication(), force = true)
        } catch (e: Exception) {
            e.message ?: "Could not reach server"
        }
    }

    suspend fun registerDevice(): String? = DeviceRegistrar.register(getApplication(), force = true)

    fun clearError() {
        error = null
    }

    private companion object {
        const val LOAD_TIMEOUT_MS = 15_000L
        val RETRY_DELAYS_MS = listOf(1_000L, 2_000L)
    }
}
