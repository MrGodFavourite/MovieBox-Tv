package com.moviebox.tv.nativeui

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class SearchUiState(
    val provider: String = "MovieBox",
    val query: String = "",
    val page: Int = 1,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val exhausted: Boolean = false,
    val results: List<NativeSearchItem> = emptyList(),
    val error: String? = null
)

/**
 * ViewModel backing direct Rust search via [NativeBridge].
 *
 * Ready to be connected to the native search screen in Phase 2.
 */
class SearchViewModel : ViewModel() {
    private val _uiState = MutableStateFlow(SearchUiState())
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    private var searchJob: Job? = null
    private var requestSeq = 0L

    fun initBridge(context: Context): Boolean = NativeBridge.init(context.applicationContext)

    fun setProvider(provider: String) {
        val trimmed = provider.trim()
        if (trimmed.isEmpty() || _uiState.value.provider == trimmed) return
        searchJob?.cancel()
        requestSeq++
        _uiState.update {
            it.copy(
                provider = trimmed,
                page = 1,
                loading = false,
                loadingMore = false,
                exhausted = false,
                results = emptyList(),
                error = null
            )
        }
    }

    fun search(query: String, forceRefresh: Boolean = false) {
        val trimmed = query.trim()
        searchJob?.cancel()
        val seq = ++requestSeq

        if (trimmed.isEmpty()) {
            _uiState.update {
                it.copy(
                    query = "",
                    page = 1,
                    loading = false,
                    loadingMore = false,
                    exhausted = false,
                    results = emptyList(),
                    error = null
                )
            }
            return
        }

        val provider = _uiState.value.provider
        _uiState.update {
            it.copy(
                query = trimmed,
                page = 1,
                loading = true,
                loadingMore = false,
                exhausted = false,
                error = null
            )
        }

        searchJob = viewModelScope.launch {
            val response = withContext(Dispatchers.IO) {
                NativeBridge.search(
                    provider = provider,
                    query = trimmed,
                    page = 1,
                    forceRefresh = forceRefresh
                )
            }
            if (seq != requestSeq) return@launch
            _uiState.update { state ->
                if (response.error != null) {
                    state.copy(
                        loading = false,
                        loadingMore = false,
                        error = response.error
                    )
                } else {
                    state.copy(
                        provider = response.provider,
                        query = response.query,
                        page = response.page,
                        loading = false,
                        loadingMore = false,
                        exhausted = response.exhausted,
                        results = response.items,
                        error = null
                    )
                }
            }
        }
    }

    fun loadNextPage() {
        val current = _uiState.value
        if (current.loading || current.loadingMore || current.exhausted || current.query.isBlank()) {
            return
        }
        val nextPage = current.page + 1
        val seq = ++requestSeq
        _uiState.update { it.copy(loadingMore = true, error = null) }

        searchJob = viewModelScope.launch {
            val response = withContext(Dispatchers.IO) {
                NativeBridge.search(
                    provider = current.provider,
                    query = current.query,
                    page = nextPage,
                    forceRefresh = false
                )
            }
            if (seq != requestSeq) return@launch
            _uiState.update { state ->
                if (response.error != null) {
                    state.copy(loadingMore = false, error = response.error)
                } else {
                    val seenIds = state.results.mapTo(HashSet(state.results.size)) { it.id }
                    val appended = response.items.filter { seenIds.add(it.id) }
                    state.copy(
                        page = response.page,
                        loadingMore = false,
                        exhausted = response.exhausted || appended.isEmpty(),
                        results = state.results + appended,
                        error = null
                    )
                }
            }
        }
    }

    fun clear() {
        searchJob?.cancel()
        requestSeq++
        _uiState.update {
            SearchUiState(provider = it.provider)
        }
    }
}
