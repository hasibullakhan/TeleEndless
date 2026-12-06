package com.awd.teledrive.ui.screens.feedback

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.data.repository.FeedbackRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class FeedbackUiState(
    val message: String = "",
    val contact: String = "",
    val screenshots: List<Uri> = emptyList(),
    val sending: Boolean = false,
    val sent: Boolean = false,
    val error: String? = null,
    val tooLarge: Boolean = false
)

@HiltViewModel
class FeedbackViewModel @Inject constructor(
    private val repository: FeedbackRepository
) : ViewModel() {

    private val _state = MutableStateFlow(FeedbackUiState())
    val state = _state.asStateFlow()

    fun setMessage(value: String) = _state.update { it.copy(message = value.take(5000)) }

    fun setContact(value: String) = _state.update { it.copy(contact = value.take(200)) }

    /** Adds picked images one by one while the total stays within 10 MB; the rest are refused. */
    fun addScreenshots(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val current = _state.value.screenshots
            var total = withContext(Dispatchers.IO) { current.sumOf { repository.sizeOf(it) } }
            val accepted = mutableListOf<Uri>()
            var refused = false
            for (uri in uris.distinct()) {
                if (uri in current) continue
                if (current.size + accepted.size >= FeedbackRepository.MAX_SCREENSHOTS) break
                val size = withContext(Dispatchers.IO) { repository.sizeOf(uri) }
                if (total + size > FeedbackRepository.MAX_TOTAL_BYTES) {
                    refused = true
                    continue
                }
                total += size
                accepted += uri
            }
            _state.update { it.copy(screenshots = it.screenshots + accepted, tooLarge = refused || it.tooLarge) }
        }
    }

    fun removeScreenshot(uri: Uri) = _state.update { it.copy(screenshots = it.screenshots - uri) }

    fun clearError() = _state.update { it.copy(error = null, tooLarge = false) }

    fun reset() {
        _state.value = FeedbackUiState()
    }

    fun send() {
        val current = _state.value
        if (current.sending || current.message.isBlank()) return
        _state.update { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            when (val result = repository.send(current.message.trim(), current.contact, current.screenshots)) {
                FeedbackRepository.Result.Sent -> _state.update { it.copy(sending = false, sent = true) }
                is FeedbackRepository.Result.Failed -> _state.update {
                    if (result.reason == FeedbackRepository.TOO_LARGE) it.copy(sending = false, tooLarge = true)
                    else it.copy(sending = false, error = result.reason)
                }
            }
        }
    }
}
