package com.xiaoyi.jumprope.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object BackupExporter {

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
        root.put("schemaVersion", 1)
        root.put("appId", "com.xiaoyi.jumprope")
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
                if (s.localVideoPath != null) put("localVideoPath", s.localVideoPath)
                put("jumpEventsJson", s.jumpEventsJson)
            }
            array.put(obj)
        }
        root.put("sessions", array)
        return root.toString(2)
    }

    fun parseJsonBackup(jsonText: String): List<TrainingSessionEntity> {
        val root = JSONObject(jsonText)
        val array = root.getJSONArray("sessions")
        val list = mutableListOf<TrainingSessionEntity>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val parsed = runCatching {
                val id = obj.optString("id").trim()
                if (id.isEmpty()) return@runCatching null
                val corrected = if (obj.has("correctedCount") && !obj.isNull("correctedCount")) {
                    obj.getInt("correctedCount").coerceAtLeast(0)
                } else {
                    null
                }
                val targetDurationSec = if (obj.has("targetDurationSec") && !obj.isNull("targetDurationSec")) {
                    obj.getInt("targetDurationSec").coerceIn(5, 7200)
                } else {
                    null
                }
                val targetCount = if (obj.has("targetCount") && !obj.isNull("targetCount")) {
                    obj.getInt("targetCount").coerceIn(1, 20000)
                } else {
                    null
                }
                val localVideoPath = if (obj.has("localVideoPath") && !obj.isNull("localVideoPath")) {
                    obj.getString("localVideoPath")
                } else {
                    null
                }
                val normalizedMode = TrainingMode.fromCode(obj.getString("mode")).code
                val normalizedStatus = SessionCompletionStatus.fromCode(obj.getString("completionStatus")).code
                TrainingSessionEntity(
                    id = id,
                    startTimeEpochMs = obj.getLong("startTimeEpochMs"),
                    endTimeEpochMs = obj.getLong("endTimeEpochMs"),
                    localDate = obj.getString("localDate"),
                    timeZoneId = obj.optString("timeZoneId", "Asia/Shanghai"),
                    mode = normalizedMode,
                    targetDurationSec = targetDurationSec,
                    targetCount = targetCount,
                    algorithmRawCount = obj.getInt("algorithmRawCount").coerceAtLeast(0),
                    correctedCount = corrected,
                    isManuallyCorrected = obj.optBoolean("isManuallyCorrected", corrected != null) && corrected != null,
                    totalDurationMs = obj.getLong("totalDurationMs").coerceAtLeast(0L),
                    completionStatus = normalizedStatus,
                    hasTrackingGap = obj.optBoolean("hasTrackingGap", false),
                    algorithmVersion = obj.optString("algorithmVersion", "jumpcounter-v1.0-lite"),
                    modelVersion = obj.optString("modelVersion", "pose_landmarker_lite_fp16_v1"),
                    localVideoPath = localVideoPath,
                    jumpEventsJson = obj.optString("jumpEventsJson", "[]"),
                )
            }.getOrNull()
            if (parsed != null) {
                list.add(parsed)
            }
        }
        return list
    }

    private fun escapeCsv(value: String): String {
        val needsQuotes = value.contains(',') || value.contains('"') || value.contains('\n')
        return if (needsQuotes) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
    }
}
