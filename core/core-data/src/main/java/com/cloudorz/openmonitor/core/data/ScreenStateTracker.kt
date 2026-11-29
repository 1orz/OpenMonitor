package com.cloudorz.openmonitor.core.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.cloudorz.openmonitor.core.common.logging.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Screen interactivity as a [StateFlow], driven by `ACTION_SCREEN_ON/OFF`
 * (seeded from `PowerManager.isInteractive`). Root-free, so app-side pollers
 * can slow down while the screen is off in every privilege mode — see
 * [adaptivePollingFlow]. Registered once on the application context for the
 * process lifetime.
 */
@Singleton
class ScreenStateTracker @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val _interactive = MutableStateFlow(readInteractive())
    val interactive: StateFlow<Boolean> = _interactive.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> _interactive.value = true
                Intent.ACTION_SCREEN_OFF -> _interactive.value = false
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        try {
            // SCREEN_ON/OFF are protected broadcasts only the system can
            // send, so exporting is harmless; NOT_EXPORTED would make the
            // compat path below API 33 demand a custom sender permission.
            ContextCompat.registerReceiver(
                context, receiver, filter, ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (e: Exception) {
            Log.w(TAG, "screen state receiver registration failed", e)
        }
        // Re-read after registering so a transition in between isn't lost.
        _interactive.value = readInteractive()
    }

    private fun readInteractive(): Boolean = try {
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    } catch (_: Exception) {
        true
    }

    private companion object {
        const val TAG = "OM-ScreenState"
    }
}
