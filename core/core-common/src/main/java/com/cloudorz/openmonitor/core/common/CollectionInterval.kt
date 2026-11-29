package com.cloudorz.openmonitor.core.common

enum class CollectionInterval(val ms: Long) {
    FAST(500L),
    MEDIUM(1000L),
    SLOW(2000L);

    companion object {
        val DEFAULT = MEDIUM

        fun fromOrdinal(ordinal: Int): CollectionInterval =
            entries.getOrElse(ordinal) { DEFAULT }
    }
}
