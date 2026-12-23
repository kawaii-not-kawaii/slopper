package io.stashapp.android.feature.connection

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.stashapp.android.core.common.AppError
import io.stashapp.android.core.common.AppResult
import io.stashapp.android.core.domain.ConnectionRepository
import io.stashapp.android.core.model.ServerInfo
import io.stashapp.android.core.model.StashServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Why the connection editor was opened. Passed as the [ARG] nav argument. */
enum class ConnectionMode {
    /** First run, or after disconnecting: blank form, no way back. */
    Setup,

    /** Change the active server's URL, API key or name: form seeded from it. */
    Edit,

    /** Point the app at a different server: blank form, can back out. */
    Switch,
    ;

    companion object {
        const val ARG = "mode"

        fun from(raw: String?) = entries.firstOrNull { it.name == raw } ?: Setup
    }
}

data class ConnectionUiState(
    val mode: ConnectionMode = ConnectionMode.Setup,
    val baseUrl: String = "",
    val apiKey: String = "",
    val displayName: String = "",
    val testing: Boolean = false,
    val error: String? = null,
    /** Non-null only while the current field values have passed a test. */
    val serverInfo: ServerInfo? = null,
    val connected: Boolean = false,
)

/**
 * The connection editor: one form for first-run setup, editing the active server and
 * switching servers. Saving requires the *current* field values to have passed a test;
 * where to go afterwards is the caller's decision.
 */
@HiltViewModel
class ConnectionViewModel
    @Inject
    constructor(
        private val connectionRepository: ConnectionRepository,
        savedStateHandle: SavedStateHandle,
    ) : ViewModel() {
        private val _state =
            MutableStateFlow(ConnectionUiState(mode = ConnectionMode.from(savedStateHandle[ConnectionMode.ARG])))
        val state: StateFlow<ConnectionUiState> = _state.asStateFlow()

        init {
            if (_state.value.mode == ConnectionMode.Edit) {
                viewModelScope.launch {
                    val server = connectionRepository.activeServer().first() ?: return@launch
                    _state.update {
                        it.copy(
                            baseUrl = server.baseUrl,
                            apiKey = server.apiKey.orEmpty(),
                            // Display name defaults to the URL on save; don't echo that back.
                            displayName = server.displayName.takeIf { name -> name != server.baseUrl }.orEmpty(),
                        )
                    }
                }
            }
        }

        // Changing the URL or key invalidates a previous successful test.
        fun setUrl(value: String) = _state.update { it.copy(baseUrl = value, error = null, serverInfo = null) }

        fun setApiKey(value: String) = _state.update { it.copy(apiKey = value, error = null, serverInfo = null) }

        fun setName(value: String) = _state.update { it.copy(displayName = value) }

        fun test() {
            val s = _state.value
            if (s.testing) return
            _state.update { it.copy(testing = true, error = null, serverInfo = null) }

            viewModelScope.launch {
                when (val result = connectionRepository.test(s.toServer())) {
                    is AppResult.Success ->
                        _state.update {
                            // Ignore the result if the fields changed while the probe ran.
                            if (it.baseUrl == s.baseUrl && it.apiKey == s.apiKey) {
                                it.copy(testing = false, serverInfo = result.data, error = null)
                            } else {
                                it.copy(testing = false)
                            }
                        }
                    is AppResult.Failure -> {
                        val msg =
                            when (val err = result.error) {
                                is AppError.Auth -> err.message
                                is AppError.Network -> "Can't reach server: ${err.message}"
                                is AppError.Server -> "Server error: ${err.message}"
                                is AppError.NotFound -> err.message
                                is AppError.Unknown -> err.message
                            }
                        _state.update { it.copy(testing = false, error = msg) }
                    }
                }
            }
        }

        /**
         * Saves the form as the active server. [onDone] receives whether the app now
         * points at a different server than before (so the caller can reset navigation).
         */
        fun connect(onDone: (serverChanged: Boolean) -> Unit) {
            val s = _state.value
            if (s.serverInfo == null) return
            viewModelScope.launch {
                val before = connectionRepository.activeServer().first()
                connectionRepository.setActive(s.toServer())
                val after = connectionRepository.activeServer().first()
                _state.update { it.copy(connected = true) }
                onDone(before?.baseUrl != after?.baseUrl)
            }
        }

        private fun ConnectionUiState.toServer() =
            StashServer(
                baseUrl = baseUrl,
                apiKey = apiKey.ifBlank { null },
                displayName = displayName.ifBlank { baseUrl },
            )
    }
