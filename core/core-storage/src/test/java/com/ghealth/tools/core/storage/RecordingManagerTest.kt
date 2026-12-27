package com.ghealth.tools.core.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RecordingManagerTest {

    @Test
    fun `explicit marker wins over counter wrap`() {
        assertEquals(Boundary.NEW_TEST, boundary(255, 0, marked = true, eightBit = true))
        assertEquals(Boundary.CONTINUOUS, boundary(255, 0, marked = false, eightBit = true))
    }

    @Test
    fun `missing marker cannot hide rollback even if recording started mid test`() {
        assertEquals(Boundary.ROLLBACK, boundary(87, 0, false, false))
        assertEquals(Boundary.ROLLBACK, boundary(87, 1, false, true))
        assertEquals(Boundary.GAP, boundary(87, 93, false, true))
    }

    @Test
    fun `missing counter and first sample do not imply restart`() {
        assertEquals(Boundary.CONTINUOUS, boundary(null, 0, false, false))
        assertEquals(Boundary.CONTINUOUS, boundary(4, null, false, false))
    }

    @Test
    fun `金标心率注入 REF_RESULT 对应列且血氧保持 REF_RESULT5 起`() {
        val values = mutableMapOf<String, Any?>("REF_RESULT0" to 0, "REF_RESULT2" to 0, "REF_RESULT5" to 0)
        injectCompareValues(values, mapOf(0 to 72, 2 to 68), mapOf(0 to 98.5f))
        assertEquals(72, values["REF_RESULT0"])
        assertEquals(68, values["REF_RESULT2"])
        assertEquals(98.5f, values["REF_RESULT5"])
    }

    @Test
    fun `无金标值时 REF_RESULT 占位保持 0 不为空`() {
        val values = mutableMapOf<String, Any?>("REF_RESULT0" to 0)
        injectCompareValues(values, emptyMap(), emptyMap())
        assertEquals(0, values["REF_RESULT0"])
    }
}
