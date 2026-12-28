package com.sugarbridge.app.glucose

import java.time.Instant

/** The readings with from <= time < to, out of readings sorted by time; found by halving, not by a full pass. */
fun List<Reading>.between(from: Instant, to: Instant): List<Reading> {
    val start = firstIndexAtOrAfter(from)
    val end = firstIndexAtOrAfter(to)
    return if (start < end) subList(start, end) else emptyList()
}

private fun List<Reading>.firstIndexAtOrAfter(t: Instant): Int {
    var low = 0
    var high = size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (this[mid].time < t) low = mid + 1 else high = mid
    }
    return low
}

/**
 * At most [points] readings for a chart, out of readings sorted by time: the time is cut into equal slices and each slice
 * becomes its average. A slice without readings stays empty, so a gap in the data stays a gap. Shorter lists come back as
 * they are.
 */
fun downsample(readings: List<Reading>, points: Int): List<Reading> {
    if (readings.size <= points || points < 2) return readings
    val start = readings.first().time.epochSecond
    val span = (readings.last().time.epochSecond - start).coerceAtLeast(1)
    val counts = IntArray(points)
    val seconds = LongArray(points)   // since the start, summed up
    val sums = DoubleArray(points)
    for (r in readings) {
        val since = r.time.epochSecond - start
        val slice = (since * points / (span + 1)).toInt()
        counts[slice]++
        seconds[slice] += since
        sums[slice] += r.mgDl
    }
    return (0 until points).filter { counts[it] > 0 }.map {
        Reading(time = Instant.ofEpochSecond(start + seconds[it] / counts[it]), mgDl = sums[it] / counts[it], trend = 0)
    }
}
