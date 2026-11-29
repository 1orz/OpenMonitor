@file:Suppress("DEPRECATION")

package com.cloudorz.openmonitor.core.data.signal

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.StatFs
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoTdscdma
import android.telephony.CellInfoWcdma
import android.telephony.PhoneStateListener
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.cloudorz.openmonitor.core.common.PermissionManager
import com.cloudorz.openmonitor.core.common.logging.Log
import com.cloudorz.openmonitor.core.data.RefreshIntervalProvider
import com.cloudorz.openmonitor.core.model.PrivilegeMode
import com.cloudorz.openmonitor.core.model.signal.BasebandAugmentation
import com.cloudorz.openmonitor.core.model.signal.Cell
import com.cloudorz.openmonitor.core.model.signal.CellularSnapshot
import com.cloudorz.openmonitor.core.model.signal.DeviceInfo
import com.cloudorz.openmonitor.core.model.signal.RatType
import com.cloudorz.openmonitor.core.model.signal.ServingState
import com.cloudorz.openmonitor.core.model.signal.Slot
import com.cloudorz.openmonitor.core.model.signal.SourceCapability
import com.cloudorz.openmonitor.core.model.signal.TelephonyAugmentation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Aggregates per-SIM telephony state into one [CellularSnapshot] stream at
 * 1 Hz, mirroring CellularZ's `CellularCollector`. Listens to subscription
 * changes via [SubscriptionService] and re-attaches the per-SIM telephony
 * callbacks accordingly.
 *
 * Uses [TelephonyCallback] on API 31+, [PhoneStateListener] otherwise. The
 * subId scoping is handled by `TelephonyManager.createForSubscriptionId` —
 * no reflection needed.
 */
@Singleton
class CellularRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val telephonyService: TelephonyService,
    private val subscriptionService: SubscriptionService,
    private val slotInfoCollector: SlotInfoCollector,
    private val permissionManager: PermissionManager,
    private val dumpsysAugmenter: DumpsysTelephonyAugmenter,
    private val getpropAugmenter: GetpropTelephonyAugmenter,
    private val shizukuTelephonyProxy: ShizukuTelephonyProxy,
    private val refreshIntervalProvider: RefreshIntervalProvider,
) : SignalDataSource {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val callbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OM-Cellular-Listener")
    }

    private val handlerThread = HandlerThread(
        "OM-Cellular-Pulse",
        Process.THREAD_PRIORITY_BACKGROUND,
    ).also { it.start() }
    @Suppress("unused")
    private val pulseHandler = Handler(handlerThread.looper)

    private val perSubState = mutableMapOf<Int, SubState>()

    /**
     * Synthetic subId used for the no-SIM fallback [SubState]. When no active
     * subscription exists we still attach a listener on the default modem
     * ([TelephonyService.managerFor] returns the base manager for this id) so
     * the modem's scan results / overall SignalStrength keep flowing.
     */
    private val fallbackSubId: Int = SubscriptionManager.INVALID_SUBSCRIPTION_ID

    /** dumpsys augmentation per phone id (== SIM slot index). */
    @Volatile private var lastAugmentations: Map<Int, TelephonyAugmentation>? = null
    @Volatile private var lastBaseband: BasebandAugmentation? = null
    @Volatile private var capabilityCache: SourceCapability? = null
    @Volatile private var capabilityKey: PrivilegeMode? = null
    @Volatile private var augmentTickCounter: Int = 0
    // DeviceInfo (battery / RAM / ROM / display / Build) only needs refreshing at
    // the pulse cadence. Rebuilding it on every telephony callback meant a
    // registerReceiver(BATTERY_CHANGED) + StatFs + getRealMetrics + getRadioVersion
    // IPC several times a second. Callbacks now reuse this cache; the pulse refreshes it.
    @Volatile private var cachedDeviceInfo: DeviceInfo? = null

    private val _snapshots = MutableStateFlow(
        CellularSnapshot(
            timestampMs = System.currentTimeMillis(),
            device = collectDeviceInfo(),
            accessMode = PrivilegeMode.BASIC,
            capability = computeCapability(PrivilegeMode.BASIC),
        )
    )
    override val snapshots: StateFlow<CellularSnapshot> = _snapshots.asStateFlow()

    private var pulseJob: Job? = null
    private var subscriptionJob: Job? = null
    private var modeJob: Job? = null
    @Volatile private var started: Boolean = false

    // Who keeps the telephony listeners running: the Cellular screen via
    // start()/stop() (one boolean holder) plus any [hold] handles (the FPS
    // session timeline). Listeners run while either is active.
    private val holdLock = Any()
    @Volatile private var uiStarted = false
    private var holdCount = 0
    @Volatile private var fullHoldCount = 0

    /**
     * Only lightweight holds are open (no screen, no full hold): the pulse
     * slows to [LIGHTWEIGHT_PULSE_MS] and skips dumpsys / getprop and the
     * DeviceInfo rebuild, so a hold during an FPS recording doesn't load the
     * device being measured. Telephony callbacks still emit as usual.
     */
    private val isLightweight: Boolean
        get() = !uiStarted && fullHoldCount == 0

    /** Idempotent — calling twice is a no-op. */
    override fun start() {
        synchronized(holdLock) {
            val wasLightweight = started && isLightweight
            uiStarted = true
            startListening()
            // The slow lightweight pulse may be mid-sleep and its
            // augmentations stale; restart it for an immediate full tick.
            if (wasLightweight) startPulse()
        }
    }

    override fun stop() {
        synchronized(holdLock) {
            uiStarted = false
            if (holdCount == 0) stopListening()
        }
    }

    /**
     * Keep [snapshots] live independently of the Cellular screen — used by
     * the FPS session timeline to catch serving-cell / RAT changes during a
     * recording (works in every privilege mode). The screen's [stop] won't
     * tear the listeners down while a hold is open, and closing the hold
     * won't stop them while the screen is showing. Extra closes are ignored.
     *
     * A [lightweight] hold only needs the serving cell / RAT: while nothing
     * else is holding, the pulse runs slowly and skips the dumpsys / getprop
     * augmenters and DeviceInfo refresh (see [isLightweight]).
     */
    fun hold(lightweight: Boolean = false): AutoCloseable {
        synchronized(holdLock) {
            val wasLightweight = started && isLightweight
            holdCount++
            if (!lightweight) fullHoldCount++
            startListening()
            if (wasLightweight && !isLightweight) startPulse()
        }
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        return AutoCloseable {
            if (released.compareAndSet(false, true)) {
                synchronized(holdLock) {
                    holdCount--
                    if (!lightweight) fullHoldCount--
                    if (holdCount == 0 && !uiStarted) stopListening()
                }
            }
        }
    }

    private fun startListening() {
        if (started) return
        started = true
        subscriptionJob = scope.launch {
            subscriptionService.activeSubscriptions().collect { subs ->
                reconcileSubscriptions(subs)
                emitSnapshot()
            }
        }
        modeJob = scope.launch {
            // StateFlow already de-dupes consecutive equal values; collect
            // emits only on real mode transitions.
            permissionManager.currentMode.collect {
                // Mode change drops cached augmentations so the next tick
                // re-fetches under the new privilege tier; capability is
                // recomputed lazily inside emitSnapshot().
                lastAugmentations = null
                lastBaseband = null
                augmentTickCounter = 0
                // Lightweight holds never run the augmenters; the pulse
                // picks them up once a full holder arrives.
                if (!isLightweight) refreshAugmentationsNow()
                emitSnapshot()
            }
        }
        startPulse()
    }

    private fun stopListening() {
        if (!started) return
        started = false
        subscriptionJob?.cancel()
        subscriptionJob = null
        modeJob?.cancel()
        modeJob = null
        pulseJob?.cancel()
        pulseJob = null
        synchronized(perSubState) {
            perSubState.values.forEach { detachListener(it) }
            perSubState.clear()
        }
    }

    private fun startPulse() {
        pulseJob?.cancel()
        pulseJob = scope.launch {
            while (started) {
                val lightweight = isLightweight
                refreshActiveCellInfo()
                if (!lightweight) refreshAugmentationsTick()
                emitSnapshot(refreshDevice = !lightweight)
                // Honour the user's chosen collection interval (the "采集频率"
                // setting). The same StateFlow drives BasicModeSnapshotSource and
                // DaemonClient, so all monitors tick at one cadence the user can
                // tune in one place. Read .value each loop so changes apply
                // without restarting the pulse.
                val interval = refreshIntervalProvider.intervalMs.value
                delay(if (lightweight) maxOf(interval, LIGHTWEIGHT_PULSE_MS) else interval)
            }
        }
    }

    /**
     * Per-tick augmenters. dumpsys runs every tick (carrier-aggregation
     * matrix and NR frequency range can change in real time on handover).
     * getprop runs once at start and every [BASEBAND_REFRESH_TICKS]
     * ticks afterwards (modem firmware doesn't change between samples).
     */
    private suspend fun refreshAugmentationsTick() {
        val mode = permissionManager.currentMode.value
        if (mode == PrivilegeMode.BASIC) {
            lastAugmentations = null
            lastBaseband = null
            return
        }
        runCatching { dumpsysAugmenter.augment() }
            .onSuccess { result -> if (result != null) lastAugmentations = result }
            .onFailure { Log.d(TAG, "dumpsys augment failed", it) }

        if (lastBaseband == null || augmentTickCounter % BASEBAND_REFRESH_TICKS == 0) {
            runCatching { getpropAugmenter.augment() }
                .onSuccess { result -> if (result != null) lastBaseband = result }
                .onFailure { Log.d(TAG, "getprop augment failed", it) }
        }
        augmentTickCounter += 1
    }

    /** One-shot refresh used on mode change so the UI sees the new tier
     *  without waiting for the next 1Hz tick. */
    private suspend fun refreshAugmentationsNow() {
        val mode = permissionManager.currentMode.value
        if (mode == PrivilegeMode.BASIC) return
        runCatching { dumpsysAugmenter.augment() }
            .onSuccess { result -> if (result != null) lastAugmentations = result }
            .onFailure { Log.d(TAG, "dumpsys augment failed", it) }
        runCatching { getpropAugmenter.augment() }
            .onSuccess { result -> if (result != null) lastBaseband = result }
            .onFailure { Log.d(TAG, "getprop augment failed", it) }
    }

    private fun computeCapability(mode: PrivilegeMode): SourceCapability {
        // Capability is mostly static per (mode, sdk) — cache by mode key.
        val cached = capabilityCache
        if (cached != null && capabilityKey == mode) return cached
        val cap = capabilityFor(mode, Build.VERSION.SDK_INT)
        capabilityCache = cap
        capabilityKey = mode
        return cap
    }

    /** Exposed for [ShizukuTelephonyProxy] consumers — useful when we want to
     *  re-parse `ServiceState.toString()` for fields the augmenter missed. */
    @Suppress("unused")
    internal suspend fun fetchShizukuServiceStateRaw(subId: Int): String? =
        if (permissionManager.currentMode.value == PrivilegeMode.SHIZUKU) {
            shizukuTelephonyProxy.getServiceStateRaw(subId)
        } else {
            null
        }

    private fun reconcileSubscriptions(subs: List<SubscriptionInfo>) {
        // Single intrinsic lock on [perSubState] keeps the add/remove + the
        // reader-side iteration in [synchronizedSnapshotOfStates] consistent.
        synchronized(perSubState) {
            val currentIds = subs.map { it.subscriptionId }.toSet()
            // Exclude the fallback id here — its lifecycle is owned solely by
            // the no-SIM if/else below, so the per-sub diff never detaches it.
            val toRemove = perSubState.keys.filterNot { it in currentIds || it == fallbackSubId }
            toRemove.forEach { subId ->
                perSubState.remove(subId)?.let { detachListener(it) }
            }
            for (info in subs) {
                val subId = info.subscriptionId
                val existing = perSubState[subId]
                if (existing != null) {
                    existing.simSlotIndex = info.simSlotIndex
                    existing.subscriptionInfo = info
                } else {
                    perSubState[subId] = SubState(
                        subId = subId,
                        simSlotIndex = info.simSlotIndex,
                        subscriptionInfo = info,
                    ).also { attachListener(it) }
                }
            }

            // No active subscription: keep exactly one fallback listener on
            // the default modem so the modem's scan results / overall
            // SignalStrength still surface (availability is device-dependent;
            // some modems report nothing without a SIM). When a real SIM
            // appears, tear it down and return to strict per-sub collection.
            if (subs.isEmpty()) {
                if (perSubState[fallbackSubId] == null && telephonyService.hasReadPhoneState()) {
                    perSubState[fallbackSubId] = SubState(
                        subId = fallbackSubId,
                        simSlotIndex = 0,
                        subscriptionInfo = null,
                    ).also { attachListener(it) }
                }
            } else {
                perSubState.remove(fallbackSubId)?.let { detachListener(it) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun attachListener(state: SubState) {
        val tm = telephonyService.managerFor(state.subId)
        val hasFineLocation = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                // CellInfoListener needs ACCESS_FINE_LOCATION; registering it
                // without the grant throws and used to drop the *whole*
                // callback (service state + signal strength included). Fall
                // back to the location-free set instead.
                val callback: TelephonyCallback = if (hasFineLocation) {
                    SubTelephonyCallbackWithCellInfo(state)
                } else {
                    SubTelephonyCallback(state)
                }
                try {
                    tm.registerTelephonyCallback(callbackExecutor, callback)
                    state.callback = callback
                } catch (e: SecurityException) {
                    if (callback !is SubTelephonyCallbackWithCellInfo) throw e
                    Log.w(TAG, "CellInfo callback denied for subId=${state.subId}; retrying without it", e)
                    val reduced = SubTelephonyCallback(state)
                    tm.registerTelephonyCallback(callbackExecutor, reduced)
                    state.callback = reduced
                }
            } else {
                val listener = SubPhoneStateListener(state)
                // Q/R: LISTEN_CELL_INFO / LISTEN_CELL_LOCATION need
                // ACCESS_FINE_LOCATION and LISTEN_DISPLAY_INFO_CHANGED (R)
                // needs READ_PHONE_STATE. listen() throws for the whole mask
                // when any flag is denied, so only ask for what's granted and
                // retry with the permission-free core on SecurityException.
                val coreMask = PhoneStateListener.LISTEN_SERVICE_STATE or
                    PhoneStateListener.LISTEN_SIGNAL_STRENGTHS or
                    PhoneStateListener.LISTEN_CALL_STATE
                var mask = coreMask
                if (hasFineLocation) {
                    mask = mask or PhoneStateListener.LISTEN_CELL_INFO or
                        PhoneStateListener.LISTEN_CELL_LOCATION
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    hasPermission(Manifest.permission.READ_PHONE_STATE)
                ) {
                    mask = mask or PhoneStateListener.LISTEN_DISPLAY_INFO_CHANGED
                }
                try {
                    @Suppress("DEPRECATION")
                    tm.listen(listener, mask)
                } catch (e: SecurityException) {
                    if (mask == coreMask) throw e
                    Log.w(TAG, "listen(mask=$mask) denied for subId=${state.subId}; retrying core flags", e)
                    @Suppress("DEPRECATION")
                    tm.listen(listener, coreMask)
                }
                state.legacyListener = listener
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "attachListener denied for subId=${state.subId}", e)
        } catch (e: Exception) {
            Log.w(TAG, "attachListener failed for subId=${state.subId}", e)
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun detachListener(state: SubState) {
        val tm = telephonyService.managerFor(state.subId)
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                state.callback?.let { tm.unregisterTelephonyCallback(it) }
                state.callback = null
            } else {
                @Suppress("DEPRECATION")
                state.legacyListener?.let { tm.listen(it, PhoneStateListener.LISTEN_NONE) }
                state.legacyListener = null
            }
        } catch (e: Exception) {
            Log.w(TAG, "detachListener failed for subId=${state.subId}", e)
        }
    }

    private fun refreshActiveCellInfo() {
        val subStates = synchronizedSnapshotOfStates()
        val now = System.currentTimeMillis()
        // Per-sub data (onCellInfoChanged / requestCellInfoUpdate) counts as
        // fresh for a few pulses; past that we fall back to getAllCellInfo().
        val staleMs = (refreshIntervalProvider.intervalMs.value * PER_SUB_STALE_PULSES)
            .coerceAtLeast(PER_SUB_STALE_MIN_MS)
        val multiSub = subStates.size > 1
        for (state in subStates) {
            // Seed so the snapshot we're about to emit always has *something*.
            // getAllCellInfo() is NOT subscription-scoped (it concatenates
            // every modem's cells even on a createForSubscriptionId manager),
            // so it must never overwrite fresh per-sub data, and on multi-SIM
            // it is filtered down to this sub's registered cells.
            if (now - state.perSubCellInfoAtMs > staleMs) {
                val all = telephonyService.getAllCellInfo(state.subId)
                state.cellInfoCache = if (multiSub) filterToSub(all, state.subId) else all
            }

            // On API 29+, getAllCellInfo() returns *only* the cached value —
            // it does NOT trigger a new modem measurement. That's why the
            // bar chart and neighbor table looked frozen: the cache was stale
            // because TelephonyCallback.onCellInfoChanged is only fired by
            // the system when *it* decides to push, and many OEMs throttle
            // that aggressively. Fire requestCellInfoUpdate() async to force
            // a fresh, per-sub measurement and publish it as soon as it lands.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                scope.launch {
                    runCatching {
                        val timeoutMs = (refreshIntervalProvider.intervalMs.value - 50L)
                            .coerceAtLeast(150L)
                        val fresh = withTimeoutOrNull(timeoutMs) {
                            telephonyService.requestCellInfoUpdate(state.subId).firstOrNull()
                        }
                        if (!fresh.isNullOrEmpty()) {
                            state.setPerSubCellInfo(fresh)
                            emitSnapshot()
                        }
                    }.onFailure { Log.w(TAG, "requestCellInfoUpdate failed for subId=${state.subId}", it) }
                }
            }
        }
    }

    /**
     * Narrow the modem-wide getAllCellInfo() list to cells that belong to
     * [subId]: registered cells whose PLMN matches the sub's registered
     * network. Neighbours are dropped — there's no way to tell which modem
     * measured them. A serving cell with no neighbours beats leaking the
     * other SIM's cells into this slot.
     */
    private fun filterToSub(all: List<CellInfo>, subId: Int): List<CellInfo> {
        val plmn = telephonyService.getNetworkOperator(subId) ?: return emptyList()
        return all.filter { it.isRegistered && it.plmnOrNull() == plmn }
    }

    private fun CellInfo.plmnOrNull(): String? {
        // CellInfo.getCellIdentity() is API 30 and the base-class MCC/MNC
        // getters are hidden; go through the concrete identity types.
        val (mcc, mnc) = when (this) {
            is CellInfoLte -> cellIdentity.let { it.mccString to it.mncString }
            is CellInfoGsm -> cellIdentity.let { it.mccString to it.mncString }
            is CellInfoWcdma -> cellIdentity.let { it.mccString to it.mncString }
            is CellInfoTdscdma -> cellIdentity.let { it.mccString to it.mncString }
            is CellInfoNr -> (cellIdentity as? CellIdentityNr)
                ?.let { it.mccString to it.mncString } ?: return null
            else -> return null
        }
        if (mcc == null || mnc == null) return null
        return mcc + mnc
    }

    private fun synchronizedSnapshotOfStates(): List<SubState> {
        // Reader-side snapshot — the writer side
        // ([reconcileSubscriptions]) holds [perSubMutex] for atomic
        // add/remove. `synchronized(perSubState)` here is enough to avoid
        // ConcurrentModificationException while iterating; per-state
        // fields are `@Volatile` so we don't need stricter ordering.
        return synchronized(perSubState) { perSubState.values.toList() }
    }

    /**
     * @param refreshDevice rebuild the (relatively expensive) [DeviceInfo].
     * Only the pulse passes true; callback- and event-driven emits reuse the
     * cached device info since battery / RAM / ROM / display don't change on a
     * cell-info or signal-strength callback.
     */
    private fun emitSnapshot(refreshDevice: Boolean = false) {
        val states = synchronized(perSubState) { perSubState.values.toList() }
        val defaultDataSubId = subscriptionService.getDefaultDataSubId()
        val defaultVoiceSubId = subscriptionService.getDefaultVoiceSubId()

        val sortedStates = states.sortedBy { it.simSlotIndex }
        val slots = sortedStates.map { buildSlot(it, defaultDataSubId, defaultVoiceSubId) }

        val activeIndex = slots.indexOfFirst { it.isDataSlot == 1 }.takeIf { it >= 0 } ?: 0
        // dumpsys prints one block per phone; show the active slot's block.
        // No fallback to another phone's block — that would mislabel CA/NR.
        val dumpsysAugmentation = lastAugmentations?.let { byPhone ->
            sortedStates.getOrNull(activeIndex)?.let { byPhone[it.simSlotIndex] }
                ?: byPhone.values.singleOrNull()
        }
        // BASIC (or a dumpsys miss): summarise CA / EN-DC from the public
        // framework APIs so the CA panel and 5G NSA flag aren't empty.
        // dumpsys doesn't report the TelephonyDisplayInfo override; carry the
        // framework's so the NSA label doesn't depend on which source won
        // (and doesn't flip when the augmenters pause for a lightweight hold).
        val activeState = sortedStates.getOrNull(activeIndex)
        val augmentation = dumpsysAugmentation?.let { aug ->
            if (aug.displayOverride != null) {
                aug
            } else {
                aug.copy(displayOverride = activeState?.overrideNetworkType?.let { FrameworkTelephonyMapper.overrideLabel(it) })
            }
        } ?: activeState?.let { frameworkAugmentation(it) }
        val mode = permissionManager.currentMode.value

        val device = if (refreshDevice || cachedDeviceInfo == null) {
            collectDeviceInfo().also { cachedDeviceInfo = it }
        } else {
            cachedDeviceInfo!!
        }

        _snapshots.value = _snapshots.value.copy(
            timestampMs = System.currentTimeMillis(),
            slots = slots,
            activeSlotIndex = activeIndex,
            device = device,
            augmentation = augmentation,
            baseband = lastBaseband,
            accessMode = mode,
            capability = computeCapability(mode),
        )
    }

    private fun buildSlot(
        state: SubState,
        defaultDataSubId: Int,
        defaultVoiceSubId: Int,
    ): Slot {
        val info = state.subscriptionInfo
        val simOperator = telephonyService.getSimOperator(state.subId)
        val mcc = simOperator?.takeIf { it.length >= 3 }?.substring(0, 3)
        val mnc = simOperator?.takeIf { it.length > 3 }?.substring(3)

        val baseSlot = Slot(
            slotSn = info?.simSlotIndex ?: -1,
            isDataSlot = if (state.subId == defaultDataSubId) 1 else 0,
            isVoiceSlot = if (state.subId == defaultVoiceSubId) 1 else 0,
            mcc = mcc,
            mnc = mnc,
            iccid = info?.iccId?.takeUnless { it.isEmpty() },
            netoperator = telephonyService.getNetworkOperatorName(state.subId),
            simoperator = telephonyService.getSimOperatorName(state.subId),
            datanet = networkTypeName(telephonyService.getDataNetworkType(state.subId)),
            voicenet = networkTypeName(telephonyService.getVoiceNetworkType(state.subId)),
        )

        val cells = state.cellInfoCache ?: emptyList()
        val registered = mutableListOf<Cell>()
        val neighbors = mutableListOf<Cell>()
        for (ci in cells) {
            val cell = slotInfoCollector.convert(ci, baseSlot)
            if (ci.isRegistered) registered.add(cell) else neighbors.add(cell)
        }

        // Pick the most-fresh registered cell as the serving one. CellularZ
        // does the same — `K` is the registered list, the head is treated as
        // primary. Prefer cells with `hasId() == true` so we don't promote
        // a metadata-only stub.
        val registeredServing = registered.firstOrNull { it.hasId() } ?: registered.firstOrNull()

        // Fallback chain for when no cell is registered (searching /
        // unregistered / no-SIM): the modem is often still measuring signal.
        // Surface it so the UI shows something useful instead of "no service".
        // 1) strongest same-RAT neighbor, 2) modem-wide SignalStrength.
        val (serving, fromFallback) = when {
            registeredServing != null -> registeredServing to false
            else -> {
                val neighborFallback = pickFallbackNeighbor(neighbors, baseSlot)
                if (neighborFallback != null) {
                    neighborFallback to true
                } else {
                    val ssCell = state.signalStrength
                        ?.let { slotInfoCollector.fromSignalStrength(it) }
                        ?.pickBest(baseSlot)
                    (ssCell ?: Cell()) to true
                }
            }
        }

        val servingState = deriveServingState(
            svc = state.serviceState,
            hasRegistered = registeredServing != null,
            hasSignal = serving.hasSignal(),
            subId = state.subId,
        )

        return baseSlot.copy(
            cell = serving,
            ncells = neighbors,
            servingState = servingState,
            servingFromFallback = fromFallback && servingState != ServingState.REGISTERED,
        )
    }

    /**
     * Root-free CA / EN-DC summary for one subscription — see
     * [FrameworkTelephonyMapper]. Null when the framework reported nothing
     * useful (API 29 with no bandwidth list or secondary cells).
     */
    private fun frameworkAugmentation(state: SubState): TelephonyAugmentation? {
        val bandwidths = runCatching {
            state.serviceState?.cellBandwidths?.toList()
        }.getOrNull().orEmpty()
        val carriers = state.cellInfoCache.orEmpty().mapNotNull { carrierInput(it) }
        return FrameworkTelephonyMapper.map(
            overrideNetworkType = state.overrideNetworkType,
            cellBandwidthsKhz = bandwidths,
            carriers = carriers,
            nowMs = System.currentTimeMillis(),
        )
    }

    private fun carrierInput(ci: CellInfo): FrameworkTelephonyMapper.CarrierInput? {
        val status = ci.cellConnectionStatus
        if (status != FrameworkTelephonyMapper.CONNECTION_PRIMARY_SERVING &&
            status != FrameworkTelephonyMapper.CONNECTION_SECONDARY_SERVING
        ) {
            return null
        }
        return when (ci) {
            is CellInfoLte -> {
                val id: CellIdentityLte = ci.cellIdentity
                FrameworkTelephonyMapper.CarrierInput(
                    rat = RatType.LTE,
                    connectionStatus = status,
                    pci = id.pci.validOrNull(),
                    arfcn = id.earfcn.validOrNull(),
                    band = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        id.bands.firstOrNull()?.validOrNull()
                    } else {
                        null
                    },
                    bandwidthKhz = id.bandwidth.validOrNull()?.takeIf { it > 0 },
                )
            }
            is CellInfoNr -> {
                val id = ci.cellIdentity as? CellIdentityNr ?: return null
                FrameworkTelephonyMapper.CarrierInput(
                    rat = RatType.NR,
                    connectionStatus = status,
                    pci = id.pci.validOrNull(),
                    arfcn = id.nrarfcn.validOrNull(),
                    band = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        id.bands.firstOrNull()?.validOrNull()
                    } else {
                        null
                    },
                )
            }
            else -> null
        }
    }

    /** CellIdentity getters return Int.MAX_VALUE (CellInfo.UNAVAILABLE) when unknown. */
    private fun Int.validOrNull(): Int? = takeIf { it != Int.MAX_VALUE && it >= 0 }

    /**
     * Comparable signal magnitude (dBm-ish; higher = stronger) drawn from the
     * cell's primary metric for its RAT. Used to rank fallback candidates.
     */
    private fun signalScore(cell: Cell): Int? =
        cell.rsrp ?: cell.ssRsrp ?: cell.csiRsrp
            ?: cell.rxlev ?: cell.cdmaDbm ?: cell.evdoDbm ?: cell.rssi

    /** Normalise a RAT label / datanet string to a coarse family for matching. */
    private fun ratFamilyOf(type: String?): String? = when {
        type == null -> null
        type.contains("NR", ignoreCase = true) -> "NR"
        type.contains("LTE", ignoreCase = true) -> "LTE"
        type.contains("TDSCDMA", ignoreCase = true) -> "TDSCDMA"
        type.contains("WCDMA", ignoreCase = true) -> "WCDMA"
        type.contains("GSM", ignoreCase = true) -> "GSM"
        type.contains("CDMA", ignoreCase = true) -> "CDMA"
        else -> null
    }

    /**
     * Strongest neighbor carrying a measurement, preferring the RAT family
     * the slot's data/voice network hints at so we don't promote an unrelated
     * band the modem happened to scan.
     */
    private fun pickFallbackNeighbor(neighbors: List<Cell>, slot: Slot): Cell? {
        val withSignal = neighbors.filter { it.hasSignal() }
        if (withSignal.isEmpty()) return null
        val family = ratFamilyOf(slot.datanet) ?: ratFamilyOf(slot.voicenet)
        val preferred = if (family != null) {
            withSignal.filter { ratFamilyOf(it.type) == family }
        } else {
            emptyList()
        }
        return (preferred.ifEmpty { withSignal })
            .maxByOrNull { signalScore(it) ?: Int.MIN_VALUE }
    }

    /**
     * Among modem-wide [SlotInfoCollector.fromSignalStrength] candidates, pick
     * the one matching the slot's expected RAT (else the strongest), so an
     * EN-DC modem reporting both LTE and NR doesn't flip the serving RAT.
     */
    private fun List<Cell>.pickBest(slot: Slot): Cell? {
        if (isEmpty()) return null
        val family = ratFamilyOf(slot.datanet) ?: ratFamilyOf(slot.voicenet)
        val preferred = if (family != null) filter { ratFamilyOf(it.type) == family } else emptyList()
        return (preferred.ifEmpty { this })
            .maxByOrNull { signalScore(it) ?: Int.MIN_VALUE }
    }

    /**
     * Map the radio's [ServiceState] (plus whether a registered cell / any
     * signal exists) to the coarse [ServingState] the UI banner reads.
     */
    private fun deriveServingState(
        svc: ServiceState?,
        hasRegistered: Boolean,
        hasSignal: Boolean,
        subId: Int,
    ): ServingState = when {
        hasRegistered -> ServingState.REGISTERED
        subId == fallbackSubId -> ServingState.NO_SIM
        svc?.state == ServiceState.STATE_POWER_OFF -> ServingState.POWER_OFF
        svc?.state == ServiceState.STATE_EMERGENCY_ONLY -> ServingState.EMERGENCY
        svc?.state == ServiceState.STATE_OUT_OF_SERVICE -> ServingState.SEARCHING
        hasSignal -> ServingState.SEARCHING
        else -> ServingState.UNKNOWN
    }

    private fun networkTypeName(networkType: Int): String? = when (networkType) {
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> null
        TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
        TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
        TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
        TelephonyManager.NETWORK_TYPE_HSDPA -> "HSDPA"
        TelephonyManager.NETWORK_TYPE_HSUPA -> "HSUPA"
        TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
        TelephonyManager.NETWORK_TYPE_CDMA -> "CDMA"
        TelephonyManager.NETWORK_TYPE_EVDO_0 -> "EVDO_0"
        TelephonyManager.NETWORK_TYPE_EVDO_A -> "EVDO_A"
        TelephonyManager.NETWORK_TYPE_EVDO_B -> "EVDO_B"
        TelephonyManager.NETWORK_TYPE_1xRTT -> "1xRTT"
        TelephonyManager.NETWORK_TYPE_IDEN -> "iDEN"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_EHRPD -> "eHRPD"
        TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPA+"
        TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
        TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "TD-SCDMA"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
        TelephonyManager.NETWORK_TYPE_NR -> "NR"
        else -> "UNKNOWN"
    }

    private fun collectDeviceInfo(): DeviceInfo {
        val battery = readBatterySnapshot()
        val ram = readRamGb()
        val rom = readRomGb()
        val display = readDisplayInfo()
        val javaVm = System.getProperty("java.vm.version") ?: ""
        val javaVmLabel = if (javaVm.isNotEmpty() && javaVm.firstOrNull()?.isDigit() == true
            && (javaVm.substringBefore('.').toIntOrNull() ?: 0) >= 2
        ) {
            "ART $javaVm"
        } else {
            "Dalvik $javaVm"
        }

        return DeviceInfo(
            batteryState = battery.state,
            batteryTechnology = battery.technology,
            batteryHealth = battery.health,
            batteryPowerSource = battery.powerSource,
            batteryPercent = battery.percent,
            batteryVoltage = battery.voltage,
            batteryTemperature = battery.temperature,
            batteryCapacityMah = battery.capacityMah,

            brand = Build.BRAND,
            model = Build.MODEL,
            hardware = Build.HARDWARE,
            supportedAbis = Build.SUPPORTED_ABIS?.joinToString(","),
            buildId = Build.ID,
            buildDisplay = Build.DISPLAY,
            board = Build.BOARD,
            product = Build.PRODUCT,
            device = Build.DEVICE,
            radio = runCatching { Build.getRadioVersion() }.getOrNull(),
            serial = "",
            screenSizeInches = display.sizeInches,
            screenWidthPx = display.widthPx,
            screenHeightPx = display.heightPx,
            displayWidthPx = display.widthPx,
            displayHeightPx = display.heightPx,
            screenDensityDpi = display.densityDpi,
            screenRefreshHz = display.refreshHz,
            ramTotalGb = ram?.total,
            ramUsedGb = ram?.used,
            romTotalGb = rom?.total,
            romUsedGb = rom?.used,

            sdkInt = Build.VERSION.SDK_INT,
            release = Build.VERSION.RELEASE,
            versionName = sdkCodeName(Build.VERSION.SDK_INT),
            bootloader = Build.BOOTLOADER,
            javaVm = javaVmLabel,
            osArchitecture = System.getProperty("os.arch"),
            osVersion = System.getProperty("os.version"),
            runtimeVersion = System.getProperty("java.vm.specification.version"),
        )
    }

    private data class BatteryFacts(
        val state: String? = null,
        val technology: String? = null,
        val health: String? = null,
        val powerSource: String? = null,
        val percent: Float? = null,
        val voltage: Float? = null,
        val temperature: Float? = null,
        val capacityMah: Int? = null,
    )

    private fun readBatterySnapshot(): BatteryFacts {
        val intent: Intent? = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (e: Exception) {
            Log.w(TAG, "registerReceiver(null, BATTERY_CHANGED) failed", e)
            null
        }
        if (intent == null) return BatteryFacts()

        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val state = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
            BatteryManager.BATTERY_STATUS_FULL -> "Full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not Charging"
            else -> null
        }
        val healthVal = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
        val health = when (healthVal) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over Voltage"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "Unspecified Failure"
            BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
            else -> null
        }
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val powerSource = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "AC"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
            else -> "Battery"
        }
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) (level * 100f / scale) else null
        val voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
        val voltage = if (voltageMv > 0) voltageMv / 1000f else null
        val tenthsC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val temperature = if (tenthsC != Int.MIN_VALUE) tenthsC / 10f else null
        val technology = intent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)
            ?.takeUnless { it.isEmpty() }

        val capacityMah = runCatching {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val charge = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: Int.MIN_VALUE
            if (charge != Int.MIN_VALUE && charge > 0) (charge / 1000) else null
        }.getOrNull()

        return BatteryFacts(
            state = state,
            technology = technology,
            health = health,
            powerSource = powerSource,
            percent = percent,
            voltage = voltage,
            temperature = temperature,
            capacityMah = capacityMah,
        )
    }

    private data class UsedTotal(val used: Float, val total: Float)

    private fun readRamGb(): UsedTotal? = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val totalGb = mi.totalMem / 1024f / 1024f / 1024f
        val usedGb = (mi.totalMem - mi.availMem) / 1024f / 1024f / 1024f
        UsedTotal(used = usedGb, total = totalGb)
    }.getOrNull()

    private fun readRomGb(): UsedTotal? = runCatching {
        val data = context.filesDir
        val stat = StatFs(data.absolutePath)
        val total = stat.blockCountLong * stat.blockSizeLong
        val avail = stat.availableBlocksLong * stat.blockSizeLong
        UsedTotal(
            used = (total - avail) / 1024f / 1024f / 1024f,
            total = total / 1024f / 1024f / 1024f,
        )
    }.getOrNull()

    private data class DisplayFacts(
        val widthPx: Int? = null,
        val heightPx: Int? = null,
        val densityDpi: Int? = null,
        val refreshHz: Int? = null,
        val sizeInches: Float? = null,
    )

    @Suppress("DEPRECATION")
    private fun readDisplayInfo(): DisplayFacts = runCatching {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display: Display = wm.defaultDisplay
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        val widthIn = metrics.widthPixels / metrics.xdpi
        val heightIn = metrics.heightPixels / metrics.ydpi
        val diag = kotlin.math.sqrt((widthIn * widthIn + heightIn * heightIn).toDouble()).toFloat()
        DisplayFacts(
            widthPx = metrics.widthPixels,
            heightPx = metrics.heightPixels,
            densityDpi = metrics.densityDpi,
            refreshHz = display.refreshRate.toInt(),
            sizeInches = if (diag.isFinite() && diag > 0) diag else null,
        )
    }.getOrElse { DisplayFacts() }

    private fun sdkCodeName(sdk: Int): String = when (sdk) {
        36 -> "BAKLAVA"
        35 -> "VANILLA_ICE_CREAM"
        34 -> "UPSIDE_DOWN_CAKE"
        33 -> "TIRAMISU"
        32 -> "S_V2"
        31 -> "S"
        30 -> "R"
        29 -> "Q"
        else -> ""
    }

    /** Internal mutable per-subscription state. Mutation guarded by [perSubMutex]. */
    private class SubState(
        val subId: Int,
        var simSlotIndex: Int,
        var subscriptionInfo: SubscriptionInfo?,
    ) {
        @Volatile var cellInfoCache: List<CellInfo>? = null
        /** Wall time of the last subscription-scoped cell-info write; 0 = never. */
        @Volatile var perSubCellInfoAtMs: Long = 0L
        @Volatile var serviceState: ServiceState? = null
        @Volatile var signalStrength: SignalStrength? = null
        /** TelephonyDisplayInfo.getOverrideNetworkType() (API 30+); null until reported. */
        @Volatile var overrideNetworkType: Int? = null

        var callback: TelephonyCallback? = null
        var legacyListener: PhoneStateListener? = null

        /**
         * Record cell info from a subscription-scoped source. An empty/null
         * push doesn't count as fresh, so the next pulse may still seed from
         * getAllCellInfo() instead of showing nothing for the stale window.
         */
        fun setPerSubCellInfo(cells: List<CellInfo>?) {
            cellInfoCache = cells
            perSubCellInfoAtMs = if (cells.isNullOrEmpty()) 0L else System.currentTimeMillis()
        }
    }

    /**
     * Location-free callback set: service state, signal strength and the
     * TelephonyDisplayInfo icon state (no permission needed when targeting
     * S+). Registered on its own when ACCESS_FINE_LOCATION is missing.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private open inner class SubTelephonyCallback(val state: SubState) :
        TelephonyCallback(),
        TelephonyCallback.ServiceStateListener,
        TelephonyCallback.SignalStrengthsListener,
        TelephonyCallback.DisplayInfoListener {

        override fun onServiceStateChanged(serviceState: ServiceState) {
            state.serviceState = serviceState
            emitSnapshot()
        }

        override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
            state.signalStrength = signalStrength
            emitSnapshot()
        }

        override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
            state.overrideNetworkType = telephonyDisplayInfo.overrideNetworkType
            emitSnapshot()
        }
    }

    /** Full set: adds CellInfoListener (requires ACCESS_FINE_LOCATION). */
    @RequiresApi(Build.VERSION_CODES.S)
    private inner class SubTelephonyCallbackWithCellInfo(state: SubState) :
        SubTelephonyCallback(state),
        TelephonyCallback.CellInfoListener {

        override fun onCellInfoChanged(cellInfo: MutableList<CellInfo>) {
            state.setPerSubCellInfo(cellInfo.toList())
            emitSnapshot()
        }
    }

    // PhoneStateListener is deprecated (API 31+) but kept as the pre-S fallback;
    // its overridden callbacks are deprecated by inheritance (OVERRIDE_DEPRECATION).
    // Uses the Executor constructor (public since API 29 = minSdk): the no-arg
    // one binds to Looper.myLooper(), which is null on the Dispatchers.Default
    // thread that attaches listeners, so construction would throw.
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private inner class SubPhoneStateListener(
        val state: SubState,
    ) : PhoneStateListener(callbackExecutor) {
        override fun onCellInfoChanged(cellInfo: MutableList<CellInfo>?) {
            state.setPerSubCellInfo(cellInfo?.toList())
            emitSnapshot()
        }

        override fun onServiceStateChanged(serviceState: ServiceState?) {
            state.serviceState = serviceState
            emitSnapshot()
        }

        override fun onSignalStrengthsChanged(signalStrength: SignalStrength?) {
            state.signalStrength = signalStrength
            emitSnapshot()
        }

        // Only delivered on API 30 (LISTEN_DISPLAY_INFO_CHANGED is added to
        // the mask there); API 31+ uses SubTelephonyCallback instead.
        @RequiresApi(Build.VERSION_CODES.R)
        override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
            state.overrideNetworkType = telephonyDisplayInfo.overrideNetworkType
            emitSnapshot()
        }
    }

    companion object {
        private const val TAG = "OM-CellularRepository"
        private const val POLL_INTERVAL_MS = 1000L
        private const val BASEBAND_REFRESH_TICKS = 5
        private const val PER_SUB_STALE_PULSES = 3L
        private const val PER_SUB_STALE_MIN_MS = 3_000L

        /** Pulse cadence while only lightweight holds keep the listeners alive. */
        private const val LIGHTWEIGHT_PULSE_MS = 5_000L

        /**
         * Pure function that maps [mode] x [sdk] to the field-availability
         * matrix the UI consumes. Extracted so unit tests can verify the
         * matrix without having to instantiate the full repository (which
         * pulls in TelephonyManager and SubscriptionManager).
         */
        fun capabilityFor(mode: PrivilegeMode, sdk: Int): SourceCapability = when (mode) {
            // BASIC: no dumpsys, but the public framework still yields a CA
            // summary (ServiceState.getCellBandwidths + SECONDARY_SERVING
            // cells, API 28+) and, from API 30, the TelephonyDisplayInfo
            // 5G NSA / 5G+ state used as the EN-DC indicator.
            PrivilegeMode.BASIC -> SourceCapability(
                canReadServingCells = true,
                canReadNeighbors = true,
                canReadBasebandVersion = true,
                canReadCarrierAggregationMatrix = true,
                canReadEndcStatus = sdk >= Build.VERSION_CODES.R,
                caFromFramework = true,
                canReadDisplayInfo = sdk >= Build.VERSION_CODES.R,
            )
            PrivilegeMode.ADB -> SourceCapability(
                canReadServingCells = true,
                canReadNeighbors = true,
                canReadNrFrequencyRange = sdk >= Build.VERSION_CODES.R,
                // dumpsys CA matrix from R; below that the framework summary.
                canReadCarrierAggregationMatrix = true,
                caFromFramework = sdk < Build.VERSION_CODES.R,
                canReadEndcStatus = sdk >= Build.VERSION_CODES.R,
                canReadFullServiceState = false,
                canReadImeiPerSlot = false,
                canReadBasebandVersion = true,
                canReadVolteStatus = sdk >= Build.VERSION_CODES.Q,
                canSetPreferredNetworkType = false,
                canReadDisplayInfo = sdk >= Build.VERSION_CODES.R,
            )
            PrivilegeMode.SHIZUKU -> SourceCapability(
                canReadServingCells = true,
                canReadNeighbors = true,
                canReadNrFrequencyRange = sdk >= Build.VERSION_CODES.R,
                // dumpsys CA matrix from R; below that the framework summary.
                canReadCarrierAggregationMatrix = true,
                caFromFramework = sdk < Build.VERSION_CODES.R,
                canReadEndcStatus = sdk >= Build.VERSION_CODES.R,
                canReadFullServiceState = sdk >= Build.VERSION_CODES.P,
                canReadImeiPerSlot = sdk >= Build.VERSION_CODES.O,
                canReadBasebandVersion = true,
                canReadVolteStatus = sdk >= Build.VERSION_CODES.Q,
                canSetPreferredNetworkType = false,
                canReadDisplayInfo = sdk >= Build.VERSION_CODES.R,
            )
            PrivilegeMode.ROOT -> SourceCapability(
                canReadServingCells = true,
                canReadNeighbors = true,
                canReadNrFrequencyRange = sdk >= Build.VERSION_CODES.R,
                // dumpsys CA matrix from R; below that the framework summary.
                canReadCarrierAggregationMatrix = true,
                caFromFramework = sdk < Build.VERSION_CODES.R,
                canReadEndcStatus = sdk >= Build.VERSION_CODES.R,
                canReadFullServiceState = sdk >= Build.VERSION_CODES.P,
                canReadImeiPerSlot = sdk >= Build.VERSION_CODES.O,
                canReadBasebandVersion = true,
                canReadVolteStatus = true,
                canSetPreferredNetworkType = true,
                canReadDisplayInfo = sdk >= Build.VERSION_CODES.R,
            )
        }
    }
}

/** Convenience wrapper used by tests / consumers that don't want to inject the scope. */
fun CellularRepository.snapshotsAsStateFlow(scope: CoroutineScope): StateFlow<CellularSnapshot> =
    snapshots.stateIn(scope, SharingStarted.Eagerly, snapshots.value)
