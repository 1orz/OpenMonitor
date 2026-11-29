package com.cloudorz.openmonitor.core.model.display

/**
 * Live state of the default display, from public `Display` APIs — usable
 * without root. This is the panel / compositor rate, NOT the frame rate any
 * app is rendering at.
 *
 * @property refreshRateHz current `Display.getRefreshRate()`.
 * @property maxRefreshRateHz highest rate among the supported modes.
 * @property hdrSdrRatio `Display.getHdrSdrRatio()` (API 34+) when the
 *   platform reports it; 1.0 = no HDR headroom in use.
 * @property hasArrSupport `Display.hasArrSupport()` (API 36+), null below.
 */
data class LiveDisplayState(
    val refreshRateHz: Float = 0f,
    val maxRefreshRateHz: Float = 0f,
    val hdrSdrRatio: Float? = null,
    val hasArrSupport: Boolean? = null,
)
