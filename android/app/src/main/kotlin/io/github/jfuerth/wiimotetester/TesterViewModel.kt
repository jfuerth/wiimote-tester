package io.github.jfuerth.wiimotetester

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Owns the dongle link and the tester model. The model is only touched on the
 * main thread. The UI gets a fresh snapshot at most every 50 ms, and only when
 * something changed (the dongle sends ~100 reports per second).
 */
class TesterViewModel(app: Application) : AndroidViewModel(app) {
    private val main = Handler(Looper.getMainLooper())
    private val model = TesterModel()
    private var dirty = true

    private val _state = MutableStateFlow(model.snapshot())
    val state: StateFlow<TesterState> = _state.asStateFlow()

    private val link = DongleLink(
        app,
        onLink = { l, detail -> onMain { model.setLink(l, detail) } },
        onMessage = { m -> onMain { model.handle(m) } },
    )

    init {
        viewModelScope.launch {
            while (isActive) {
                if (dirty) {
                    dirty = false
                    _state.value = model.snapshot()
                }
                delay(50)
            }
        }
    }

    private fun onMain(block: () -> Unit) = main.post {
        block()
        dirty = true
    }

    private fun change(block: () -> Unit) {
        block()
        dirty = true
    }

    /** Call when the app comes to the front or a dongle is plugged in. */
    fun connect() = link.connect()

    /** The dongle is still there but the user wants to retry (e.g. after an error). */
    fun reconnect() {
        link.close()
        link.connect()
    }

    fun toggleRumble() = change {
        if (!model.connected) return@change
        model.rumble = !model.rumble
        link.send("rumble ${if (model.rumble) 1 else 0}")
    }

    fun toggleLed(index: Int) = change {
        if (!model.connected) return@change
        model.leds = model.leds xor (1 shl index)
        link.send("leds ${model.leds}")
    }

    /** Don't leave the motor running when the app goes to the background. */
    fun stopRumble() = change {
        if (model.rumble) {
            model.rumble = false
            link.send("rumble 0")
        }
    }

    fun zeroGyro() = change { model.zeroGyro() }
    fun clearChecks() = change { model.clearChecks() }
    fun redetect() = link.send("reinit")
    fun requestStatus() = link.send("status")
    fun disconnectRemote() = link.send("disconnect")
    fun toggleScan() = link.send("scan ${if (model.scan) 0 else 1}")

    override fun onCleared() {
        if (model.rumble) link.send("rumble 0")
        link.release()
    }
}
