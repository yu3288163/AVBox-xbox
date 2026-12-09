package com.github.avbox.osc.sourcedata

import com.github.avbox.osc.bean.AbsSortXml
import com.github.avbox.osc.bean.Movie
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap

object SourceRuntimeState {

    @JvmField
    val sortCache: MutableMap<String, AbsSortXml?> =
        object : LinkedHashMap<String, AbsSortXml?>(5, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AbsSortXml?>): Boolean {
                return size > 5
            }
        }

    @JvmField
    val extendCache: ConcurrentHashMap<String, String> = ConcurrentHashMap()

    /**
     * 最近一次分类/列表页加载出的视频，按 sourceKey 保存。
     * 供详情页「系列剧」从列表数据里筛同系列——因为不少源的 search 接口被限流/拦截，
     * 但分类列表接口正常，列表里同系列的季往往排在一起。
     */
    @JvmField
    val lastListVideos: ConcurrentHashMap<String, List<Movie.Video>> = ConcurrentHashMap()

    @JvmStatic
    fun cacheListVideos(sourceKey: String?, videos: List<Movie.Video>?) {
        if (sourceKey.isNullOrEmpty() || videos.isNullOrEmpty()) return
        lastListVideos[sourceKey] = videos.toList()
    }

    @JvmStatic
    fun getCachedListVideos(sourceKey: String?): List<Movie.Video>? =
        if (sourceKey.isNullOrEmpty()) null else lastListVideos[sourceKey]

    /** 最近一次「全站搜索」按标题聚合的全部结果，供详情页系列剧复用（避免重复搜索漏源）。 */
    @JvmField
    var lastSearchTitle: String = ""

    @JvmField
    val lastSearchVideos: MutableList<Movie.Video> = java.util.Collections.synchronizedList(ArrayList())

    @JvmStatic
    fun cacheSearchResults(title: String?, videos: Collection<Movie.Video>) {
        if (title.isNullOrBlank()) return
        synchronized(lastSearchVideos) {
            if (title != lastSearchTitle) {
                lastSearchTitle = title
                lastSearchVideos.clear()
            }
            lastSearchVideos.addAll(videos)
        }
    }

    @JvmStatic
    fun getCachedSearchVideos(title: String?): List<Movie.Video> {
        if (title.isNullOrBlank() || lastSearchTitle.isBlank()) return emptyList()
        // 标题可能带/不带季号，用双向包含容忍差异。
        val a = title.trim()
        val b = lastSearchTitle.trim()
        if (a != b && !a.contains(b) && !b.contains(a)) return emptyList()
        return synchronized(lastSearchVideos) { lastSearchVideos.toList() }
    }

    @JvmStatic
    fun clearRuntimeCache() {
        synchronized(sortCache) {
            sortCache.clear()
        }
        extendCache.clear()
        lastListVideos.clear()
        synchronized(lastSearchVideos) {
            lastSearchVideos.clear()
            lastSearchTitle = ""
        }
    }
}
