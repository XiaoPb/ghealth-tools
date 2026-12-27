package com.ghealth.tools.core.storage

import com.ghealth.tools.core.model.FunctionMode
import com.ghealth.tools.core.model.TestConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/** 血氧参考列起始下标（REF_RESULT5，见 .claude/csv_rules 下 yaml 规则的 spo_ref_column）。 */
internal const val REF_RESULT_SPO2_OFFSET = 5

/**
 * 把比较设备（金标）实时值注入 server CSV 行。
 * - 心率: REF_RESULT0..4（对应比较设备 index）
 * - 血氧: REF_RESULT5..9（手动输入/实时推送，index 从 REF_RESULT_SPO2_OFFSET 开始）
 * 列名保持 REF_RESULT 原样，金标设备名记录在首行 JSON（ref_result_devices）。
 * 比较值取入队时的快照。
 */
internal fun injectCompareValues(
    serverValues: MutableMap<String, Any?>,
    compareHrs: Map<Int, Int>,
    compareSpo2s: Map<Int, Float>
) {
    for ((index, hr) in compareHrs) {
        serverValues["REF_RESULT$index"] = hr
    }
    for ((index, spo2) in compareSpo2s) {
        serverValues["REF_RESULT${REF_RESULT_SPO2_OFFSET + index}"] = spo2
    }
}

private const val HR_TIMEOUT_NANOS = 5_000_000_000L

@Singleton
class RecordingManager internal constructor(
    @Named("storageBaseDir") private val baseDir: File,
    @Named("app_version") private val appVersion: String,
    @Named("phone_device") private val phoneDevice: String,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val upload: (File) -> Unit
) {
    @Inject constructor(
        @Named("storageBaseDir") baseDir: File,
        @Named("app_version") appVersion: String,
        @Named("phone_device") phoneDevice: String,
        csvUploadManager: CsvUploadManager
    ) : this(baseDir, appVersion, phoneDevice, upload = csvUploadManager::uploadCsvFile)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _isSessionActive = MutableStateFlow(false)
    val isSessionActive: StateFlow<Boolean> = _isSessionActive.asStateFlow()


    private val lifecycle = Mutex()
    private val _warning = MutableStateFlow<String?>(null)
    val warning = _warning.asStateFlow()
    @Volatile private var active: Session? = null

    private class Session(
        val master: String,
        val slaves: Map<String, String>,
        val compares: List<String>
    ) {
        val modes = mutableMapOf<String, Channel<WriteTask>>()
        val jobs = mutableListOf<Job>()
        val generations = mutableMapOf<String, Long>()
        val hrs = mutableMapOf<Int, Reference<Int>>()
        val hrReceivedAt = mutableMapOf<Int, Long>()
        val spo2 = mutableMapOf<Int, Reference<Float>>()
        var revision = 0L
    }

    private fun warn(message: String) {
        Timber.w(message)
        _warning.value = message
    }

    suspend fun startSession(
        config: TestConfig,
        chip: String = "gh3036",
        masterDeviceName: String,
        masterDeviceAddress: String,
        slaveDevices: Map<String, String> = emptyMap(),
        compareDeviceNames: List<String> = emptyList(),
        compareDeviceAddresses: List<String> = emptyList(),
        projectName: String = "",
        projectId: Int = 0,
        username: String = "",
        sdkVersion: String? = null,
        hrVersion: String? = null,
        spo2Version: String? = null,
        nadtVersion: String? = null,
        hrvVersion: String? = null,
        beforeStart: () -> Unit = {}
    ) = lifecycle.withLock {
        finishSession()
        beforeStart()
        _warning.value = null
        val session = Session(masterDeviceAddress, slaveDevices.toMap(), compareDeviceAddresses.toList())
        val template = StoragePath(
            mode = "", scenario = config.scenario.name, tester = config.testerName.ifBlank { "unknown" },
            chip = chip, deviceName = masterDeviceName, deviceAddress = masterDeviceAddress,
            compareDeviceNames = compareDeviceNames.toList(), phoneDevice = phoneDevice,
            appVersion = appVersion, projectName = projectName, projectId = projectId, username = username,
            sdkVersion = sdkVersion, hrVersion = hrVersion, spo2Version = spo2Version,
            nadtVersion = nadtVersion, hrvVersion = hrvVersion
        )
        for (mode in FunctionMode.entries) {
            val channel = Channel<WriteTask>(256)
            session.modes[mode.name] = channel
            session.jobs += scope.launch {
                ModeRecorder(baseDir, template.copy(mode = mode.name), session.slaves, upload, ::warn)
                    .consume(channel)
            }
        }
        active = session
        _isSessionActive.value = true
    }

    suspend fun endSession() = lifecycle.withLock { finishSession() }

    private suspend fun finishSession() {
        val session = active ?: return
        synchronized(session) {
            active = null
            _isSessionActive.value = false
            session.modes.values.forEach { it.close() }
        }
        withContext(NonCancellable) {
            session.jobs.forEach { it.join() }
        }
    }

    /** Bind the frame to the current session before performing the column conversion. */
    fun record(address: String, mode: FunctionMode, chip: String, columns: () -> Map<String, Any?>) {
        val session = active ?: return
        if (address != session.master && address !in session.slaves) return
        val generation = synchronized(session) { session.generations[address] ?: 0L }
        val values = columns()
        synchronized(session) {
            // A disconnect or a reported loss can invalidate an in-flight conversion.
            if (active !== session || generation != (session.generations[address] ?: 0L)) return
            val now = monotonicNanos()
            session.hrs.keys.removeAll { now - session.hrReceivedAt.getValue(it) >= HR_TIMEOUT_NANOS }
            val task = WriteTask(
                address, chip, values, generation,
                session.revision, session.hrs.toMap(), session.spo2.toMap()
            )
            if (session.modes.getValue(mode.name).trySend(task).isFailure) {
                session.generations[address] = task.generation + 1
                warn("录制队列已满，部分数据未保存（${mode.name}）")
            }
        }
    }

    private inline fun updateSession(block: Session.() -> Unit) {
        val session = active ?: return
        synchronized(session) {
            if (active === session) session.block()
        }
    }

    fun reportLoss(address: String) = updateSession {
        if (address == master || address in slaves) {
            generations[address] = (generations[address] ?: 0L) + 1
            warn("协议数据不完整，已跳过异常包，下一条有效数据将另存新段")
        }
    }

    fun disconnected(address: String) = updateSession {
        generations[address] = (generations[address] ?: 0L) + 1
        hrs.remove(compares.indexOf(address))
    }

    fun updateCompareHr(address: String, heartRate: Int) = updateSession {
        val index = compares.indexOf(address)
        if (index in 0..4) {
            hrs[index] = Reference(++revision, heartRate)
            hrReceivedAt[index] = monotonicNanos()
        }
    }

    fun updateCompareSpo2(index: Int, value: Float?) = updateSession {
        if (index in 0..4) {
            if (value == null) spo2.remove(index) else spo2[index] = Reference(++revision, value)
        }
    }

    fun removeCompareSpo2(index: Int) = updateSession {
        // Moving a device must not turn an old reading into a fresh measurement.
        if (index !in 0..4) return@updateSession
        for (slot in index until 4) {
            val next = spo2[slot + 1]
            if (next == null) spo2.remove(slot) else spo2[slot] = next
        }
        spo2.remove(4)
    }
}
