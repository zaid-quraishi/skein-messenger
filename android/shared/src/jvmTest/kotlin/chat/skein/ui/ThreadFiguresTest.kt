package chat.skein.ui

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The onboarding illustrations, held to the constraint the app mark is held to. */
class ThreadFiguresTest {

    /**
     * `tools/make_icon.py` line 37: `STROKE = 5.2`, against the same coil parameters copied
     * into [ThreadFigures]. The generator scales stroke and geometry by one factor (`STROKE =
     * STROKE  SCALE` beside `gap = (DROP / LOOPS)  SCALE`), so the ratio between them is the
     * thing that survives fitting, and it is what these cases measure against.
     *
     * The screen draws these figures LIGHTER than the mark — a fixed 2.6.dp, converted at draw
     * time, because they are line art beside a sign.
     */
    private val markStroke = 5.2f

    @Test
    fun `the coil turns clear the stroke, so it cannot ink over into a lozenge`() {
        val spacing = ThreadFigures.turnSpacing()

        assertTrue(
            spacing > markStroke,
            "turns are $spacing apart against a $markStroke stroke — the gaps close and " +
                "the coil inks over, which is the failure tools/make_icon.py asserts against",
        )
        // The generator's own arithmetic, so the two cannot drift: DROP / LOOPS.
        assertEquals(11.0f, spacing, absoluteTolerance = 0.01f, "eleven units per turn, as the icon has")

        // And the sweep really does complete three turns, which is what makes that spacing
        // describe the figure rather than a figure it might have been.
        val pts = ThreadFigures.coil()
        val fallPerTurn = (pts.last().y - pts.first().y) / ThreadFigures.COIL_LOOPS
        assertEquals(
            spacing,
            fallPerTurn,
            absoluteTolerance = 0.5f,
            "the drawn coil does not fall by one turn-spacing per turn, so the parameters and the",
        )
    }

    /**
     * The highlighted run is one whole turn and it is the MIDDLE one. An end turn is the
     * coil's loose end — the mark's own tail — and would read as "the newest thing", which is
     * the opposite of what "find anything you have ever said" claims.
     */
    @Test
    fun `search highlights exactly one middle turn of the coil`() {
        val (pts, highlight) = ThreadFigures.searchFigure(samples = 360)
        val perTurn = 360 / ThreadFigures.COIL_LOOPS.toInt()

        assertEquals(perTurn, highlight.count(), "the highlight is one whole turn, not a stub")
        assertTrue(highlight.first > 0, "it does not start at the coil's first point")
        assertTrue(highlight.last < pts.lastIndex, "and does not run to its last")
        assertTrue(
            highlight.first >= perTurn && highlight.last <= perTurn * 2,
            "it is the middle turn, so it reads as one strand among many rather than the tail",
        )
    }

    /**
     * The branch must MEET the main line at both ends. A branch that merely comes close reads
     * as two threads crossing — which is what a group chat does wrong and what this feature
     * exists to fix, so the figure would be illustrating the problem.
     */
    @Test
    fun `the branch leaves and rejoins the main thread exactly`() {
        val (main, branch) = ThreadFigures.branchFigure(samples = 240)

        val start = branch.first()
        val end = branch.last()
        val nearestToStart = main.minOf { abs(it.x - start.x) + abs(it.y - start.y) }
        val nearestToEnd = main.minOf { abs(it.x - end.x) + abs(it.y - end.y) }

        assertTrue(nearestToStart < 0.5f, "the branch departs from a point on the main line (off by $nearestToStart)")
        assertTrue(nearestToEnd < 0.5f, "and rejoins one (off by $nearestToEnd)")

        // And it genuinely leaves: a branch that hugs the line is not a branch.
        val clearance = branch.indices.maxOf { i ->
            val b = branch[i]
            main.minOf { abs(it.y - b.y) }
        }
        assertTrue(clearance > 8f, "the branch only rises $clearance from the line; it reads as a wobble")
    }

    @Test
    fun `the gathered strands end parallel and evenly spaced, and start neither`() {
        val strands = ThreadFigures.gatheredFigure(count = 5, samples = 120)
        assertEquals(5, strands.size)

        val endYs = strands.map { it.last().y }.sorted()
        val endGaps = endYs.zipWithNext { a, b -> b - a }
        val startYs = strands.map { it.first().y }.sorted()
        val startGaps = startYs.zipWithNext { a, b -> b - a }

        // Settled: every gap the same, within a hair.
        val spread = endGaps.max() - endGaps.min()
        assertTrue(spread < 0.5f, "the right-hand ends are not evenly spaced (spread $spread)")

        // Tangled: the left-hand gaps are NOT all the same, or the left edge is a second comb
        // and the figure says nothing.
        assertTrue(
            startGaps.max() - startGaps.min() > 1.5f,
            "the left-hand entries are as even as the right; there is no disorder to resolve",
        )

        // And the strands stay clear of each other where they settle.
        assertTrue(endGaps.min() > markStroke, "settled strands touch: gap ${endGaps.min()}")
    }

    /**
     * A coil is SUPPOSED to cross itself, and that is why there is no point-scanning metric
     * here any more.
     *
     * The first version of this suite walked the sampled points for two passes of thread that
     * came too close.
     */
    @Test
    fun `the coil reads as wound thread seen at an angle, not as a spring`() {
        val pts = ThreadFigures.coil()
        val width = pts.maxOf { it.x } - pts.minOf { it.x }
        val height = pts.maxOf { it.y } - pts.minOf { it.y }

        assertTrue(width > height, "the coil is $width x $height — taller than wide reads as a spring")
        assertTrue(
            width / height > 1.15f,
            "at $width x $height it is nearly square, which reads as neither one thing nor the other",
        )
    }

    /** Every figure fills the frame’s height, so the illustration holds still between pages. */
    @Test
    fun `every figure is limited by the frame’s height, so all three fill it`() {
        val frame = ThreadFigures.FRAME_WIDTH / ThreadFigures.FRAME_HEIGHT
        val figures = mapOf(
            "coil" to ThreadFigures.coil(),
            "branch" to ThreadFigures.branchFigure().let { (main, branch) -> main + branch },
            "gathered" to ThreadFigures.gatheredFigure().flatten(),
        )

        figures.forEach { (name, points) ->
            val r = ratio(points)
            assertTrue(
                r < frame,
                "$name is $r wide-over-tall against a frame of $frame, so it is fitted by WIDTH and " +
                    "draws short: the illustration changes size when the reader swipes to it",
            )
            // And not so much narrower that it draws as a sliver in a wide frame.
            assertTrue(r > frame / 3f, "$name is only $r wide-over-tall; it is lost in the frame")
        }
    }

    /**
     * Width over height of a figure’s bounding box — what fitting it into a fixed frame acts
     * on.
     */
    private fun ratio(points: List<Offset>): Float =
        (points.maxOf { it.x } - points.minOf { it.x }) / (points.maxOf { it.y } - points.minOf { it.y })
}
