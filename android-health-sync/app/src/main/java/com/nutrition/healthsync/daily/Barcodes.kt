package com.nutrition.healthsync.daily

/** Use the same check digit and equivalent GTIN forms as the diary endpoint. */
internal fun normalizedBarcode(raw: String): String? {
    val code = raw.trim()
    if (code.length !in listOf(8, 12, 13, 14) || code.any { it !in '0'..'9' }) return null
    var sum = 0
    for (i in code.indices) {
        val weight = if ((code.lastIndex - i) % 2 == 0) 1 else 3
        sum += (code[i] - '0') * weight
    }
    if (sum % 10 != 0) return null
    return code.drop(minOf(code.takeWhile { it == '0' }.length, (code.length - 12).coerceAtLeast(0)))
}

/** UPC-E has a number system, six compressed digits and a UPC-A check digit. */
internal fun expandUpce(raw: String): String? {
    if (raw.length != 8 || raw.first() !in '0'..'1' || raw.any { it !in '0'..'9' }) return null
    val digits = raw.substring(1, 7)
    val expanded = when (val last = digits.last()) {
        '0', '1', '2' -> digits.take(2) + last + "0000" + digits.substring(2, 5)
        '3' -> digits.take(3) + "00000" + digits.substring(3, 5)
        '4' -> digits.take(4) + "00000" + digits[4]
        else -> digits.take(5) + "0000" + last
    }
    return normalizedBarcode(raw.first() + expanded + raw.last())
}
