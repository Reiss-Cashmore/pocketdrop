package dev.dropspike.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dropspike.service.MiningNotifications

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) openAccountFrom(intent)
        setContent {
            val dynamic by vm.dynamicColor.collectAsStateWithLifecycle()
            val themeMode by vm.themeMode.collectAsStateWithLifecycle()
            DropSpikeTheme(dynamicColor = dynamic, themeMode = themeMode) { PocketDropApp(vm) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openAccountFrom(intent)
    }

    /** A notification about one account (e.g. "sign in again") opens the app on that account. */
    private fun openAccountFrom(intent: Intent?) {
        intent?.getStringExtra(MiningNotifications.EXTRA_ACCOUNT)?.let(vm::select)
    }

    override fun onResume() {
        super.onResume()
        vm.autoMineCheck("app opened")
    }
}
