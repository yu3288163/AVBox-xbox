package com.github.avbox.osc.player

import android.content.Context

interface PageHost {

    fun context(): Context

    fun isPageAlive(): Boolean

    fun runOnUi(action: Runnable)

    fun toast(text: CharSequence)

    fun launchLocalSubtitlePicker()

    fun requestNotificationPermission()

    fun showEpisodeSheet()

    fun onPlaybackLinesExhausted(): Boolean

    /** 当前季最后一集播完，页面可自动切到下一季；返回 true 表示已接管。 */
    fun onLastEpisodeCompleted(): Boolean = false
}
