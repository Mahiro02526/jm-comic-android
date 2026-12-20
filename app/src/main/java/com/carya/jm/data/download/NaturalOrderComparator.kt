package com.carya.jm.data.download

/**
 * Mihon-style case-insensitive natural order comparator.
 *
 * Ensures "2.jpg" < "10.jpg" and "第2话" < "第10话" without integer overflow
 * on long numeric runs.
 */
object NaturalOrderComparator : Comparator<String> {

    override fun compare(a: String?, b: String?): Int {
        if (a === b) return 0
        if (a == null) return -1
        if (b == null) return 1

        var i = 0
        var j = 0
        val lenA = a.length
        val lenB = b.length

        while (i < lenA && j < lenB) {
            val ca = a[i]
            val cb = b[j]

            if (ca.isDigit() && cb.isDigit()) {
                // Skip leading zeros while tracking start of each numeric run
                val startA = i
                val startB = j
                while (i < lenA && a[i] == '0') i++
                while (j < lenB && b[j] == '0') j++

                val nzStartA = i
                val nzStartB = j
                while (i < lenA && a[i].isDigit()) i++
                while (j < lenB && b[j].isDigit()) j++

                val nzLenA = i - nzStartA
                val nzLenB = j - nzStartB
                if (nzLenA != nzLenB) {
                    return nzLenA.compareTo(nzLenB)
                }
                for (k in 0 until nzLenA) {
                    val diff = a[nzStartA + k].compareTo(b[nzStartB + k])
                    if (diff != 0) return diff
                }
                // If numerically equal (e.g. "01" vs "001"), prefer fewer leading zeros
                val totalLenA = i - startA
                val totalLenB = j - startB
                if (totalLenA != totalLenB) {
                    return totalLenA.compareTo(totalLenB)
                }
            } else {
                val la = ca.lowercaseChar()
                val lb = cb.lowercaseChar()
                if (la != lb) return la.compareTo(lb)
                i++
                j++
            }
        }
        return (lenA - i).compareTo(lenB - j)
    }
}
