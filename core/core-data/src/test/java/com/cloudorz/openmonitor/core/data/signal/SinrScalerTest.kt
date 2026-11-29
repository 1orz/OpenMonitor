package com.cloudorz.openmonitor.core.data.signal

import android.content.Context
import android.content.SharedPreferences
import com.cloudorz.openmonitor.core.model.signal.Cell
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Covers the four code paths in [SinrScaler.applySinr]:
 *   1. Huawei + small range  : raw * boost-multiplier (10 or 1)
 *   2. Huawei + large range  : raw kept; boost flipped off and persisted
 *   3. non-Huawei + API >= 30: raw * 10
 *   4. non-Huawei + API < 30 : raw raw
 *
 * Sentinel restoration: result null but previous == -10 -> -10.
 *
 * Build state is fed via the [SinrScaler.manufacturerOverride] /
 * [SinrScaler.sdkIntOverride] internal hooks since `Build.MANUFACTURER`
 * is not mockable on the desktop JVM.
 */
class SinrScalerTest {

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var editor: SharedPreferences.Editor

    @Before
    fun setUp() {
        prefs = mockk(relaxed = true)
        editor = mockk(relaxed = true)
        every { prefs.edit() } returns editor
        every { prefs.getBoolean(any(), any()) } returns true
        every { editor.putBoolean(any(), any()) } returns editor
        every { editor.apply() } just runs

        context = mockk()
        every { context.getSharedPreferences(any(), any()) } returns prefs
    }

    private fun newScaler(manufacturer: String, sdk: Int): SinrScaler =
        SinrScaler(context).apply {
            manufacturerOverride = manufacturer
            sdkIntOverride = sdk
        }

    @Test
    fun `non-Huawei API 30+ multiplies SINR by 10`() {
        val scaler = newScaler("samsung", 31)
        val out = scaler.applySinr(15, Cell())
        assertEquals(150, out.sinr)
    }

    @Test
    fun `non-Huawei API below 30 keeps raw value`() {
        val scaler = newScaler("samsung", 29)
        val out = scaler.applySinr(13, Cell())
        assertEquals(13, out.sinr)
    }

    @Test
    fun `Huawei small range with boost on multiplies by 10`() {
        val scaler = newScaler("HUAWEI", 31)
        val out = scaler.applySinr(20, Cell())
        assertEquals(200, out.sinr)
    }

    @Test
    fun `Huawei large range disables boost and keeps raw`() {
        val scaler = newScaler("HONOR", 31)
        val out = scaler.applySinr(150, Cell())
        assertEquals(150, out.sinr)
        // Boost is now off — next small-range sample should not multiply.
        val after = scaler.applySinr(15, Cell())
        assertEquals(15, after.sinr)
    }

    @Test
    fun `Huawei out-of-range keeps previous`() {
        val scaler = newScaler("HUAWEI", 31)
        val out = scaler.applySinr(2000, Cell(sinr = 50))
        assertEquals(50, out.sinr)
    }

    @Test
    fun `sentinel result restores previous -10`() {
        val scaler = newScaler("samsung", 29)
        // raw=0 -> 0 (since SDK<30, no x10) -> sentinel -> null; prev was
        // -10 -> restored to -10.
        val out = scaler.applySinr(0, Cell(sinr = -10))
        assertEquals(-10, out.sinr)
    }

    @Test
    fun `sentinel result without previous -10 stays null`() {
        val scaler = newScaler("samsung", 31)
        // raw=0 -> 0*10=0 -> sentinel -> null; prev null -> null.
        val out = scaler.applySinr(0, Cell())
        assertNull(out.sinr)
    }

    @Test
    fun `null input is no-op`() {
        val scaler = newScaler("samsung", 31)
        val original = Cell(sinr = 50)
        val out = scaler.applySinr(null, original)
        assertEquals(original, out)
    }
}
