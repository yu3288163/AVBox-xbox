package com.github.avbox.osc.ui

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.avbox.osc.R
import com.github.avbox.osc.api.ApiConfig
import com.github.avbox.osc.event.UiChange
import com.github.avbox.osc.event.UiEvents
import com.github.avbox.osc.bean.AbsXml
import com.github.avbox.osc.bean.Movie
import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.data.AppGraph
import com.github.avbox.osc.data.EpisodeTotals
import com.github.avbox.osc.data.HistoryWriter
import com.github.avbox.osc.data.VodFollow
import com.github.avbox.osc.player.PlaybackService
import com.github.avbox.osc.player.PlaybackSession
import com.github.avbox.osc.sourcedata.SourceViewModel
import com.github.avbox.osc.util.AppContextHolder
import com.github.avbox.osc.api.TmdbApi
import com.github.avbox.osc.api.TmdbPoster
import com.github.avbox.osc.bean.TmdbDetail
import com.github.avbox.osc.bean.TmdbEpisode
import com.github.avbox.osc.bean.TmdbPerson
import com.github.avbox.osc.bean.TmdbPosterCache
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import com.github.avbox.osc.util.TmdbImages
import com.github.avbox.osc.util.DetailIntent
import com.github.avbox.osc.util.HistoryHelper
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.LanguageManager
import com.github.avbox.osc.sourcedata.Thunder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.github.avbox.osc.ui.components.toVodInfo

class DetailViewModel : ViewModel(), TmdbPosterCache {

    val tmdbPosterStyleCode: StateFlow<Int> = TmdbImages.configEpoch
        .map { KV.get(KVKeys.TMDB_POSTER_STYLE, 0) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, KV.get(KVKeys.TMDB_POSTER_STYLE, 0))

    override fun tmdbCachedPoster(name: String?, year: Int, altName: String?): String? =
        TmdbPoster.cachedPoster(name, year, altName)

    private fun str(resId: Int, vararg args: Any): String {
        val context = AppContextHolder.context() ?: return ""
        return LanguageManager.localized(context).getString(resId, *args)
    }

    sealed interface PageState {
        data object Loading : PageState
        data class Empty(val msg: String? = null) : PageState
        data object Ready : PageState
    }

    data class SourceChip(val key: String, val name: String)

    /** 同系列的一部剧：季号 + 可切源播放的条目。 */
    data class SeriesItem(
        val season: Int,
        val title: String,
        val pic: String?,
        val video: Movie.Video,
        val isCurrent: Boolean = false,
    )

    private val _pageState = MutableStateFlow<PageState>(PageState.Loading)
    val pageState = _pageState.asStateFlow()

    data class VodUiSnapshot(val rev: Int, val info: VodInfo)

    private val _vodUi = MutableStateFlow<VodUiSnapshot?>(null)
    val vodUi: StateFlow<VodUiSnapshot?> = _vodUi.asStateFlow()
    private val _fullScreen = MutableStateFlow(false)
    val fullScreen = _fullScreen.asStateFlow()
    private val _rotating = MutableStateFlow(false)
    val rotating: StateFlow<Boolean> = _rotating.asStateFlow()
    private val _enteringFullscreen = MutableStateFlow(false)
    val enteringFullscreen = _enteringFullscreen.asStateFlow()
    private val _exitingFullscreen = MutableStateFlow(false)
    val exitingFullscreen = _exitingFullscreen.asStateFlow()
    private val _playSignal = MutableStateFlow(0)
    val playSignal = _playSignal.asStateFlow()
    private val _directPlay = MutableStateFlow(KV.get(KVKeys.VOD_DIRECT_PLAY, KVKeys.VOD_DIRECT_PLAY_DEFAULT))
    val directPlay: StateFlow<Boolean> = _directPlay.asStateFlow()
    private val _pipMode = MutableStateFlow(false)
    val pipMode: StateFlow<Boolean> = _pipMode.asStateFlow()

    /** 画中画态：详情页只保留播放器铺满，退出后还原原布局。 */
    fun setPipMode(active: Boolean) {
        _pipMode.value = active
    }
    private var autoInlineTriggered = false

    /** 自动切下一季的待起播季号；>0 表示数据就绪后要强制起播并提示。 */
    private var autoNextSeasonPending = 0
    private val _collected = MutableStateFlow(false)
    val collected = _collected.asStateFlow()
    private val _follow = MutableStateFlow<VodFollow?>(null)
    val follow = _follow.asStateFlow()

    private val _tmdbDetail = MutableStateFlow<TmdbDetail?>(null)
    val tmdbDetail = _tmdbDetail.asStateFlow()
    private val _tmdbLogoPath = MutableStateFlow<String?>(null)
    val tmdbLogoPath = _tmdbLogoPath.asStateFlow()
    private val _tmdbEpisodeMeta = MutableStateFlow<List<TmdbEpisode>?>(null)
    val tmdbEpisodeMeta = _tmdbEpisodeMeta.asStateFlow()
    private val _tmdbHeroImages = MutableStateFlow<TmdbImagesState?>(null)
    val tmdbHeroImages = _tmdbHeroImages.asStateFlow()
    private val _tmdbHeroBackdrops = MutableStateFlow<TmdbImagesState?>(null)
    val tmdbHeroBackdrops = _tmdbHeroBackdrops.asStateFlow()
    private val _tmdbPerson = MutableStateFlow<TmdbPersonState?>(null)
    val tmdbPerson = _tmdbPerson.asStateFlow()
    private val _tmdbPosterPath = MutableStateFlow<TmdbPosterPathState?>(null)
    val tmdbPosterPath = _tmdbPosterPath.asStateFlow()

    fun seasonHintFor(name: String?, flag: String?): Int? =
        TmdbApi.parseSeasonHint(name) ?: TmdbApi.parseSeasonHint(flag)

    fun ensureTmdbDetail(name: String?, altName: String?, year: Int) {
        if (name.isNullOrBlank()) {
            _tmdbDetail.value = null
            tmdbDetailKey = null
            return
        }
        val epoch = TmdbImages.configEpoch.value
        val key = listOf(name, altName, year, epoch)
        if (tmdbDetailKey == key) return
        tmdbDetailKey = key
        val cached = TmdbPoster.cachedDetail(name, year, altName)
        _tmdbDetail.value = cached
        if (cached == null) {
            viewModelScope.launch {
                val resolved = TmdbPoster.resolveDetail(name, year, altName)
                if (tmdbDetailKey == key) _tmdbDetail.value = resolved
            }
        }
    }

    fun ensureTmdbLogo(title: String?, altTitle: String?, year: Int) {
        if (title.isNullOrBlank()) {
            _tmdbLogoPath.value = null
            tmdbLogoKey = null
            return
        }
        val epoch = TmdbImages.configEpoch.value
        val key = listOf(title, altTitle, year, epoch)
        if (tmdbLogoKey == key) return
        tmdbLogoKey = key
        val cached = TmdbPoster.cachedLogo(title, year, altTitle)
        _tmdbLogoPath.value = cached
        if (cached == null) {
            viewModelScope.launch {
                val resolved = TmdbPoster.resolveLogo(title, year, altTitle)
                if (tmdbLogoKey == key) _tmdbLogoPath.value = resolved
            }
        }
    }

    fun ensureTmdbEpisodeMeta(
        name: String?,
        altName: String?,
        year: Int,
        episodeCount: Int,
        seasonHint: Int?,
        sourceOrder: List<Int>,
    ) {
        if (name.isNullOrBlank() || episodeCount <= 0) {
            _tmdbEpisodeMeta.value = null
            tmdbEpisodeMetaKey = null
            return
        }
        val epoch = TmdbImages.configEpoch.value
        val key = listOf(name, altName, year, episodeCount, seasonHint, sourceOrder, epoch)
        if (tmdbEpisodeMetaKey == key) return
        tmdbEpisodeMetaKey = key
        val cached = TmdbPoster.cachedEpisodeMeta(name, episodeCount, seasonHint, sourceOrder, altName)
        _tmdbEpisodeMeta.value = cached
        if (cached == null) {
            viewModelScope.launch {
                val resolved = TmdbPoster.resolveEpisodeMeta(
                    name, year, episodeCount, seasonHint, sourceOrder, altName,
                )
                if (tmdbEpisodeMetaKey == key) _tmdbEpisodeMeta.value = resolved
            }
        }
    }

    fun ensureTmdbHeroImages(title: String?, altTitle: String?, year: Int) {
        ensureTmdbImages(
            title, altTitle, year, _tmdbHeroImages,
            cached = { name, y, alt -> TmdbPoster.cachedImages(name, y, alt) },
            resolve = { name, y, alt -> TmdbPoster.resolveImages(name, y, alt) },
        )
    }

    fun ensureTmdbHeroBackdrops(title: String?, altTitle: String?, year: Int) {
        ensureTmdbImages(
            title, altTitle, year, _tmdbHeroBackdrops,
            cached = { name, y, alt -> TmdbPoster.cachedBackdrops(name, y, alt) },
            resolve = { name, y, alt -> TmdbPoster.resolveBackdrops(name, y, alt) },
        )
    }

    private fun ensureTmdbImages(
        title: String?,
        altTitle: String?,
        year: Int,
        target: MutableStateFlow<TmdbImagesState?>,
        cached: (String, Int, String?) -> List<String>?,
        resolve: suspend (String, Int, String?) -> List<String>,
    ) {
        if (title.isNullOrBlank()) {
            target.value = null
            return
        }
        val key = listOf(title, altTitle, year, TmdbImages.configEpoch.value)
        if (target.value?.key == key) return
        val cachedPaths = cached(title, year, altTitle)
        target.value = TmdbImagesState(key, cachedPaths)
        if (cachedPaths == null) {
            viewModelScope.launch {
                val resolved = resolve(title, year, altTitle)
                if (target.value?.key == key) target.value = TmdbImagesState(key, resolved)
            }
        }
    }

    fun ensureTmdbPerson(id: Int) {
        if (id <= 0) {
            _tmdbPerson.value = null
            return
        }
        val epoch = TmdbImages.configEpoch.value
        val existing = _tmdbPerson.value
        if (existing?.id == id && existing.epoch == epoch) return
        val cached = TmdbPoster.cachedPerson(id)
        _tmdbPerson.value = TmdbPersonState(id, epoch, cached, cached == null)
        if (cached == null) {
            viewModelScope.launch {
                val resolved = TmdbPoster.resolvePerson(id)
                val current = _tmdbPerson.value
                if (current?.id == id && current.epoch == epoch) {
                    _tmdbPerson.value = TmdbPersonState(id, epoch, resolved, false)
                }
            }
        }
    }

    data class TmdbImagesState(val key: List<Any?>, val paths: List<String>?)

    data class TmdbPersonState(val id: Int, val epoch: Int, val person: TmdbPerson?, val loading: Boolean)

    data class TmdbPosterPathState(val key: List<Any?>, val path: String?)

    fun ensureTmdbPosterPath(title: String?, altTitle: String?, year: Int) {
        val key = listOf(title, altTitle, year, TmdbImages.configEpoch.value)
        if (title.isNullOrBlank() || !TmdbImages.isActive()) {
            _tmdbPosterPath.value = TmdbPosterPathState(key, "")
            return
        }
        if (_tmdbPosterPath.value?.key == key) return
        val cached = TmdbPoster.cachedPoster(title, year, altTitle) ?: ""
        _tmdbPosterPath.value = TmdbPosterPathState(key, cached)
        if (cached.isEmpty()) {
            viewModelScope.launch {
                val resolved = TmdbPoster.resolvePoster(title, year, altTitle) ?: ""
                if (_tmdbPosterPath.value?.key == key) {
                    _tmdbPosterPath.value = TmdbPosterPathState(key, resolved)
                }
            }
        }
    }

    private var tmdbDetailKey: List<Any?>? = null
    private var tmdbLogoKey: List<Any?>? = null
    private var tmdbEpisodeMetaKey: List<Any?>? = null
    private val _qualityOptions = MutableStateFlow<List<String>>(emptyList())
    val qualityOptions = _qualityOptions.asStateFlow()
    private val _qualitySelected = MutableStateFlow(0)
    val qualitySelected = _qualitySelected.asStateFlow()
    private val _sourceChips = MutableStateFlow<List<SourceChip>>(emptyList())
    val sourceChips = _sourceChips.asStateFlow()
    private val _sourcesSearching = MutableStateFlow(false)
    val sourcesSearching = _sourcesSearching.asStateFlow()

    private val _seriesItems = MutableStateFlow<List<SeriesItem>>(emptyList())
    val seriesItems = _seriesItems.asStateFlow()
    private val _seriesSearching = MutableStateFlow(false)
    val seriesSearching = _seriesSearching.asStateFlow()
    private val _episodeSheet = MutableStateFlow(false)
    val episodeSheet = _episodeSheet.asStateFlow()
    private val _toastEvent = MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val toastEvent: SharedFlow<String> = _toastEvent.asSharedFlow()

    private val _finishEvent = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val finishEvent: SharedFlow<Unit> = _finishEvent.asSharedFlow()

    private val playbackCommandChannel = Channel<PlaybackCommand>(Channel.BUFFERED)
    val playbackCommands: Flow<PlaybackCommand> = playbackCommandChannel.receiveAsFlow()

    var vodInfo: VodInfo? = null; private set
    var vodId = ""; private set
    var sourceKey = ""; private set
    var firstsourceKey = ""; private set

    private var manualLineSwitchPending = false

    private var manualLineSwitchTargetIndex = -1

    private var vodName = ""
    private var vodPicture = ""
    private var fromCollect = false

    val pendingPicture: String get() = vodPicture

    private val sourceViewModel = SourceViewModel()
    private val navStack = DetailNavStack()
    private var searchJob: Job? = null
    private var detailBuildToken = 0

    private var detailRequestToken = 0

    private var detailRetryTarget: String? = null
    private var detailRetryJob: Job? = null

    private val fallbackCandidates = ArrayList<Movie.Video>()
    private val candidateKeys = HashSet<String>()
    private val triedKeys = HashSet<String>()
    private val usedSourceKeys = HashSet<String>()
    private val semaphore = Semaphore(SOURCE_SEARCH_CONCURRENCY)
    // 系列剧搜索用独立并发槽：原先与换源共用 6 个 permit，两路搜索同时发起时
    // 互相排队，8s 超时内大量源还没轮到就放弃，导致冷启动进详情只搜到当前季。
    private val seriesSemaphore = Semaphore(SOURCE_SEARCH_CONCURRENCY)
    private val pendingSearchDone = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val searchCaller = SourceViewModel()
    private var fallbackKeepCurrentDetail = false
    private var fallbackLoadingCandidate = false
    private var fallbackActive = false
    private var fallbackAutoSwitch = false
    private var fallbackEpisode: VodInfo.VodSeries? = null
    private var fallbackEpisodeIndex = -1
    private var detailTimeoutScheduled = false
    private var detailTimeoutJob: Job? = null

    private class SwitchSnapshot(
        val vodInfo: VodInfo,
        val vodId: String,
        val sourceKey: String,
        val firstsourceKey: String,
        val vodName: String,
        val vodPicture: String,
        val wasPlaying: Boolean,
    )

    private var switchSnapshot: SwitchSnapshot? = null

    private var searchToken = 0
    private var searchTitle = ""
    /** 换源搜索看门狗：独立于搜索协程，超时强制熄灭状态，防止源卡死导致永久转圈。 */
    private var sourceWatchdogJob: Job? = null

    // 系列剧搜索走独立实例与 token 前缀，绝不与「换源」搜索共用通道，避免互相吞结果。
    private val seriesCaller = SourceViewModel()
    private val seriesPendingDone = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private var seriesJob: Job? = null
    /** 系列剧搜索看门狗：独立于搜索协程，超时强制熄灭"寻找同系列"状态。 */
    private var seriesWatchdogJob: Job? = null
    private var seriesToken = 0
    private var seriesBaseName = ""
    private var seriesCurrentSeason = 0

    init {
        viewModelScope.launch {
            sourceViewModel.detailResult.flow.collect { data ->
                if (DetailResponseGuard.isCurrent(detailRequestToken, data?.detailToken)) onDetailResult(data)
            }
        }
        viewModelScope.launch {
            sourceViewModel.searchResult.flow.collect { onSearchResult(it) }
        }
        viewModelScope.launch {
            seriesCaller.searchResult.flow.collect { onSeriesSearchResult(it) }
        }
        observeUiEvents()
        observeEngineState()
    }

    private var engineStateJob: Job? = null

    private fun observeEngineState() {
        if (engineStateJob?.isActive == true) return
        engineStateJob = viewModelScope.launch {
            while (isActive) {
                val engine = PlaybackService.peek()
                val controller = engine?.controller()
                if (engine == null || controller == null) {
                    delay(250)
                    continue
                }
                val subscriptions = launch {
                    launch {
                        controller.selection.collect {
                            val playing = controller.vod() ?: return@collect
                            syncPlayingVodInfo(playing)
                        }
                    }
                    launch {
                        controller.quality.collect { result ->
                            val playing = controller.vod() ?: return@collect
                            val info = vodInfo ?: return@collect
                            if (playing.id != info.id || playing.sourceKey != info.sourceKey) return@collect
                            updateQualityOptions(result)
                        }
                    }
                    launch {
                        controller.persistedPlayerCfg.collect { cfg ->
                            val playing = controller.vod() ?: return@collect
                            val info = vodInfo ?: return@collect
                            if (playing.id != info.id || playing.sourceKey != info.sourceKey) return@collect
                            if (cfg != null && info.playerCfg != cfg) {
                                commitVodInfo(info.copy(playerCfg = cfg))
                                insertVod()
                            }
                        }
                    }
                }
                while (isActive && PlaybackService.peek() === engine) delay(500)
                subscriptions.cancel()
            }
        }
    }

    fun initFromIntent(intent: Intent?) {
        if (vodId.isNotEmpty()) return
        val target = parseTarget(intent) ?: return
        navStack.push(target)
        applyTarget(target)
    }

    fun pushTargetFromIntent(intent: Intent?) {
        val target = parseTarget(intent) ?: return
        if (!navStack.push(target)) return
        applyTarget(target)
    }

    fun backToPreviousTarget(): Boolean {
        val previous = navStack.pop() ?: return false
        applyTarget(previous)
        return true
    }

    private fun parseTarget(intent: Intent?): DetailNavStack.Target? {
        val bundle = intent?.extras ?: return null
        // 走 DetailIntent 兼容层：认 key/id/name/pic 等多种别名，
        // 第三方 jar、py 脚本按影视TV 约定塞的 extra 也能读出来
        return DetailNavStack.Target(
            vodId = DetailIntent.id(bundle),
            sourceKey = DetailIntent.sourceKey(bundle),
            title = DetailIntent.title(bundle),
            picture = DetailIntent.picture(bundle),
            fromCollect = bundle.getBoolean("collect", false),
        )
    }

    private fun applyTarget(target: DetailNavStack.Target) {
        cancelInFlightContent()
        resetContentState()
        sendCommand(PlaybackCommand.StopForContentSwitch)
        sendCommand(PlaybackCommand.SetEpisodeSheetOpen(false))
        fromCollect = target.fromCollect
        vodName = target.title
        vodPicture = target.picture
        loadDetail(target.vodId, target.sourceKey)
        AppLog.i("echo-detail-open collect=$fromCollect key=$sourceKey id=$vodId")
        if (vodName.isNotEmpty()) startSourceSearch()
    }

    private fun cancelInFlightContent() {
        searchJob?.cancel()
        searchJob = null
        sourceWatchdogJob?.cancel()
        sourceWatchdogJob = null
        pendingSearchDone.values.forEach { it.complete(Unit) }
        pendingSearchDone.clear()
        seriesJob?.cancel()
        seriesJob = null
        seriesWatchdogJob?.cancel()
        seriesWatchdogJob = null
        seriesCaller.cancelSearch()
        seriesPendingDone.values.forEach { it.complete(Unit) }
        seriesPendingDone.clear()
        cancelDetailTimeout()
        searchToken = SEARCH_SEQ.incrementAndGet()
        seriesToken = SEARCH_SEQ.incrementAndGet()
    }

    private fun resetContentState() {
        publishVodInfo(null)
        switchSnapshot = null
        firstsourceKey = ""
        searchTitle = ""
        manualLineSwitchPending = false
        _collected.value = false
        _follow.value = null
        _sourcesSearching.value = false
        _seriesItems.value = emptyList()
        _seriesSearching.value = false
        seriesAccumulated.clear()
        seriesBaseName = ""
        seriesCurrentSeason = 0
        _qualityOptions.value = emptyList()
        _qualitySelected.value = 0
        _episodeSheet.value = false
        _pageState.value = PageState.Loading
        fallbackEpisode = null
        fallbackEpisodeIndex = -1
        usedSourceKeys.clear()
        detailRetryTarget = null
        resetEngineState(keepChips = false)
    }

    fun onFullScreenToggleRequested(requested: Boolean, facts: DetailPlaybackFacts) {
        if (requested) {
            val reason = DetailFullScreenGate.refusalReason(
                _pageState.value,
                loadingText = { str(R.string.detail_content_not_ready) },
                emptyText = { str(R.string.detail_empty_source) },
            )
            if (reason != null) {
                _toastEvent.tryEmit(reason)
                return
            }
            enterFullscreen()
            return
        }
        val next = DetailFullScreenSlide.exit(slideState()) ?: return
        applySlideState(next)
        Thunder.cancelPendingParse()
        _rotating.value = DetailPlaybackCommands.exitFullScreenState(facts).second
    }

    fun settleRotation() {
        if (!_rotating.value) return
        _rotating.value = false
    }

    fun bumpRevision() {
        _vodUi.update { it?.copy(rev = it.rev + 1) }
    }

    private fun commitVodInfo(info: VodInfo) {
        vodInfo = info
        _vodUi.update { it?.copy(info = info, rev = it.rev + 1) }
    }

    private fun publishVodInfo(info: VodInfo?) {
        vodInfo = info
        _vodUi.value = info?.let { VodUiSnapshot(0, it) }
    }

    internal fun onPlayRequested(entry: DetailPlaybackEntry) {
        val list = vodInfo?.seriesMap?.get(vodInfo?.playFlag)
        if (list.isNullOrEmpty()) {
            _toastEvent.tryEmit(str(R.string.detail_no_playable_content))
            return
        }
        applyPlaybackEntry(entry)
    }

    /**
     * 详情数据就绪后自动在顶部小窗起播（OK影视模式）。
     * 只在本次详情页生命周期内触发一次；换源、切线路、回滚各有自己的播放策略，不该被重复起播。
     */
    fun requestAutoInlinePlay(enabled: Boolean) {
        // enabled 由页面按布局传入：TV 横屏 flatHero 是整屏海报 + 底部信息，
        // 塞一个顶部小窗会盖住返回按钮，那类布局保持原来的两步式。
        if (!enabled || !_directPlay.value || autoInlineTriggered) return
        if (vodInfo?.seriesMap?.get(vodInfo?.playFlag).isNullOrEmpty()) return
        autoInlineTriggered = true
        applyPlaybackEntry(DetailPlaybackEntry.AutoInline)
    }

    internal fun applyPlaybackEntry(entry: DetailPlaybackEntry, resumable: Boolean = false) {
        val plan = DetailPlaybackPolicy.plan(entry, resumable, _directPlay.value)
        if (plan.enterFullScreen) enterFullscreen()
        if (plan.startPlayback) _playSignal.value += 1
    }

    private fun enterFullscreen() {
        val next = DetailFullScreenSlide.enter(slideState()) ?: return
        applySlideState(next)
    }

    fun onEntrySlideFinished() {
        val next = DetailFullScreenSlide.entryFinished(slideState()) ?: return
        applySlideState(next)
    }

    fun onExitSlideFinished() {
        applySlideState(DetailFullScreenSlide.exitFinished(slideState()))
    }

    fun cancelEntrySlide() {
        val next = DetailFullScreenSlide.cancelEntry(slideState()) ?: return
        applySlideState(next)
    }

    private fun slideState() = DetailFullScreenSlideState(
        fullScreen = _fullScreen.value,
        entering = _enteringFullscreen.value,
        exiting = _exitingFullscreen.value,
    )

    private fun applySlideState(state: DetailFullScreenSlideState) {
        _fullScreen.value = state.fullScreen
        _enteringFullscreen.value = state.entering
        _exitingFullscreen.value = state.exiting
    }

    private fun consumeManualLineSwitch(): Boolean {
        val pending = manualLineSwitchPending
        manualLineSwitchPending = false
        return pending
    }

    fun showEpisodeSheet() {
        _episodeSheet.value = true
        sendCommand(PlaybackCommand.SetEpisodeSheetOpen(true))
    }

    fun dismissEpisodeSheet() {
        _episodeSheet.value = false
        sendCommand(PlaybackCommand.SetEpisodeSheetOpen(false))
    }

    private fun retryDetailOnce(reason: String): Boolean {
        val key = sourceKey
        val id = vodId
        if (id.isEmpty()) return false
        val target = key + "|" + id
        if (detailRetryTarget == target) return false
        detailRetryTarget = target
        AppLog.i("echo-detail-retry key=$key id=$id reason=$reason")
        detailRetryJob?.cancel()
        detailRetryJob = viewModelScope.launch {
            delay(DETAIL_RETRY_DELAY_MS)
            if (sourceKey == key && vodId == id) loadDetail(id, key)
        }
        return true
    }

    private fun loadDetail(vid: String, key: String) {
        val requestToken = nextDetailRequestToken()
        vodId = vid.orEmpty()
        sourceKey = key.orEmpty()
        firstsourceKey = sourceKey
        usedSourceKeys.add(firstsourceKey)
        refreshCollectState(sourceKey, vodId)
        if (DetailResponseGuard.isUnloadableTarget(vodId, ApiConfig.get().getSource(sourceKey) == null)) {
            onDetailUnavailable()
            return
        }
        _pageState.value = PageState.Loading
        sourceViewModel.getDetail(sourceKey, vodId, false, requestToken)
    }

    private fun nextDetailRequestToken(): Int = ++detailRequestToken

    private fun refreshCollectState(key: String, vid: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val isCollected = try {
                AppGraph.collectRepository.isVodCollect(key, vid)
            } catch (th: Throwable) {
                AppLog.e("DetailViewModel", "collect state read failed: " + th, th)
                return@launch
            }
            val followRecord = try {
                AppGraph.followRepository.find(key, vid)
            } catch (th: Throwable) {
                AppLog.e("DetailViewModel", "follow state read failed: " + th, th)
                return@launch
            }
            withContext(Dispatchers.Main) {
                if (sourceKey != key || vodId != vid) return@withContext
                _collected.value = isCollected
                _follow.value = followRecord
            }
        }
    }

    fun retry() {
        if (vodId.isEmpty()) return
        detailRetryTarget = null
        loadDetail(vodId, sourceKey)
        if (searchTitle.isNotEmpty() && !_sourcesSearching.value) startSourceSearch()
    }

    private fun onDetailUnavailable() {
        if (fallbackActive) {
            fallbackLoadingCandidate = false
            loadNextFallbackCandidate()
            return
        }
        if (vodName.isNotEmpty() && !_sourcesSearching.value) startSourceSearch()
        val staleSource = ApiConfig.get().getSource(sourceKey) == null
        if (!(staleSource && startFallbackIfNeeded(auto = true))) {
            if (!rollbackManualSwitch()) enterEmpty()
        }
    }

    fun onDetailResult(absXml: AbsXml?) {
        if (fallbackActive && !fallbackLoadingCandidate) return
        if (absXml != null && !absXml.sourceKey.isNullOrEmpty() && absXml.sourceKey != sourceKey) return
        val videoList = absXml?.movie?.videoList
        val detailToken = ++detailBuildToken
        if (videoList != null && videoList.isNotEmpty()) {
            val wasFallback = fallbackLoadingCandidate
            if (fallbackLoadingCandidate) {
                fallbackLoadingCandidate = false
                cancelDetailTimeout()
            }
            if (wasFallback) {
                val fallbackSource = ApiConfig.get().getSource(sourceKey)
                _toastEvent.tryEmit(str(R.string.detail_switch_site, fallbackSource?.name ?: sourceKey))
            }
            if (isSourceErrorMsg(absXml.msg)) {
                if (!rollbackManualSwitch(absXml.msg)) {
                    absXml.msg?.let { _toastEvent.tryEmit(it) }
                    enterEmpty(absXml.msg)
                }
                return
            }
            val detailVideo = videoList[0]
            detailVideo.id = vodId
            if (detailVideo.name.isNullOrEmpty()) detailVideo.name = vodName
            if (detailVideo.name.isNullOrEmpty()) detailVideo.name = "TVBox"
            if (detailVideo.pic.isNullOrEmpty() && vodPicture.isNotEmpty()) {
                detailVideo.pic = vodPicture
            }
            val keep = vodInfo?.takeIf { it.sourceKey == detailVideo.sourceKey }
            val keepFlag = keep?.playFlag
            val keepIndex = keep?.playIndex
            var info = VodInfo.fromVideo(detailVideo)
            info = info.copy(sourceKey = detailVideo.sourceKey)
            sourceKey = detailVideo.sourceKey ?: sourceKey

            val recordKey = sourceKey
            val recordId = vodId
            viewModelScope.launch {
                val record = withContext(Dispatchers.IO) {
                    if (HistoryHelper.isIncognito()) null else AppGraph.historyRepository.getVodInfo(recordKey, recordId)
                }
                if (detailToken != detailBuildToken || sourceKey != recordKey || vodId != recordId) return@launch
                info = if (record != null) {
                    info.copy(
                        playIndex = maxOf(record.playIndex, 0),
                        playFlag = record.playFlag,
                        playerCfg = record.playerCfg,
                        reverseSort = record.reverseSort,
                    )
                } else {
                    info.copy(playIndex = 0, playFlag = null, playerCfg = "", reverseSort = false)
                }
                if (info.reverseSort) info.reverse()
                if (info.playFlag == null || info.seriesMap?.containsKey(info.playFlag) != true) {
                    info = info.copy(playFlag = info.seriesMap?.keys?.firstOrNull())
                }
                if (keepFlag != null && info.seriesMap?.containsKey(keepFlag) == true) {
                    info = info.copy(
                        playFlag = keepFlag,
                        playIndex = (keepIndex ?: 0).coerceIn(0, (info.seriesMap?.get(keepFlag)?.size ?: 1) - 1),
                    )
                }
                val restored = restoredSelection(info)
                info = info.copy(playFlag = restored.first, playIndex = restored.second)
                resetEngineState(keepChips = true)
                val playingList = info.seriesMap?.get(info.playFlag)
                if (!playingList.isNullOrEmpty()) {
                    info = info.copy(playIndex = info.playIndex.coerceIn(0, playingList.size - 1))
                }
                publishVodInfo(info)
                // 片名带季号时自动跨源搜同系列；普通剧集内部会直接返回，零请求。
                // 同一系列（切季/换源）不重复起搜，只刷新「当前季」高亮。
                val nextSeriesBase = info.name?.let { stripSeasonSuffix(it) }.orEmpty()
                if (nextSeriesBase.length >= 2) {
                    if (nextSeriesBase != seriesBaseName) {
                        startSeriesSearch(info.name, detailVideo)
                    } else {
                        info.name?.let { TmdbApi.parseSeasonHint(it) }?.takeIf { it > 0 }?.let {
                            seriesCurrentSeason = it
                            seriesAccumulated[it] = detailVideo
                            publishSeriesItems()
                        }
                    }
                }
                if (searchTitle.isEmpty() && !info.name.isNullOrEmpty()) {
                    searchTitle = info.name.orEmpty().trim()
                    startSourceSearch()
                }
                vodName = detailVideo.name ?: vodName
                // 自动切下一季：数据就绪后强制起播（切季不会重置 autoInlineTriggered），
                // 并给出「自动播放下一季」提示。强制从新季第一集起播，不沿用旧季的播放进度/排序。
                if (autoNextSeasonPending > 0) {
                    val pendingSeason = autoNextSeasonPending
                    autoNextSeasonPending = 0
                    if (!playingList.isNullOrEmpty()) {
                        val firstEpIndex = if (info.reverseSort) playingList.size - 1 else 0
                        val updated = info.copy(playIndex = firstEpIndex)
                        publishVodInfo(updated)
                        val label = updated.name?.takeIf { it.isNotBlank() } ?: "第${pendingSeason}季"
                        _toastEvent.tryEmit(str(R.string.detail_auto_next_season, label))
                        _playSignal.value += 1
                    }
                }
                if (!playingList.isNullOrEmpty()) switchSnapshot = null
                _pageState.value = PageState.Ready
                bumpRevision()
                if (playingList.isNullOrEmpty()) {
                    if (retryDetailOnce("no-line")) return@launch
                    AppLog.i("echo-detail-no-line key=$sourceKey id=$vodId name=${info.name}")
                    _toastEvent.tryEmit(str(R.string.detail_no_playable_content))
                }
            }
        } else {
            if (fallbackLoadingCandidate) {
                if (retryDetailOnce("empty-candidate")) return
                fallbackLoadingCandidate = false
                cancelDetailTimeout()
                loadNextFallbackCandidate()
                return
            }
            handleEmptyDetail(absXml)
        }
    }

    private fun handleEmptyDetail(data: AbsXml?) {
        val msg = data?.msg.orEmpty()
        if (isSourceErrorMsg(msg)) {
            if (rollbackManualSwitch(msg)) return
            if (fallbackToPreviousTarget(msg)) return
            AppLog.i("echo-detail-finish reason=source-msg msg=$msg key=$sourceKey id=$vodId")
            resetEngineState(keepChips = false)
            _toastEvent.tryEmit(msg)
            _finishEvent.tryEmit(Unit)
            return
        }
        if (retryDetailOnce("empty-detail")) return
        if (fallbackActive) {
            fallbackLoadingCandidate = false
            loadNextFallbackCandidate()
        } else {
            AppLog.i("echo-detail-empty key=$sourceKey id=$vodId name=$vodName")
            if (!rollbackManualSwitch()) enterEmpty()
        }
    }

    private fun fallbackToPreviousTarget(reason: String?): Boolean {
        val previous = navStack.pop() ?: return false
        applyTarget(previous)
        if (!reason.isNullOrEmpty()) _toastEvent.tryEmit(reason)
        return true
    }

    private fun startSourceSearch() {
        val rawTitle = searchTitle.ifEmpty { vodName.trim() }
        if (rawTitle.isEmpty()) return
        // 与搜索页一致，用剥掉季号的纯净标题去搜。原来用带季号全名（"…第三季"），
        // 大多数站点 Piece 标题不带季号（"…全120集"），精确词搜不到任何换源站点。
        val title = stripSeasonSuffix(rawTitle).ifEmpty { rawTitle }
        // ① 先复用搜索页已聚合的全站结果（用户多半是从搜索页点进详情的）：
        // 这是拿到「哪些站点有这部剧」最可靠的来源，且零网络请求。
        mergeSourceCandidatesFromCache(title)
        if (_sourcesSearching.value && searchTitle == rawTitle) return
        searchTitle = rawTitle
        searchToken = SEARCH_SEQ.incrementAndGet()
        val myToken = searchToken
        val tokenStr = "detail_$myToken"
        // ② 与搜索页「全站搜索」一致：所有可搜源都参与，不再限定 quickSearch。
        // 否则只有少数源被扫，换源列表凑不出截图里那 5~6 个站点。
        val sources = ApiConfig.get().getSourceBeanList()
            .filter { it.isSearchable() }
            .sortedBy { it.key != ApiConfig.get().homeSourceBean().key }
        _sourcesSearching.value = sources.isNotEmpty()
        if (sources.isEmpty()) return
        // 看门狗：无论搜索协程是否卡死，超时后强制熄灭状态。
        sourceWatchdogJob?.cancel()
        sourceWatchdogJob = viewModelScope.launch {
            delay(SOURCE_SEARCH_TIMEOUT_MS + 2_000L)
            if (tokenStr == currentTokenStr()) _sourcesSearching.value = false
        }
        searchJob = viewModelScope.launch {
            // try/finally 兜底：源抛异常/超时/取消时 awaitAll 会抛异常，
            // 必须保证"寻找片源中"状态被熄灭，否则永远卡在转圈。
            try {
                coroutineScope {
                    sources.map { bean ->
                        async {
                            semaphore.withPermit {
                                val done = CompletableDeferred<Unit>()
                                pendingSearchDone.put(bean.key.orEmpty(), done)?.complete(Unit)
                                try {
                                    withTimeoutOrNull(SOURCE_SEARCH_TIMEOUT_MS) {
                                        searchCaller.getSearch(bean.key, title, tokenStr)
                                        done.await()
                                    }
                                } finally {
                                    pendingSearchDone.remove(bean.key)
                                }
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                sourceWatchdogJob?.cancel()
                sourceWatchdogJob = null
                if (tokenStr == currentTokenStr()) {
                    _sourcesSearching.value = false
                    if (fallbackActive && fallbackAutoSwitch && !fallbackLoadingCandidate) loadNextFallbackCandidate()
                }
            }
        }
    }

    private fun onSearchResult(data: AbsXml?) {
        val info = data ?: return
        if (info.searchToken != currentTokenStr()) return
        pendingSearchDone.remove(info.sourceKey)?.complete(Unit)
        val videos = info.movie?.videoList.orEmpty()
        addSourceCandidates(videos, searchTitle)
        // 详情页搜到的结果回写缓存：换源与系列剧走同一个剥季号标题，
        // 两路结果互相补齐，下次进入同剧详情可直接命中、无需重新联网。
        if (videos.isNotEmpty()) {
            val cacheTitle = stripSeasonSuffix(searchTitle).ifEmpty { searchTitle }
            com.github.avbox.osc.sourcedata.SourceRuntimeState.cacheSearchResults(cacheTitle, videos)
        }
    }

    /**
     * 把一批视频里属于「当前这部剧」的条目收进换源候选。
     * 匹配放宽为：剥掉季号/噪音后的系列名双向包含或尾部核心词相同——
     * 详情页标题常带「第三季」，而搜索结果多是「…老祖 全120集」的无季号全名，
     * 原先的精确相等永远匹配不上，导致换源列表空。
     */
    private fun addSourceCandidates(videos: List<Movie.Video>, title: String) {
        if (videos.isEmpty()) return
        val baseNorm = normalizeSeriesName(title.ifEmpty { vodName })
        if (baseNorm.isEmpty()) return
        val currentSeason = seriesCurrentSeason
        val fresh = videos.filter { video ->
            if (video.id.isNullOrEmpty()) return@filter false
            val name = video.name.orEmpty()
            // 换源 = 「有这部剧的站点」。之前把「带季号且≠当前季」的条目全部排除，
            // 当某剧各站都只返回带季号片名（如"…第6季"）时，非当前季被排除、当前季
            // 又往往只有当前站 → 换源候选为空 → 整个区块消失。现改为同系列全收，
            // 严格用 isSameSeries 保证不混入无关剧；同季的排在前面，点换源优先切到
            // 当前季，其余季作为兜底站点（比"换源不见"更符合用户预期）。
            val nameNorm = normalizeSeriesName(name)
            val sameName = isSameSeries(nameNorm, baseNorm)
            sameName && !usedSourceKeys.contains(video.sourceKey) && video.sourceKey != sourceKey
        }.sortedWith { a, b ->
            // 同一季优先；都不带季号次之；不同季最后。稳定排序保留源顺序。
            fun rank(v: Movie.Video): Int {
                val s = TmdbApi.parseSeasonHint(v.name.orEmpty())
                return when {
                    currentSeason > 0 && s == currentSeason -> 0
                    s == null || s <= 0 -> 1
                    else -> 2
                }
            }
            rank(a).compareTo(rank(b))
        }.filter { candidateKeys.add(candidateKey(it)) }
        if (fresh.isNotEmpty()) {
            synchronized(fallbackCandidates) { fallbackCandidates.addAll(fresh) }
            publishSourceChips()
            if (fallbackActive && fallbackAutoSwitch && !fallbackLoadingCandidate) loadNextFallbackCandidate()
        }
    }

    /** 从搜索页聚合缓存补齐换源候选；按当前标题（带/不带季号均可）宽松匹配。 */
    private fun mergeSourceCandidatesFromCache(title: String) {
        val cached = com.github.avbox.osc.sourcedata.SourceRuntimeState.getCachedSearchVideos(title)
        if (cached.isNotEmpty()) addSourceCandidates(cached, title)
    }

    private fun currentTokenStr(): String = "detail_$searchToken"

    private fun publishSourceChips() {
        val candidates = synchronized(fallbackCandidates) { fallbackCandidates.toList() }
        _sourceChips.value = candidates
            .filter { !usedSourceKeys.contains(it.sourceKey) && it.sourceKey != sourceKey }
            .map { video ->
                val key = video.sourceKey.orEmpty()
                SourceChip(key, ApiConfig.get().getSource(key)?.name ?: key)
            }
            .distinctBy { it.key }
    }

    // ---------- 同系列剧（按季号跨源搜索） ----------

    private fun currentSeriesTokenStr(): String = "series_$seriesToken"

    /** 供「全站搜索」按钮使用：当前片名剥掉季号后的纯净标题。 */
    fun searchTitleWithoutSeason(): String {
        val raw = listOfNotNull(vodInfo?.name, vodName).firstOrNull { it.isNotBlank() }.orEmpty()
        return stripSeasonSuffix(raw)
    }

    /** 从「开局青云宗召唤大帝境老祖第三季」剥掉季号得到「开局青云宗召唤大帝境老祖」。 */
    private fun stripSeasonSuffix(name: String): String {
        val patterns = listOf(
            Regex("""第\s*[0-9一二三四五六七八九十百]+\s*季"""),
            Regex("""season\s*[0-9]+""", RegexOption.IGNORE_CASE),
            Regex("""\bS[0-9]{1,2}\b""", RegexOption.IGNORE_CASE),
        )
        var result = name.trim()
        for (pattern in patterns) result = pattern.replace(result, "")
        return result.replace(Regex("""[\s\-—_·:：]+$"""), "").trim()
    }

    /** 规范化系列名用于宽松比对：去空白/标点/常见后缀词，统一大小写。 */
    private fun normalizeSeriesName(name: String): String {
        var s = name.trim().lowercase()
        // 剥掉季号
        s = stripSeasonSuffix(s)
        // 去掉常见噪音词与所有非字母数字/中文字符
        s = s.replace(Regex("""(全集|完整版|高清|国语|粤语|第[0-9一二三四五六七八九十百]+集|全[0-9一二三四五六七八九十百]+集)"""), "")
        s = s.replace(Regex("""[^\p{L}\p{N}]+"""), "")
        return s
    }

    /**
     * 系列名是否同类。除了相等/双向包含，还支持「全称 vs 简称」：
     * 详情标题是「开局青云宗主召唤大帝境老祖」这种长名，而搜索结果常显示
     * 「竞老祖」这类简称——两者共享尾部核心词（如"老祖"/"境老祖"）应判为同系列。
     */
    private fun isSameSeries(nameNorm: String, baseNorm: String): Boolean {
        if (nameNorm.isEmpty() || baseNorm.isEmpty()) return false
        if (nameNorm == baseNorm) return true
        if (nameNorm.length >= 4 && baseNorm.contains(nameNorm)) return true
        if (baseNorm.length >= 4 && nameNorm.contains(baseNorm)) return true
        // 尾部核心词匹配：取双方末尾 2~4 字，任一方是另一方后缀即算同系列。
        // 只有带季号的候选会走到这，误判面很小。
        for (len in 4 downTo 2) {
            if (baseNorm.length < len || nameNorm.length < len) continue
            val baseTail = baseNorm.takeLast(len)
            val nameTail = nameNorm.takeLast(len)
            if (baseTail == nameTail) return true
        }
        return false
    }

    /** 季号解析增强：标准 parseSeasonHint 之外，识别「开局…老祖10」这种系列名后跟的纯数字季。 */
    private fun parseSeriesSeason(name: String): Int? {
        TmdbApi.parseSeasonHint(name)?.let { if (it > 0) return it }
        // 剥掉系列核心名后剩下的部分若是纯数字（1~99），当作季号。
        val norm = normalizeSeriesName(name)
        val baseNorm = normalizeSeriesName(seriesBaseName)
        val rest = if (norm.startsWith(baseNorm)) norm.removePrefix(baseNorm) else ""
        if (rest.isEmpty()) return null
        return rest.toIntOrNull()?.takeIf { it in 1..99 }
    }

    /**
     * 进详情页后按标题自动搜同系列。仅当标题带季号才触发；普通剧集零请求。
     * 用独立 seriesCaller + series_ token，与换源搜索隔离。
     */
    private fun startSeriesSearch(title: String?, currentVideo: Movie.Video? = null) {
        if (title.isNullOrBlank()) return
        val season = TmdbApi.parseSeasonHint(title) ?: return
        if (season <= 0) return
        val base = stripSeasonSuffix(title)
        if (base.length < 2) return
        seriesCurrentSeason = season
        seriesBaseName = base
        seriesAccumulated.clear()
        // 先把当前这部剧作为确定条目放入：带季号的剧一定能看到「系列剧」区块，
        // 且源被封/搜不到其他季时也不会一片空白（只有当前季一张卡）。
        if (currentVideo != null) seriesAccumulated[season] = currentVideo
        publishSeriesItems()
        // 先从列表缓存补齐同系列的其他季（列表接口通、搜索接口常被限流）。
        mergeSeriesFromListCache()

        val myToken = SEARCH_SEQ.incrementAndGet()
        seriesToken = myToken
        val tokenStr = currentSeriesTokenStr()
        // 与搜索页「全站搜索」一致：用所有可搜索源。之前限定「勾选源」导致搜不到
        // 柚子/贱片等源里的其他季（用户搜索页选的是全站，能搜出第1~11季）。
        val sources = ApiConfig.get().getSourceBeanList()
            .filter { it.isSearchable() }
            .sortedBy { it.key != ApiConfig.get().homeSourceBean().key }
        if (sources.isEmpty()) {
            _seriesSearching.value = false
            return
        }
        _seriesSearching.value = true

        // 看门狗：搜索协程可能卡在 semaphore.withPermit 或 spider 同步阻塞，
        // 用独立协程保证超时后一定熄灭状态。
        seriesWatchdogJob?.cancel()
        seriesWatchdogJob = viewModelScope.launch {
            delay(SERIES_SEARCH_TIMEOUT_MS + 2_000L)
            if (tokenStr == currentSeriesTokenStr()) {
                _seriesSearching.value = false
                publishSeriesItems()
            }
        }

        seriesJob?.cancel()
        seriesPendingDone.values.forEach { it.complete(Unit) }
        seriesPendingDone.clear()
        seriesJob = viewModelScope.launch {
            // try/finally 兜底：任何源抛异常 / 被取消都要熄灭"寻找"态，
            // 否则 awaitAll 抛异常会让 launch 崩溃，状态永远卡在 searching=true。
            try {
                coroutineScope {
                    sources.map { bean ->
                        async {
                            seriesSemaphore.withPermit {
                                val done = CompletableDeferred<Unit>()
                                seriesPendingDone.put(bean.key.orEmpty(), done)?.complete(Unit)
                                try {
                                    withTimeoutOrNull(SERIES_SEARCH_TIMEOUT_MS) {
                                        seriesCaller.getSearch(bean.key, base, tokenStr)
                                        done.await()
                                    }
                                } finally {
                                    seriesPendingDone.remove(bean.key)
                                }
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                seriesWatchdogJob?.cancel()
                seriesWatchdogJob = null
                if (tokenStr == currentSeriesTokenStr()) {
                    _seriesSearching.value = false
                    publishSeriesItems()
                }
            }
        }
    }

    private fun onSeriesSearchResult(data: AbsXml?) {
        val info = data ?: return
        if (info.searchToken != currentSeriesTokenStr()) return
        seriesPendingDone.remove(info.sourceKey)?.complete(Unit)
        val videos = info.movie?.videoList.orEmpty()
        mergeSeriesVideos(videos)
        // 系列剧搜到的各季同样回写缓存，供换源/下次进入复用。
        if (videos.isNotEmpty() && seriesBaseName.isNotBlank()) {
            com.github.avbox.osc.sourcedata.SourceRuntimeState.cacheSearchResults(seriesBaseName, videos)
        }
    }

    /**
     * 把一批视频里属于同系列的季合并进 seriesAccumulated。
     * 搜索结果和被拦截时的列表缓存都走这里，匹配规则一致。
     */
    private fun mergeSeriesVideos(videos: List<Movie.Video>) {
        if (videos.isEmpty() || seriesBaseName.isEmpty()) return
        val baseNorm = normalizeSeriesName(seriesBaseName)
        val fresh = videos.filter { video ->
            val name = video.name?.trim().orEmpty()
            val season = parseSeriesSeason(name)
            if (season == null || season <= 0 || video.id.isNullOrEmpty() || baseNorm.isEmpty()) return@filter false
            val nameNorm = normalizeSeriesName(name)
            isSameSeries(nameNorm, baseNorm)
        }
        if (fresh.isEmpty()) return
        var changed = false
        synchronized(seriesAccumulated) {
            fresh.forEach { video ->
                val name = video.name.orEmpty()
                val season = parseSeriesSeason(name) ?: return@forEach
                // 每个季号只保留一条；已有则跳过（首页源优先，因为搜索按首页源排序）
                if (!seriesAccumulated.containsKey(season)) {
                    seriesAccumulated[season] = video
                    changed = true
                }
            }
        }
        if (changed) publishSeriesItems()
    }

    /** 从列表缓存 / 最近全站搜索结果里筛同系列：搜索接口被限流时，这是拿到其他季最可靠的来源。 */
    private fun mergeSeriesFromListCache() {
        val runtime = com.github.avbox.osc.sourcedata.SourceRuntimeState
        // 1) 当前源最近一次列表/搜索结果
        runtime.getCachedListVideos(sourceKey)?.let { mergeSeriesVideos(it) }
        // 2) 用户刚在搜索页做过的「全站搜索」聚合结果（覆盖多源的第1~11季）
        val cache = runtime
        listOf(seriesBaseName, vodName, vodName?.let { stripSeasonSuffix(it) })
            .distinct()
            .forEach { title ->
                if (title.isNullOrBlank()) return@forEach
                val hits = cache.getCachedSearchVideos(title)
                if (hits.isNotEmpty()) mergeSeriesVideos(hits)
            }
    }

    private val seriesAccumulated = java.util.concurrent.ConcurrentHashMap<Int, Movie.Video>()

    private fun publishSeriesItems() {
        val base = seriesBaseName
        if (base.isEmpty()) {
            _seriesItems.value = emptyList()
            return
        }
        val items = seriesAccumulated.entries
            .map { (season, video) ->
                SeriesItem(
                    season = season,
                    title = video.name.orEmpty(),
                    pic = video.pic,
                    video = video,
                    isCurrent = season == seriesCurrentSeason,
                )
            }
            .sortedBy { it.season }
        _seriesItems.value = items
    }

    /** 点某一季：在当前详情页直接切到那部剧播放（复用换源切源通道）。 */
    fun switchSeries(item: SeriesItem) {
        switchSource(item.video)
    }

    /**
     * 当前季最后一集播完时由播放器回调：自动切到下一季第一集并起播。
     * 返回 true 表示已接管（有下一季），播放器不再提示「最后一集」。
     */
    fun autoPlayNextSeason(): Boolean {
        val nextSeason = seriesCurrentSeason + 1
        // 优先取搜索到的确切下一季；没有确切条目时按季号取最近的一个更大的季，
        // 这样即使中间某季没搜到也能续播（例如只有第11季时从10季直接续到11季）。
        val next = synchronized(seriesAccumulated) {
            seriesAccumulated[nextSeason]
                ?: seriesAccumulated.entries
                    .filter { it.key > seriesCurrentSeason }
                    .minByOrNull { it.key }
                    ?.value
        } ?: return false
        // 设置待起播标志：切季后 onDetailResult 就绪时会据此强制起播并弹提示。
        autoNextSeasonPending = nextSeason
        switchSource(next)
        return true
    }

    fun candidateForKey(key: String): Movie.Video? =
        synchronized(fallbackCandidates) { fallbackCandidates.firstOrNull { it.sourceKey == key } }

    fun switchSource(video: Movie.Video) {
        stopPlaybackForSwitch()
        captureFallbackEpisode()
        detailRetryTarget = null
        usedSourceKeys.add(video.sourceKey.orEmpty())
        vodName = video.name ?: vodName
        vodPicture = video.pic ?: vodPicture
        resetEngineState(keepChips = true)
        loadDetail(video.id.orEmpty(), video.sourceKey.orEmpty())
    }

    private fun stopPlaybackForSwitch() {
        val info = vodInfo ?: return
        if (switchSnapshot == null) {
            switchSnapshot = SwitchSnapshot(
                info,
                vodId,
                sourceKey,
                firstsourceKey,
                vodName,
                vodPicture,
                wasPlaying = _fullScreen.value,
            )
        }
        sendCommand(PlaybackCommand.StopForSourceSwitch(str(R.string.detail_switching_source)))
    }

    private fun rollbackManualSwitch(reason: String? = null): Boolean {
        val snapshot = switchSnapshot ?: return false
        if (snapshot.vodInfo.seriesMap?.get(snapshot.vodInfo.playFlag).isNullOrEmpty()) return false
        switchSnapshot = null
        autoNextSeasonPending = 0
        nextDetailRequestToken()
        publishVodInfo(snapshot.vodInfo)
        vodId = snapshot.vodId
        sourceKey = snapshot.sourceKey
        firstsourceKey = snapshot.firstsourceKey
        vodName = snapshot.vodName
        vodPicture = snapshot.vodPicture
        resetEngineState(keepChips = true)
        _toastEvent.tryEmit(
            if (reason.isNullOrEmpty()) {
                str(R.string.detail_switch_failed)
            } else {
                str(R.string.detail_switch_failed_reason, reason)
            },
        )
        _pageState.value = PageState.Ready
        bumpRevision()
        applyPlaybackEntry(DetailPlaybackEntry.SwitchRollback, resumable = snapshot.wasPlaying)
        return true
    }

    private fun enterEmpty(msg: String? = null) {
        sendCommand(PlaybackCommand.ClearSourceSwitchTip)
        AppLog.i("echo-detail-empty-state msg=$msg key=$sourceKey id=$vodId")
        _pageState.value = PageState.Empty(msg)
    }

    fun startFallbackAfterLinesExhausted(): Boolean = startFallbackIfNeeded(auto = true, fromLinesExhausted = true)

    private fun startFallbackIfNeeded(auto: Boolean, fromLinesExhausted: Boolean = false): Boolean {
        val currentSource = ApiConfig.get().getSource(sourceKey)
        if (currentSource != null && !currentSource.isChangeable()) return false
        if (fallbackActive) return true
        val title = (if (vodInfo?.name.isNullOrEmpty()) vodName else vodInfo?.name).orEmpty().trim()
        if (title.isEmpty()) return false
        fallbackKeepCurrentDetail = fromLinesExhausted && vodInfo != null && !vodInfo?.seriesMap.isNullOrEmpty()
        captureFallbackEpisode()
        searchTitle = title
        // 不要把当前源加入 usedSourceKeys：那是换源 UI 列表的过滤集合。
        // 当前源由 publishSourceChips 的 `it.sourceKey != sourceKey` 自动隐藏，
        // 加入这里会让 fallback 反复失败时换源列表被逐渐清空直到整块消失。
        fallbackActive = true
        fallbackAutoSwitch = auto
        triedKeys.add(candidateKey(sourceKey, vodId))
        loadNextFallbackCandidate()
        return fallbackActive
    }

    private fun loadNextFallbackCandidate() {
        // 注意：自动 fallback 绝不 removeAt 消耗 fallbackCandidates，也不往 usedSourceKeys 加源。
        // 这两个集合是「换源 UI 列表」的数据源；一旦被 fallback 逐个吃掉/标记，
        // 播放中途源失败时换源区块会肉眼可见地一个个变少直到整块消失——
        // 用户重新进详情重搜才恢复。去重只用 triedKeys（已尝试的 sourceKey|id）。
        // 当前正用的源由 publishSourceChips 的 `it.sourceKey != sourceKey` 自动隐藏。
        val snapshot = synchronized(fallbackCandidates) { fallbackCandidates.toList() }
        val next = snapshot.firstOrNull { video ->
            isAutoSwitchable(video.sourceKey.orEmpty())
                && isFallbackSeasonSafe(video)
                && video.sourceKey != sourceKey
                && !triedKeys.contains(candidateKey(video))
        } ?: run {
            publishSourceChips()
            if (!_sourcesSearching.value) finishFallbackWithoutResult()
            return
        }
        triedKeys.add(candidateKey(next))
        fallbackLoadingCandidate = true
        fallbackActive = true
        fallbackAutoSwitch = true
        vodName = next.name ?: vodName
        vodPicture = next.pic ?: vodPicture
        publishSourceChips()
        scheduleDetailTimeout()
        loadDetailInternal(next.id.orEmpty(), next.sourceKey.orEmpty(), detailRequestToken)
    }

    private fun isAutoSwitchable(key: String): Boolean {
        if (key.isEmpty()) return false
        val source = ApiConfig.get().getSource(key) ?: return false
        return source.isChangeable()
    }

    /**
     * 自动 fallback 的季号安全门：只放行「当前季」或「不带季号」的条目。
     * 换源 UI 列表允许展示同系列其他季站点（保证列表不空），但自动失败切换
     * 若切到别的季属于串剧，必须挡住。
     */
    private fun isFallbackSeasonSafe(video: Movie.Video): Boolean {
        val current = seriesCurrentSeason
        if (current <= 0) return true
        val season = TmdbApi.parseSeasonHint(video.name.orEmpty())
        return season == null || season <= 0 || season == current
    }

    private fun loadDetailInternal(vid: String, key: String, requestToken: Int) {
        vodId = vid
        sourceKey = key
        firstsourceKey = key
        refreshCollectState(sourceKey, vodId)
        sourceViewModel.getDetail(sourceKey, vodId, true, requestToken)
    }

    private fun finishFallbackWithoutResult() {
        val keep = fallbackKeepCurrentDetail
        resetEngineState(keepChips = true)
        if (!keep && rollbackManualSwitch()) return
        if (!keep && _pageState.value != PageState.Ready) {
            enterEmpty()
        }
    }

    private fun scheduleDetailTimeout() {
        if (detailTimeoutScheduled) return
        detailTimeoutScheduled = true
        detailTimeoutJob = viewModelScope.launch {
            delay(DETAIL_FALLBACK_DETAIL_TIMEOUT_MS)
            detailTimeoutScheduled = false
            if (fallbackLoadingCandidate) {
                fallbackLoadingCandidate = false
                sourceViewModel.cancelDetail()
                loadNextFallbackCandidate()
            }
        }
    }

    private fun cancelDetailTimeout() {
        detailTimeoutScheduled = false
        detailTimeoutJob?.cancel()
        detailTimeoutJob = null
        detailRetryJob?.cancel()
        detailRetryJob = null
    }

    private fun captureFallbackEpisode() {
        val info = vodInfo
        fallbackEpisode = null
        fallbackEpisodeIndex = -1
        if (info?.seriesMap == null || info.playFlag.isNullOrEmpty()) return
        val list = info.seriesMap?.get(info.playFlag) ?: return
        if (list.isEmpty()) return
        fallbackEpisodeIndex = info.playIndex.coerceIn(0, list.size - 1)
        fallbackEpisode = list[fallbackEpisodeIndex]
    }

    private fun restoredSelection(info: VodInfo): Pair<String?, Int> {
        val episode = fallbackEpisode
        if (episode == null || fallbackEpisodeIndex < 0 || info.seriesMap == null) {
            return info.playFlag to info.playIndex
        }
        val preferredFlag = info.playFlag
        val preferredList = info.seriesMap?.get(preferredFlag)
        var matched = findMatchingEpisodeIndex(episode, preferredList)
        if (matched >= 0) {
            return preferredFlag to matched
        }
        for (flag in info.seriesFlags.orEmpty()) {
            if (flag.name.isNullOrEmpty() || flag.name == preferredFlag) continue
            matched = findMatchingEpisodeIndex(episode, info.seriesMap?.get(flag.name))
            if (matched >= 0) {
                return flag.name to matched
            }
        }
        if (preferredList != null && preferredList.isNotEmpty()) {
            return preferredFlag to fallbackEpisodeIndex.coerceIn(0, preferredList.size - 1)
        }
        return preferredFlag to info.playIndex
    }

    private fun resetEngineState(keepChips: Boolean) {
        fallbackActive = false
        fallbackAutoSwitch = false
        fallbackKeepCurrentDetail = false
        fallbackLoadingCandidate = false
        detailTimeoutScheduled = false
        cancelDetailTimeout()
        triedKeys.clear()
        if (!keepChips) {
            synchronized(fallbackCandidates) { fallbackCandidates.clear() }
            candidateKeys.clear()
        }
        publishSourceChips()
    }

    fun destroyEngine() {
        cancelDetailTimeout()
        sourceViewModel.cancelDetail()
        searchCaller.cancelSearch()
        Thunder.cancelPendingParse()
    }

    private fun candidateKey(video: Movie.Video): String =
        (video.sourceKey ?: "") + "|" + (video.id ?: "")

    private fun candidateKey(key: String, id: String): String = "$key|$id"

    fun onEpisodeClick(position: Int) {
        val info = vodInfo ?: return
        val list = info.seriesMap?.get(info.playFlag) ?: return
        if (position < 0 || position >= list.size) return
        if (position != manualLineSwitchTargetIndex) manualLineSwitchPending = false
        commitVodInfo(info.copy(playIndex = position))
        onPlayRequested(DetailPlaybackEntry.Episode)
    }

    fun onFlagClick(flagName: String) {
        val info = vodInfo ?: return
        if (info.playFlag == flagName) return
        val oldList = info.seriesMap?.get(info.playFlag)
        val currentIndex = info.playIndex.coerceAtLeast(0)
        val currentSeries = oldList?.getOrNull(currentIndex)
        val newList = info.seriesMap?.get(flagName)
        val newIndex = if (newList != null && newList.isNotEmpty()) {
            findSameEpisodeIndex(currentSeries, newList, currentIndex)
        } else {
            info.playIndex
        }
        manualLineSwitchPending = true
        manualLineSwitchTargetIndex = newIndex
        _qualityOptions.value = emptyList()
        _qualitySelected.value = 0
        commitVodInfo(info.copy(playFlag = flagName, playIndex = newIndex))
    }

    fun toggleReverse() {
        val info = vodInfo ?: return
        val list = info.seriesMap?.get(info.playFlag) ?: return
        if (list.size <= 1) return
        info.reverse()
        commitVodInfo(info.copy(reverseSort = !info.reverseSort, playIndex = (list.size - 1) - info.playIndex))
    }

    fun toggleCollect() {
        val info = vodInfo ?: return
        val key = sourceKey
        if (_collected.value) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    AppGraph.collectRepository.deleteVodCollect(key, info)
                } catch (th: Throwable) {
                    AppLog.e("DetailViewModel", "collect delete failed: " + th, th)
                }
            }
            _toastEvent.tryEmit(str(R.string.toast_removed_from_collect))
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    AppGraph.collectRepository.insertVodCollect(key, info)
                } catch (th: Throwable) {
                    AppLog.e("DetailViewModel", "collect insert failed: " + th, th)
                }
            }
            _toastEvent.tryEmit(str(R.string.toast_added_to_collect))
        }
        _collected.value = !_collected.value
    }

    fun saveFollow(days: Set<Int>, hour: Int) {
        val info = vodInfo ?: return
        val key = sourceKey
        val vid = vodId
        viewModelScope.launch(Dispatchers.IO) {
            try {
                AppGraph.followRepository.upsert(key, info, days, hour)
                val record = AppGraph.followRepository.find(key, vid)
                withContext(Dispatchers.Main) { _follow.value = record }
            } catch (th: Throwable) {
                AppLog.e("DetailViewModel", "follow save failed: " + th, th)
            }
        }
        _toastEvent.tryEmit(str(R.string.toast_follow_saved))
    }

    private fun updateQualityOptions(result: org.json.JSONObject?) {
        val options = ArrayList<String>()
        try {
            val value = result?.opt("url")
            val urls = when (value) {
                is org.json.JSONArray -> value
                is String -> org.json.JSONArray(value)
                else -> null
            }
            if (urls != null) {
                var i = 0
                while (i + 1 < urls.length()) {
                    options.add(urls.optString(i))
                    i += 2
                }
            }
        } catch (ignored: Throwable) {
            AppLog.d("DetailViewModel", "quality url list parse failed, keep empty options")
        }
        if (options == _qualityOptions.value) return
        _qualityOptions.value = options
        _qualitySelected.value = 0
    }

    fun switchQuality(position: Int) {
        sendCommand(PlaybackCommand.SelectQuality(position))
    }

    fun onQualitySelectionAccepted(position: Int) {
        _qualitySelected.value = position
    }

    private fun sendCommand(command: PlaybackCommand) {
        playbackCommandChannel.trySend(command)
    }

    private fun observeUiEvents() {
        viewModelScope.launch {
            UiEvents.changes.collect { change ->
                if (change is UiChange.PlaybackStarted) onPlaybackStarted()
            }
        }
    }

    private fun onPlaybackStarted() {
        val info = vodInfo ?: return
        val playing = PlaybackService.peek()?.controller()?.vod() ?: return
        if (playing.id != info.id || playing.sourceKey != info.sourceKey) return
        if (playing.playFlag != info.playFlag || playing.playIndex != info.playIndex) return
        val controller = PlaybackService.peek()?.controller() ?: return
        if (!controller.isSameStartedContent()) return
        AppLog.i("echo-history insert on playback-started key=" + sourceKey + "|" + vodId)
        insertVod()
    }

    fun syncEpisodeAfterMusicReturn() {
        val info = vodInfo ?: return
        val playing = PlaybackService.peek()?.controller()?.vod() ?: return
        if (playing.id != info.id) return
        if (playing.playFlag == info.playFlag && playing.playIndex == info.playIndex) return
        syncPlayingVodInfo(playing)
    }

    suspend fun isVideoCollected(video: Movie.Video): Boolean = withContext(Dispatchers.IO) {
        AppGraph.collectRepository.isVodCollect(video.sourceKey, video.id)
    }

    fun toggleVideoCollect(video: Movie.Video, toCollect: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            if (toCollect) {
                AppGraph.collectRepository.insertVodCollect(video.sourceKey, toVodInfo(video))
            } else {
                AppGraph.collectRepository.deleteVodCollect(video.sourceKey, toVodInfo(video))
            }
        }
    }

    private fun syncPlayingVodInfo(playing: VodInfo) {
        val info = vodInfo ?: return
        if (playing.id != info.id || playing.sourceKey != info.sourceKey) return
        val newFlag = playing.playFlag
        if (newFlag.isNullOrEmpty() || info.seriesMap?.containsKey(newFlag) != true) return
        val newList = info.seriesMap?.get(newFlag) ?: return
        if (newList.isEmpty()) return
        val playingList = playing.seriesMap?.get(newFlag)
        val playingSeries = playingList?.getOrNull(playing.playIndex.coerceIn(0, playingList.size - 1))
        val newIndex = findSameEpisodeIndex(playingSeries, newList, playing.playIndex)
        val cfg = playing.playerCfg ?: info.playerCfg
        commitVodInfo(
            info.copy(
                playFlag = newFlag,
                playIndex = newIndex,
                playerCfg = cfg,
                playNote = playNoteOf(info, newFlag, newIndex),
            ),
        )
        AppLog.i("echo-detail sync -> $newFlag/$newIndex")
    }

    private fun insertVod() {
        val info = vodInfo ?: return
        EpisodeTotals.putFromVod(info)
        HistoryWriter.write(firstsourceKey, info.copy(playNote = playNoteOf(info, info.playFlag, info.playIndex)))
    }

    private fun playNoteOf(info: VodInfo, flag: String?, index: Int): String {
        return try {
            info.seriesMap?.get(flag)?.get(index)?.name ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    fun preparePlaySession(): PlaybackSession? {
        val info = vodInfo ?: return null
        val list = info.seriesMap?.get(info.playFlag) ?: return null
        if (list.isEmpty()) return null
        val preview = info.copy(
            playNote = playNoteOf(info, info.playFlag, info.playIndex),
            seriesFlags = copySeriesFlags(info.seriesFlags),
            seriesMap = copySeriesMap(info.seriesMap),
        )
        return PlaybackSession(preview, sourceKey, consumeManualLineSwitch())
    }

    private fun copySeriesFlags(flags: ArrayList<VodInfo.VodSeriesFlag>?): ArrayList<VodInfo.VodSeriesFlag>? {
        if (flags == null) return null
        val copy = ArrayList<VodInfo.VodSeriesFlag>(flags.size)
        for (flag in flags) {
            copy.add(VodInfo.VodSeriesFlag(flag.name))
        }
        return copy
    }

    private fun copySeriesMap(
        map: LinkedHashMap<String?, MutableList<VodInfo.VodSeries>>?,
    ): LinkedHashMap<String?, MutableList<VodInfo.VodSeries>>? {
        if (map == null) return null
        val copy = LinkedHashMap<String?, MutableList<VodInfo.VodSeries>>()
        for ((flag, list) in map) {
            val items = ArrayList<VodInfo.VodSeries>(list.size)
            for (series in list) {
                items.add(VodInfo.VodSeries(series.name, series.url))
            }
            copy[flag] = items
        }
        return copy
    }

    private fun findSameEpisodeIndex(current: VodInfo.VodSeries?, target: List<VodInfo.VodSeries>, fallback: Int): Int {
        if (target.isEmpty()) return 0
        if (target.size == 1) return 0
        if (current == null || current.name.isNullOrEmpty()) {
            return fallback.coerceIn(0, target.size - 1)
        }
        val currentEpisode = extractEpisodeNumber(current.name)
        var matched = -1
        var best = 0
        target.forEachIndexed { i, series ->
            val score = episodeMatchScore(current.name, currentEpisode, series.name)
            if (score > best) {
                best = score
                matched = i
            }
        }
        return if (matched >= 0) matched else fallback.coerceIn(0, target.size - 1)
    }

    private fun findMatchingEpisodeIndex(current: VodInfo.VodSeries?, target: List<VodInfo.VodSeries>?): Int {
        if (target.isNullOrEmpty()) return -1
        if (target.size == 1) return 0
        if (current == null || current.name.isNullOrEmpty()) return -1
        val currentEpisode = extractEpisodeNumber(current.name)
        var matched = -1
        var best = 0
        target.forEachIndexed { i, series ->
            val score = episodeMatchScore(current.name, currentEpisode, series.name)
            if (score > best) {
                best = score
                matched = i
            }
        }
        return matched
    }

    private fun episodeMatchScore(currentName: String?, currentEpisode: Int, targetName: String?): Int {
        if (currentName.isNullOrEmpty() || targetName.isNullOrEmpty()) return 0
        if (targetName.equals(currentName, ignoreCase = true)) return 100
        if (currentEpisode >= 0 && extractEpisodeNumber(targetName) == currentEpisode) return 80
        val currentLower = currentName.lowercase(Locale.ROOT)
        val targetLower = targetName.lowercase(Locale.ROOT)
        if (currentEpisode < 0 && currentName.length >= 2 && targetLower.contains(currentLower)) return 70
        if (currentEpisode < 0 && targetName.length >= 2 && currentLower.contains(targetLower)) return 60
        return 0
    }

    private fun extractEpisodeNumber(name: String?): Int {
        if (name.isNullOrEmpty()) return -1
        return try {
            var text = name.replace(Regex("\\[.*?]|\\(.*?\\)"), "")
            text = text.replace(Regex("\\b(19|20)\\d{2}\\b"), "")
            text = text.lowercase(Locale.ROOT).replace(Regex("2160p|1080p|720p|480p|4k|h26[45]|x26[45]|mp4"), "")

        val matcher = Regex("(?i)(?:ep|第|e|[\\-\\.\\s])\\s?(\\d{1,4})").find(text) // i18n: keep(选集序号匹配关键字)
            if (matcher != null) {
                matcher.groupValues[1].toInt()
            } else {
                val number = text.replace(Regex("\\D+"), "")
                if (number.isNotEmpty()) number.toInt() else -1
            }
        } catch (_: Exception) {
            -1
        }
    }

    override fun onCleared() {
        destroyEngine()
        super.onCleared()
    }

    companion object {
        private val SEARCH_SEQ = java.util.concurrent.atomic.AtomicInteger(0)

        private const val DETAIL_FALLBACK_DETAIL_TIMEOUT_MS = 6000L
        private const val DETAIL_RETRY_DELAY_MS = 700L
        private const val SOURCE_SEARCH_TIMEOUT_MS = 30_000L
        /**
         * 系列剧超时与搜索页保持一致（30s）。原先仅 8s，冷启动进详情时多数源
         * 还没返回结果就被放弃，导致只显示当前季——这是"系列剧没数据"的主因。
         * "寻找同系列"看门狗会随搜索完成/超时熄灭，不会永久转圈。
         */
        private const val SERIES_SEARCH_TIMEOUT_MS = 30_000L
        private const val SOURCE_SEARCH_CONCURRENCY = 6

        private const val SOURCE_EMPTY_MSG = "数据列表" // i18n: keep(源错误消息判据值,只比较不展示)

        internal fun isSourceErrorMsg(msg: String?): Boolean =
            !msg.isNullOrEmpty() && msg != SOURCE_EMPTY_MSG
    }
}
