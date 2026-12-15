package kr.hs.gwangyang.temidelivery.data

import android.util.Log
import com.robotemi.sdk.Robot
import com.robotemi.sdk.permission.Permission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kr.hs.gwangyang.temidelivery.roam.LoopWaypoint
import kr.hs.gwangyang.temidelivery.roam.MapLoopPlanner
import kr.hs.gwangyang.temidelivery.roam.OccupancyGrid

/** Reads temi's current map and plans one lap along its walls. Needs temi's MAP permission. */
class TemiMapLoopLoader(private val robot: Robot) {

    suspend fun load(): List<LoopWaypoint>? = withContext(Dispatchers.IO) {
        if (!robot.isReady) return@withContext null
        if (robot.checkSelfPermission(Permission.MAP) != Permission.GRANTED) {
            Log.w(TAG, "temi MAP permission missing; asking and patrolling saved locations meanwhile")
            withContext(Dispatchers.Main) { robot.requestPermissions(listOf(Permission.MAP), MAP_PERMISSION_REQUEST_CODE) }
            return@withContext null
        }
        val model = robot.getMapData() ?: return@withContext null.also { Log.w(TAG, "getMapData returned null") }
        val image = model.mapImage
        val info = model.mapInfo
        val known = model.locations.flatMap { layer -> layer.layerPoses.orEmpty().map { it.x to it.y } }
        val grid = OccupancyGrid(
            rows = image.rows,
            cols = image.cols,
            resolution = info.resolution,
            originX = info.originX,
            originY = info.originY,
            cells = image.data.toIntArray(),
            knownFree = known,
        )
        val pose = robot.getPosition()
        val start = if (pose.isInMapArea == false) null else pose.x to pose.y
        val points = MapLoopPlanner.plan(grid, start)
        val histogram = image.data.groupingBy { if (it < 0) -1 else it / 25 * 25 }.eachCount().toSortedMap()
        Log.i(
            TAG,
            "map ${image.cols}x${image.rows} res=${info.resolution} origin=(${info.originX},${info.originY}) " +
                "values=$histogram pose=$start locations=${known.size} -> ${points.size} waypoints in " +
                "${points.maxOfOrNull { it.zone + 1 } ?: 0} zones " +
                points.joinToString(prefix = "[", postfix = "]") { "(%.2f,%.2f)".format(it.x, it.y) },
        )
        points
    }

    private companion object {
        const val TAG = "TemiMapLoop"
        const val MAP_PERMISSION_REQUEST_CODE = 4102
    }
}
