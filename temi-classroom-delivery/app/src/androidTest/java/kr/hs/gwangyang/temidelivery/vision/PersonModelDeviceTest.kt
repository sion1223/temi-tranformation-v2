package kr.hs.gwangyang.temidelivery.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the packaged neural model on the real Android CPU, without robot movement. */
@RunWith(AndroidJUnit4::class)
class PersonModelDeviceTest {
    private fun detect(bitmap: Bitmap): Int {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val detector = ObjectDetector.createFromOptions(context, ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(PersonCamera.MODEL_ASSET).build())
            .setCategoryAllowlist(listOf("person")).setScoreThreshold(PersonTracker.MIN_SCORE).setMaxResults(10).build())
        val image = BitmapImageBuilder(bitmap).build()
        return try {
            val started = SystemClock.elapsedRealtime()
            val detections = detector.detect(image).detections()
            Log.i("PersonModelTest", "people=${detections.size}, inferenceMs=${SystemClock.elapsedRealtime() - started}, " +
                "scores=${detections.map { it.categories().first().score() }}")
            assertTrue(detections.all { it.categories().all { category -> category.categoryName() == "person" } })
            detections.size
        } finally { image.close(); detector.close() }
    }

    private fun example(): Bitmap = InstrumentationRegistry.getInstrumentation().context.assets.open("vision/pose.jpg").use {
        checkNotNull(BitmapFactory.decodeStream(it))
    }

    @Test fun detectsPersonInOfficialExample() {
        assertTrue("A full visible person must be detected by the shipped model", detect(example()) >= 1)
    }

    @Test fun blankFrameHasNoPerson() {
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(140, 140, 140))
        assertEquals(0, detect(bitmap))
    }

    @Test fun twoPeopleAreBothReportedSoApproachCanRejectAmbiguity() {
        val source = example()
        val bitmap = Bitmap.createBitmap(source.width * 2, source.height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawBitmap(source, null, Rect(0, 0, source.width, source.height), null)
            drawBitmap(source, null, Rect(source.width, 0, source.width * 2, source.height), null)
        }
        source.recycle()
        assertTrue("Multiple people must reach the single-person safety check", detect(bitmap) >= 2)
    }
}
