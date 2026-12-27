package com.ghealth.tools.core.storage

import com.ghealth.tools.core.model.TestConfig
import com.ghealth.tools.core.model.FunctionMode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class RecordingIsolationTest {
    @TempDir lateinit var dir: File
    private val uploads = java.util.Collections.synchronizedList(mutableListOf<File>())
    private var now = 0L
    private val manager by lazy { RecordingManager(dir, "1", "phone", { now }) { uploads.add(it) } }

    private suspend fun start() = manager.startSession(
        TestConfig("A"), "gh3220", "M", "M", mapOf("S" to "Slave"),
        listOf("Gold"), listOf("G")
    )

    private fun frame(id: Int, value: Int?, address: String = "M", newTest: Boolean = false, ts: Long = 1000L + id) {
        val data = mapOf("TimeStamp" to ts, "FRAME_ID" to id, "NEW_TEST" to newTest, "ALGO_RESULT0" to value)
        manager.record(address, FunctionMode.HR, "gh3220") { data }
    }

    private fun File.values(column: String, header: Int = 1): List<String> {
        val lines = readLines()
        val index = lines[header].split(",").indexOf(column)
        return lines.drop(header + 1).map { it.split(",")[index] }
    }

    @Test
    fun `lost first frame followed by counter rollback isolates new segment`() = runBlocking {
        start()
        frame(85, 91)
        frame(86, null)
        frame(2, null, ts = 1200)
        manager.endSession()
        assertEquals(2, uploads.distinct().size)
        assertEquals(listOf("91", "91"), uploads.first().values("ALGO_RESULT0"))
        assertEquals(listOf("0"), uploads.last().values("ALGO_RESULT0"))
    }

    @Test
    fun `ordinary wrap is continuous but forward loss clears cached fields`() = runBlocking {
        start()
        frame(255, 74)
        frame(0, null, ts = 1300)
        frame(3, null, ts = 1310)
        frame(4, 0, ts = 1320)
        manager.endSession()
        assertEquals(listOf("74", "74", "0", "0"), uploads.single().values("ALGO_RESULT0"))
    }

    @Test
    fun `new test and new session never inherit data or discard restarted counters`() = runBlocking {
        start()
        frame(0, 83, newTest = true)
        frame(1, 0)
        frame(0, null, newTest = true, ts = 1100)
        start()
        frame(0, null, newTest = true, ts = 1100)
        manager.endSession()
        manager.endSession()
        assertEquals(3, uploads.distinct().size)
        assertEquals(listOf("83", "0", "0", "0"), uploads.flatMap { it.values("ALGO_RESULT0") })
    }

    @Test
    fun `records aggregate both devices and flush the last second without stale slave`() = runBlocking {
        start()
        frame(1, 84)
        frame(1, 71, "S")
        frame(2, null, ts = 2100)
        frame(2, 99, "unknown")
        manager.endSession()
        assertEquals(2, uploads.size)
        val records = File(dir, "records/HR").listFiles()!!.single()
        assertEquals(listOf("84", "84"), records.values("HR", 0))
        assertEquals(listOf("71", "0"), records.values("Slave_HR", 0))
    }

    @Test
    fun `queued frames keep reference snapshots and a new segment waits for fresh references`() = runBlocking {
        start()
        manager.updateCompareHr("G", 81)
        manager.updateCompareSpo2(0, 97f)
        frame(4, 67)
        manager.updateCompareHr("G", 90)
        frame(5, 69)
        frame(0, null, newTest = true, ts = 1020)
        manager.updateCompareHr("G", 89)
        frame(1, null, ts = 1030)
        manager.disconnected("G")
        frame(2, null, ts = 1040)
        manager.endSession()
        assertEquals(listOf("81", "90", "0", "89", "0"), uploads.flatMap { it.values("REF_RESULT0") })
        assertEquals(listOf("97.0", "97.0", "0", "0", "0"), uploads.flatMap { it.values("REF_RESULT5") })
    }

    @Test
    fun `reconnection and session change reject stale fields and in flight mapping`() = runBlocking {
        start()
        frame(1, 72)
        manager.disconnected("M")
        frame(1, null)
        manager.record("M", FunctionMode.HR, "gh3220") {
            runBlocking { start() }
            mapOf("FRAME_ID" to 42, "ALGO_RESULT0" to 99)
        }
        frame(2, null)
        manager.endSession()
        assertEquals(listOf("72", "0", "0"), uploads.flatMap { it.values("ALGO_RESULT0") })
    }

    @Test
    fun `mode and device caches remain independent and a duplicate is ignored`() = runBlocking {
        start()
        frame(10, 72)
        frame(10, 72)
        frame(10, null, "S")
        manager.record("M", FunctionMode.SPO2, "gh3220") { mapOf("FRAME_ID" to 10) }
        manager.endSession()
        assertEquals(listOf("0", "0", "72"), uploads.flatMap { it.values("ALGO_RESULT0") }.sorted())
    }

    @Test
    fun `failed storage remains visible and the session closes without uploading`() = runBlocking {
        File(dir, "server").writeText("blocked")
        start()
        frame(1, 70)
        manager.endSession()
        assertEquals(false, manager.isSessionActive.value)
        assertEquals(true, manager.warning.value != null)
        assertEquals(0, uploads.size)
    }

    @Test
    fun `parser reports a loss even when the next id looks continuous`() = runBlocking {
        start()
        frame(8, 73)
        manager.reportLoss("M")
        frame(9, null)
        manager.endSession()
        assertEquals(2, uploads.size)
        assertEquals(listOf("73", "0"), uploads.flatMap { it.values("ALGO_RESULT0") })
    }

    @Test
    fun `a lost boundary clears stale peer data used by records`() = runBlocking {
        start()
        frame(1, 72, "S")
        frame(60, 84)
        frame(2, 90, ts = 1100)
        frame(2, null, "S", ts = 1101)
        manager.endSession()
        val records = File(dir, "records/HR").listFiles()!!.single()
        assertEquals(listOf("72", "0"), records.values("Slave_HR", 0))
    }

    @Test
    fun `automatic reference expires after five seconds without an update`() = runBlocking {
        start()
        manager.updateCompareHr("G", 81)
        frame(1, 70)
        now += 5_000_000_000L
        frame(2, 71)
        manager.endSession()
        assertEquals(listOf("81", "0"), uploads.single().values("REF_RESULT0"))
    }

    @Test
    fun `disconnect during conversion cannot seed the next segment with a stale sample`() = runBlocking {
        start()
        frame(1, 73)
        manager.record("M", FunctionMode.HR, "gh3220") {
            manager.disconnected("M")
            mapOf("TimeStamp" to 1002L, "FRAME_ID" to 2, "ALGO_RESULT0" to 99)
        }
        frame(3, null)
        manager.endSession()

        assertEquals(listOf("73", "0"), uploads.flatMap { it.values("ALGO_RESULT0") })
    }
}
