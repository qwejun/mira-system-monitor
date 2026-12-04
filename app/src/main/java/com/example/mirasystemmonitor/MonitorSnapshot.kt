package com.example.mirasystemmonitor

data class MonitorSnapshot(
    val connected: Boolean = false,
    val host: String = "MIRA-PC",
    // Zero defaults: a missing JSON field must never render as plausible fake data.
    val cpuPercent: Float = 0f,
    val memoryPercent: Float = 0f,
    val memoryUsedBytes: Long = 0L,
    val memoryTotalBytes: Long = 0L,
    val downloadBytesPerSecond: Long = 0L,
    val uploadBytesPerSecond: Long = 0L,
    val networkType: String = "UNKNOWN",
    val networkName: String = "",
    val temperatureC: Float? = null,
    val fanRpm: Int? = null,
    val fanPercent: Float? = null,
    val chassisRpm: Int? = null,
    val psuRpm: Int? = null,
    val gpuRpm: Int? = null,
    val gpuPercent: Float? = null,
    val timestampMs: Long = System.currentTimeMillis()
) {
    companion object {
        // Explicit fixture for layout previews only.
        val Demo = MonitorSnapshot(
            connected = true,
            cpuPercent = 24f,
            memoryPercent = 58f,
            memoryUsedBytes = 10_000_000_000L,
            memoryTotalBytes = 17_000_000_000L,
            downloadBytesPerSecond = 38_200_000L,
            uploadBytesPerSecond = 5_100_000L,
            networkType = "ETHERNET",
            temperatureC = 37f,
            chassisRpm = 1018,
            psuRpm = 1257,
            gpuRpm = 0,
            gpuPercent = 0f
        )

        // A lost connection never shows demo values.
        val Disconnected = MonitorSnapshot()
    }
}
