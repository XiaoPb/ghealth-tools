package com.ghealth.tools.ble.connection

import com.ghealth.tools.ble.protocol.gh3036.AgcPhysicalCodec
import com.ghealth.tools.ble.protocol.gh3036.GhFuncFrame
import com.ghealth.tools.ble.protocol.gh3036.GhFuncId
import com.ghealth.tools.core.model.DeviceType
import com.ghealth.tools.core.model.FunctionMode

/** 缺失字段留给识别完分段边界的消费者处理。 */
internal fun GhFuncFrame.recordingColumns(chip: DeviceType): Map<String, Any?> = buildMap {
    fun series(prefix: String, data: IntArray, limit: Int) {
        for (i in 0 until minOf(limit, data.size)) put("$prefix$i", data[i])
    }
    put("TimeStamp", timestamp.takeIf { it > 0 } ?: System.currentTimeMillis())
    if (hasFrameId) put("FRAME_ID", frameCnt)
    put("ACCX", gsData.getOrNull(0))
    put("ACCY", gsData.getOrNull(1))
    put("ACCZ", gsData.getOrNull(2))
    series("FLAG", flags, 8)
    series("ALGO_RESULT", algoData, 16)
    when (chip) {
        DeviceType.GH3036 -> {
            series("Ipd", phyValue, 32)
            series("Rawdata", rawdata, 32)
            val (agc, led) = AgcPhysicalCodec.encodeColumns(agcInfo, agcInfoHigh)
            series("AGC_INFO_CH", agc, 32)
            series("LED_INFO_CH", led, 32)
        }
        DeviceType.GH3220, DeviceType.GH3300 -> {
            put("NEW_TEST", Gh3220FrameAdapter.isNewTestFrame(this@recordingColumns))
            series("CH", rawdata, 32)
            series("AGC_INFO_CH", agcInfo, 32)
            series("AMB_CH", phyValue, 16)
            put("GYRO_X", gyro.getOrNull(0))
            put("GYRO_Y", gyro.getOrNull(1))
            put("GYRO_Z", gyro.getOrNull(2))
        }
    }
}

fun GhFuncId.toFunctionMode(): FunctionMode? = when (this) {
    GhFuncId.ADT -> FunctionMode.ADT
    GhFuncId.HR -> FunctionMode.HR
    GhFuncId.HRV -> FunctionMode.HRV
    GhFuncId.SPO2 -> FunctionMode.SPO2
    GhFuncId.NADT_GREEN -> FunctionMode.NADT_GREEN
    GhFuncId.NADT_IR -> FunctionMode.NADT_IR
    GhFuncId.TEST1 -> FunctionMode.TEST1
    GhFuncId.TEST2 -> FunctionMode.TEST2
    GhFuncId.EVK -> FunctionMode.EVK
    GhFuncId.ECG -> FunctionMode.ECG
    GhFuncId.GSR -> FunctionMode.GSR
    GhFuncId.BIA -> FunctionMode.BIA
    GhFuncId.HSM -> FunctionMode.HSM
    GhFuncId.FPBP -> FunctionMode.FPBP
    GhFuncId.PWA -> FunctionMode.PWA
    GhFuncId.PWTT -> FunctionMode.PWTT
    GhFuncId.BT -> FunctionMode.BT
    GhFuncId.RESP -> FunctionMode.RESP
    GhFuncId.AF -> FunctionMode.AF
    GhFuncId.LEAD -> FunctionMode.LEAD
    else -> null
}
