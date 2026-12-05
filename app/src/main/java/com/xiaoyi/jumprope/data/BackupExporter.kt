package com.xiaoyi.jumprope.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object BackupExporter {

    private const val APP_ID = "com.xiaoyi.jumprope"
    private const val SCHEMA_VERSION = 1

    data class ParsedBackup(
        val sessions: List<TrainingSessionEntity>,
        val invalidRecordCount: Int,
    )

    private val csvTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun toCsv(sessions: List<TrainingSessionEntity>): String {
        val sb = StringBuilder()
        // UTF-8 BOM，方便 Excel / Numbers 直接打开中文不乱码
        sb.append('\uFEFF')
        sb.appendLine(
            "ID,本地日期,时区,开始时间,结束时间,模式,目标时长(秒),目标次数,算法原始次数,家长修正次数,是否已修正,最终计入次数,总耗时(毫秒),完成状态,是否含识别缺口,算法版本,模型版本"
        )
        for (s in sessions) {
            val zone = runCatching { ZoneId.of(s.timeZoneId) }.getOrDefault(ZoneId.systemDefault())
            val startStr = Instant.ofEpochMilli(s.startTimeEpochMs).atZone(zone).format(csvTimeFormatter)
            val endStr = Instant.ofEpochMilli(s.endTimeEpochMs).atZone(zone).format(csvTimeFormatter)
            val cols = listOf(
                escapeCsv(s.id),
                escapeCsv(s.localDate),
                escapeCsv(s.timeZoneId),
                escapeCsv(startStr),
                escapeCsv(endStr),
                escapeCsv(TrainingMode.fromCode(s.mode).displayName),
                s.targetDurationSec?.toString() ?: "",
                s.targetCount?.toString() ?: "",
                s.algorithmRawCount.toString(),
                s.correctedCount?.toString() ?: "",
                if (s.isManuallyCorrected) "已修正" else "原始",
                s.finalCount.toString(),
                s.totalDurationMs.toString(),
                escapeCsv(SessionCompletionStatus.fromCode(s.completionStatus).displayName),
                if (s.hasTrackingGap) "有缺口" else "无缺口",
                escapeCsv(s.algorithmVersion),
                escapeCsv(s.modelVersion),
            )
            sb.appendLine(cols.joinToString(","))
        }
        return sb.toString()
    }

    fun toJsonBackup(sessions: List<TrainingSessionEntity>): String {
        val root = JSONObject()
        root.put("schemaVersion", SCHEMA_VERSION)
        root.put("appId", APP_ID)
        root.put("exportedAtEpochMs", System.currentTimeMillis())
        val array = JSONArray()
        for (s in sessions) {
            val obj = JSONObject().apply {
                put("id", s.id)
                put("startTimeEpochMs", s.startTimeEpochMs)
                put("endTimeEpochMs", s.endTimeEpochMs)
                put("localDate", s.localDate)
                put("timeZoneId", s.timeZoneId)
                put("mode", s.mode)
                if (s.targetDurationSec != null) put("targetDurationSec", s.targetDurationSec)
                if (s.targetCount != null) put("targetCount", s.targetCount)
                put("algorithmRawCount", s.algorithmRawCount)
                if (s.correctedCount != null) put("correctedCount", s.correctedCount)
                put("isManuallyCorrected", s.isManuallyCorrected)
                put("totalDurationMs", s.totalDurationMs)
                put("completionStatus", s.completionStatus)
                put("hasTrackingGap", s.hasTrackingGap)
                put("algorithmVersion", s.algorithmVersion)
                put("modelVersion", s.modelVersion)
                put("jumpEventsJson", s.jumpEventsJson)
            }
            array.put(obj)
        }
        root.put("sessions", array)
        return root.toString(2)
    }

    fun parseJsonBackup(jsonText: String): List<TrainingSessionEntity> =
        readJsonBackup(jsonText).sessions

    fun readJsonBackup(jsonText: String): ParsedBackup {
        val root = JSONObject(jsonText.removePrefix("\uFEFF"))
        require(root.optString("appId") == APP_ID) { "此文件不是小依跳绳的备份" }
        require(root.optInt("schemaVersion") == SCHEMA_VERSION) { "不支持此备份版本" }
        val array = root.getJSONArray("sessions")
        val list = mutableListOf<TrainingSessionEntity>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            runCatching { readSession(obj) }.getOrNull()?.let(list::add)
        }
        return ParsedBackup(list, array.length() - list.size)
    }

    private fun readSession(obj: JSONObject): TrainingSessionEntity {
        val id = obj.getString("id").trim()
        require(id.isNotBlank() && id.length <= 128)
        val mode = TrainingMode.entries.first { it.code == obj.getString("mode") }
        val status = SessionCompletionStatus.entries.first { it.code == obj.getString("completionStatus") }
        val targetDurationSec = if (obj.isNull("targetDurationSec")) null else obj.getInt("targetDurationSec")
        val targetCount = if (obj.isNull("targetCount")) null else obj.getInt("targetCount")
        require(when (mode) {
            TrainingMode.TIMED -> targetDurationSec != null && targetDurationSec in 5..7200 && targetCount == null
            TrainingMode.TARGET_COUNT -> targetCount != null && targetCount in 1..20000 && targetDurationSec == null
        })
        val rawCount = obj.getInt("algorithmRawCount").also { require(it in 0..100_000) }
        val corrected = if (obj.isNull("correctedCount")) null else obj.getInt("correctedCount")
        require(corrected == null || corrected in 0..50_000)
        val totalDurationMs = obj.getLong("totalDurationMs").also { require(it >= 0L) }
        val localDate = LocalDate.parse(obj.getString("localDate"))
        val timeZone = ZoneId.of(obj.optString("timeZoneId", "Asia/Shanghai"))
        val events = obj.optString("jumpEventsJson", "[]")
        JSONArray(events)
        return TrainingSessionEntity(
            id = id,
            startTimeEpochMs = obj.getLong("startTimeEpochMs"),
            endTimeEpochMs = obj.getLong("endTimeEpochMs"),
            localDate = localDate.toString(),
            timeZoneId = timeZone.id,
            mode = mode.code,
            targetDurationSec = targetDurationSec,
            targetCount = targetCount,
            algorithmRawCount = rawCount,
            correctedCount = corrected,
            isManuallyCorrected = corrected != null || obj.optBoolean("isManuallyCorrected", false),
            totalDurationMs = totalDurationMs,
            completionStatus = if (status == SessionCompletionStatus.IN_PROGRESS) {
                SessionCompletionStatus.INTERRUPTED.code
            } else {
                status.code
            },
            hasTrackingGap = obj.optBoolean("hasTrackingGap", false),
            algorithmVersion = obj.optString("algorithmVersion", "jumpcounter-v1.0-lite"),
            modelVersion = obj.optString("modelVersion", "pose_landmarker_lite_fp16_v1"),
            jumpEventsJson = events,
        )
    }

    private fun escapeCsv(value: String): String {
        val startsFormula = value.firstOrNull() in listOf('\t', '\r', '\n') ||
            value.trimStart().firstOrNull() in listOf('=', '+', '-', '@', '＝', '＋', '－', '＠')
        val safe = if (startsFormula) "'$value" else value
        val needsQuotes = safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuotes) {
            "\"${safe.replace("\"", "\"\"")}\""
        } else {
            safe
        }
    }
}
