package com.nutrition.healthsync.daily

private const val NUMBER = """(\d+(?:[.,]\d+)?)"""
private val basis = Regex(
    """(?i)\bper\s*((?:serving|portion)(?:\s*\([^)]*\))?|\d+(?:[.,]\d+)?\s*(?:g|ml))(?!\w)""",
)
private val energy = Regex("""(?i)^(?:energy\s*:?\s*)?(?:[\d.,]+\s*kj\s*/?\s*)?$NUMBER\s*kcal\b""")
private val calories = Regex("""(?i)^calories\s*:?\s*$NUMBER\s*$""")
private val servingSize = Regex("""(?i)^serving size\s*:?\s*(.+)$""")
private val heading = Regex(
    """(?i)^(?:nutrition\w*|energy|per|fat|carbohydrates?|carbs|protein|of which|total|serving|amount|calories|ingredients|salt|sugar\w*|fibre|saturated)\b""",
)

internal data class LabelLine(val text: String, val left: Int, val centerY: Int, val height: Int)

// Text blocks often follow a single column. Read across instead, keeping similar-height rows separate.
internal fun labelRows(lines: List<LabelLine>): String {
    val rows = mutableListOf<MutableList<LabelLine>>()
    for (line in lines.sortedBy { it.centerY }) {
        val row = rows.lastOrNull()
        val first = row?.first()
        if (first != null && line.centerY - first.centerY <= minOf(line.height, first.height) / 2) {
            row.add(line)
        } else {
            rows.add(mutableListOf(line))
        }
    }
    return rows.joinToString("\n") { row -> row.sortedBy { it.left }.joinToString(" ") { it.text } }
}

internal fun readLabel(photos: List<String>, barcode: String): LabelDraft {
    val lines = photos.flatMap { it.lines() }.map(String::trim).filter(String::isNotEmpty)
    val sizes = lines.mapNotNull { servingSize.find(it)?.groupValues?.get(1) }.distinct()
    // Nutrient rows below use the first value only, so the basis must also come from the first column.
    val bases = lines.mapNotNull { basis.find(it)?.groupValues?.get(1) }
        .flatMap { column ->
            if (column.equals("serving", true) || column.equals("portion", true)) {
                sizes.ifEmpty { listOf("1 $column") }
            } else listOf(column)
        }
        .ifEmpty { sizes }
        .distinctBy { it.lowercase().replace(" ", "") }
    // Different nutrition panels cannot be combined reliably. Let the user remove a photo or type the values.
    if (bases.size > 1) return LabelDraft(barcode = barcode)
    fun value(pattern: Regex): Double? = lines.mapNotNull {
        pattern.find(it)?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
    }.distinct().singleOrNull()
    fun grams(nutrient: String) = value(Regex("""(?i)^(?:total\s+)?$nutrient\s*:?\s*$NUMBER\s*g\b"""))
    return LabelDraft(
        name = photos.map { it.trim().substringBefore('\n').trim() }.firstOrNull {
            it.length in 3..80 && it.all { c -> c.isLetter() || c.isWhitespace() || c in "&'-" } &&
                !heading.containsMatchIn(it)
        }.orEmpty(),
        barcode = barcode,
        serving = bases.singleOrNull().orEmpty(),
        kcal = value(energy) ?: value(calories),
        protein = grams("protein"),
        carbs = grams("(?:carbohydrates?|carbs)"),
        fat = grams("fat"),
    )
}
