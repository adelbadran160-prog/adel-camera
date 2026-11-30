package com.adel.ilook

/** Formats a device/camera metadata dump as plain text: sections, keys sorted, long values truncated. */
object RawDump {
    private const val MAX_VAL = 240
    fun format(title: String, sections: List<Pair<String, List<Pair<String, String>>>>): String {
        val sb = StringBuilder(title).appendLine()
        for ((sec, pairs) in sections) {
            sb.appendLine().append('[').append(sec).appendLine(']')
            for ((k, v) in pairs.sortedBy { it.first }) {
                val t = if (v.length > MAX_VAL) v.substring(0, MAX_VAL) + " …(truncated, " + v.length + " chars)" else v
                sb.append(k).append(" = ").appendLine(t)
            }
        }
        return sb.toString()
    }
}
