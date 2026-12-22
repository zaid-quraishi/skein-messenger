package chat.skein.ui

import androidx.compose.ui.geometry.Offset
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/** The onboarding illustrations, as GEOMETRY rather than as drawings. */
internal object ThreadFigures {

    /** The mark's own parameters, from `tools/make_icon.py` lines 37-43. */
    const val COIL_LOOPS = 3.0f
    const val COIL_RX = 21.0f
    const val COIL_RY = 10.5f
    const val COIL_DROP = 33.0f
    const val COIL_TILT = -0.10f

    /**
     * The coil: an ellipse swept round while descending — *"what a skein looks like from the
     * side"*. Returned in drawing order, so a slice of it is a contiguous run of thread.
     */
    fun coil(
        loops: Float = COIL_LOOPS,
        rx: Float = COIL_RX,
        ry: Float = COIL_RY,
        drop: Float = COIL_DROP,
        tilt: Float = COIL_TILT,
        samples: Int = 360,
    ): List<Offset> {
        val total = loops * 2f * PI.toFloat()
        return (0..samples).map { i ->
            val t = total * i / samples
            val x = rx * cos(t)
            val y = ry * sin(t) + drop * (t / total - 0.5f)
            Offset(x * cos(tilt) - y * sin(tilt), x * sin(tilt) + y * cos(tilt))
        }
    }

    /**
     * SEARCH — the whole skein, and the one strand picked out of it.
     *
     * Returns the coil and the index range of a single turn within it. The screen strokes the
     * whole thing quietly and that one run in Madder, which is the sentence beside it made
     * literal: everything you have ever said, and the one thing you were looking for.
     *
     * The highlighted turn is the middle one, not the first or last. An end turn reads as the
     * loose end of the coil — the mark's own tail — and would say "the newest thing", which is
     * the opposite of what this screen claims.
     */
    fun searchFigure(samples: Int = 360): Pair<List<Offset>, IntRange> {
        val pts = coil(samples = samples)
        val perTurn = samples / COIL_LOOPS.toInt()
        return pts to (perTurn until perTurn * 2)
    }

    /**
     * THREADS — a line that leaves and comes back.
     *
     * The main thread runs left to right. One strand departs it, loops clear of it, and rejoins
     * downstream: *"the conversation branches off. The group chat keeps moving, and the side
     * conversation is still there when you want it."*
     *
     * The branch leaves and returns at points ON the main line rather than near it, because a
     * branch that merely approaches reads as two threads crossing — which is the thing group
     * chats do wrong and this feature exists to fix.
     */
    fun branchFigure(
        width: Float = 84.0f,
        rise: Float = 36.0f,
        wobble: Float = 2.5f,
        samples: Int = 240,
    ): Pair<List<Offset>, List<Offset>> {
        val midY = rise + wobble
        val main = (0..samples).map { i ->
            val u = i.toFloat() / samples
            // A gentle sine along the run, so the "main flow" is thread and not a rule.
            Offset(u * width, midY + wobble * sin(u * PI.toFloat() * 2f))
        }
        val from = (samples * DEPART).toInt()
        val to = (samples * (1f - DEPART)).toInt()
        val branch = (0..samples).map { i ->
            val u = i.toFloat() / samples
            val x = main[from].x + u * (main[to].x - main[from].x)
            // Away and back: zero at both ends, so it meets the main line exactly, but
            // FLAT-TOPPED rather than a plain sine - see PLATEAU.
            val lift = sin(u * PI.toFloat()).coerceAtLeast(0f).pow(PLATEAU) * rise
            val base = main[from].y + u * (main[to].y - main[from].y)
            Offset(x, base - lift)
        }
        return main to branch
    }

    /**
     * ORGANISATION — many threads, combed into order.
     *
     * Strands enter from the left at different heights and angles and leave parallel and evenly
     * spaced: "so the list still makes sense when it is long." The disorder is on the left
     * because that is the state the screen is promising to fix, and reading order puts the
     * promise last.
     *
     * [count] is five rather than the three the other figures use. Three parallel lines read as
     * a stack of two gaps; five reads as "a lot of them", which is the claim.
     */
    fun gatheredFigure(count: Int = 5, width: Float = 84.0f, height: Float = 48.0f, samples: Int = 120): List<List<Offset>> {
        val spacing = height / (count + 1)
        return (0 until count).map { k ->
            val settled = spacing * (k + 1)
            // Where this strand comes in: spread wider than the settled spacing, and unevenly,
            // so the left edge is a tangle rather than a second neat comb.
            val entry = settled + (k - (count - 1) / 2f) * spacing * TANGLE + sin(k * 2.3f) * 4f
            (0..samples).map { i ->
                val u = i.toFloat() / samples
                // Ease-in-out: loose at the left, parallel well before the right edge, so the
                // right half reads as settled rather than still-converging.
                val e = u * u * (3f - 2f * u)
                Offset(u * width, entry + (settled - entry) * e)
            }
        }
    }

    /**
     * The vertical distance between successive turns — the number `tools/make_icon.py` asserts
     * on, computed its way: `DROP / LOOPS`.
     *
     * A closed form, and not a scan, and getting that wrong was instructive. The first version
     * of this walked the sampled points looking for two passes of thread that came too close,
     * on the assumption that "does the coil fill in" is a question about distances between
     * curve points.
     */
    fun turnSpacing(loops: Float = COIL_LOOPS, drop: Float = COIL_DROP): Float = drop / loops

    /** How much wider than their settled spacing the strands enter. */
    const val TANGLE = 1.15f

    /**
     * Where along the main thread the branch leaves, as a fraction of the run.
     *
     * It was 0.28, which left the branch only 44% of the width to depart, arc and return in.
     * Raising the arc to fill the frame then drew it 37 units wide and 66 tall: a spike, or a
     * tent, or a bell curve — anything except a conversation stepping aside and coming back.
     * Leaving earlier buys the arc the width to be an arc.
     */
    const val DEPART = 0.12f

    /**
     * How flat the top of the branch is: the exponent on its `sin` profile.
     *
     * A plain sine, which is what this was, draws a symmetric hump — and at the width it needs
     * to fill the frame, that hump is a DOME. On the device it read as a graph, or an arch: the
     * eye sees one line rising and falling, not a second thread that left. What says "left, ran
     * alongside, came back" is a flat-topped loop, which is also what the sentence beside it
     * describes — the side conversation is not a peak, it is somewhere the thread stays for a
     * while.
     */
    const val PLATEAU = 0.35f

    /**
     * The frame all three figures are drawn into — a RATIO, not a size, since the box takes the
     * width it is given — and the one number that makes the three look like a set.
     *
     * Three figures cannot all fill one frame, and the first two attempts each picked the wrong
     * thing to equalise. Fitting each independently (`min(w/bw, h/bh)`) into a 200x132 box let
     * the coil fill it, the branch draw as a ribbon across the middle, and the comb draw as a
     * column — their bounding boxes being 45x38, 84x21 and 84x94. Retuning all three to the
     * coil’s own 1.17 fixed the sizes and broke the drawings, because a thread that leaves a
     * flow and rejoins it is INTRINSICALLY wide and turns into a spike when squared up.
     */
    const val FRAME_WIDTH = 336f

    /** The frame’s height; see [FRAME_WIDTH] for why the pair is one decision. */
    const val FRAME_HEIGHT = 140f
}
