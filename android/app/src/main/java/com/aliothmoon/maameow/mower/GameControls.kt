package com.aliothmoon.maameow.mower

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import com.aliothmoon.maameow.mower.MowerStyle.action
import com.aliothmoon.maameow.mower.MowerStyle.dp
import com.aliothmoon.maameow.mower.MowerStyle.label
import com.aliothmoon.maameow.mower.MowerStyle.surface

/** The touch indicators and game share one 16:9 rectangle underneath the menu. */
@SuppressLint("ViewConstructor") // Built with the activity's preview and touch layer, never inflated.
internal class GamePreviewLayout(preview: View, touches: View, controls: GameControls) : FrameLayout(preview.context) {
    private val game = FrameLayout(context)

    init {
        setBackgroundColor(Color.BLACK)
        game.addView(preview)
        game.addView(touches)
        addView(game, LayoutParams(0, 0, Gravity.CENTER))
        addView(controls)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val h = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
        game.layoutParams.width = minOf(w, h * 16 / 9)
        game.layoutParams.height = minOf(h, w * 9 / 16)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Only the handle intercepts input while collapsed. No system overlay is created. */
@SuppressLint("ViewConstructor") // Requires the host's action callbacks at construction.
internal class GameControls(
    context: Context,
    onManual: () -> Unit,
    onGameBack: () -> Unit,
    onInput: () -> Unit,
    onPip: (() -> Unit)?,
    onExit: () -> Unit,
) : FrameLayout(context) {
    private val gap = context.dp(8)
    private val size = context.dp(48)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var dockRight = false
    private var position = .5f
    private var dragging = false
    private var manual = false
    private val shade = View(context)
    private val panel = ScrollView(context)
    private val handle = Button(context)
    private val actions = LinearLayout(context)
    val status = context.label("正在连接后台画面…", 13f)
    val manualButton = context.action("手动操作", true, onManual)
    val expanded get() = panel.visibility == VISIBLE

    init {
        shade.setBackgroundColor(0x33000000)
        shade.setOnClickListener { collapse() }
        addView(shade)
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val inset = context.dp(12)
            setPadding(inset, inset, inset, inset)
        }
        panel.apply {
            isClickable = true
            elevation = context.dp(6).toFloat()
            background = context.surface(if (MowerStyle.dark) Color.rgb(31, 31, 36) else MowerStyle.paper, 16).apply {
                setStroke(context.dp(1), MowerStyle.border)
            }
            clipToOutline = true
            addView(content)
        }
        addView(panel, LayoutParams(-2, -2).apply { topMargin = gap; bottomMargin = gap })
        status.gravity = Gravity.CENTER
        status.setPadding(0, 0, 0, context.dp(10))
        content.addView(status, LinearLayout.LayoutParams(-1, -2))
        content.addView(manualButton, LinearLayout.LayoutParams(-1, -2))
        fun row(group: LinearLayout, buttons: List<Button>) {
            for ((index, button) in buttons.withIndex()) {
                button.setPadding(gap, 0, gap, 0)
                group.addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index > 0) marginStart = gap
                })
            }
            content.addView(group, LinearLayout.LayoutParams(-1, -2).apply { topMargin = gap })
        }
        row(actions, listOf(
            context.action("游戏返回") { collapse(); onGameBack() },
            context.action("输入") { collapse(); onInput() },
        ))
        row(LinearLayout(context), buildList {
            if (onPip != null) add(context.action("小窗") { collapse(); onPip() })
            add(context.action("返回 WebUI", run = onExit))
        })
        handle.apply {
            setPadding(0, 0, 0, 0)
            stateListAnimator = null
            elevation = context.dp(8).toFloat()
            setTextColor(Color.WHITE)
            setOnClickListener { setExpanded(!expanded) }
        }
        addView(handle, LayoutParams(size, size))
        enableDrag()
        setManual(false)
    }

    fun setManual(enabled: Boolean) {
        manual = enabled
        manualButton.text = if (enabled) "结束手动操作" else "手动操作"
        actions.visibility = if (enabled) VISIBLE else GONE
        collapse()
    }

    fun showError(message: String?) {
        status.text = message ?: "游戏画面连接失败"
        setExpanded(true)
    }

    fun setPip(inPip: Boolean) {
        if (inPip) collapse()
        visibility = if (inPip) GONE else VISIBLE
    }

    fun collapse() = setExpanded(false)

    private fun setExpanded(open: Boolean) {
        panel.visibility = if (open) VISIBLE else GONE
        shade.visibility = panel.visibility
        if (open) panel.scrollTo(0, 0)
        handle.contentDescription = if (open) "收起游戏菜单" else if (manual) "手动操作中，展开游戏菜单" else "展开游戏菜单"
        handle.text = if (open) "×" else if (manual) "手动" else "菜单"
        handle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (open) 24f else 13f)
        handle.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (manual) 0xec08784c.toInt() else 0xdc20262e.toInt())
            setStroke(context.dp(1), 0x66ffffff)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec) - size - 3 * gap
        panel.layoutParams.width = available.coerceIn(0, context.dp(252))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!dragging) dock()
        if (expanded) {
            panel.x = (if (dockRight) width - size - 2 * gap - panel.width else size + 2 * gap).toFloat()
            panel.y = (handle.y + (size - panel.height) / 2f)
                .coerceIn(gap.toFloat(), maxOf(gap, height - gap - panel.height).toFloat())
        }
    }

    private fun dock() {
        handle.x = (if (dockRight) maxOf(gap, width - size - gap) else gap).toFloat()
        handle.y = gap + position * maxOf(0, height - size - 2 * gap)
    }

    @SuppressLint("ClickableViewAccessibility") // Taps use the same performClick as keyboard and accessibility actions.
    private fun enableDrag() {
        var downX = 0f
        var downY = 0f
        var startX = 0f
        var startY = 0f
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = view.x; startY = view.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && dx * dx + dy * dy > slop * slop) {
                        dragging = true
                        if (expanded) collapse()
                    }
                    if (dragging) {
                        view.x = (startX + dx).coerceIn(gap.toFloat(), maxOf(gap, width - size - gap).toFloat())
                        view.y = (startY + dy).coerceIn(gap.toFloat(), maxOf(gap, height - size - gap).toFloat())
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        dockRight = view.x + size / 2f > width / 2f
                        position = (view.y - gap) / maxOf(1, height - size - 2 * gap)
                        dragging = false
                        dock()
                    } else view.performClick()
                }
                MotionEvent.ACTION_CANCEL -> { dragging = false; dock() }
            }
            true
        }
    }
}
