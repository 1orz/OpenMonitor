package com.cloudorz.openmonitor.ui.util

enum class UpdateChannel(val value: Int) {
    STABLE(0),
    BETA(1),
    ALPHA(2);

    companion object {
        fun fromValue(value: Int) = entries.find { it.value == value } ?: STABLE
    }
}
