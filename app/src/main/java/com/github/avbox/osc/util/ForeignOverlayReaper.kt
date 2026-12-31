package com.github.avbox.osc.util

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView

/**
 * 移除第三方 spider.jar 通过反射注入到播放器视频区的「弹幕搜索」悬浮按钮。
 *
 * 现象：一播放视频，画面中央就出现一个白色放大镜圆环（带手柄），点它会弹出
 * 「支持平台：腾讯、奇艺…」的弹幕搜索对话框。该 View 是 jar 里的
 * DanmakuSearchButton，绕过 App 的全部入口短路，直接 addView 到 Activity 的
 * ComposeView / AndroidViewsHandler 上。
 *
 * 实现方式：
 *  1) 注册 OnPreDrawListener，在每一帧绘制「之前」扫描并移除注入的 View，
 *     这样它永远不会被画到屏幕上，彻底消除「一闪而过」；
 *  2) 另加低频（1s）轮询兜底，防止某些注入路径不触发绘制回调。
 *
 * 移除条件：
 *   - android.widget.ImageView（非 androidx Compose 绘制）
 *   - clickable = true
 *   - 没有 resource-id（我方 View 都有 id 或用 tag 标记）
 *   - 尺寸接近整个视频区（宽高 >= 父容器 60%）
 *   - 未被 [markOurs] 标记
 *
 * 只影响这类明确的悬浮按钮，不碰弹幕、字幕、封面等正常图层。
 */
object ForeignOverlayReaper {
    private val handler = Handler(Looper.getMainLooper())
    private var activityRef: Activity? = null
    private var running = false
    private var decorRef: View? = null
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private const val FALLBACK_INTERVAL_MS = 1000L

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                activityRef?.let { sweep(it) }
            } catch (ignored: Throwable) {
            }
            handler.postDelayed(this, FALLBACK_INTERVAL_MS)
        }
    }

    fun start(activity: Activity) {
        if (running && activityRef === activity) return
        stop()
        activityRef = activity
        running = true

        // 关键：在绘制前移除，避免注入按钮被画出产生闪烁
        val decor = activity.window?.decorView
        if (decor != null) {
            decorRef = decor
            val listener = ViewTreeObserver.OnPreDrawListener {
                try {
                    sweep(activity)
                } catch (ignored: Throwable) {
                }
                true // 不阻止正常绘制
            }
            preDrawListener = listener
            try {
                decor.viewTreeObserver.addOnPreDrawListener(listener)
            } catch (ignored: Throwable) {
            }
        }

        handler.postDelayed(tick, FALLBACK_INTERVAL_MS)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tick)
        decorRef?.let { decor ->
            preDrawListener?.let { listener ->
                try {
                    val vo = decor.viewTreeObserver
                    if (vo.isAlive) vo.removeOnPreDrawListener(listener)
                } catch (ignored: Throwable) {
                }
            }
        }
        preDrawListener = null
        decorRef = null
        activityRef = null
    }

    /** 标记我方 View，避免被误删 */
    fun markOurs(view: View) {
        view.setTag(TAG_KEY, java.lang.Boolean.TRUE)
    }

    private const val TAG_KEY = 0x7f00a1b2

    private fun sweep(activity: Activity) {
        val decor = activity.window?.decorView?.rootView as? ViewGroup ?: return
        sweepTree(decor)
    }

    private fun sweepTree(v: View) {
        if (v is ViewGroup) {
            for (i in v.childCount - 1 downTo 0) {
                val child = v.getChildAt(i)
                if (isForeignSearchButton(child, v)) {
                    if (child.parent === v) {
                        AppLog.i("ForeignOverlayReaper: remove injected view=$child")
                        try { v.removeView(child) } catch (ignored: Throwable) {}
                    }
                } else {
                    sweepTree(child)
                }
            }
        }
    }

    private fun isForeignSearchButton(v: View, parent: ViewGroup): Boolean {
        if (v !is ImageView) return false
        if (java.lang.Boolean.TRUE === v.getTag(TAG_KEY)) return false
        if (!v.isClickable) return false
        if (v.id != View.NO_ID) return false
        val pw = parent.width
        val ph = parent.height
        if (pw <= 0 || ph <= 0) return false
        // 只处理接近铺满视频区的悬浮 ImageView
        return v.width >= pw * 0.6f && v.height >= ph * 0.6f
    }
}
