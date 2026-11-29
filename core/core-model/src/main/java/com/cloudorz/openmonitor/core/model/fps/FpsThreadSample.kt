package com.cloudorz.openmonitor.core.model.fps

data class FpsThreadSample(
    val timestamp: Long,
    val tid: Int,
    val name: String,
    val cpuPct: Double,
)
