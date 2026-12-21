package com.openminis.app.service

/** Main-looper only. A pending start belongs to Android until onStartCommand acknowledges it. */
internal class ForegroundDispatch<T : Any> {
    private var starting = false
    private var running: T? = null

    fun reconcile(wanted: Boolean, start: () -> Boolean, refresh: (T) -> Unit, stop: (T) -> Unit) {
        if (starting) return // The command will read the latest demand, even after a stop/start burst.
        val instance = running
        when {
            instance == null -> if (wanted) starting = start()
            wanted -> refresh(instance)
            else -> {
                running = null
                stop(instance)
            }
        }
    }

    fun promoted(instance: T) {
        starting = false
        running = instance
    }

    fun failed() { starting = false }

    fun detached(instance: T) {
        if (running === instance) running = null
    }
}
