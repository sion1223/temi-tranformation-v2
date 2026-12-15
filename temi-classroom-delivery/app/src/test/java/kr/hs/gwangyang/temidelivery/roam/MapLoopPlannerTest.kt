package kr.hs.gwangyang.temidelivery.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class MapLoopPlannerTest {
    /** 8 m x 6 m room at 5 cm cells with a 2 m x 1 m desk block in the middle. */
    private fun room(): OccupancyGrid {
        val res = 0.05f
        val cols = 160
        val rows = 120
        val cells = IntArray(rows * cols) { i ->
            val r = i / cols
            val c = i % cols
            when {
                r < 2 || c < 2 || r >= rows - 2 || c >= cols - 2 -> 100
                r in 50 until 70 && c in 60 until 100 -> 100
                else -> 0
            }
        }
        return OccupancyGrid(rows, cols, res, originX = -4f, originY = -3f, cells = cells)
    }

    @Test
    fun `lap hugs the walls at the clearance and skips the desks`() {
        val points = MapLoopPlanner.plan(room(), start = 0f to 0f)
        assertTrue("got ${points.size}", points.size >= 30)
        for (p in points) {
            val toWall = minOf(p.x + 4f - 0.1f, 4f - 0.1f - p.x, p.y + 3f - 0.1f, 3f - 0.1f - p.y)
            assertTrue("($p) too close: $toWall", toWall >= 0.5f)
            assertTrue("($p) not along a wall: $toWall", toWall <= 0.75f)
        }
        // Consecutive points are about one spacing apart (no jumps across the room).
        points.zipWithNext().forEach { (a, b) -> assertTrue(hypot(a.x - b.x, a.y - b.y) < 0.9f) }
    }

    @Test
    fun `lap starts at the point nearest temi`() {
        val points = MapLoopPlanner.plan(room(), start = 3.5f to 2.5f)
        val first = points.first()
        assertTrue("$first", hypot(first.x - 3.5f, first.y - 2.5f) < 1.0f)
    }

    @Test
    fun `flipped maps are detected from known standing points`() {
        val base = room()
        // Wall off the bottom half (rows 0..59); only the top half (y > 0 in ROS order) is free.
        val cells = base.cells.copyOf()
        for (r in 0 until 60) for (c in 0 until base.cols) cells[r * base.cols + c] = 100
        val rosGrid = OccupancyGrid(base.rows, base.cols, base.resolution, -4f, -3f, cells, knownFree = listOf(0f to 1.5f))
        // Same data, read as if row 0 were the top: free area now maps to y < 0.
        val flippedGrid = OccupancyGrid(base.rows, base.cols, base.resolution, -4f, -3f, cells, knownFree = listOf(0f to -1.5f))
        assertTrue(MapLoopPlanner.plan(rosGrid, null).all { it.y > 0f })
        assertTrue(MapLoopPlanner.plan(flippedGrid, null).all { it.y < 0f })
    }

    /** Two 5 m x 5 m rooms side by side, joined by a 0.9 m door (narrower than 2 x 0.6 m). */
    private fun twoRooms(): OccupancyGrid {
        val res = 0.05f
        val cols = 204 // room A 0..99, wall 100..103, room B 104..203
        val rows = 100
        val cells = IntArray(rows * cols) { i ->
            val r = i / cols
            val c = i % cols
            val outer = r < 2 || r >= rows - 2 || c < 2 || c >= cols - 2
            val divider = c in 100..103 && r !in 41 until 59
            if (outer || divider) 100 else 0
        }
        return OccupancyGrid(rows, cols, res, originX = 0f, originY = 0f, cells = cells)
    }

    @Test
    fun `rooms split by a narrow door each get a lap, nearest room first`() {
        val points = MapLoopPlanner.plan(twoRooms(), start = 9f to 2.5f) // temi in room B
        assertEquals(setOf(0, 1), points.map { it.zone }.toSet())
        assertTrue("room B first", points.first().x > 5.2f)
        val roomA = points.filter { it.zone == 1 }
        assertTrue(roomA.isNotEmpty() && roomA.all { it.x < 5f })
        // Each region is visited in one go: zones never interleave.
        assertEquals(1, points.zipWithNext().count { (a, b) -> a.zone != b.zone })
    }

    @Test
    fun `a long corridor becomes one lap down one side and back the other`() {
        val res = 0.05f
        val cols = 600 // 30 m
        val rows = 48 // 2.4 m
        val cells = IntArray(rows * cols) { i ->
            val r = i / cols
            val c = i % cols
            if (r < 2 || r >= rows - 2 || c < 2 || c >= cols - 2) 100 else 0
        }
        val grid = OccupancyGrid(rows, cols, res, 0f, 0f, cells)
        val points = MapLoopPlanner.plan(grid, start = 1f to 1.2f)
        assertTrue("${points.size}", points.size in 60..120)
        assertTrue(points.all { it.y in 0.6f..1.8f })
        assertTrue(points.maxOf { it.x } > 28f)
    }

    @Test
    fun `no free floor gives no lap`() {
        val grid = OccupancyGrid(10, 10, 0.05f, 0f, 0f, IntArray(100) { 100 })
        assertEquals(emptyList<LoopWaypoint>(), MapLoopPlanner.plan(grid, null))
    }
}
