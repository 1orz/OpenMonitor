@file:Suppress("PrivateApi")

package com.cloudorz.openmonitor.core.data.signal

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import android.telephony.ServiceState
import com.android.internal.telephony.IPhoneSubInfo
import com.android.internal.telephony.ITelephony
import com.cloudorz.openmonitor.core.common.logging.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Calls hidden ITelephony / IPhoneSubInfo methods over the Shizuku binder.
 *
 * Independent of [com.cloudorz.openmonitor.core.common.ShizukuExecutor] — the
 * latter routes shell commands through a UserService whereas this proxy goes
 * directly to system_server via [SystemServiceHelper] + [ShizukuBinderWrapper],
 * matching the demo at `Shizuku-API/demo/src/main/java/rikka/shizuku/demo/util/`.
 *
 * All public methods catch every Throwable and return null on failure so a
 * hidden-API drift on a future Android release cannot crash the app.
 *
 * Cross-version dispatch: the underlying ITelephony AIDL changes signatures
 * across SDK levels, so we resolve the method by name + parameter list at
 * runtime via reflection. Linear order: most-recent (5-arg) → mid (4-arg) →
 * legacy (2-arg). On NoSuchMethodException, fall through to the next
 * candidate.
 */
@Singleton
@SuppressLint("PrivateApi")
class ShizukuTelephonyProxy @Inject constructor(
    @param:ApplicationContext private val ctx: Context,
) {

    /** True when Shizuku binder is alive AND permission has been granted. */
    fun isAvailable(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        Log.d(TAG, "isAvailable check failed", t)
        false
    }

    /**
     * Returns ServiceState for [subId] via hidden
     * `ITelephony.getServiceStateForSubscriber(...)`. Tries 5-, 4-, then
     * 2-arg signatures to cover API 33+, 30-32, and earlier respectively.
     */
    suspend fun getServiceState(subId: Int): ServiceState? = withContext(Dispatchers.IO) {
        if (!isAvailable()) return@withContext null
        val telephony: Any = iTelephonyOrNull() ?: return@withContext null
        invokeServiceState(telephony, subId)
    }

    /**
     * Returns the raw `ServiceState.toString()` so callers can re-parse
     * fields not exposed via getters (e.g. NSA/SA hidden state in some
     * API ranges).
     */
    suspend fun getServiceStateRaw(subId: Int): String? = withContext(Dispatchers.IO) {
        getServiceState(subId)?.toString()
    }

    suspend fun getImeiForSlot(slotIndex: Int): String? = withContext(Dispatchers.IO) {
        if (!isAvailable()) return@withContext null
        val telephony: Any = iTelephonyOrNull() ?: return@withContext null
        invokeImeiForSlot(telephony, slotIndex)
    }

    suspend fun getSubscriberId(subId: Int): String? = withContext(Dispatchers.IO) {
        if (!isAvailable()) return@withContext null
        val phoneSubInfo: Any = iPhoneSubInfoOrNull() ?: return@withContext null
        invokeSubscriberId(phoneSubInfo, subId)
    }

    private fun iTelephonyOrNull(): ITelephony? = try {
        val raw: IBinder = SystemServiceHelper.getSystemService(SERVICE_PHONE) ?: return null
        ITelephony.Stub.asInterface(ShizukuBinderWrapper(raw))
    } catch (t: Throwable) {
        Log.d(TAG, "iTelephony asInterface failed", t)
        null
    }

    private fun iPhoneSubInfoOrNull(): IPhoneSubInfo? = try {
        val raw: IBinder = SystemServiceHelper.getSystemService(SERVICE_PHONE_SUB_INFO)
            ?: return null
        IPhoneSubInfo.Stub.asInterface(ShizukuBinderWrapper(raw))
    } catch (t: Throwable) {
        Log.d(TAG, "iPhoneSubInfo asInterface failed", t)
        null
    }

    /** Visible for testing — kept as method-shape so tests can substitute
     *  a plain Java object that implements one of the candidate signatures. */
    internal fun invokeServiceState(telephony: Any, subId: Int): ServiceState? {
        val cls = telephony.javaClass
        val pkg = ctx.packageName
        val attempts: List<Pair<Array<Class<*>>, Array<Any?>>> = listOf(
            arrayOf<Class<*>>(
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                String::class.java,
                String::class.java,
            ) to arrayOf<Any?>(subId, false, false, pkg, null),
            arrayOf<Class<*>>(
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                String::class.java,
            ) to arrayOf<Any?>(subId, false, false, pkg),
            arrayOf<Class<*>>(
                Int::class.javaPrimitiveType!!,
                String::class.java,
            ) to arrayOf<Any?>(subId, pkg),
        )
        for ((sig, args) in attempts) {
            val result = invokeQuiet(cls, telephony, METHOD_GET_SERVICE_STATE, sig, args)
            if (result != null) return result as? ServiceState
        }
        return null
    }

    /** Visible for testing — see [invokeServiceState]. */
    internal fun invokeImeiForSlot(telephony: Any, slotIndex: Int): String? {
        val cls = telephony.javaClass
        val pkg = ctx.packageName
        val attempts: List<Pair<Array<Class<*>>, Array<Any?>>> = listOf(
            arrayOf<Class<*>>(
                Int::class.javaPrimitiveType!!,
                String::class.java,
                String::class.java,
            ) to arrayOf<Any?>(slotIndex, pkg, null),
            arrayOf<Class<*>>(
                Int::class.javaPrimitiveType!!,
                String::class.java,
            ) to arrayOf<Any?>(slotIndex, pkg),
            arrayOf<Class<*>>(
                Int::class.javaPrimitiveType!!,
            ) to arrayOf<Any?>(slotIndex),
        )
        for ((sig, args) in attempts) {
            val result = invokeQuiet(cls, telephony, METHOD_GET_IMEI_FOR_SLOT, sig, args)
            if (result != null) return result as? String
        }
        return null
    }

    /** Visible for testing — see [invokeServiceState]. */
    internal fun invokeSubscriberId(phoneSubInfo: Any, subId: Int): String? {
        val cls = phoneSubInfo.javaClass
        val pkg = ctx.packageName
        val attempts: List<Pair<Array<Class<*>>, Array<Any?>>> = listOf(
            arrayOf<Class<*>>(
                Int::class.javaPrimitiveType!!,
                String::class.java,
                String::class.java,
            ) to arrayOf<Any?>(subId, pkg, null),
            arrayOf<Class<*>>(
                Int::class.javaPrimitiveType!!,
                String::class.java,
            ) to arrayOf<Any?>(subId, pkg),
            arrayOf<Class<*>>(
                Int::class.javaPrimitiveType!!,
            ) to arrayOf<Any?>(subId),
        )
        for ((sig, args) in attempts) {
            val result = invokeQuiet(cls, phoneSubInfo, METHOD_GET_SUBSCRIBER_ID, sig, args)
            if (result != null) return result as? String
        }
        return null
    }

    /** Reflective method invocation that swallows NoSuchMethod silently
     *  (so the caller can try the next candidate) and logs other failures
     *  at debug only. */
    private fun invokeQuiet(
        cls: Class<*>,
        receiver: Any,
        name: String,
        sig: Array<Class<*>>,
        args: Array<Any?>,
    ): Any? = try {
        val m = cls.getMethod(name, *sig)
        m.invoke(receiver, *args)
    } catch (_: NoSuchMethodException) {
        null
    } catch (t: Throwable) {
        Log.d(TAG, "invoke $name${sig.contentToString()} failed", t)
        null
    }

    companion object {
        private const val TAG = "OM-ShizukuTelephony"

        private const val SERVICE_PHONE = "phone"
        private const val SERVICE_PHONE_SUB_INFO = "iphonesubinfo"

        private const val METHOD_GET_SERVICE_STATE = "getServiceStateForSubscriber"
        private const val METHOD_GET_IMEI_FOR_SLOT = "getImeiForSlot"
        private const val METHOD_GET_SUBSCRIBER_ID = "getSubscriberIdForSubscriber"
    }
}
