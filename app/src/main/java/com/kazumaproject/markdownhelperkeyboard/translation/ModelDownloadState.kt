package com.kazumaproject.markdownhelperkeyboard.translation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide state for background official translation model downloads so
 * [ModelImportActivity] can be closed and reopened without losing progress.
 */
internal object ModelDownloadState {

    sealed interface State {
        data object Idle : State
        data object Preparing : State
        data class Running(val progress: OfficialModelInstaller.Progress) : State
        data object Success : State
        data class Failed(val error: OfficialModelInstaller.Error?) : State
        data object Cancelled : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    val isActive: Boolean
        get() = when (_state.value) {
            is State.Preparing, is State.Running -> true
            else -> false
        }

    fun update(newState: State) {
        _state.value = newState
    }
}
