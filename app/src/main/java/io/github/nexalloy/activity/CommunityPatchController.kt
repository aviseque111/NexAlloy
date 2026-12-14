package io.github.nexalloy.activity

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * The patch run the settings UI shows, kept outside the activity so it survives a rotation or a
 * trip to the background while the foreground service works.
 */
internal data class CommunityPatchUiState(
    val running: Boolean = false,
    val packageName: String? = null,
    val appName: String? = null,
    val title: String = "",
    val detail: String? = null,
    val fraction: Float? = null,
    val success: CommunityPatchResult? = null,
    val error: String? = null,
)

internal object CommunityPatchController {
    val state = MutableStateFlow(CommunityPatchUiState())

    fun begin(packageName: String, appName: String) {
        // The title stays empty so the settings dialog can use its localized default.
        state.value = CommunityPatchUiState(
            running = true,
            packageName = packageName,
            appName = appName,
        )
    }

    fun progress(progress: CommunityPatchProgress) {
        state.update {
            it.copy(
                title = progress.title,
                detail = progress.detail,
                fraction = progress.fraction,
            )
        }
    }

    fun succeed(result: CommunityPatchResult) {
        state.value = CommunityPatchUiState(success = result)
    }

    fun fail(message: String) {
        state.value = CommunityPatchUiState(error = message)
    }

    fun clearResult() {
        if (!state.value.running) state.value = CommunityPatchUiState()
    }
}
