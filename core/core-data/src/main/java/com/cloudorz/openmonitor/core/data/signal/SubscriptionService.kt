@file:Suppress("DEPRECATION")

package com.cloudorz.openmonitor.core.data.signal

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import com.cloudorz.openmonitor.core.common.logging.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [SubscriptionManager] wrapper. Emits the active SIM list as a Flow and
 * exposes default-data / default-voice subscription IDs.
 */
@Singleton
class SubscriptionService @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val manager: SubscriptionManager =
        context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager

    /**
     * Active SIMs. Re-emits whenever
     * [SubscriptionManager.OnSubscriptionsChangedListener] fires (e.g. SIM
     * insertion/removal/eSIM provisioning). Empty list if
     * READ_PHONE_STATE is not granted.
     */
    fun activeSubscriptions(): Flow<List<SubscriptionInfo>> = callbackFlow {
        val emit = {
            trySend(readActiveSubscriptions())
            Unit
        }
        // On Android 10/11 the no-arg OnSubscriptionsChangedListener()
        // constructor itself does `new Handler()` on the *calling* thread's
        // Looper. This flow is collected on CellularRepository's
        // Dispatchers.Default scope (no Looper), so construction threw
        // "Can't create handler inside thread that has not called
        // Looper.prepare()" and the signal pipeline died before any listener
        // was attached. Build *and* register on the main thread.
        // addOnSubscriptionsChangedListener(listener) likewise binds to the
        // caller's Looper; API 30+ has an Executor overload.
        val listener: SubscriptionManager.OnSubscriptionsChangedListener? = try {
            withContext(Dispatchers.Main.immediate) {
                val created = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                    override fun onSubscriptionsChanged() {
                        emit()
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    manager.addOnSubscriptionsChangedListener(ContextCompat.getMainExecutor(context), created)
                } else {
                    manager.addOnSubscriptionsChangedListener(created)
                }
                created
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // Never let a listener failure kill the flow: still publish the
            // current SIM list once so the signal screen has something.
            Log.w(TAG, "OnSubscriptionsChangedListener registration failed", e)
            null
        }
        emit()
        awaitClose {
            if (listener != null) {
                // Pair removal with registration on the main thread so it
                // can't race a callback still queued there.
                Handler(Looper.getMainLooper()).post {
                    runCatching { manager.removeOnSubscriptionsChangedListener(listener) }
                }
            }
        }
    }

    fun readActiveSubscriptions(): List<SubscriptionInfo> {
        if (!hasReadPhoneState()) return emptyList()
        return try {
            @Suppress("MissingPermission")
            manager.activeSubscriptionInfoList ?: emptyList()
        } catch (e: SecurityException) {
            Log.w(TAG, "activeSubscriptionInfoList denied", e)
            emptyList()
        }
    }

    fun getDefaultDataSubId(): Int = SubscriptionManager.getDefaultDataSubscriptionId()

    fun getDefaultVoiceSubId(): Int = SubscriptionManager.getDefaultVoiceSubscriptionId()

    fun getDefaultSubId(): Int = SubscriptionManager.getDefaultSubscriptionId()

    private fun hasReadPhoneState(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "OM-SubscriptionService"
    }
}
