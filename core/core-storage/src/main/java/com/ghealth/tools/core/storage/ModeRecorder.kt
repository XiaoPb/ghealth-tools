package com.ghealth.tools.core.storage

import com.ghealth.tools.core.model.FunctionMode
import kotlinx.coroutines.channels.ReceiveChannel
import timber.log.Timber
import java.io.File
import java.util.Date

internal data class Reference<T>(val revision: Long, val value: T)

internal data class WriteTask(
    val address: String,
    val chip: String,
    val fields: Map<String, Any?>,
    val generation: Long,
    val revision: Long,
    val hrs: Map<Int, Reference<Int>>,
    val spo2: Map<Int, Reference<Float>>
)

internal enum class Boundary { CONTINUOUS, NEW_TEST, ROLLBACK, GAP }

internal fun boundary(previous: Int?, id: Int?, marked: Boolean, eightBit: Boolean): Boundary = when {
    marked -> Boundary.NEW_TEST
    previous == null || id == null -> Boundary.CONTINUOUS
    eightBit && previous == 255 && id == 0 -> Boundary.CONTINUOUS
    id < previous -> Boundary.ROLLBACK
    id.toLong() > previous.toLong() + 1 -> Boundary.GAP
    else -> Boundary.CONTINUOUS
}

private class Stream {
    var writer: CsvWriter? = null
    var generation = 0L
    var previous: Int? = null
    val recent = ArrayDeque<Pair<Int, Long>>()
    val cache = mutableMapOf<String, Any>()
}

/** One consumer owns all mutable file and aggregate state for this mode and session. */
internal class ModeRecorder(
    private val baseDir: File,
    private val template: StoragePath,
    private val slaves: Map<String, String>,
    private val upload: (File) -> Unit,
    private val warn: (String) -> Unit
) {
    private val streams = mutableMapOf<String, Stream>()
    private val completed = mutableListOf<File>()
    private val records = RecordsWindow(baseDir, template, slaves.keys.toList(), slaves.values.toList())
    private var referenceFloor = 0L
    private var failed = false
    private var discarded = 0L

    suspend fun consume(channel: ReceiveChannel<WriteTask>) {
        try {
            for (task in channel) {
                if (failed) discarded++ else guarded { write(task) }
            }
        } finally {
            if (!failed) guarded { records.flush() }
            guarded { records.close() }
            for (stream in streams.values) guarded { finish(stream) }
            for (file in completed) guarded { upload(file) }
            if (discarded > 0) warn("${template.mode} 写入中断，后续 $discarded 帧未保存")
        }
    }

    private suspend inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            failed = true
            Timber.e(e, "CSV failure: ${template.mode}")
            warn("${template.mode} 文件处理失败，数据可能不完整，请检查存储并重新录制")
        }
    }

    private suspend fun finish(stream: Stream) {
        val writer = stream.writer ?: return
        stream.writer = null
        writer.close()
        if (!failed) completed.add(writer.outputFile)
    }

    private suspend fun open(address: String): CsvWriter {
        val master = address == template.deviceAddress
        val path = template.copy(
            deviceAddress = address,
            deviceName = if (master) template.deviceName else slaves.getValue(address),
            deviceRole = if (master) DeviceRole.MASTER else DeviceRole.SLAVE,
            date = Date()
        )
        val writer = CsvWriter(File(baseDir, path.serverPath()), CsvRuleParser.forChip(path.chip), path.infoJson())
        writer.open()
        return writer
    }

    private suspend fun write(task: WriteTask) {
        if (!template.chip.equals(task.chip, ignoreCase = true)) {
            warn("${template.mode} 芯片与录制配置不一致，已跳过该帧")
            return
        }
        val stream = streams.getOrPut(task.address) { Stream() }
        val fields = task.fields
        val timestamp = (fields["TimeStamp"] as? Long)?.takeIf { it > 0 } ?: System.currentTimeMillis()
        val id = (fields["FRAME_ID"] as? Number)?.toInt()
        val stamp = id?.let { it to timestamp }
        val reconnect = task.generation != stream.generation
        if (!reconnect && stamp != null && stamp in stream.recent) return
        val previous = stream.previous
        val change = boundary(previous, id, fields["NEW_TEST"] == true, task.chip.equals("gh3220", true))
        val rollback = change == Boundary.ROLLBACK
        val gap = change == Boundary.GAP
        val split = reconnect || change == Boundary.NEW_TEST || rollback
        if (split || gap) {
            if (stream.writer != null || reconnect) {
                records.reset()
                referenceFloor = task.revision
            }
            // A peer may have missed the same boundary. Never reuse its old values in Records.
            if (split) streams.values.forEach { it.cache.clear() } else stream.cache.clear()
            stream.recent.clear()
            if (split) finish(stream)
            if (!reconnect && (rollback || gap)) {
                warn("${template.mode} 帧号不连续（$previous → $id），已清除缓存" +
                    if (rollback) "并另存新段" else "")
            }
        }
        stream.previous = id
        stream.generation = task.generation
        if (stamp != null) {
            stream.recent.addLast(stamp)
            if (stream.recent.size > 16) stream.recent.removeFirst()
        }

        val writer = stream.writer ?: open(task.address).also { stream.writer = it }
        val values = mutableMapOf<String, Any?>()
        for (column in CsvRuleParser.forChip(task.chip).columns) {
            val actual = fields[column]
            if (actual != null) stream.cache[column] = actual
            values[column] = actual ?: stream.cache[column] ?: 0
        }
        values["FRAME_ID"] = id ?: 0
        values["TimeStamp"] = timestamp
        val hrs = task.hrs.filterValues { it.revision > referenceFloor }.mapValues { it.value.value }
        val spo2 = task.spo2.filterValues { it.revision > referenceFloor }.mapValues { it.value.value }
        injectCompareValues(values, hrs, spo2)
        writer.writeRow(values)
        records.add(task.address, timestamp, values, hrs, spo2)
    }
}

private class RecordsWindow(
    baseDir: File,
    template: StoragePath,
    private val slaveAddresses: List<String>,
    slaveNames: List<String>
) {
    private val columns = RecordsFormat.columnsFor(
        FunctionMode.valueOf(template.mode), template.compareDeviceNames.firstOrNull(),
        template.compareDeviceNames.drop(1), slaveNames
    )
    private val writer = CsvWriter(
        File(baseDir, template.recordsPathForMode()), CsvRule(chip = "records", columns = columns.map { it.name })
    )
    private var timestamp: Long? = null
    private val master = IntArray(16)
    private val slaves = Array(RecordsFormat.MAX_SLAVE_DEVICES) { IntArray(16) }
    private var hrs = emptyMap<Int, Int>()
    private var spo2 = emptyMap<Int, Float>()

    suspend fun add(
        address: String, time: Long, values: Map<String, Any?>,
        currentHrs: Map<Int, Int>, currentSpo2: Map<Int, Float>
    ) {
        val second = timestamp?.div(1000)
        if (second != null && time / 1000 < second) return
        if (second != null && time / 1000 != second) reset()
        if (timestamp == null) timestamp = time
        val slot = slaveSlotFor(slaveAddresses, address)
        if (address !in slaveAddresses) copyAlgoValues(values, master)
        else if (slot >= 0) copyAlgoValues(values, slaves[slot])
        hrs = currentHrs
        spo2 = currentSpo2
    }

    suspend fun reset() {
        flush()
        timestamp = null
        master.fill(0)
        slaves.forEach { it.fill(0) }
    }

    suspend fun flush() {
        val time = timestamp ?: return
        if (!writer.isOpen) writer.open()
        writer.writeRow(buildRecordsValues(columns, master, slaves, hrs, spo2, time))
        writer.flush()
    }

    suspend fun close() = writer.close()
}
