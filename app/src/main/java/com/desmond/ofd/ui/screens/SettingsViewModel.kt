package com.desmond.ofd.ui.screens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.desmond.ofd.BuildConfig
import com.desmond.ofd.update.UpdateChecker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState

    /** [isUnread] until the user has closed the dialog that explains the result, if it needs one. */
    data class Done(val result: UpdateChecker.Result, val isUnread: Boolean) : UpdateUiState
}

/** Runs the check for a newer release of the app, which a rotation or a change of the tab must not end. */
class SettingsViewModel(
    private val check: suspend (currentVersion: String) -> UpdateChecker.Result = { UpdateChecker().check(it) },
) : ViewModel() {

    private val _update = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val update: StateFlow<UpdateUiState> = _update.asStateFlow()

    fun checkForUpdate() {
        if (_update.value == UpdateUiState.Checking) return
        _update.value = UpdateUiState.Checking
        viewModelScope.launch { _update.value = UpdateUiState.Done(check(BuildConfig.VERSION_NAME), isUnread = true) }
    }

    fun closeDialog() {
        val done = _update.value as? UpdateUiState.Done ?: return
        _update.value = done.copy(isUnread = false)
    }
}
