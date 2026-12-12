package com.morph.app.core

/** PBI 6.7: page order of the photos that become one PDF. */
object ImageOrder {

    /** Ignores case and compares digit runs as numbers, so IMG_2 comes before IMG_10. */
    val naturalNames: Comparator<String> = Comparator { a, b ->
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (a[i] in '0'..'9' && b[j] in '0'..'9') {
                val x = a.substring(i).takeWhile { it in '0'..'9' }
                val y = b.substring(j).takeWhile { it in '0'..'9' }
                i += x.length
                j += y.length
                // Without leading zeros, length then text is number order at any size
                val m = x.trimStart('0')
                val n = y.trimStart('0')
                val byNumber = if (m.length != n.length) m.length - n.length else m.compareTo(n)
                if (byNumber != 0) return@Comparator byNumber
            } else {
                val byChar = a[i++].lowercaseChar().compareTo(b[j++].lowercaseChar())
                if (byChar != 0) return@Comparator byChar
            }
        }
        (a.length - i) - (b.length - j)
    }

    fun <T> move(list: List<T>, from: Int, to: Int): List<T> =
        list.toMutableList().apply { add(to, removeAt(from)) }

    /** Puts [part] (same members, new order) back into the slots those members hold in [all]. */
    fun withPart(all: List<Int>, part: List<Int>): List<Int> {
        val members = part.toHashSet()
        val next = part.iterator()
        return all.map { if (it in members) next.next() else it }
    }

    /** The default name follows the first photo until the user types one. */
    fun nextName(current: String, oldDefault: String, newDefault: String): String =
        if (current == oldDefault) newDefault else current
}
