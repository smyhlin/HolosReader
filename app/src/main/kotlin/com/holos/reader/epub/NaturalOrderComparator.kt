package com.holos.reader.epub

/**
 * Natural numeric comparator for filenames and archive entry paths
 * (`track2.mp3` < `track10.mp3`, `ch1/02.mp3` < `ch1/10.mp3`,
 * case-insensitive with deterministic tie-breaking).
 */
object NaturalOrderComparator : Comparator<String> {

    override fun compare(a: String, b: String): Int {
        val na = a.replace('\\', '/')
        val nb = b.replace('\\', '/')
        var ia = 0
        var ib = 0
        while (ia < na.length && ib < nb.length) {
            val ca = na[ia]
            val cb = nb[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var ea = ia
                while (ea < na.length && na[ea].isDigit()) ea++
                var eb = ib
                while (eb < nb.length && nb[eb].isDigit()) eb++
                val numA = na.substring(ia, ea).trimStart('0').ifEmpty { "0" }
                val numB = nb.substring(ib, eb).trimStart('0').ifEmpty { "0" }
                if (numA.length != numB.length) return numA.length.compareTo(numB.length)
                val cmp = numA.compareTo(numB)
                if (cmp != 0) return cmp
                // Shorter zero-padding sorts first if values are equal
                val rawLenCmp = (ea - ia).compareTo(eb - ib)
                if (rawLenCmp != 0) return rawLenCmp
                ia = ea
                ib = eb
            } else {
                val la = ca.lowercaseChar()
                val lb = cb.lowercaseChar()
                if (la != lb) return la.compareTo(lb)
                ia++
                ib++
            }
        }
        if (na.length != nb.length) return na.length.compareTo(nb.length)
        return na.compareTo(nb)
    }
}
