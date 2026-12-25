package app.ollago.body_link

/** Adding up one app's own records for a workout. No Android types, so it can be tested on its own. */
internal object Totals {
    /**
     * [rows] are (start, end, value) in milliseconds. A stretch of time counts once: some apps write the total and the
     * small pieces as well, or the same minute from the phone and from the watch. Where records overlap, the one that
     * started first counts (the longer one if they started together) and the next counts from where it ended.
     */
    fun within(from: Long, to: Long, rows: List<Triple<Long, Long, Double>>): Double? {
        if (rows.isEmpty() || to <= from) return null
        var sum = 0.0
        var done = from
        for ((start, end, value) in rows.sortedWith(compareBy({ it.first }, { -it.second }))) {
            if (end <= start) {
                if (start in done..to) sum += value
                continue
            }
            val left = maxOf(start, done)
            val right = minOf(end, to)
            if (right <= left) continue
            sum += value * (right - left) / (end - start)
            done = right
        }
        return sum
    }
}
