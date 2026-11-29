package com.cloudorz.openmonitor.core.common

enum class AffinityKind { Unknown, Unconstrained, Cluster, Custom }

data class AffinityClassification(
    val kind: AffinityKind,
    val mask: Set<Int>,
    /** `#a-b` for Cluster, `[a-b,c]` for Custom, empty for Unknown/Unconstrained. */
    val maskText: String,
)

fun parseAffinityMask(list: String): Set<Int> {
    if (list.isBlank()) return emptySet()
    val out = mutableSetOf<Int>()
    for (part in list.split(',')) {
        val p = part.trim()
        if (p.isEmpty()) continue
        val dash = p.indexOf('-')
        if (dash < 0) {
            p.toIntOrNull()?.let(out::add)
        } else {
            val lo = p.substring(0, dash).toIntOrNull()
            val hi = p.substring(dash + 1).toIntOrNull()
            if (lo != null && hi != null && lo <= hi) {
                for (i in lo..hi) out.add(i)
            }
        }
    }
    return out
}

fun formatAffinityMask(mask: Set<Int>): String {
    if (mask.isEmpty()) return ""
    val sorted = mask.sorted()
    val sb = StringBuilder()
    var i = 0
    while (i < sorted.size) {
        var j = i
        while (j + 1 < sorted.size && sorted[j + 1] == sorted[j] + 1) j++
        if (sb.isNotEmpty()) sb.append(',')
        if (i == j) sb.append(sorted[i]) else sb.append("${sorted[i]}-${sorted[j]}")
        i = j + 1
    }
    return sb.toString()
}

fun findProcessorClusterIdx(processor: Int, clusterCoreIndices: List<List<Int>>): Int {
    if (processor < 0) return -1
    return clusterCoreIndices.indexOfFirst { processor in it }
}

fun classifyAffinity(
    affinityList: String,
    clusterCoreIndices: List<List<Int>>,
    allCoreIndices: Set<Int>,
): AffinityClassification {
    val mask = parseAffinityMask(affinityList)
    if (mask.isEmpty()) {
        return AffinityClassification(AffinityKind.Unknown, emptySet(), "")
    }
    if (allCoreIndices.isNotEmpty() && mask == allCoreIndices) {
        return AffinityClassification(AffinityKind.Unconstrained, mask, "")
    }
    val matched = clusterCoreIndices.firstOrNull { it.toSet() == mask }
    if (matched != null && matched.isNotEmpty()) {
        val first = matched.first()
        val last = matched.last()
        val label = if (first == last) "#$first" else "#$first-$last"
        return AffinityClassification(AffinityKind.Cluster, mask, label)
    }
    return AffinityClassification(AffinityKind.Custom, mask, "[${formatAffinityMask(mask)}]")
}
