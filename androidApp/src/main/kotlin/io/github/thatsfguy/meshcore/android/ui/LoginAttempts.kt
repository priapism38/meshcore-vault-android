package io.github.thatsfguy.meshcore.android.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-thread ownership of sign-ins, including cancellation cleanup after replacement. */
internal class LoginAttempts {
    private val jobs = HashMap<String, Job>()
    private val _inFlight = MutableStateFlow<Set<String>>(emptySet())
    val inFlight: StateFlow<Set<String>> = _inFlight.asStateFlow()

    fun start(key: String, job: Job) {
        val previous = jobs.put(key, job)
        _inFlight.value = jobs.keys.toSet()
        // Publish the replacement before cancellation can run the old finally.
        if (previous !== job) previous?.cancel()
    }

    fun finish(key: String, job: Job) {
        if (jobs[key] !== job) return
        jobs.remove(key)
        _inFlight.value = jobs.keys.toSet()
    }

    fun cancel(key: String) {
        val job = jobs.remove(key) ?: return
        _inFlight.value = jobs.keys.toSet()
        job.cancel()
    }

    fun clear() {
        val old = jobs.values.toList()
        jobs.clear()
        _inFlight.value = emptySet()
        old.forEach { it.cancel() }
    }
}
