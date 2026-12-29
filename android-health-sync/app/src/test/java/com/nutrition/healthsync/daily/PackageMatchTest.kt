package com.nutrition.healthsync.daily

import org.junit.Assert.assertEquals
import org.junit.Test

class PackageMatchTest {
    @Test
    fun `hint uses the front brand and product whichever photo comes first`() {
        val back = "Typical values per 100 ml\nEnergy 180 kJ / 43 kcal\nProtein 1g"
        val front = "FARM VALLEY\n Vanilla   Oat Drink \n1 L"
        for (photos in listOf(listOf(back, front), listOf(front, back))) {
            assertEquals("FARM VALLEY Vanilla Oat Drink", packageNameHint(photos))
        }
    }

    @Test
    fun `back panel text and stray figures never supply a product name`() {
        val panels = listOf(
            "Nutrition Facts\nServing size 2 biscuits (32g)\nAmount per serving",
            "Ingredients: Wholemeal Flour,\nCocoa Butter\nMilk Powder",
            "Fat 2 g\nof which saturates 1 g\nCarbohydrates 25g\nProtein 8g\nSalt 0.5g",
            "Energy\n1200 kJ / 280 kcal\nSugars\nSalt",
            "Allergy advice: Contains milk\nMay contain nuts",
            "Keep refrigerated\nUse by 15/04\nStore in a cool dry place",
            "\n 1234567891011\n%\n1 kg ℮",
        )
        for (text in panels) assertEquals(text, "", packageNameHint(listOf(text)))
    }

    @Test
    fun `matches whole product words across lines and accents but not recipes or a lone shared word`() {
        val latte = Food("latte", "Café Azul - Oat Latte")
        val others = listOf(
            Food("recipe", latte.name, recipe = true), Food("milk", "Oat Milk"), Food("oat", "Oat"),
            Food("cookie", "Cafe Azul Cookies"), Food("flat", "Oat Flattened"),
        )
        val photos = listOf("Ingredients:\nCafe Azul Cookies\nOat Milk", "CAFE AZUL\nOat-Latte 250ml")
        assertEquals(listOf(latte), packageMatches(photos, others + latte))
        assertEquals(emptyList<Food>(), packageMatches(photos.take(1), others))
    }

    @Test
    fun `printed pack size breaks name ties without treating nutrition basis or serving as pack weight`() {
        val drink = Food("carton", "Orchard Apple Juice 1L", serving = "100 ml")
        val small = Food("small", "Orchard Apple Juice 100 ml")
        val single = Food("single", "Orchard Apple Juice", serving = "1 bottle (1,0 L)")
        val unknown = Food("unknown", "Orchard Apple Juice", serving = "100 ml")
        val photos = listOf("Per 100 ml\nFat 0g", "Orchard\nApple Juice\n1000 ML ℮")
        assertEquals(
            listOf(drink, single, unknown),
            packageMatches(photos, listOf(small, unknown, single, drink)),
        )
    }

    @Test
    fun `shortlist keeps distinct ambiguous variants behind the best name and preserves catalogue order on ties`() {
        val plain = Food("plain", "Meadow Greek Yogurt")
        val strawberry = Food("berry", "Meadow Strawberry Greek Yogurt")
        val honey = Food("honey", "Meadow Greek Yogurt with Honey")
        val other = Food("other", "Hilltop Greek Yogurt")
        val foods = listOf(strawberry, strawberry, honey, other, plain)
        assertEquals(listOf(plain, strawberry, honey), packageMatches(listOf("Meadow\nGreek Yogurt"), foods))
    }

    @Test
    fun `front claims and net weight are not product names or nutrition columns`() {
        val front = "NEW!\nHigh Protein\nRiver Mill\nPeanut Protein Bar\n20g protein\nNet Wt. 60 g ℮\nIngredients: peanuts"
        val bar = Food("bar", "River Mill Peanut Protein Bar 60g")
        assertEquals("River Mill Peanut Protein Bar", packageNameHint(listOf(front)))
        val mini = bar.copy(id = "mini", name = "River Mill Peanut Protein Bar 20g")
        assertEquals(listOf(bar), packageMatches(listOf(front), listOf(mini, bar)))
    }

    @Test
    fun `multiple fronts contribute independent candidates without making a product up from fragments`() {
        val oats = Food("oats", "Golden Oats")
        val jam = Food("jam", "Raspberry Jam")
        val hybrid = Food("hybrid", "Golden Raspberry")
        val photos = listOf("Golden Oats", "Raspberry Jam", "Golden Oats")
        assertEquals(listOf(oats, jam), packageMatches(photos, listOf(hybrid, oats, jam)))
    }

    @Test
    fun `cropped ingredient lists do not outweigh a shorter front or its product description`() {
        val back = "WHEAT FLOUR, Cane Sugar, Malt Extract,\nPeanut Butter\nMilk Chocolate"
        val front = "RIDGE\nHigh Protein Bar (50g)"
        val bar = Food("bar", "Ridge High Protein Bar")
        val ingredient = Food("ingredient", "Peanut Butter")
        assertEquals("RIDGE High Protein Bar", packageNameHint(listOf(back, front)))
        assertEquals(listOf(bar), packageMatches(listOf(back, front), listOf(ingredient, bar)))
    }
}
