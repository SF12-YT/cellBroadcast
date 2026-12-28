package com.android.cb

import org.json.JSONArray
import org.json.JSONObject

data class DiagnosticReport(
    val requestId: String,
    val sequence: Long,
    val capturedAtEpochMs: Long,
    val permissionGranted: Boolean,
    val cellRecords: List<CellRecord>,
    val freshnessAssessment: String = "NON_CONCLUSIVE_HEURISTIC_ONLY",
    val collectionStatus: String
) {
    fun toJson(): String = JSONObject().apply {
        put("requestId", requestId)
        put("sequence", sequence)
        put("capturedAtEpochMs", capturedAtEpochMs)
        put("permissionGranted", permissionGranted)
        put("freshnessAssessment", freshnessAssessment)
        put("collectionStatus", collectionStatus)
        put("cellRecords", JSONArray().also { array ->
            cellRecords.forEach { cell ->
                array.put(JSONObject().apply {
                    put("radioType", cell.radioType)
                    put("identity", cell.identity ?: JSONObject.NULL)
                    put("signalDbm", cell.signalDbm ?: JSONObject.NULL)
                    put("registered", cell.registered)
                })
            }
        })
    }.toString()
}

data class CellRecord(
    val radioType: String,
    val identity: String?,
    val signalDbm: Int?,
    val registered: Boolean
)
