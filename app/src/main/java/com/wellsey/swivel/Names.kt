package com.wellsey.swivel

/** The files that make up one recording: one or two originals, and the small copy the camera makes for previews. */
data class Recording<T>(val id: String, val main: T, val second: T?, val small: T?)

object Names {
    // VID_20260816_141502_00_007.insv: the date and time, then which lens and which copy, then a number
    private val PATTERN = Regex("""^(?:PRO_)?(VID|LRV)_(\d{8}_\d{6})_(\d)(\d)_(\d+)(?:\(\d+\))?\.(insv|lrv)$""", RegexOption.IGNORE_CASE)

    /** Sorts files into recordings, newest first. Anything that isn't part of one is left out. */
    fun <T> group(files: List<Pair<String, T>>): List<Recording<T>> {
        class Parts { var main: T? = null; var second: T? = null; var small: T? = null }
        val all = HashMap<String, Parts>()
        for ((name, file) in files) {
            val m = PATTERN.find(name) ?: continue
            val (kind, date, lens, copy, number) = m.destructured
            val p = all.getOrPut("${date}_$number") { Parts() }
            when {
                kind.equals("LRV", true) || copy != "0" -> p.small = p.small ?: file
                lens == "0" -> p.main = p.main ?: file
                else -> p.second = p.second ?: file
            }
        }
        return all.mapNotNull { (id, p) -> p.main?.let { Recording(id, it, p.second, p.small) } }.sortedByDescending { it.id }
    }

    /** "20260816_141502_007" as "16 Aug 2026, 14:15". */
    fun title(id: String): String {
        val months = "Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split(' ')
        val month = months.getOrNull((id.substring(4, 6).toIntOrNull() ?: 0) - 1) ?: return id
        return "${id.substring(6, 8).trimStart('0')} $month ${id.substring(0, 4)}, ${id.substring(9, 11)}:${id.substring(11, 13)}"
    }
}
