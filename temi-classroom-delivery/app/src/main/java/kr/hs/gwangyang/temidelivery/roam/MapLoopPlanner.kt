package kr.hs.gwangyang.temidelivery.roam

import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max

/**
 * temi's map as an occupancy grid. [cells] is row-major, [rows] x [cols]; each value is an
 * occupancy percentage (0 free … 100 wall), anything negative is unexplored.
 * [knownFree] are map points temi can stand on (saved locations, its own pose); they decide
 * whether row 0 is the bottom (ROS style) or the top of the map.
 */
class OccupancyGrid(
    val rows: Int,
    val cols: Int,
    val resolution: Float,
    val originX: Float,
    val originY: Float,
    val cells: IntArray,
    val knownFree: List<Pair<Float, Float>> = emptyList(),
) {
    init {
        require(rows > 0 && cols > 0 && cells.size == rows * cols) { "map size ${rows}x$cols != ${cells.size}" }
        require(resolution > 0f) { "map resolution must be positive" }
    }
}

/**
 * A point on the patrol. [yaw] faces the next point so temi keeps rolling instead of turning;
 * [zone] numbers the free-floor region (room, corridor) the point belongs to, from 0.
 */
data class LoopWaypoint(val x: Float, val y: Float, val yaw: Float, val zone: Int = 0)

/**
 * Turns temi's map into one patrol round: for every region of free floor big enough to matter
 * (a classroom, a corridor), a lap along its outline kept [Config.clearanceMeters] from walls and
 * furniture, sampled every [Config.spacingMeters]. Doors narrower than twice the clearance split
 * regions; temi's own navigator drives through them between laps, nearest region first. Desks in
 * the middle of a room are holes in the free floor and are ignored, so laps hug the walls.
 */
object MapLoopPlanner {
    data class Config(
        /** temi is ~0.25 m in radius; 0.6 m leaves room for map drift and chairs left out. */
        val clearanceMeters: Float = 0.6f,
        /** Used where the whole map is too tight for [clearanceMeters]. */
        val minClearanceMeters: Float = 0.5f,
        /** Short legs keep temi on the planned line instead of cutting corners. */
        val spacingMeters: Float = 0.6f,
        /** Over the whole round; long corridors get wider spacing instead of more points. */
        val maxWaypoints: Int = 120,
        /** Smaller pockets (between desks, behind a cabinet) are skipped. */
        val minRegionSquareMeters: Float = 4f,
        /** Occupancy at or below this is floor temi can drive on. */
        val freeMax: Int = 25,
    )

    fun plan(grid: OccupancyGrid, start: Pair<Float, Float>?, config: Config = Config()): List<LoopWaypoint> {
        val flipY = shouldFlipY(grid, listOfNotNull(start) + grid.knownFree, config.freeMax)
        val free = BooleanArray(grid.cells.size) { grid.cells[it] in 0..config.freeMax }
        val clearance = distanceToObstacle(grid.rows, grid.cols, free)
        val minRegionCells = config.minRegionSquareMeters / (grid.resolution * grid.resolution)

        var minCells = config.clearanceMeters / grid.resolution
        val floorCells = config.minClearanceMeters / grid.resolution
        while (true) {
            val safe = BooleanArray(free.size) { free[it] && clearance[it] >= minCells }
            val (label, sizes) = labelRegions(grid, safe)
            val outlines = sizes.indices
                .filter { sizes[it] >= minRegionCells }
                .map { id -> traceOutline(grid.rows, grid.cols, BooleanArray(safe.size) { label[it] == id }) }
                .filter { it.size >= 3 }
                .map { outline -> outline.map { (r, c) -> worldOf(grid, r, c, flipY) } }
            if (outlines.isNotEmpty()) {
                val total = outlines.sumOf { perimeter(it).toDouble() }.toFloat()
                val spacing = max(config.spacingMeters, total / config.maxWaypoints)
                val laps = outlines.map { sample(it, spacing) }.filter { it.size >= 3 }
                if (laps.isNotEmpty()) return chain(laps, start)
            }
            if (minCells <= floorCells) return emptyList()
            minCells = max(floorCells, minCells - 0.05f / grid.resolution)
        }
    }

    // ---- coordinates -------------------------------------------------------------------

    private fun cellOf(grid: OccupancyGrid, x: Float, y: Float, flipY: Boolean): Pair<Int, Int>? {
        val col = floor((x - grid.originX) / grid.resolution).toInt()
        val rawRow = floor((y - grid.originY) / grid.resolution).toInt()
        val row = if (flipY) grid.rows - 1 - rawRow else rawRow
        return if (row in 0 until grid.rows && col in 0 until grid.cols) row to col else null
    }

    private fun worldOf(grid: OccupancyGrid, row: Int, col: Int, flipY: Boolean): Pair<Float, Float> {
        val rawRow = if (flipY) grid.rows - 1 - row else row
        return (grid.originX + (col + 0.5f) * grid.resolution) to (grid.originY + (rawRow + 0.5f) * grid.resolution)
    }

    /** Pick the row direction that puts more known standing points on free floor. */
    private fun shouldFlipY(grid: OccupancyGrid, probes: List<Pair<Float, Float>>, freeMax: Int): Boolean {
        fun score(flip: Boolean) = probes.count { (x, y) ->
            cellOf(grid, x, y, flip)?.let { (r, c) -> grid.cells[r * grid.cols + c] in 0..freeMax } == true
        }
        return score(true) > score(false)
    }

    // ---- free-space analysis ---------------------------------------------------------------

    /** Two-pass chamfer distance (in cells) from every cell to the nearest non-free cell or map edge. */
    internal fun distanceToObstacle(rows: Int, cols: Int, free: BooleanArray): FloatArray {
        val inf = Float.MAX_VALUE / 4
        val d = FloatArray(free.size) { if (free[it]) inf else 0f }
        val diag = 1.4142135f
        fun at(r: Int, c: Int) = if (r < 0 || c < 0 || r >= rows || c >= cols) 0f else d[r * cols + c]
        for (r in 0 until rows) for (c in 0 until cols) {
            val i = r * cols + c
            if (d[i] == 0f) continue
            d[i] = minOf(d[i], at(r - 1, c) + 1, at(r, c - 1) + 1, at(r - 1, c - 1) + diag, at(r - 1, c + 1) + diag)
        }
        for (r in rows - 1 downTo 0) for (c in cols - 1 downTo 0) {
            val i = r * cols + c
            if (d[i] == 0f) continue
            d[i] = minOf(d[i], at(r + 1, c) + 1, at(r, c + 1) + 1, at(r + 1, c + 1) + diag, at(r + 1, c - 1) + diag)
        }
        return d
    }

    /** 4-connected regions of [safe]: a label per cell (-1 outside) and each region's size in cells. */
    private fun labelRegions(grid: OccupancyGrid, safe: BooleanArray): Pair<IntArray, List<Int>> {
        val label = IntArray(safe.size) { -1 }
        val sizes = mutableListOf<Int>()
        val queue = IntArray(safe.size)
        for (seed in safe.indices) {
            if (!safe[seed] || label[seed] >= 0) continue
            val id = sizes.size
            var head = 0
            var tail = 0
            queue[tail++] = seed
            label[seed] = id
            while (head < tail) {
                val i = queue[head++]
                val r = i / grid.cols
                val c = i % grid.cols
                for ((nr, nc) in arrayOf(r - 1 to c, r + 1 to c, r to c - 1, r to c + 1)) {
                    if (nr !in 0 until grid.rows || nc !in 0 until grid.cols) continue
                    val n = nr * grid.cols + nc
                    if (safe[n] && label[n] < 0) {
                        label[n] = id
                        queue[tail++] = n
                    }
                }
            }
            sizes += tail
        }
        return label to sizes
    }

    // ---- outline -------------------------------------------------------------------------

    /** Moore-neighbour tracing of the region's outer boundary, as an ordered list of (row, col). */
    internal fun traceOutline(rows: Int, cols: Int, region: BooleanArray): List<Pair<Int, Int>> {
        fun inside(r: Int, c: Int) = r in 0 until rows && c in 0 until cols && region[r * cols + c]
        val first = region.indexOfFirst { it }
        if (first < 0) return emptyList()
        val start = first / cols to first % cols
        // Clockwise neighbours (row grows downward), starting west.
        val dirs = arrayOf(0 to -1, -1 to -1, -1 to 0, -1 to 1, 0 to 1, 1 to 1, 1 to 0, 1 to -1)
        val outline = mutableListOf(start)
        var current = start
        // The topmost-leftmost cell's west neighbour is outside the region.
        var backtrack = 0
        repeat(region.size * 4) {
            var foundDir = -1
            for (k in 1..8) {
                val dir = (backtrack + k) % 8
                val (dr, dc) = dirs[dir]
                if (inside(current.first + dr, current.second + dc)) {
                    foundDir = dir
                    break
                }
            }
            if (foundDir < 0) return outline // isolated single cell
            val next = current.first + dirs[foundDir].first to current.second + dirs[foundDir].second
            // Resume the clockwise sweep just past the outside cell checked before `next`.
            backtrack = (foundDir + 5) % 8
            if (next == start) return outline
            outline += next
            current = next
        }
        return outline
    }

    private fun perimeter(pts: List<Pair<Float, Float>>): Float {
        var length = 0f
        for (i in pts.indices) {
            val a = pts[i]
            val b = pts[(i + 1) % pts.size]
            length += hypot(b.first - a.first, b.second - a.second)
        }
        return length
    }

    /** Evenly spaced points along a closed outline. */
    private fun sample(pts: List<Pair<Float, Float>>, spacing: Float): List<Pair<Float, Float>> {
        val length = perimeter(pts)
        val count = max(3, ceil(length / spacing).toInt())
        val step = length / count
        val samples = mutableListOf<Pair<Float, Float>>()
        var nextAt = 0f
        var walked = 0f
        for (i in pts.indices) {
            val a = pts[i]
            val b = pts[(i + 1) % pts.size]
            val len = hypot(b.first - a.first, b.second - a.second)
            while (samples.size < count && nextAt <= walked + len) {
                val t = if (len == 0f) 0f else (nextAt - walked) / len
                samples += (a.first + (b.first - a.first) * t) to (a.second + (b.second - a.second) * t)
                nextAt += step
            }
            walked += len
        }
        return samples
    }

    /**
     * Visit regions nearest-first from temi's pose, entering each lap at the point closest to
     * where the previous lap ended, so temi never crosses the building twice in one round.
     */
    private fun chain(laps: List<List<Pair<Float, Float>>>, start: Pair<Float, Float>?): List<LoopWaypoint> {
        val remaining = laps.toMutableList()
        var here = start ?: laps.first().first()
        val ordered = mutableListOf<List<Pair<Float, Float>>>()
        while (remaining.isNotEmpty()) {
            val from = here
            fun distance(p: Pair<Float, Float>) = hypot(p.first - from.first, p.second - from.second)
            val lap = remaining.minBy { candidate -> candidate.minOf(::distance) }
            remaining.remove(lap)
            val entry = lap.indices.minBy { distance(lap[it]) }
            val rotated = lap.drop(entry) + lap.take(entry)
            ordered += rotated
            here = rotated.last()
        }
        val flat = ordered.flatMapIndexed { zone, lap -> lap.map { Triple(it.first, it.second, zone) } }
        return flat.mapIndexed { i, (x, y, zone) ->
            val (nx, ny, _) = flat[(i + 1) % flat.size]
            LoopWaypoint(x, y, atan2(ny - y, nx - x), zone)
        }
    }
}
