package com.cloudorz.openmonitor.core.data.signal

import com.cloudorz.openmonitor.core.model.signal.Operator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IccidAnalyzerTest {

    @Test
    fun `null and short ICCIDs return null`() {
        assertNull(IccidAnalyzer.analyze(null))
        assertNull(IccidAnalyzer.analyze(""))
        assertNull(IccidAnalyzer.analyze("898"))
    }

    @Test
    fun `unrecognised prefix returns null`() {
        assertNull(IccidAnalyzer.analyze("898602012345678901"))
        assertNull(IccidAnalyzer.analyze("123456789012345"))
    }

    @Test
    fun `CMCC ICCID extracts province year supplier`() {
        // Layout (pos 0..n):
        //   0..5 = prefix 898600
        //   6    = business code   ("0" -> 159 head)
        //   7    = sub-code         ("9")
        //   8..9 = province         ("01" -> 北京)
        //   10..11 = year           ("20" -> 2020)
        //   12   = supplier         ("0" -> 雅斯拓)
        val info = IccidAnalyzer.analyze("8986000901200468123")!!
        assertEquals(Operator.CMCC, info.operator)
        assertEquals("北京", info.province)
        assertEquals("2020", info.year)
        assertEquals("雅斯拓", info.supplier)
        assertEquals("中国移动", info.operatorName)
        assertEquals("?1599*******", info.msisdn)
    }

    @Test
    fun `CMCC pre-2000 issuance year decoded as 19xx`() {
        // pos10 == '9' -> "19xx" branch. Build with province 01, year 98.
        val info = IccidAnalyzer.analyze("898600090198012345")!!
        assertEquals("1998", info.year)
    }

    @Test
    fun `CUCC ICCID extracts year and province`() {
        // 898601 prefix; pos6-7 = "21" -> 2021; pos9-10 = "11" -> 北京.
        val info = IccidAnalyzer.analyze("8986012101112345")!!
        assertEquals(Operator.CUCC, info.operator)
        assertEquals("中国联通", info.operatorName)
        assertEquals("2021", info.year)
        assertEquals("北京", info.province)
    }

    @Test
    fun `CTCC ICCID resolves direct city code`() {
        // pos6-7 = year "20"; pos10..12 = "010" -> 北京市 (direct city table).
        val info = IccidAnalyzer.analyze("8986032099010012345")!!
        assertEquals(Operator.CTCC, info.operator)
        assertEquals("中国电信", info.operatorName)
        assertEquals("2020", info.year)
        assertEquals("北京市", info.city)
        assertEquals("北京市", info.province)
    }

    @Test
    fun `CTCC ICCID resolves nested province city`() {
        // pos10..12 = "311" -> 河北省 / 石家庄
        val info = IccidAnalyzer.analyze("8986032099311012345")!!
        assertEquals("河北省", info.province)
        assertEquals("石家庄", info.city)
    }

    @Test
    fun `CTCC unknown city code keeps null`() {
        val info = IccidAnalyzer.analyze("8986032099000123456")!!
        assertNull(info.city)
    }
}
