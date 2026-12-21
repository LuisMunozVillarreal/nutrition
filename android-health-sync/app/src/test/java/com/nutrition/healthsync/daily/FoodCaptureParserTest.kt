package com.nutrition.healthsync.daily

import com.google.mlkit.vision.barcode.common.Barcode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FoodCaptureParserTest {
    @Test
    fun `scanner expands only UPC-E and rejects bad UPC-E rather than guessing EAN-8`() {
        assertEquals("042100005264", scannedCode(Barcode.FORMAT_UPC_E, "04252614"))
        assertEquals("00123457", scannedCode(Barcode.FORMAT_EAN_8, "00123457"))
        assertNull(scannedCode(Barcode.FORMAT_UPC_E, "96385074"))
        assertNull(scannedCode(Barcode.FORMAT_UPC_E, null))
    }

    @Test
    fun `combines photos of one item without changing its printed basis or inventing missing values`() {
        val draft = readLabel(
            listOf(
                "Vanilla Oat Drink",
                "Nutrition per 100 ml\nEnergy 176 kJ / 42 kcal\nFat 0 g",
                "Carbohydrate 8,5g\nof which sugars 3,1g\nProtein <0.5 g",
            ),
            barcode = "0012345678905",
        )
        assertEquals(
            LabelDraft(
                name = "Vanilla Oat Drink", barcode = "0012345678905", serving = "100 ml",
                kcal = 42.0, fat = 0.0, carbs = 8.5, protein = null,
            ),
            draft,
        )
    }

    @Test
    fun `uses printed serving size for nutrition facts and ignores percent daily values`() {
        val facts = """
            Nutrition Facts
            3 servings per container
            Serving size 2 biscuits (32 g)
            Amount per serving
            Calories 150
            Total Fat 4.5g 6%
            Saturated Fat 3g
            Total Carbohydrate 24g 9%
            Sugars 12 g
            Protein 2g
        """.trimIndent()
        assertEquals(
            LabelDraft(serving = "2 biscuits (32 g)", kcal = 150.0, protein = 2.0, carbs = 24.0, fat = 4.5),
            readLabel(listOf(facts), ""),
        )
    }

    @Test
    fun `never mixes two different bases across photos or copies a reference unit`() {
        val left = "Per 100g\nEnergy 1046 kJ / 250 kcal\nProtein 12g"
        val right = "Per 30 g\nFat 3g\nCarbohydrate 9g"
        assertEquals(LabelDraft(barcode = "123"), readLabel(listOf(left, right), "123"))
        val unclear = "Per 100g\nFat 0g\nCarbs 12%\nEnergy 400kJ\nProtein 17 mg\nFat 8g"
        assertEquals(LabelDraft(serving = "100g"), readLabel(listOf(unclear), ""))
    }

    @Test
    fun `reconstructs a table by position when ML Kit returns separate label and value blocks`() {
        val rows = labelRows(
            listOf(
                LabelLine("Per 100 g", 120, 10, 12), LabelLine("Per serving", 260, 11, 12),
                LabelLine("Fat", 5, 40, 12), LabelLine("Protein", 5, 60, 12),
                LabelLine("9.5g", 120, 41, 10), LabelLine("3g", 120, 62, 10),
                LabelLine("2.8g", 260, 40, 10), LabelLine("0.9g", 260, 62, 10),
            ),
        )
        assertEquals(LabelDraft(serving = "100 g", fat = 9.5, protein = 3.0), readLabel(listOf(rows), ""))
    }

    @Test
    fun `reads the first labelled column even when per serving precedes per 100 g`() {
        val panel = "Serving size: 1 bar (35 g)\nPer serving Per 100 g\nFat 4 g 11 g\nProtein 3.5g 10g"
        assertEquals(
            LabelDraft(serving = "1 bar (35 g)", fat = 4.0, protein = 3.5),
            readLabel(listOf(panel), ""),
        )
    }
}
