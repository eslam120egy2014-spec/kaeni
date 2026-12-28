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

    fun update(transform: (KaeniUiState) -> KaeniUiState) {
        _uiState.update(transform)
    }
}

