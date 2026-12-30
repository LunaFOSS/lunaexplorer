package com.lunaexplorer.core

object NaturalOrder : Comparator<Entry> {
    override fun compare(left: Entry, right: Entry): Int = compareNames(left.name, right.name)

    fun compareNames(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val x = a[i]
            val y = b[j]
            // Other digit scripts must keep code-point order relative to intervening non-digits.
            if (x in '0'..'9' && y in '0'..'9') {
                while (i < a.length && a[i] == '0') i++
                while (j < b.length && b[j] == '0') j++
                val startX = i
                val startY = j
                while (i < a.length && a[i] in '0'..'9') i++
                while (j < b.length && b[j] in '0'..'9') j++
                val length = i - startX
                val otherLength = j - startY
                if (length != otherLength) return length - otherLength
                for (offset in 0 until length) {
                    val difference = a[startX + offset] - b[startY + offset]
                    if (difference != 0) return difference
                }
            } else {
                if (x != y) {
                    val byChar = x.lowercaseChar().compareTo(y.lowercaseChar())
                    if (byChar != 0) return byChar
                }
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }
}
