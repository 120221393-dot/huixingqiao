package com.gggateway.gateway

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProxyPortRangesTest {
    private fun parsed(raw: String): List<String> =
        ProxyPortRanges.parse(raw).map { it.toSingBox() }

    @Test
    fun `单区间`() {
        assertEquals(listOf("20000:30000"), parsed("20000-30000"))
    }

    @Test
    fun `逗号分隔的混合段`() {
        assertEquals(listOf("20000:20000", "20001:30000", "443:443"), parsed("20000,20001-30000,443"))
    }

    @Test
    fun `带空格与首尾空白`() {
        assertEquals(listOf("20000:30000", "443:443"), parsed("  20000-30000 , 443  "))
    }

    @Test
    fun `非法段被忽略`() {
        assertEquals(listOf("443:443"), parsed("abc,0,65536,-1,70000-80000,443"))
    }

    @Test
    fun `区间越界或倒序被忽略`() {
        assertTrue(parsed("0-100").isEmpty())
        assertTrue(parsed("30000-20000").isEmpty())
        assertTrue(parsed("1-70000").isEmpty())
    }

    @Test
    fun `去重保持首次出现顺序`() {
        assertEquals(listOf("20000:30000", "443:443"), parsed("20000-30000,443,20000-30000"))
    }

    @Test
    fun `空与非法输入返回空`() {
        assertTrue(parsed("").isEmpty())
        assertTrue(parsed("   ").isEmpty())
        assertTrue(parsed(",,,").isEmpty())
    }
}
