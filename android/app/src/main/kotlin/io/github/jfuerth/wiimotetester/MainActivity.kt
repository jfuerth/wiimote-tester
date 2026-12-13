package io.github.jfuerth.wiimotetester

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import io.github.jfuerth.wiimotetester.ui.TesterScreen
import io.github.jfuerth.wiimotetester.ui.TesterTheme

class MainActivity : ComponentActivity() {
    private val vm: TesterViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // You're holding a remote, not the phone: keep the screen on.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            TesterTheme {
                TesterScreen(vm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // USB_DEVICE_ATTACHED while we're already open.
        vm.connect()
    }

    override fun onStart() {
        super.onStart()
        vm.connect()
    }

    override fun onStop() {
        vm.stopRumble()
        super.onStop()
    }
}
