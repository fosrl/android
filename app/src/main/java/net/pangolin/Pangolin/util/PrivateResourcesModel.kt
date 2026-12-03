package net.pangolin.Pangolin.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the Resources screen shows. */
data class PrivateResourcesState(
    val query: String = "",
    val resources: List<LauncherResource> = emptyList(),
    /** True while the first page for the current org and search is loading. */
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val errorMessage: String? = null,
    /** The server has no launcher API, so there's nothing to show. */
    val isUnsupported: Boolean = false,
    /** The search the shown results belong to, trimmed; null until the first load. */
    val loadedQuery: String? = null
)

/**
 * The private resources the user can reach in the current organization, searched and paged on
 * the server through the launcher API. Orgs can hold thousands of resources, so only the pages
 * scrolled to are fetched, and search runs on the server rather than over loaded rows.
 *
 * Same behavior as the iOS app's PrivateResourcesModel. Call everything from the main thread.
 */
class PrivateResourcesModel(
    private val apiClient: APIClient,
    private val scope: CoroutineScope,
    /** Called when a load finds the session no longer accepted, to ask the user to log in again. */
    private val onSessionExpired: () -> Unit
) {
    private val _state = MutableStateFlow(PrivateResourcesState())
    val state: StateFlow<PrivateResourcesState> = _state.asStateFlow()

    /**
     * An org on a particular server, as seen by one user: org IDs are only unique per server,
     * and each user sees their own resources.
     */
    private data class Scope(val server: String, val userId: String?, val orgId: String)

    private var currentScope: Scope? = null
    private var nextPage = 1
    private var hasMore = false
    /** Bumped by every new load, so responses for an older org or search are dropped. */
    private var generation = 0
    private var searchJob: Job? = null
    private var loadJob: Job? = null
    /** The search the latest first-page load was started for, trimmed. */
    private var requestedQuery: String? = null

    private val trimmedQuery: String get() = _state.value.query.trim()

    /**
     * Shows [orgId]'s resources for [userId]. A new org or user starts with an empty search;
     * the same one reloads the current search, so returning to the screen shows fresh results.
     */
    fun load(orgId: String?, userId: String?) {
        if (orgId == null) {
            reset()
            return
        }
        val newScope = Scope(apiClient.baseURL, userId, orgId)
        if (newScope != currentScope) {
            reset()
            currentScope = newScope
        }
        reload()
    }

    /** Clears everything, e.g. after logging out. */
    fun reset() {
        generation++
        searchJob?.cancel()
        loadJob?.cancel()
        loadJob = null
        currentScope = null
        requestedQuery = null
        nextPage = 1
        hasMore = false
        _state.value = PrivateResourcesState()
    }

    /** The search text. Changing it searches again once typing pauses. */
    fun setQuery(query: String) {
        if (query == _state.value.query) return
        _state.update { it.copy(query = query) }
        searchJob?.cancel()
        searchJob = scope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            if (trimmedQuery != requestedQuery || _state.value.errorMessage != null) reload()
        }
    }

    /**
     * Reloads from scratch, like the web launcher's refresh: the server's cached results (kept up
     * to a minute) are dropped first so recent changes show. [onDone] runs once the first page
     * is in, e.g. to stop a pull-to-refresh spinner.
     */
    fun refresh(onDone: () -> Unit = {}) {
        val scopeNow = currentScope ?: return onDone()
        val generation = ++generation
        searchJob?.cancel()
        loadJob?.cancel()
        loadJob = null
        _state.update { it.copy(isLoading = true, isLoadingMore = false) }

        scope.launch {
            // Older servers may lack the endpoint; reloading still helps once the cache expires.
            try {
                apiClient.invalidateLauncherCache(scopeNow.orgId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Ignored, see above.
            }
            // A newer load (another org, search or refresh) has taken over.
            if (this@PrivateResourcesModel.generation != generation) return@launch onDone()
            reload()
            loadJob?.join()
            onDone()
        }
    }

    /** Fetches the next page once the row at [index] comes into view near the end. */
    fun loadMoreIfNeeded(index: Int) {
        val state = _state.value
        if (!hasMore || state.isLoading || state.isLoadingMore || loadJob != null) return
        // Start a few rows early so scrolling rarely reaches the spinner.
        if (index < state.resources.size - LOAD_AHEAD_ROWS) return
        fetch(nextPage, replacing = false)
    }

    private fun reload() {
        searchJob?.cancel()
        fetch(1, replacing = true)
    }

    private fun fetch(page: Int, replacing: Boolean) {
        val scopeNow = currentScope ?: return
        val generation = ++generation
        val query = trimmedQuery
        loadJob?.cancel()

        if (replacing) {
            requestedQuery = query
            _state.update { it.copy(isLoading = true, isLoadingMore = false) }
        } else {
            _state.update { it.copy(isLoadingMore = true) }
        }

        loadJob = scope.launch {
            var nextPage = page
            val collected = mutableListOf<LauncherResource>()
            var more = false
            var failure: Exception? = null

            // Older servers can't filter by type, so a page may hold only public resources and
            // come back empty here. Keep going until something shows, within reason.
            for (attempt in 0 until MAX_PAGES_PER_LOAD) {
                try {
                    val result = apiClient.listLauncherPrivateResources(scopeNow.orgId, query, nextPage, PAGE_SIZE)
                    collected += result.resources
                    more = result.pagination.page * result.pagination.pageSize < result.pagination.total
                    nextPage++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e
                    break
                }
                if (collected.isNotEmpty() || !more) break
            }

            if (this@PrivateResourcesModel.generation != generation) return@launch
            finish(replacing, query, collected, nextPage, more, failure)
        }
    }

    private fun finish(
        replacing: Boolean,
        query: String,
        items: List<LauncherResource>,
        nextPage: Int,
        hasMore: Boolean,
        failure: Exception?
    ) {
        loadJob = null

        if (failure != null) {
            _state.update { it.copy(isLoading = false, isLoadingMore = false) }
            // Logging in again is the fix, so ask for that rather than showing an error.
            // The scope then clears, which empties the list.
            if ((failure as? APIError)?.requiresReauthentication == true) {
                onSessionExpired()
                return
            }
            if (failure is APIError.HttpError && failure.status == 404) {
                _state.update { it.copy(isUnsupported = true, resources = emptyList()) }
            } else if (replacing || _state.value.resources.isEmpty()) {
                _state.update { it.copy(errorMessage = failure.message ?: "Couldn't load resources") }
            }
            // A failed next page keeps what's loaded; scrolling back down retries.
            if (items.isNotEmpty()) {
                append(items, replacing)
                this.nextPage = nextPage
                this.hasMore = hasMore
            }
            if (replacing) _state.update { it.copy(loadedQuery = query) }
            return
        }

        _state.update { it.copy(isLoading = false, isLoadingMore = false, errorMessage = null, isUnsupported = false) }
        append(items, replacing)
        _state.update { it.copy(loadedQuery = query) }
        this.nextPage = nextPage
        this.hasMore = hasMore
    }

    private fun append(items: List<LauncherResource>, replacing: Boolean) {
        _state.update { state ->
            if (replacing) {
                state.copy(resources = items)
            } else {
                // Resources added or removed between page loads shift the pages, so skip repeats.
                val seen = state.resources.mapTo(HashSet()) { it.id }
                state.copy(resources = state.resources + items.filter { it.id !in seen })
            }
        }
    }

    companion object {
        const val PAGE_SIZE = 25
        /** How long typing has to pause before a search is sent. */
        const val SEARCH_DEBOUNCE_MS = 300L
        private const val LOAD_AHEAD_ROWS = 5
        private const val MAX_PAGES_PER_LOAD = 10
    }
}
