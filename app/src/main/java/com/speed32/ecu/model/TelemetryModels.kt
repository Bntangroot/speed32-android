package com.speed32.ecu.model

import java.util.UUID

object BleConstants {
    const val DEVICE_NAME = "SPEED32-ECU"

    val SERVICE_UUID: UUID = UUID.fromString("4f9a0001-8c3b-4e1d-9b2a-7e6f5c4d3a00")
    val CHAR_TELEMETRY_UUID: UUID = UUID.fromString("4f9a0002-8c3b-4e1d-9b2a-7e6f5c4d3a00")
    val CHAR_COMMAND_UUID: UUID = UUID.fromString("4f9a0003-8c3b-4e1d-9b2a-7e6f5c4d3a00")
    val CHAR_DIAG_RESP_UUID: UUID = UUID.fromString("4f9a0004-8c3b-4e1d-9b2a-7e6f5c4d3a00")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val REQUESTED_MTU = 247

    const val CSV_HEADER =
        "timestamp_ms,rpm,tps_percent,map_kpa,iat_c,batt_v," +
            "gps_speed_kmh,gps_lat,gps_lon,gps_sats,gps_valid,ecu_vss_kmh,ecu_temp_c"

    const val CMD_SCAN_DTC = "SCAN_DTC"
    const val CMD_CLEAR_DTC = "CLEAR_DTC"
    const val CMD_RESCAN_ECU = "RESCAN_ECU"
    const val CMD_CLEAR_BUFFER = "CLEAR_BUFFER"
    const val CMD_GET_STATUS = "GET_STATUS"
}

enum class BleConnState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED,
    RECONNECTING
}

data class TelemetryFrame(
    val seq: Long = 0L,
    val csv13Line: String = "",
    val timestampMs: Long = 0L,
    val rpm: Int = 0,
    val tpsPercent: Float = 0f,
    val mapKpa: Float = 0f,
    val iatC: Float = 0f,
    val battV: Float = 0f,
    val gpsSpeedKmh: Float = 0f,
    val gpsLat: Double = 0.0,
    val gpsLon: Double = 0.0,
    val gpsSats: Int = 0,
    val gpsValid: Boolean = false,
    val ecuVssKmh: Float = 0f,
    val ecuTempC: Float? = null,
    val profile: String = "OFFLINE",
    val ecmIdHex: String = "--",
    val hasVss: Boolean = false,
    val hasIat: Boolean = false,
    val hasMap: Boolean = false,
    val ecuOk: Boolean = false,
    val tempLabel: String = "--",
    val injectorMs: Float = 0f,
    val ignitionDeg: Float = 0f,
    val tpsVolts: Float = 0f,
    val sdOk: Boolean = false
)

data class DtcCodeItem(
    val code: String,
    val description: String,
    val isActive: Boolean
)

sealed interface DiagEvent {
    data class DtcScan(
        val ok: Boolean,
        val scanned: Boolean,
        val activeCount: Int,
        val storedCount: Int,
        val activeList: List<DtcCodeItem>,
        val storedList: List<DtcCodeItem>,
        val message: String
    ) : DiagEvent

    data class DtcClear(
        val ok: Boolean,
        val statusCode: String,
        val remainingActive: Int,
        val remainingStored: Int,
        val message: String
    ) : DiagEvent

    data class BufferCleared(val ok: Boolean, val message: String) : DiagEvent

    data class RescanResult(
        val ok: Boolean,
        val profile: String,
        val ecmId: String,
        val tableHex: String,
        val message: String
    ) : DiagEvent

    data class StatusInfo(
        val ecuOk: Boolean,
        val profile: String,
        val ecmId: String,
        val sdOk: Boolean,
        val latestSeq: Long,
        val dtcScanned: Boolean,
        val dtcCount: Int
    ) : DiagEvent

    data class ErrorNotice(val message: String) : DiagEvent
}

data class SavedCsvFile(
    val name: String,
    val absolutePath: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long
)

object TelemetryParser {

    fun parseTelemetry(raw: String): TelemetryFrame? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("T|")) return null
        val p = trimmed.split("|")
        if (p.size < 14) return null

        val seq = p[1].toLongOrNull() ?: return null
        val csvLine = p[2]
        val c = csvLine.split(",")
        if (c.size < 13) return null

        val tempStr = c[12].trim()
        val ecuTemp = if (tempStr.equals("NaN", ignoreCase = true) || tempStr.isEmpty()) {
            null
        } else {
            tempStr.toFloatOrNull()
        }

        return TelemetryFrame(
            seq = seq,
            csv13Line = csvLine,
            timestampMs = c[0].toLongOrNull() ?: 0L,
            rpm = c[1].toIntOrNull() ?: 0,
            tpsPercent = c[2].toFloatOrNull() ?: 0f,
            mapKpa = c[3].toFloatOrNull() ?: 0f,
            iatC = c[4].toFloatOrNull() ?: 0f,
            battV = c[5].toFloatOrNull() ?: 0f,
            gpsSpeedKmh = c[6].toFloatOrNull() ?: 0f,
            gpsLat = c[7].toDoubleOrNull() ?: 0.0,
            gpsLon = c[8].toDoubleOrNull() ?: 0.0,
            gpsSats = c[9].toIntOrNull() ?: 0,
            gpsValid = (c[10].toIntOrNull() ?: 0) == 1,
            ecuVssKmh = c[11].toFloatOrNull() ?: 0f,
            ecuTempC = ecuTemp,
            profile = p[3].ifBlank { "OFFLINE" },
            ecmIdHex = formatEcmHex(p[4]),
            hasVss = p[5] == "1",
            hasIat = p[6] == "1",
            hasMap = p[7] == "1",
            ecuOk = p[8] == "1",
            tempLabel = p[9].ifBlank { "--" },
            injectorMs = p[10].toFloatOrNull() ?: 0f,
            ignitionDeg = p[11].toFloatOrNull() ?: 0f,
            tpsVolts = p[12].toFloatOrNull() ?: 0f,
            sdOk = p[13] == "1"
        )
    }

    fun parseDiagResponse(raw: String): DiagEvent? {
        val trimmed = raw.trim()
        val p = trimmed.split("|")
        if (p.isEmpty()) return null

        return when (p[0]) {
            "DTC" -> {
                if (p.size < 8) return null
                DiagEvent.DtcScan(
                    ok = p[1] == "1",
                    scanned = p[2] == "1",
                    activeCount = p[3].toIntOrNull() ?: 0,
                    storedCount = p[4].toIntOrNull() ?: 0,
                    activeList = parseDtcItems(p[5], isActive = true),
                    storedList = parseDtcItems(p[6], isActive = false),
                    message = p[7]
                )
            }
            "CLR" -> {
                if (p.size < 6) return null
                DiagEvent.DtcClear(
                    ok = p[1] == "1",
                    statusCode = p[2],
                    remainingActive = p[3].toIntOrNull() ?: 0,
                    remainingStored = p[4].toIntOrNull() ?: 0,
                    message = p[5]
                )
            }
            "BUF" -> {
                val ok = p.getOrNull(1) == "OK"
                val msg = p.getOrNull(2) ?: if (ok) "Cleared" else "Gagal"
                DiagEvent.BufferCleared(ok, msg)
            }
            "RESCAN" -> {
                if (p.size < 6) return null
                DiagEvent.RescanResult(
                    ok = p[1] == "1",
                    profile = p[2],
                    ecmId = formatEcmHex(p[3]),
                    tableHex = p[4],
                    message = p[5]
                )
            }
            "STAT" -> {
                if (p.size < 8) return null
                DiagEvent.StatusInfo(
                    ecuOk = p[1] == "1",
                    profile = p[2],
                    ecmId = formatEcmHex(p[3]),
                    sdOk = p[4] == "1",
                    latestSeq = p[5].toLongOrNull() ?: 0L,
                    dtcScanned = p[6] == "1",
                    dtcCount = p[7].toIntOrNull() ?: 0
                )
            }
            else -> DiagEvent.ErrorNotice(trimmed)
        }
    }

    private fun parseDtcItems(segment: String, isActive: Boolean): List<DtcCodeItem> {
        if (segment.isBlank() || segment == "-") return emptyList()
        return segment.split(";").mapNotNull { entry ->
            val parts = entry.split("~", limit = 2)
            val code = parts.getOrNull(0)?.trim().orEmpty()
            if (code.isEmpty()) null
            else DtcCodeItem(
                code = code,
                description = parts.getOrNull(1)?.trim().orEmpty().ifEmpty { "Kode DTC Honda PGM-FI" },
                isActive = isActive
            )
        }
    }

    private fun formatEcmHex(raw: String): String {
        val clean = raw.trim()
        if (clean.length != 10) return clean.ifEmpty { "--" }
        return clean.chunked(2).joinToString(" ")
    }
}
