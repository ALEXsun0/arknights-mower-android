package com.aliothmoon.maameow.mower

import android.app.Activity
import android.app.Application
import android.os.Binder
import android.os.Looper
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.manager.RemoteServiceManager
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 33], application = Application::class, qualifiers = "w800dp-h360dp-land-mdpi")
class GameControlsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val game = View(context)
    private val touches = View(context)
    private val input = mutableListOf<Pair<Int, Int>>()
    private val actions = mutableListOf<String>()
    private val controls = GameControls(context, { actions += "manual" }, { actions += "back" },
        { actions += "input" }, { actions += "pip" }, { actions += "exit" })
    private val root = GamePreviewLayout(game, touches, controls)
    private val ViewGroup.descendants: Sequence<View> get() = sequence {
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            yield(child)
            if (child is ViewGroup) yieldAll(child.descendants)
        }
    }
    private val handle get() = controls.descendants.single { it.contentDescription?.endsWith("游戏菜单") == true }
    private val panel get() = controls.descendants.filterIsInstance<ScrollView>().single()
    private fun button(text: String) = controls.descendants.filterIsInstance<Button>().single { it.text == text }

    init {
        game.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) input.add(event.x.toInt() to event.y.toInt())
            true
        }
    }

    private fun layout(w: Int = 800, h: Int = 360) {
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
    }

    private fun send(action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(0, 0, action, x, y, 0)
        try { root.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun tap(x: Float, y: Float) {
        send(MotionEvent.ACTION_DOWN, x, y)
        send(MotionEvent.ACTION_UP, x, y)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun menuDoesNotShrinkPreviewOrShiftTouchCoordinates() {
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        host.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        layout()
        assertEquals(640, game.width)
        assertEquals(360, game.height)
        assertEquals(80, (game.parent as ViewGroup).left)
        tap(400f, 180f)
        tap(handle.x + 24, handle.y + 24)
        layout()
        assertTrue(controls.expanded)
        assertEquals(360, game.height)
        assertEquals(game.height, touches.height)
        assertEquals(game.width, touches.width)
        tap(500f, 100f)
        assertFalse(controls.expanded)
        assertEquals(listOf(320 to 180), input)
        layout()
        tap(500f, 100f)
        assertEquals(listOf(320 to 180, 420 to 100), input)
        assertTrue(actions.isEmpty())
    }

    @Test fun dragDocksInsideInsetsAndRetainsPositionAfterResize() {
        root.setPadding(20, 10, 30, 20)
        layout()
        send(MotionEvent.ACTION_DOWN, 20 + handle.x + 24, 10 + handle.y + 24)
        send(MotionEvent.ACTION_MOVE, 900f, 500f)
        send(MotionEvent.ACTION_UP, 900f, 500f)
        assertEquals(750 - 8 - 48, handle.x.toInt())
        assertEquals(330 - 8 - 48, handle.y.toInt())
        assertFalse(controls.expanded)
        assertTrue(input.isEmpty())
        controls.setManual(true)
        handle.performClick()
        layout(412, 210)
        assertTrue(controls.expanded)
        assertEquals(362 - 8 - 48, handle.x.toInt())
        assertEquals(180 - 8 - 48, handle.y.toInt())
        assertTrue(panel.x >= 0 && panel.x + panel.width < handle.x)
        assertTrue(panel.y >= 0 && panel.y + panel.height <= controls.height)
        assertTrue(panel.canScrollVertically(1))
        assertEquals(180, game.height)
        assertTrue(actions.isEmpty())
    }

    @Test fun cancellationAndShortMovementNeverForwardGameInput() {
        layout()
        send(MotionEvent.ACTION_DOWN, 32f, 180f)
        send(MotionEvent.ACTION_MOVE, 600f, 30f)
        send(MotionEvent.ACTION_CANCEL, 600f, 30f)
        assertFalse(controls.expanded)
        assertEquals(8, handle.x.toInt())
        send(MotionEvent.ACTION_DOWN, 32f, 180f)
        send(MotionEvent.ACTION_MOVE, 33f, 181f)
        send(MotionEvent.ACTION_UP, 33f, 181f)
        assertTrue(controls.expanded)
        assertTrue(input.isEmpty())
    }

    @Test fun manualActionsAndPipNeverToggleSchedulingImplicitly() {
        layout()
        handle.performClick()
        layout()
        assertEquals(View.GONE, (button("输入").parent as View).visibility)
        button("手动操作").performClick()
        assertEquals(listOf("manual"), actions)
        controls.setManual(true)
        assertFalse(controls.expanded)
        handle.performClick()
        layout()
        assertEquals(View.VISIBLE, (button("输入").parent as View).visibility)
        button("游戏返回").performClick()
        assertFalse(controls.expanded)
        handle.performClick()
        button("输入").performClick()
        handle.performClick()
        button("小窗").performClick()
        handle.performClick()
        controls.setPip(true)
        layout(320, 180)
        assertEquals(View.GONE, controls.visibility)
        assertEquals(320, game.width)
        assertEquals(180, game.height)
        controls.setPip(false)
        layout()
        assertFalse(controls.expanded)
        assertTrue(handle.contentDescription.startsWith("手动操作中"))
        handle.performClick()
        button("结束手动操作").performClick()
        controls.setManual(false)
        handle.performClick()
        button("返回 WebUI").performClick()
        assertEquals(listOf("manual", "back", "input", "pip", "manual", "exit"), actions)
    }

    @Test fun sixteenByNineUsesTheEntireWindowInBothModes() {
        layout(640, 360)
        assertEquals(640, game.width)
        assertEquals(360, game.height)
        controls.setManual(true)
        handle.performClick()
        layout(640, 360)
        assertEquals(640, game.width)
        assertEquals(360, game.height)
        assertEquals(0, (game.parent as ViewGroup).top)
        assertEquals(0, (game.parent as ViewGroup).left)
        assertTrue(controls.expanded)
        assertTrue(actions.isEmpty())
    }

    @Test fun connectionErrorIsVisibleWithoutHuntingForTheMenu() {
        layout()
        controls.showError("后台服务未启动")
        layout()
        assertTrue(controls.expanded)
        assertEquals("后台服务未启动", controls.status.text)
        assertTrue(actions.isEmpty())
    }

    @Test fun endingManualWhileHoldingGameCancelsTouchBeforeReleasingControl() {
        val calls = mutableListOf<String>()
        val binder = Binder()
        val remote = Proxy.newProxyInstance(RemoteService::class.java.classLoader,
            arrayOf(RemoteService::class.java)) { _, method, _ ->
            when (method.name) {
                "asBinder" -> binder
                else -> { calls += "${method.name}:${MowerService.manual}"; null }
            }
        }
        val service = RemoteServiceManager::class.java.getDeclaredField("service").apply { isAccessible = true }
        val previous = service.get(RemoteServiceManager)
        val host = Robolectric.buildActivity(MowerGameActivity::class.java).create()
        try {
            val activity = host.get()
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            val preview = content.descendants.filterIsInstance<SurfaceView>().single()
            val menu = content.descendants.filterIsInstance<GameControls>().single()
            // Enter an already connected manual session without a real display or task runner.
            for (name in listOf("ready", "manual")) {
                MowerGameActivity::class.java.getDeclaredField(name).apply {
                    isAccessible = true
                    setBoolean(activity, true)
                }
            }
            service.set(RemoteServiceManager, remote)
            MowerService.manual = true
            menu.setManual(true)
            menu.manualButton.isEnabled = true
            preview.layout(0, 0, 640, 360)
            fun finger(action: Int) {
                val event = MotionEvent.obtain(0, 0, action, 320f, 180f, 0)
                try { preview.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            finger(MotionEvent.ACTION_DOWN)
            finger(MotionEvent.ACTION_UP)
            assertEquals(listOf("touchDown:true", "touchUp:true"), calls)
            calls.clear()
            finger(MotionEvent.ACTION_DOWN)
            // A second finger operates the menu while the preview still owns the first.
            menu.descendants.single { it.contentDescription?.endsWith("游戏菜单") == true }.performClick()
            menu.manualButton.performClick()
            assertFalse(MowerService.manual)
            finger(MotionEvent.ACTION_UP)
            assertEquals(listOf("touchDown:true", "touchCancel:true"), calls)
        } finally {
            service.set(RemoteServiceManager, previous)
            MowerService.manual = false
            host.destroy()
        }
    }
}
