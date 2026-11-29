@file:Suppress("DEPRECATION")

package com.cloudorz.openmonitor.core.data.signal

import android.os.Build
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoCdma
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoTdscdma
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrength
import android.telephony.CellSignalStrengthCdma
import android.telephony.CellSignalStrengthGsm
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.CellSignalStrengthTdscdma
import android.telephony.CellSignalStrengthWcdma
import android.telephony.SignalStrength
import com.cloudorz.openmonitor.core.model.signal.Cell
import com.cloudorz.openmonitor.core.model.signal.Slot
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Per-call CellInfo to [Cell] converter — equivalent to CellularZ's
 * `SlotInfo.a()` + `SlotInfo.f()`. Uses [SignalSentinel] for filtering and
 * [SinrScaler] for the OEM-specific SINR unit normalisation.
 *
 * Stateless: pass the parent [Slot] for operator detection (TDSCDMA flag,
 * NR band fallback) and receive a fresh [Cell] back. The repository
 * aggregates these into the snapshot.
 */
@Singleton
class SlotInfoCollector @Inject constructor(
    private val sinrScaler: SinrScaler,
) {
    /**
     * Convert one [CellInfo] sample into a [Cell]. Caller decides whether
     * the result is the registered/serving cell (CellInfo.isRegistered)
     * or a neighbor.
     */
    fun convert(cellInfo: CellInfo, slot: Slot): Cell {
        var cell = Cell()
        cell = when (cellInfo) {
            is CellInfoLte -> populateLte(cell, cellInfo)
            is CellInfoGsm -> populateGsm(cell, cellInfo)
            is CellInfoWcdma -> populateWcdma(cell, cellInfo, slot)
            is CellInfoTdscdma -> populateTdscdma(cell, cellInfo)
            is CellInfoCdma -> populateCdma(cell, cellInfo)
            is CellInfoNr -> populateNr(cell, cellInfo, slot)
            else -> cell
        }
        return cell
    }

    /**
     * Convert a modem-wide [SignalStrength] into one [Cell] per reported RAT.
     * This is the *no-CellInfo* fallback path: while searching / unregistered
     * (and crucially when `ACCESS_FINE_LOCATION` is denied so `getAllCellInfo`
     * returns empty), the modem can still report overall signal here. The
     * resulting cells carry signal only — no identity (`hasId() == false`) —
     * so [Cell.type] is inferred from the [CellSignalStrength] subtype.
     *
     * `getCellSignalStrengths()` is stable from API 29 (project minSdk), so no
     * version guard is needed. EN-DC modems report both LTE and NR entries;
     * the caller picks the best one.
     */
    fun fromSignalStrength(ss: SignalStrength): List<Cell> =
        ss.cellSignalStrengths.mapNotNull { css ->
            val type = ratTypeFor(css) ?: return@mapNotNull null
            populateGenericSignal(Cell(type = type), css).takeIf { it.hasSignal() }
        }

    private fun ratTypeFor(css: CellSignalStrength): String? = when (css) {
        is CellSignalStrengthNr -> "NR"
        is CellSignalStrengthLte -> "LTE"
        is CellSignalStrengthTdscdma -> "TDSCDMA"
        is CellSignalStrengthWcdma -> "WCDMA"
        is CellSignalStrengthGsm -> "GSM"
        is CellSignalStrengthCdma -> "CDMA"
        else -> null
    }

    private fun populateLte(cell: Cell, ci: CellInfoLte): Cell {
        var c = cell.copy(type = "LTE")
        val identity = ci.cellIdentity
        c = c.copy(
            tac = SignalSentinel.filter(identity.tac, SignalSentinel.TAC_SENTINELS),
            pci = SignalSentinel.filter(identity.pci, SignalSentinel.PCI_SENTINELS),
            eci = SignalSentinel.filter(identity.ci, SignalSentinel.ECI_SENTINELS),
            bandWidth = if (Build.VERSION.SDK_INT >= 28)
                SignalSentinel.filter(identity.bandwidth, SignalSentinel.BAND_WIDTH_SENTINELS)
            else c.bandWidth,
            earfcn = SignalSentinel.filter(identity.earfcn, SignalSentinel.EARFCN_SENTINELS),
        )
        return populateLteSignal(c, ci.cellSignalStrength)
    }

    private fun populateLteSignal(cell: Cell, css: CellSignalStrengthLte): Cell {
        var c = cell
        if (c.rsrp == null) {
            c = c.copy(rsrp = SignalSentinel.filter(css.rsrp, SignalSentinel.RSRP_SENTINELS))
        }
        // RSSI: API 29+ exposes rssi directly. Below that AOSP didn't
        // expose it through CellSignalStrength so the Cell.rssi stays null
        // until the legacy onSignalStrengths path supplies it.
        val rawRssi: Number? = if (Build.VERSION.SDK_INT >= 29) css.rssi else null
        if (rawRssi != null) {
            val v = rawRssi.toInt()
            val newRssi = if (v > 0)
                SignalSentinel.filter(v * 2 - 113, SignalSentinel.RSSI_SENTINELS)
            else
                SignalSentinel.filter(v, SignalSentinel.RSSI_SENTINELS)
            if (newRssi != null) {
                val current = c.rssi
                c = if (current == null) {
                    c.copy(rssi = newRssi)
                } else {
                    val rsrp = c.rsrp
                    if (rsrp != null && rsrp >= current && newRssi > current) {
                        c.copy(rssi = newRssi)
                    } else c
                }
            }
        }
        if (c.rsrq == null) {
            c = c.copy(rsrq = SignalSentinel.filter(css.rsrq, SignalSentinel.RSRQ_SENTINELS))
        }
        if (c.sinr == null || c.sinr == -10) {
            val rawSinr = css.rssnr
            // OEM-specific re-arm: if we already turned the boost off but
            // the level/sinr pair looks suspicious, flip it back on so
            // the next sample gets the ×10 treatment.
            val level = css.level
            if ((level == 4 && rawSinr < 45) ||
                (level == 3 && rawSinr < 13) ||
                (level == 2 && rawSinr < 5)
            ) {
                sinrScaler.reArmBoost()
            }
            c = sinrScaler.applySinr(rawSinr, c)
        }
        c = c.copy(cqi = SignalSentinel.filter(css.cqi, SignalSentinel.CQI_SENTINELS))
        return c
    }

    private fun populateGsm(cell: Cell, ci: CellInfoGsm): Cell {
        var c = cell.copy(type = "GSM")
        val identity = ci.cellIdentity
        c = c.copy(
            lac = SignalSentinel.filter(identity.lac, SignalSentinel.LAC_SENTINELS),
            ci = SignalSentinel.filter(identity.cid, SignalSentinel.CI_SENTINELS),
            arfcn = SignalSentinel.filter(identity.arfcn, SignalSentinel.GSM_ARFCN_SENTINELS),
            bsic = SignalSentinel.filter(identity.bsic, SignalSentinel.BSIC_SENTINELS),
        )
        c = populateGenericSignal(c, ci.cellSignalStrength)
        return c
    }

    private fun populateWcdma(cell: Cell, ci: CellInfoWcdma, slot: Slot): Cell {
        // CellularZ forces TDSCDMA on CMCC SIMs. This stays here for fidelity
        // even though the flag is operator-heuristic-based. Devices roaming
        // outside CMCC will still be tagged as TDSCDMA — see notes 01 §10
        // gotcha #7.
        val type = if (slot.isCMCC()) "TDSCDMA" else "WCDMA"
        var c = cell.copy(type = type)
        val identity = ci.cellIdentity
        c = c.copy(
            lac = SignalSentinel.filter(identity.lac, SignalSentinel.LAC_SENTINELS),
            ci = SignalSentinel.filter(identity.cid, SignalSentinel.CI_SENTINELS),
            psc = SignalSentinel.filter(identity.psc, SignalSentinel.PSC_SENTINELS),
            uarfcn = SignalSentinel.filter(identity.uarfcn, SignalSentinel.UARFCN_SENTINELS),
        )
        c = populateGenericSignal(c, ci.cellSignalStrength)
        return c
    }

    private fun populateTdscdma(cell: Cell, ci: CellInfoTdscdma): Cell {
        var c = cell.copy(type = "TDSCDMA")
        val identity = ci.cellIdentity
        c = c.copy(
            lac = SignalSentinel.filter(identity.lac, SignalSentinel.LAC_SENTINELS),
            ci = SignalSentinel.filter(identity.cid, SignalSentinel.CI_SENTINELS),
            uarfcn = SignalSentinel.filter(identity.uarfcn, SignalSentinel.UARFCN_SENTINELS),
        )
        c = populateGenericSignal(c, ci.cellSignalStrength)
        return c
    }

    private fun populateCdma(cell: Cell, ci: CellInfoCdma): Cell {
        var c = cell.copy(type = "CDMA")
        val identity = ci.cellIdentity
        c = c.copy(
            nid = SignalSentinel.filter(identity.networkId, SignalSentinel.NID_SENTINELS),
            bid = SignalSentinel.filter(identity.basestationId, SignalSentinel.BID_SENTINELS),
            sid = SignalSentinel.filter(identity.systemId, SignalSentinel.SID_SENTINELS),
        )
        c = populateGenericSignal(c, ci.cellSignalStrength)
        return c
    }

    private fun populateNr(cell: Cell, ci: CellInfoNr, slot: Slot): Cell {
        var c = cell.copy(type = "NR")
        val identity = ci.cellIdentity as? CellIdentityNr ?: return c
        c = c.copy(
            nrarfcn = SignalSentinel.filter(identity.nrarfcn, SignalSentinel.NRARFCN_SENTINELS),
            nci = SignalSentinel.filter(identity.nci, SignalSentinel.NCI_SENTINELS),
            nrTac = SignalSentinel.filter(identity.tac, SignalSentinel.TAC_SENTINELS),
            nrPci = SignalSentinel.filter(identity.pci, SignalSentinel.PCI_SENTINELS),
            nrBands = NrArfcnLookup.resolveBands(identity, slot),
        )
        c = populateGenericSignal(c, ci.cellSignalStrength)
        return c
    }

    private fun populateGenericSignal(cell: Cell, css: CellSignalStrength): Cell {
        return when (css) {
            is CellSignalStrengthLte -> populateLteSignal(cell, css)
            is CellSignalStrengthGsm -> {
                if (cell.rxlev == null) {
                    cell.copy(rxlev = SignalSentinel.filter(css.dbm, SignalSentinel.GSM_RXLEV_SENTINELS))
                } else cell
            }
            is CellSignalStrengthWcdma -> {
                if (cell.rxlev == null) {
                    val v = SignalSentinel.filter(css.dbm, SignalSentinel.WCDMA_RXLEV_SENTINELS)
                    if (v != null) cell.copy(rxlev = v) else cell
                } else cell
            }
            is CellSignalStrengthTdscdma -> {
                if (cell.rxlev == null) {
                    val v = SignalSentinel.filter(css.dbm, SignalSentinel.WCDMA_RXLEV_SENTINELS)
                    if (v != null) cell.copy(rxlev = v) else cell
                } else cell
            }
            is CellSignalStrengthCdma -> {
                var c = cell
                if (c.cdmaDbm == null) {
                    c = c.copy(cdmaDbm = SignalSentinel.filter(css.cdmaDbm, SignalSentinel.CDMA_DBM_SENTINELS))
                }
                if (c.cdmaEcio == null) {
                    c = c.copy(cdmaEcio = SignalSentinel.filter(css.cdmaEcio, SignalSentinel.CDMA_ECIO_SENTINELS))
                }
                if (c.evdoDbm == null) {
                    c = c.copy(evdoDbm = SignalSentinel.filter(css.evdoDbm, SignalSentinel.EVDO_DBM_SENTINELS))
                }
                if (c.evdoEcio == null) {
                    c = c.copy(evdoEcio = SignalSentinel.filter(css.evdoEcio, SignalSentinel.EVDO_ECIO_SENTINELS))
                }
                if (c.evdoSnr == null) {
                    c = c.copy(evdoSnr = SignalSentinel.filter(css.evdoSnr, SignalSentinel.EVDO_SNR_SENTINELS))
                }
                c
            }
            is CellSignalStrengthNr -> populateNrSignal(cell, css)
            else -> cell
        }
    }

    private fun populateNrSignal(cell: Cell, css: CellSignalStrengthNr): Cell {
        // Math.abs(...) * -1 enforces a non-positive dBm reading. CellularZ
        // does this because some OEM drivers report magnitudes (positive
        // numbers) and others report dBm (negative). Without this both
        // styles would produce dramatically different ranges in the UI.
        var c = cell
        if (c.csiRsrp == null) {
            c = c.copy(csiRsrp = SignalSentinel.filter(abs(css.csiRsrp) * -1, SignalSentinel.NR_RSRP_SENTINELS))
        }
        if (c.csiRsrq == null) {
            c = c.copy(csiRsrq = SignalSentinel.filter(abs(css.csiRsrq) * -1, SignalSentinel.NR_RSRQ_SENTINELS))
        }
        if (c.csiSinr == null) {
            c = c.copy(csiSinr = SignalSentinel.filter(css.csiSinr, SignalSentinel.NR_SINR_SENTINELS))
        }
        if (c.ssRsrp == null) {
            c = c.copy(ssRsrp = SignalSentinel.filter(abs(css.ssRsrp) * -1, SignalSentinel.NR_RSRP_SENTINELS))
        }
        if (c.ssRsrq == null) {
            c = c.copy(ssRsrq = SignalSentinel.filter(abs(css.ssRsrq) * -1, SignalSentinel.NR_RSRQ_SENTINELS))
        }
        if (c.ssSinr == null) {
            c = c.copy(ssSinr = SignalSentinel.filter(css.ssSinr, SignalSentinel.NR_SINR_SENTINELS))
        }
        return c
    }
}
