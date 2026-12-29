package com.kaeni.assistant.data

import com.kaeni.assistant.model.KaeniUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide reactive bridge between KaeniService and the Compose UI.
 */
object KaeniStateHolder {
    private val _uiState = MutableStateFlow(KaeniUiState())
    val uiState: StateFlow<KaeniUiState> = _uiState.asStateFlow()

    /**
     * Atomic via StateFlow.update. Note [transform] may run more
     * than once under contention, so it must stay pure (copy-only,
     * no side effects).
     */
    fun update(transform: (KaeniUiState) -> KaeniUiState) {
        _uiState.update(transform)
    }
}

