package me.aap.fermata.core.util

fun compareNatural(a: String, b: String, ignoreCase: Boolean = false): Int {
	var i = 0
	var j = 0
	while (i < a.length && j < b.length) {
		if (a[i].isDigit() && b[j].isDigit()) {
			while (i < a.length && a[i].isDigit() && a[i].digitToInt() == 0) i++
			while (j < b.length && b[j].isDigit() && b[j].digitToInt() == 0) j++
			var ai = i
			var bj = j
			while (ai < a.length && a[ai].isDigit()) ai++
			while (bj < b.length && b[bj].isDigit()) bj++
			val length = (ai - i).compareTo(bj - j)
			if (length != 0) return length
			while (i < ai) {
				val digit = a[i++].digitToInt().compareTo(b[j++].digitToInt())
				if (digit != 0) return digit
			}
		} else {
			val char = if (ignoreCase) a[i++].lowercaseChar().compareTo(b[j++].lowercaseChar()) else a[i++].compareTo(b[j++])
			if (char != 0) return char
		}
	}
	return (a.length - i).compareTo(b.length - j)
}
