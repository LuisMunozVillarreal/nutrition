package com.nutrition.healthsync.daily

import java.text.Normalizer

private val spaces = Regex("""\s+""")
// Stop at a panel heading: wrapped ingredient lines can look exactly like product names.
private val panel = Regex(
    """(?i)\b(?:nutrition\w*|typical values|ingredients?|allerg\w*|may contain|contains|storage|""" +
        """keep refrigerated|store in|best before|use by|servings?|per\s*\d+\s*(?:g|ml)?|of which|reference intake|daily value)\b|""" +
        """\b(?:energy|calories|fat|saturates?|sugars?|carbohydrates?|carbs|fibre|fiber|protein|sodium|salt)\b\s*[:<]?\s*(?:\d|$)|""" +
        """\d\s*(?:kcal|kj)\b""",
)
private val claim = Regex(
    """(?i)^(?:new[!]?|(?:high(?: in)?|low|source of|no added|\d+(?:[.,]\d+)?\s*g)\s+""" +
        """(?:protein|fibre|fiber|fat|sugars?|salt)(?: per .*)?)$""",
)
private val netWeight = Regex("""(?i)\bnet\s*(?:wt|weight|contents?)?\b[.:]?""")
private val packSize = Regex("""(?i)\b(\d+(?:[.,]\d+)?)\s*(kg|g|ml|l)\b""")

private fun sizeOf(text: String): String? {
    val (amount, unit) = packSize.find(text)?.destructured ?: return null
    val value = amount.replace(',', '.').toBigDecimal()
    val base = if (unit.lowercase() in listOf("kg", "l")) value.movePointRight(3) else value
    return base.stripTrailingZeros().toPlainString() + if (unit.endsWith('g', true)) "g" else "ml"
}

private data class Front(val name: String, val size: String?) {
    val terms = words(name)
}

private fun front(text: String): Front {
    val lines = text.lineSequence()
        .map { it.trim().replace(spaces, " ") }
        .filterNot(claim::matches)
        .takeWhile { line ->
            line.length <= 80 && !panel.containsMatchIn(line) &&
                !line.endsWith(',') && line.count { it == ',' } < 2
        }
        .toList()
    val name = lines.asSequence()
        .map { it.replace(packSize, "").replace(netWeight, "").replace("()", "").trim(' ', '℮', '®', '™') }
        .filter { line -> line.count(Char::isLetter) >= 2 }
        .take(3)
        .joinToString(" ").take(80).trimEnd()
    return Front(name, lines.firstNotNullOfOrNull(::sizeOf))
}

internal fun packageNameHint(texts: List<String>): String =
    texts.map(::front).maxByOrNull { it.name.length }?.name.orEmpty()

private val connectors = setOf("and", "with", "the", "of", "in", "for")
private val accents = Regex("""\p{M}+""")
private val word = Regex("""[\p{L}\d]+""")

private fun words(name: String): Set<String> {
    val plain = Normalizer.normalize(name.lowercase(), Normalizer.Form.NFD).replace(accents, "")
    return word.findAll(plain).map { it.value }
        .filter { it.length >= 2 && it.any(Char::isLetter) && it !in connectors }
        .toSet()
}

private data class Candidate(val food: Food, val similarity: Double, val sizeRank: Int)

private val byEvidence = compareBy<Candidate> { it.similarity }.thenBy { it.sizeRank }

private fun Front.match(food: Food, product: Set<String>): Candidate? {
    val shared = product.count { it in terms }
    if (shared < 2 && product != terms) return null
    // Require at least half of the distinct words across both names to agree.
    val similarity = shared.toDouble() / (terms.size + product.size - shared)
    if (similarity < 0.5) return null

    val explicit = sizeOf(food.name)
    // A serving can be smaller than the package. Only a printed size in the name can contradict it.
    val sizeRank = when {
        size == null -> 0
        explicit == size -> 2
        explicit != null -> return null
        sizeOf(food.serving) == size -> 1
        else -> 0
    }
    return Candidate(food, similarity, sizeRank)
}

internal fun packageMatches(texts: List<String>, foods: List<Food>): List<Food> {
    val fronts = texts.map(::front).filter { it.terms.isNotEmpty() }.distinct()
    if (fronts.isEmpty()) return emptyList()
    return foods.mapNotNull { food ->
        if (food.recipe) return@mapNotNull null
        val product = words(food.name.replace(packSize, ""))
        // Score each photo independently, so a second item can't supply missing words.
        fronts.mapNotNull { it.match(food, product) }.maxWithOrNull(byEvidence)
    }.sortedWith(byEvidence.reversed())
        .map { it.food }
        .distinct()
        .take(3)
}
