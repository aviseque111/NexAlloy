package io.github.nexalloy.ondemand

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

internal data class PatchProgress(
    val title: String,
    val detail: String? = null,
    val fraction: Float? = null,
)

internal data class OnDemandMessage(
    val title: String,
    val text: String,
    val isError: Boolean,
)

internal data class OnDemandUiState(
    val running: Boolean = false,
    val title: String = "",
    val detail: String? = null,
    val fraction: Float? = null,
    val message: OnDemandMessage? = null,
    val cacheRevision: Int = 0,
)

internal object OnDemandController {
    private val _state = MutableStateFlow(OnDemandUiState())
    val state: StateFlow<OnDemandUiState> = _state

    fun begin(title: String) {
        _state.update {
            it.copy(
                running = true,
                title = title,
                detail = null,
                fraction = null,
                message = null,
            )
        }
    }

    fun progress(progress: PatchProgress) {
        _state.update {
            it.copy(
                running = true,
                title = progress.title,
                detail = progress.detail,
                fraction = progress.fraction,
            )
        }
    }

    fun succeed(title: String, text: String) {
        _state.update {
            it.copy(
                running = false,
                title = "",
                detail = null,
                fraction = null,
                message = OnDemandMessage(title = title, text = text, isError = false),
            )
        }
    }

    fun fail(title: String, text: String) {
        _state.update {
            it.copy(
                running = false,
                title = "",
                detail = null,
                fraction = null,
                message = OnDemandMessage(title = title, text = text, isError = true),
            )
        }
    }

    fun cacheChanged() {
        _state.update { it.copy(cacheRevision = it.cacheRevision + 1) }
    }

    fun dismissMessage() {
        _state.update { it.copy(message = null) }
    }
}
