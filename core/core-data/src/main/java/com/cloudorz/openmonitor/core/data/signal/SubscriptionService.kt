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
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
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
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                emit()
            }
        }
        // SubscriptionManager.addOnSubscriptionsChangedListener(listener) creates a Handler
        // off the calling thread's Looper; coroutine workers have none. API 30+ has an
        // Executor overload; on API 29 the call must be posted to the main Looper.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val executor = ContextCompat.getMainExecutor(context)
            manager.addOnSubscriptionsChangedListener(executor, listener)
        } else {
            Handler(Looper.getMainLooper()).post {
                manager.addOnSubscriptionsChangedListener(listener)
            }
        }
        emit()
        awaitClose {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.removeOnSubscriptionsChangedListener(listener)
            } else {
                Handler(Looper.getMainLooper()).post {
                    manager.removeOnSubscriptionsChangedListener(listener)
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
