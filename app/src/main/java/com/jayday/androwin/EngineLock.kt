package com.jayday.androwin

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One VM engine at a time.
 *
 * Android gives every app a small slice of RAM. Running the QEMU desktop VM and
 * the Wine game prefix together would make both fall over, so each service asks
 * this lock before it starts a process.
 *
 * Names used by the services: "qemu" and "wine".
 */
object EngineLock {

    private val held = AtomicBoolean(false)
    private val _activeEngine = MutableStateFlow("")
    val activeEngine: StateFlow<String> = _activeEngine.asStateFlow()

    /** True when this call took the lock. */
    fun tryAcquire(engine: String): Boolean {
        if (!held.compareAndSet(false, true)) return false
        _activeEngine.value = engine
        return true
    }

    /** Releases the lock only for the engine that holds it. */
    fun release(engine: String) {
        if (_activeEngine.value == engine) {
            _activeEngine.value = ""
            held.set(false)
        }
    }

    fun isBusy(): Boolean = held.get()

    fun active(): String = _activeEngine.value

    fun label(): String = when (_activeEngine.value) {
        "qemu" -> "Windows desktop VM"
        "wine" -> "Wine game runner"
        else -> "none"
    }
}
