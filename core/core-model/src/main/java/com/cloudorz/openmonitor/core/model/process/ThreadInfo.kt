package com.cloudorz.openmonitor.core.model.process

data class ThreadInfo(
    val tid: Int = 0,
    val name: String = "",
    val cpuLoadPercent: Double = 0.0,
    /** CPU number the thread was last scheduled on. -1 when unknown. */
    val processor: Int = -1,
    /** `Cpus_allowed_list` from status, e.g. "0-7" or "4-7". Empty when unknown. */
    val affinityList: String = "",
)
