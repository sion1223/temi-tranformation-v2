package kr.hs.gwangyang.temidelivery.vision

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import kotlin.math.min

class PersonPreview(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val imageBounds = RectF()
    private val labelSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18f, resources.displayMetrics)
    private var frame: PersonFrame? = null

    fun showFrame(value: PersonFrame?) {
        frame = value
        contentDescription = value?.let { "카메라에서 ${it.people.size}명 탐지" } ?: "카메라 꺼짐"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(14, 24, 38))
        val current = frame ?: return
        val scale = min(width.toFloat() / current.bitmap.width, height.toFloat() / current.bitmap.height)
        val w = current.bitmap.width * scale
        val h = current.bitmap.height * scale
        val x = (width - w) / 2
        val y = (height - h) / 2
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        imageBounds.set(x, y, x + w, y + h)
        canvas.drawBitmap(current.bitmap, null, imageBounds, paint)
        paint.color = Color.argb(55, 80, 180, 255)
        canvas.drawRect(x + w * .465f, y, x + w * .535f, y + h, paint)
        for (person in current.people) {
            val box = person.box
            paint.color = if (person.stable) Color.rgb(65, 235, 155) else Color.rgb(255, 204, 85)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3 * resources.displayMetrics.density
            canvas.drawRect(x + box.left * w, y + box.top * h, x + box.right * w, y + box.bottom * h, paint)
            paint.style = Paint.Style.FILL
            paint.textSize = labelSize
            canvas.drawText("사람 #${person.id} · 점수 ${(box.score * 100).toInt()}",
                x + box.left * w + 4, (y + box.top * h - 8).coerceAtLeast(y + paint.textSize), paint)
        }
    }
}
