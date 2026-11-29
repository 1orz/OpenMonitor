package com.cloudorz.openmonitor.core.data.signal

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.CellInfo
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.cloudorz.openmonitor.core.common.logging.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import javax.inject.Inject
import javax.inject.Singleton
import java.util.concurrent.Executors

/**
 * Thin wrapper over [TelephonyManager] with per-subscription scoping.
 *
 * MinSdk is 29 (see app/build.gradle.kts), so every call uses
 * `createForSubscriptionId(subId)` directly — no reflection. When the
 * caller passes [SubscriptionManager.INVALID_SUBSCRIPTION_ID] we fall back
 * to the default-subscription instance.
 */
@Singleton
class TelephonyService @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val baseManager: TelephonyManager =
        context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager

    private val cellInfoExecutor by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "OM-TelephonyCellInfo")
        }
    }

    fun managerFor(subId: Int): TelephonyManager =
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) baseManager
        else baseManager.createForSubscriptionId(subId)

    /**
     * Synchronous, may stall on some OEM stacks if called from main. Wrap
     * in `withContext(Dispatchers.IO)` from the caller. Returns empty list
     * on permission denial / SecurityException.
     */
    fun getAllCellInfo(subId: Int): List<CellInfo> {
        if (!hasReadPhoneState()) return emptyList()
        return try {
            @Suppress("MissingPermission")
            managerFor(subId).allCellInfo ?: emptyList()
        } catch (e: SecurityException) {
            Log.w(TAG, "getAllCellInfo denied for subId=$subId", e)
            emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "getAllCellInfo failed for subId=$subId", e)
            emptyList()
        }
    }

    /**
     * Async API 29+ path. Emits one list per callback then closes; collect
     * with a timeout — some stacks never invoke the callback.
     */
    fun requestCellInfoUpdate(subId: Int): Flow<List<CellInfo>> = callbackFlow {
        if (!hasReadPhoneState()) {
            close()
            return@callbackFlow
        }
        val callback = object : TelephonyManager.CellInfoCallback() {
            override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                trySend(cellInfo.toList())
                close()
            }

            override fun onError(errorCode: Int, detail: Throwable?) {
                Log.w(TAG, "cellInfoCallback error subId=$subId code=$errorCode", detail)
                close()
            }
        }
        try {
            @Suppress("MissingPermission")
            managerFor(subId).requestCellInfoUpdate(cellInfoExecutor, callback)
        } catch (e: Exception) {
            Log.w(TAG, "requestCellInfoUpdate failed for subId=$subId", e)
            close()
        }
        awaitClose { /* TelephonyManager has no cancellation API for this */ }
    }

    fun getSimOperator(subId: Int): String? =
        managerFor(subId).simOperator?.takeUnless { it.isEmpty() }

    fun getSimOperatorName(subId: Int): String? =
        managerFor(subId).simOperatorName?.takeUnless { it.isEmpty() }

    fun getNetworkOperator(subId: Int): String? =
        managerFor(subId).networkOperator?.takeUnless { it.isEmpty() }

    fun getNetworkOperatorName(subId: Int): String? =
        managerFor(subId).networkOperatorName?.takeUnless { it.isEmpty() }

    fun getDataNetworkType(subId: Int): Int = try {
        if (!hasReadPhoneState()) TelephonyManager.NETWORK_TYPE_UNKNOWN
        else {
            @Suppress("MissingPermission")
            managerFor(subId).dataNetworkType
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "getDataNetworkType denied for subId=$subId", e)
        TelephonyManager.NETWORK_TYPE_UNKNOWN
    }

    fun getVoiceNetworkType(subId: Int): Int = try {
        if (!hasReadPhoneState()) TelephonyManager.NETWORK_TYPE_UNKNOWN
        else {
            @Suppress("MissingPermission")
            managerFor(subId).voiceNetworkType
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "getVoiceNetworkType denied for subId=$subId", e)
        TelephonyManager.NETWORK_TYPE_UNKNOWN
    }

    fun getServiceState(subId: Int): ServiceState? = try {
        if (!hasReadPhoneState()) null
        else {
            @Suppress("MissingPermission")
            managerFor(subId).serviceState
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "getServiceState denied for subId=$subId", e)
        null
    }

    fun getSimState(subId: Int): Int = try {
        if (Build.VERSION.SDK_INT >= 26) baseManager.getSimState(subId)
        else managerFor(subId).simState
    } catch (e: Exception) {
        TelephonyManager.SIM_STATE_UNKNOWN
    }

    fun isNetworkRoaming(subId: Int): Boolean = try {
        managerFor(subId).isNetworkRoaming
    } catch (e: Exception) {
        false
    }

    fun hasReadPhoneState(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "OM-TelephonyService"
    }
}
