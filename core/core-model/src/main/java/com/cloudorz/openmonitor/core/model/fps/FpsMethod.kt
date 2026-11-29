package com.cloudorz.openmonitor.core.model.fps

enum class FpsMethod(
    val displayName: String,
    val description: String,
) {
    DAEMON(
        displayName = "Daemon",
        description = "Privileged daemon via shared memory, requires Root/Shizuku",
    ),
}
