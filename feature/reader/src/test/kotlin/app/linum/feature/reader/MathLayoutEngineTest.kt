package app.linum.feature.reader

import app.linum.core.model.AccentKind
import app.linum.core.model.FracStyle
import app.linum.core.model.MathNode
import app.linum.core.model.MathTextStyle
import app.linum.core.model.MatrixKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MathLayoutEngineTest {

    private val deterministicMeasurer = MathTextMeasurer { text, _, fontSize ->
        MathTextMetrics(
            width = text.length * fontSize * 0.55f,
            ascent = fontSize * 0.72f,
            descent = fontSize * 0.20f
        )
    }

    @Test
    fun fracPlacesNumeratorAboveBarAndDenominatorBelowBar() {
        val frac = MathNode.Frac(
            numerator = MathNode.Atom("a", MathTextStyle.ITALIC),
            denominator = MathNode.Atom("b", MathTextStyle.ITALIC),
            style = FracStyle.AUTO
        )
        val box = MathLayoutEngine.layout(frac, baseFontSize = 20f, isDisplay = true, measurer = deterministicMeasurer)
        assertTrue(box is MathBox.Group)
        val group = box as MathBox.Group
        assertEquals(3, group.children.size)

        val num = group.children[0]
        val bar = group.children[1]
        val den = group.children[2]
        assertTrue(bar.box is MathBox.HLine)
        // Numerator bottom lies strictly above the fraction bar; denominator top strictly below.
        assertTrue(num.baselineYOffset + num.box.descent < bar.baselineYOffset)
        assertTrue(den.baselineYOffset - den.box.ascent > bar.baselineYOffset)
    }

    @Test
    fun binomOmitsFractionBar() {
        val binom = MathNode.Frac(
            numerator = MathNode.Atom("n", MathTextStyle.ITALIC),
            denominator = MathNode.Atom("k", MathTextStyle.ITALIC),
            style = FracStyle.BINOM
        )
        val group = MathLayoutEngine.layout(binom, 20f, true, deterministicMeasurer) as MathBox.Group
        assertEquals(2, group.children.size)
        assertTrue(group.children.none { it.box is MathBox.HLine })
    }

    @Test
    fun sqrtPlacesBarAboveRadicandAndOptionalIndexToLeft() {
        val sqrt = MathNode.Sqrt(
            index = MathNode.Atom("3", MathTextStyle.NORMAL),
            radicand = MathNode.Atom("x", MathTextStyle.ITALIC)
        )
        val box = MathLayoutEngine.layout(sqrt, 20f, true, deterministicMeasurer) as MathBox.RadicalBox
        assertNotNull(box.index)
        assertTrue(box.barYOffset < -box.radicand.box.ascent)
        assertTrue(box.radicand.x >= box.barLeftX)
        assertTrue(box.width > box.radicand.box.width + box.hookWidth)
    }

    @Test
    fun scriptsStackLimitsInDisplayModeAndSidePlaceInInlineMode() {
        val sum = MathNode.Scripts(
            base = MathNode.BigOp("∑", limitsInDisplay = true),
            sub = MathNode.Atom("i=1", MathTextStyle.NORMAL),
            sup = MathNode.Atom("n", MathTextStyle.ITALIC),
            limits = true
        )
        val displayBox = MathLayoutEngine.layout(
            sum,
            20f,
            isDisplay = true,
            measurer = deterministicMeasurer
        ) as MathBox.Group
        val inlineBox = MathLayoutEngine.layout(
            sum,
            20f,
            isDisplay = false,
            measurer = deterministicMeasurer
        ) as MathBox.Group

        // Display stacks limits vertically -> taller and narrower than inline side-placed scripts.
        assertTrue(displayBox.height > inlineBox.height)
        assertTrue(displayBox.width < inlineBox.width)

        // Side-placed sub and sup never collide vertically.
        val sup = inlineBox.children[1]
        val sub = inlineBox.children[2]
        assertTrue(sub.baselineYOffset - sub.box.ascent > sup.baselineYOffset + sup.box.descent)
    }

    @Test
    fun unaryMinusIsTighterThanBinaryMinus() {
        val unary = MathNode.Row(
            listOf(
                MathNode.Atom("−", MathTextStyle.BINARY_OP),
                MathNode.Atom("x", MathTextStyle.ITALIC)
            )
        )
        val binary = MathNode.Row(
            listOf(
                MathNode.Atom("y", MathTextStyle.ITALIC),
                MathNode.Atom("−", MathTextStyle.BINARY_OP),
                MathNode.Atom("x", MathTextStyle.ITALIC)
            )
        )
        val uBox = MathLayoutEngine.layout(unary, 20f, false, deterministicMeasurer) as MathBox.Group
        val bBox = MathLayoutEngine.layout(binary, 20f, false, deterministicMeasurer) as MathBox.Group

        // Unary minus has zero extra space between `−` and `x`.
        val uMinus = uBox.children[0]
        val uX = uBox.children[1]
        assertEquals(uMinus.x + uMinus.box.width, uX.x, 0.01f)

        // Binary minus has symmetric medium space around `−`.
        val bY = bBox.children[0]
        val bMinus = bBox.children[1]
        val bX = bBox.children[2]
        assertTrue(bMinus.x > bY.x + bY.box.width)
        assertTrue(bX.x > bMinus.x + bMinus.box.width)
    }

    @Test
    fun matrixCasesAndAlignedProduceValidNonOverlappingGeometry() {
        val pmat = MathNode.Matrix(
            kind = MatrixKind.PAREN,
            rows = listOf(
                listOf(MathNode.Atom("1", MathTextStyle.NORMAL), MathNode.Atom("2", MathTextStyle.NORMAL)),
                listOf(MathNode.Atom("3", MathTextStyle.NORMAL), MathNode.Atom("4", MathTextStyle.NORMAL))
            )
        )
        val pBox = MathLayoutEngine.layout(pmat, 20f, true, deterministicMeasurer) as MathBox.Group
        assertEquals(3, pBox.children.size) // '(' + grid + ')'
        assertTrue((pBox.children[0].box as MathBox.DelimiterBox).stretched)
        assertTrue((pBox.children[2].box as MathBox.DelimiterBox).stretched)

        val cases = MathNode.Matrix(
            kind = MatrixKind.CASES,
            rows = listOf(
                listOf(MathNode.Atom("1", MathTextStyle.NORMAL), MathNode.Atom("x>0", MathTextStyle.NORMAL)),
                listOf(MathNode.Atom("0", MathTextStyle.NORMAL), MathNode.Atom("x≤0", MathTextStyle.NORMAL))
            )
        )
        val cBox = MathLayoutEngine.layout(cases, 20f, true, deterministicMeasurer) as MathBox.Group
        assertEquals(2, cBox.children.size) // '{' + grid (no right delimiter)

        val aligned = MathNode.Matrix(
            kind = MatrixKind.ALIGNED,
            rows = listOf(
                listOf(MathNode.Atom("a", MathTextStyle.ITALIC), MathNode.Atom("=1", MathTextStyle.NORMAL)),
                listOf(MathNode.Atom("long", MathTextStyle.ITALIC), MathNode.Atom("=2", MathTextStyle.NORMAL))
            )
        )
        val aBox = MathLayoutEngine.layout(aligned, 20f, true, deterministicMeasurer) as MathBox.Group
        // In ALIGNED, column 0 is right-aligned so shorter `a` starts to the right of `long`.
        assertTrue(aBox.children[0].x > aBox.children[2].x)
    }

    @Test
    fun accentsAndBoxedExpandAppropriateBounds() {
        val base = MathNode.Atom("x", MathTextStyle.ITALIC)
        val baseBox = MathLayoutEngine.layout(base, 20f, false, deterministicMeasurer)
        val vecBox = MathLayoutEngine.layout(MathNode.Accent(AccentKind.VEC, base), 20f, false, deterministicMeasurer)
        val underBox = MathLayoutEngine.layout(
            MathNode.Accent(AccentKind.UNDERLINE, base),
            20f,
            false,
            deterministicMeasurer
        )
        val framed = MathLayoutEngine.layout(MathNode.Accent(AccentKind.BOXED, base), 20f, false, deterministicMeasurer)

        assertTrue(vecBox.ascent > baseBox.ascent)
        assertTrue(underBox.descent > baseBox.descent)
        assertTrue(framed.width > baseBox.width)
        assertTrue(framed.ascent > baseBox.ascent)
        assertTrue(framed.descent > baseBox.descent)
    }

    @Test
    fun alignedOddColumnAddsRelationLeadingSpaceAndNegativeSpacePreservesWidth() {
        // I5 regression: `x &= 1` inserts leading thick space before `=` in odd aligned column.
        val aligned = MathNode.Matrix(
            kind = MatrixKind.ALIGNED,
            rows = listOf(
                listOf(
                    MathNode.Atom("x", MathTextStyle.ITALIC),
                    MathNode.Row(
                        listOf(
                            MathNode.Atom("=", MathTextStyle.RELATION),
                            MathNode.Atom("1", MathTextStyle.NORMAL)
                        )
                    )
                )
            )
        )
        val aBox = MathLayoutEngine.layout(aligned, 20f, true, deterministicMeasurer) as MathBox.Group
        val leftCol = aBox.children[0]
        val rightCol = aBox.children[1]
        val rightRow = rightCol.box as MathBox.Group
        val eqPlaced = rightRow.children[0]
        assertTrue("Expected thick leading space before '=' in aligned column 1", eqPlaced.x > 0f)
        assertTrue(rightCol.x + eqPlaced.x > leftCol.x + leftCol.box.width)

        // I6 regression: trailing negative space `\!` must not shrink Row width below placed glyph right edge.
        val negSpaceRow = MathNode.Row(
            listOf(
                MathNode.Atom("x", MathTextStyle.ITALIC),
                MathNode.Space(widthEmHundredths = -50)
            )
        )
        val rowBox = MathLayoutEngine.layout(negSpaceRow, 20f, false, deterministicMeasurer) as MathBox.Group
        val xChild = rowBox.children[0]
        assertTrue(rowBox.width >= xChild.x + xChild.box.width)

        // M1 regression: `\sum_{i=1}^n -x` treats `-` as unary, and `\stackrel{?}{=}` gets relation spacing.
        val sumNeg = MathNode.Row(
            listOf(
                MathNode.Scripts(
                    base = MathNode.BigOp("∑", limitsInDisplay = true),
                    sub = MathNode.Atom("i", MathTextStyle.ITALIC),
                    sup = null,
                    limits = true
                ),
                MathNode.Atom("−", MathTextStyle.BINARY_OP),
                MathNode.Atom("x", MathTextStyle.ITALIC)
            )
        )
        val sBox = MathLayoutEngine.layout(sumNeg, 20f, false, deterministicMeasurer) as MathBox.Group
        assertEquals(sBox.children[1].x + sBox.children[1].box.width, sBox.children[2].x, 0.01f)

        // M3 regression: non-finite baseFontSize never produces NaN dimensions.
        val nanBox = MathLayoutEngine.layout(
            MathNode.Atom("x", MathTextStyle.ITALIC),
            Float.NaN,
            false,
            deterministicMeasurer
        )
        assertTrue(nanBox.width.isFinite() && nanBox.width > 0f)
        assertTrue(nanBox.height.isFinite() && nanBox.height > 0f)
    }

    @Test
    fun vectorPrimesStayFullScaleAlongsideSuperscriptsAndDoNotAffectAsciiQuotes() {
        val yPrime = MathNode.Scripts(
            base = MathNode.Atom("y", MathTextStyle.ITALIC),
            sub = null,
            sup = MathNode.Atom("′", MathTextStyle.NORMAL),
            limits = false
        )
        val group = MathLayoutEngine.layout(yPrime, 20f, false, deterministicMeasurer) as MathBox.Group
        val primePlaced = group.children[1]
        assertTrue(primePlaced.box is MathBox.PrimeBox)
        val primeBox = primePlaced.box as MathBox.PrimeBox
        assertEquals(1, primeBox.count)
        assertTrue("Prime height should scale with base font (not double-shrunk)", primeBox.ascent >= 7.0f)

        // y'^2 keeps full-size prime followed by normal scaled superscript '2'.
        val yPrimeSq = MathNode.Scripts(
            base = MathNode.Atom("y", MathTextStyle.ITALIC),
            sub = null,
            sup = MathNode.Row(
                listOf(
                    MathNode.Atom("′", MathTextStyle.NORMAL),
                    MathNode.Atom("2", MathTextStyle.NORMAL)
                )
            ),
            limits = false
        )
        val sqGroup = MathLayoutEngine.layout(yPrimeSq, 20f, false, deterministicMeasurer) as MathBox.Group
        val supGroup = sqGroup.children[1].box as MathBox.Group
        val leadingPrime = supGroup.children[0].box as MathBox.PrimeBox
        val trailingTwo = supGroup.children[1].box as MathBox.TextRun
        assertEquals(1, leadingPrime.count)
        assertEquals("2", trailingTwo.text)
        assertTrue(trailingTwo.fontSize < 20f)

        // Consecutive `\prime\prime` atoms in `y^{\prime\prime}` merge into a single PrimeBox(count = 2).
        val multiPrime = MathNode.Scripts(
            base = MathNode.Atom("y", MathTextStyle.ITALIC),
            sub = null,
            sup = MathNode.Row(
                listOf(
                    MathNode.Atom("′", MathTextStyle.NORMAL),
                    MathNode.Atom("′", MathTextStyle.NORMAL)
                )
            ),
            limits = false
        )
        val mpGroup = MathLayoutEngine.layout(multiPrime, 20f, false, deterministicMeasurer) as MathBox.Group
        val mpBox = mpGroup.children[1].box as MathBox.PrimeBox
        assertEquals(2, mpBox.count)

        // ASCII straight quote inside `\text{'a'}` stays a plain TextRun, never a PrimeBox.
        val quoted = MathLayoutEngine.layout(
            MathNode.Atom("'a'", MathTextStyle.NORMAL),
            20f,
            false,
            deterministicMeasurer
        )
        assertTrue(quoted is MathBox.TextRun)
    }

    @Test
    fun dddotCancelAndTaggedProduceExpectedGeometry() {
        val base = MathNode.Atom("x", MathTextStyle.ITALIC)
        val baseBox = MathLayoutEngine.layout(base, 20f, false, deterministicMeasurer)
        val dddotBox = MathLayoutEngine.layout(
            MathNode.Accent(AccentKind.DDDOT, base),
            20f,
            false,
            deterministicMeasurer
        )
        val cancelBox = MathLayoutEngine.layout(
            MathNode.Accent(AccentKind.CANCEL, base),
            20f,
            false,
            deterministicMeasurer
        )
        assertTrue(dddotBox.ascent > baseBox.ascent)
        assertTrue(cancelBox.width > baseBox.width)
        assertTrue(cancelBox.height > baseBox.height)

        val tagged = MathLayoutEngine.layout(
            MathNode.Tagged(
                body = MathNode.Atom("E=mc²", MathTextStyle.NORMAL),
                tag = MathNode.Atom("1", MathTextStyle.NORMAL),
                starred = false
            ),
            20f,
            true,
            deterministicMeasurer
        ) as MathBox.TaggedBox
        assertTrue(tagged.width > tagged.body.width + tagged.tag.width)
        val tagGroup = tagged.tag as MathBox.Group
        assertEquals(3, tagGroup.children.size) // '(' '1' ')'

        val starred = MathLayoutEngine.layout(
            MathNode.Tagged(
                body = MathNode.Atom("E=mc²", MathTextStyle.NORMAL),
                tag = MathNode.Atom("A", MathTextStyle.NORMAL),
                starred = true
            ),
            20f,
            true,
            deterministicMeasurer
        ) as MathBox.TaggedBox
        assertTrue(starred.tag is MathBox.TextRun)
    }

    @Test
    fun italicFunctionBeforeTallDelimiterAddsOverhangClearanceAndFracBinaryOpsGetCompactSpacing() {
        val fOfFrac = MathNode.Row(
            listOf(
                MathNode.Atom("f", MathTextStyle.ITALIC),
                MathNode.Delimited(
                    left = "(",
                    right = ")",
                    body = MathNode.Frac(
                        numerator = MathNode.Row(
                            listOf(
                                MathNode.Atom("a", MathTextStyle.ITALIC),
                                MathNode.Atom("+", MathTextStyle.BINARY_OP),
                                MathNode.Atom("b", MathTextStyle.ITALIC)
                            )
                        ),
                        denominator = MathNode.Atom("c", MathTextStyle.ITALIC),
                        style = FracStyle.AUTO
                    )
                )
            )
        )
        val group = MathLayoutEngine.layout(fOfFrac, 20f, true, deterministicMeasurer) as MathBox.Group
        val fPlaced = group.children[0]
        val delimPlaced = group.children[1]
        assertTrue(
            "Expected generous italic correction gap between italic 'f' and tall '('",
            delimPlaced.x >= fPlaced.x + fPlaced.box.width + 4.0f
        )

        // Numerator `+` at scriptLevel == 1 receives compact non-zero spacing on both sides.
        val delimGroup = delimPlaced.box as MathBox.Group
        val fracGroup = delimGroup.children[1].box as MathBox.Group
        val numGroup = fracGroup.children[0].box as MathBox.Group
        val aPlaced = numGroup.children[0]
        val plusPlaced = numGroup.children[1]
        val bPlaced = numGroup.children[2]
        assertTrue(plusPlaced.x > aPlaced.x + aPlaced.box.width)
        assertTrue(bPlaced.x > plusPlaced.x + plusPlaced.box.width)

        // Exact user regression: `f\!\left(\dfrac{a+b}{c}\right)` must NOT pull tall '(' into italic 'f'.
        val fNegKern = MathNode.Row(
            listOf(
                MathNode.Atom("f", MathTextStyle.ITALIC),
                MathNode.Space(widthEmHundredths = -17),
                MathNode.Delimited(
                    left = "(",
                    right = ")",
                    body = MathNode.Frac(
                        numerator = MathNode.Atom("a", MathTextStyle.ITALIC),
                        denominator = MathNode.Atom("c", MathTextStyle.ITALIC),
                        style = FracStyle.DISPLAY
                    )
                )
            )
        )
        val negGroup = MathLayoutEngine.layout(fNegKern, 20f, false, deterministicMeasurer) as MathBox.Group
        val negF = negGroup.children[0]
        val negDelim = negGroup.children[1]
        assertTrue(
            "Expected '\\!' not to collapse italic clearance between 'f' and tall '('",
            negDelim.x >= negF.x + negF.box.width + 4.0f
        )
    }
}
