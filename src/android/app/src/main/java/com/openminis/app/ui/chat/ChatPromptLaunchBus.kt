package com.openminis.app.ui.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight one-shot handoff bus allowing Settings / Diagnostics screens to
 * open a newly created chat session and seamlessly deliver a pre-populated
 * prompt to the AI agent without coupling ViewModel constructors.
 */
object ChatPromptLaunchBus {

    data class PendingPrompt(
        val targetSessionId: String,
        val prompt: String,
        val autoSend: Boolean = true,
    )

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    @Volatile
    private var pending: PendingPrompt? = null

    @Synchronized
    fun enqueue(targetSessionId: String, prompt: String, autoSend: Boolean = true) {
        pending = PendingPrompt(
            targetSessionId = targetSessionId,
            prompt = prompt,
            autoSend = autoSend,
        )
        _version.value = _version.value + 1
    }

    @Synchronized
    fun hasPendingFor(sessionId: String): Boolean =
        pending?.targetSessionId == sessionId

    @Synchronized
    fun consumeFor(sessionId: String): PendingPrompt? {
        val current = pending ?: return null
        if (current.targetSessionId != sessionId) return null
        pending = null
        return current
    }
}
