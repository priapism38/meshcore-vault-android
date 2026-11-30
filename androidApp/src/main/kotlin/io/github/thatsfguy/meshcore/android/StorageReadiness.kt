package io.github.thatsfguy.meshcore.android

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.thatsfguy.meshcore.android.storage.MeshCoreDatabase
import io.github.thatsfguy.meshcore.android.storage.StorageUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface StorageOpenState<out T> {
    data object Opening : StorageOpenState<Nothing>
    data class Ready<T>(val value: T) : StorageOpenState<T>
    data class Unavailable(val message: String) : StorageOpenState<Nothing>
}

/** A cold-start gate. It never closes an already opened process database. */
internal class StorageReadiness<T>(
    private val scope: CoroutineScope,
    private val open: () -> T,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutableState = MutableStateFlow<StorageOpenState<T>>(StorageOpenState.Opening)
    val state: StateFlow<StorageOpenState<T>> = mutableState
    private var opening: Job? = null

    /** Called on the main thread by lifecycle events and the retry button. */
    fun retry() {
        if (opening?.isActive == true || mutableState.value is StorageOpenState.Ready) return
        mutableState.value = StorageOpenState.Opening
        opening = scope.launch {
            try {
                val database = withContext(ioDispatcher) { open() }
                mutableState.value = StorageOpenState.Ready(database)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unavailable: StorageUnavailableException) {
                mutableState.value = StorageOpenState.Unavailable(
                    unavailable.message ?: UNAVAILABLE_MESSAGE,
                )
            } catch (_: Exception) {
                // Unexpected platform errors must not expose paths, key material,
                // or raw Keystore/SQLCipher exception details in the UI.
                mutableState.value = StorageOpenState.Unavailable(UNAVAILABLE_MESSAGE)
            }
        }
    }

    companion object {
        const val UNAVAILABLE_MESSAGE =
            "Encrypted storage is unavailable. Unlock your device and retry."
    }
}

internal class StorageGateViewModel(app: Application) : AndroidViewModel(app) {
    private val readiness = StorageReadiness(viewModelScope, { MeshCoreDatabase.openEncrypted(app) })
    val state = readiness.state

    init { retry() }

    fun retry() = readiness.retry()
}
