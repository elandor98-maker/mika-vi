package vn.motcham.dieukhien

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.hypot
import kotlin.math.min

/**
 * Màn dạy hình mở khóa (2.7): anh vẽ hình khóa máy của mình HAI lần
 * khớp nhau ngay trong app Một Chạm; hình được mã hóa Android Keystore
 * (PatternVault) và không bao giờ rời máy — Muse chính/phụ chỉ gọi
 * lệnh wake_unlock_full, app tự vẽ tại chỗ khi khuôn mặt không nhận.
 *
 * FLAG_SECURE: chặn chụp màn hình/quay màn hình/thumbnail gần đây ở
 * màn này. Hình đang vẽ chỉ nằm trong bộ nhớ của màn này, đóng màn là
 * mất; không ghi log, không gửi relay.
 */
class PatternTeachActivity : Activity() {

    private lateinit var promptText: TextView
    private lateinit var gridView: PatternGridView
    private var firstEntry: List<Int>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(32), dp(24), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "Dạy hình mở khóa"
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Vẽ đúng hình anh đang dùng để khóa máy. Hình chỉ lưu " +
                "mã hóa trong máy này, Muse không nhìn thấy hình."
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })
        promptText = TextView(this).apply {
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(22), 0, dp(6))
        }
        root.addView(promptText)

        gridView = PatternGridView(this) { cells -> onPatternDrawn(cells) }
        val gridSize = min(resources.displayMetrics.widthPixels - dp(48), dp(340))
        root.addView(
            gridView,
            LinearLayout.LayoutParams(gridSize, gridSize).apply {
                topMargin = dp(8)
            }
        )

        root.addView(Button(this).apply {
            text = "Hủy"
            isAllCaps = false
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
        ).apply { topMargin = dp(20) })

        if (PatternVault.hasPattern(this)) {
            root.addView(Button(this).apply {
                text = "Xóa hình đã dạy"
                isAllCaps = false
                setOnClickListener {
                    PatternVault.clearPattern(this@PatternTeachActivity)
                    toast("Đã xóa hình đã dạy. Muse sẽ không tự vẽ hình nữa.")
                    finish()
                }
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(8) })
        }

        setContentView(root)
        updatePrompt()
    }

    private fun updatePrompt() {
        promptText.text = if (firstEntry == null) {
            if (PatternVault.hasPattern(this)) {
                "Đã có hình. Vẽ hình mới lần 1 để dạy lại"
            } else {
                "Vẽ hình lần 1"
            }
        } else {
            "Vẽ lại đúng hình đó lần 2"
        }
    }

    private fun onPatternDrawn(cells: List<Int>) {
        val normalized = PatternVault.normalize(cells)
        if (normalized.size < 4) {
            toast("Hình phải nối ít nhất 4 điểm, vẽ lại giúp anh")
            return
        }
        val first = firstEntry
        if (first == null) {
            firstEntry = normalized
            updatePrompt()
            return
        }
        if (first != normalized) {
            firstEntry = null
            updatePrompt()
            toast("Hai lần vẽ chưa khớp, vẽ lại từ đầu giúp anh")
            return
        }
        firstEntry = null
        runCatching { PatternVault.savePattern(this, normalized) }
            .onSuccess {
                toast("Đã học hình. Từ nay Muse tự mở khóa được khi khuôn mặt không nhận.")
                finish()
            }
            .onFailure {
                updatePrompt()
                toast("Chưa lưu được hình trong máy, thử vẽ lại giúp anh")
            }
    }

    override fun onDestroy() {
        firstEntry = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}

/** Lưới 3×3 vẽ hình bằng ngón tay, như lưới khóa của hệ thống. */
class PatternGridView(
    context: Context,
    private val onDrawn: (List<Int>) -> Unit
) : View(context) {

    private val selected = ArrayList<Int>()
    private var touchX = -1f
    private var touchY = -1f
    private var drawing = false

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9AA3B2")
        style = Paint.Style.FILL
    }
    private val activeDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B7A55")
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B7A55")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private fun cellCenter(cell: Int): Pair<Float, Float> {
        val stepX = width / 3f
        val stepY = height / 3f
        return (stepX * (cell % 3) + stepX / 2f) to (stepY * (cell / 3) + stepY / 2f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = min(width, height) / 18f
        linePaint.strokeWidth = radius * 0.55f
        // Nét nối các điểm đã chọn + nét theo ngón tay.
        var prev: Pair<Float, Float>? = null
        for (cell in selected) {
            val center = cellCenter(cell)
            prev?.let { canvas.drawLine(it.first, it.second, center.first, center.second, linePaint) }
            prev = center
        }
        if (drawing && prev != null && touchX >= 0f) {
            canvas.drawLine(prev.first, prev.second, touchX, touchY, linePaint)
        }
        for (cell in 0..8) {
            val center = cellCenter(cell)
            val active = cell in selected
            canvas.drawCircle(
                center.first, center.second,
                if (active) radius * 1.25f else radius,
                if (active) activeDotPaint else dotPaint
            )
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                drawing = true
                touchX = event.x
                touchY = event.y
                hitCell(event.x, event.y)?.let { cell ->
                    val before = selected.size
                    val normalized = PatternVault.normalize(selected + cell)
                    if (normalized.size != before) {
                        selected.clear()
                        selected.addAll(normalized)
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                drawing = false
                touchX = -1f
                touchY = -1f
                val result = ArrayList(selected)
                selected.clear()
                invalidate()
                if (event.actionMasked == MotionEvent.ACTION_UP && result.isNotEmpty()) {
                    onDrawn(result)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitCell(x: Float, y: Float): Int? {
        val hitRadius = min(width, height) / 6f
        for (cell in 0..8) {
            val center = cellCenter(cell)
            if (hypot(x - center.first, y - center.second) <= hitRadius) return cell
        }
        return null
    }
}
