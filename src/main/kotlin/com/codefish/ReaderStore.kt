package com.codefish

import com.intellij.openapi.Disposable
import com.intellij.execution.configurations.PtyCommandLine
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.readAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.util.EnvironmentUtil
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.encodeToJsonElement
import com.intellij.openapi.ide.CopyPasteManager
import java.awt.datatransfer.StringSelection
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO
import javax.swing.ImageIcon
import javax.swing.JComponent
import javax.swing.KeyStroke
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val COMMENTS_PER_PAGE = 10
private const val PREFETCH_COUNT = 2
private const val DEEP_COMMENT_LIMIT = 30
private const val HISTORY_LIMIT = 30
private const val SAVED_LIMIT = 100

internal enum class BrowseKind { FEED, SEARCH, SAVED }
internal enum class Connection { UNKNOWN, CHECKING, CONNECTED, LOGIN_REQUIRED, UNAVAILABLE, SERVICE_ERROR }
internal enum class ReadingDepth { QUICK, STANDARD, DEEP }
internal enum class Layout { COMPACT, VERTICAL, WIDE }

@Serializable
internal data class ViewAnchor(val key: String = "", val offset: Int = 0, val folds: List<String> = emptyList(), val media: Boolean? = null)

internal data class HistoryEntry(val id: Long, val kind: BrowseKind, val query: String, val time: Long, val count: Int, val visited: Int)

private data class ReadingView(val showComments: Boolean, val visibleComments: Int)

private data class BrowseSession(
    val id: Long, val kind: BrowseKind, val query: String, val items: List<FeedItem>,
    val selected: NoteKey? = null, val filter: String = "", val reading: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(), val visited: MutableSet<NoteKey> = linkedSetOf(),
    val listAnchor: ViewAnchor = ViewAnchor(), val noteAnchors: MutableMap<NoteKey, ViewAnchor> = linkedMapOf(),
    val noteViews: MutableMap<NoteKey, ReadingView> = linkedMapOf(), val summaryAttempts: MutableSet<NoteKey> = linkedSetOf(),
)


internal data class ReaderState(
    val items: List<FeedItem> = emptyList(),
    val index: Int = -1,
    val note: Note? = null,
    val listStatus: String = "",
    val noteStatus: String = "",
    val detailFailed: Boolean = false,
    val options: CodeFishOptions = CodeFishOptions(),
    val showComments: Boolean = options.showComments,
    val visibleComments: Int = COMMENTS_PER_PAGE,
    val loadingMoreComments: Boolean = false,
    val commentsStatus: String = "",
    val sessionId: Long = 0,
    val kind: BrowseKind = BrowseKind.FEED,
    val query: String = "",
    val filter: String = "",
    val reading: Boolean = false,
    val listFailed: Boolean = false,
    val listRequest: Long? = null,
    val noteRequest: Long? = null,
    val commentsRequest: Long? = null,
    val repliesKey: String? = null,
    val repliesStatus: String = "",
    val connection: Connection = Connection.UNKNOWN,
    val depth: ReadingDepth = ReadingDepth.STANDARD,
    val layout: Layout = Layout.COMPACT,
    val summaryKey: NoteKey? = null,
    val contentRevision: Long = 0,
    val imageRevision: Long = 0,
)

@Service(Service.Level.PROJECT)
internal class ReaderStore(private val project: Project, private val scope: CoroutineScope) {
    private data class DetailFlight(val result: Deferred<Result<Note>?>, val background: Boolean)
    private data class ReplyFlight(val commentId: String, val job: Job)
    private val settings = service<CodeFishSettings>()
    private val provider = requireNotNull(Platforms.provider(Platforms.xiaohongshu.id, settings))
    private val mutableState = MutableStateFlow(ReaderState(options = settings.state))
    val state = mutableState.asStateFlow()

    private val disk = ReaderDiskCache(project.locationHash)
    private val images = ReaderImages(scope, disk)
    private var refreshJob: Job? = null
    private var warmImageJob: Job? = null
    private var diskClearJob: Job? = null
    private val searches = TimedCache<Pair<String, String>, List<FeedItem>>(10, 5.minutes)
    private val notes = TimedCache<NoteKey, Note>(settings.state.noteCacheCapacity, 15.minutes)
    private val firstDetails = mutableMapOf<NoteKey, DetailFlight>()
    private val history = LinkedHashMap<Long, BrowseSession>()
    private val saved = LinkedHashMap<NoteKey, FeedItem>()
    private var session = BrowseSession(0, BrowseKind.FEED, "", emptyList())
    private var nextId = 0L
    private var cacheGeneration = 0L
    private var idleJob: Job? = null
    private var listJob: Job? = null
    private var detailJob: Job? = null
    private var commentsJob: Job? = null
    private var replyFlight: ReplyFlight? = null
    private var visibleComments = emptyList<String>()
    private var pendingReplies: Pair<NoteKey, String>? = null
    private var listTarget = BrowseKind.FEED to ""
    private var checkedLogin = false
    private val exhaustedReplies = mutableSetOf<String>()
    private val attemptedReplies = mutableSetOf<String>()
    private val attemptedPrefetch = mutableSetOf<NoteKey>()
    private var visible = emptyList<FeedItem>()
    private var connected = false
    private var readerActive = true
    private var direction = 1

    init {
        scope.launch(Dispatchers.EDT) {
            settings.changes.collect { change ->
                val current = state.value
                val options = settings.state
                notes.resize(options.noteCacheCapacity)
                if (!options.prefetchNext || options.summaryBudget == 0) cancelPrefetch()
                mutableState.value = current.copy(
                    options = options,
                    showComments = if (current.options.showComments != options.showComments) options.showComments else current.showComments,
                )
                if (change.connectionChanged) {
                    cancelWaiting()
                    clearCaches()
                    checkedLogin = false
                    // 地址或凭证改变时，旧引用不能用于新连接。
                    activate(BrowseSession(++nextId, BrowseKind.FEED, "", emptyList()))
                    history.clear()
                    saved.clear()
                    if (connected) recommend()
                }
            }
        }
    }

    /** 打开工具窗后沿用项目里的会话，首次显示时请求推荐。 */
    fun connect() {
        readerActive = true
        connected = true
        if (session.id == 0L && listJob?.isActive != true) loadList(BrowseKind.FEED, "", refresh = false)
    }

    /** 切到 AI 面板时停止后台读取，同一篇已由前台接管的请求继续执行。 */
    fun setReaderActive(active: Boolean) {
        if (readerActive == active) return
        readerActive = active
        val current = state.value
        LOG.info("CodeFish 阅读器可见性 session=${current.sessionId} active=$active")
        if (active) {
            scheduleIdle()
            return
        }
        cancelPrefetch()
        refreshJob?.cancel()
        warmImageJob?.cancel()
        cancelOtherBackground(current.items.getOrNull(current.index)?.key?.takeIf { current.noteRequest != null })
        if (current.commentsRequest == null) replyFlight?.job?.cancel()
    }

    /** 保留 Swing 刷新推荐的原有入口。 */
    fun recommend() = loadList(BrowseKind.FEED, "", refresh = true)

    /** 复用最近的推荐列表。用户可以用刷新按钮主动取新推荐。 */
    fun home() {
        if (state.value.kind == BrowseKind.FEED && session.id != 0L) {
            if (listTarget.first != BrowseKind.FEED) {
                state.value.listRequest?.let(::cancelRequest)
                mutableState.value = state.value.copy(listStatus = "", listFailed = false)
            }
            back()
            return
        }
        val recent = history.values.lastOrNull { it.kind == BrowseKind.FEED }
        if (recent != null) restore(recent.id, openReader = false) else loadList(BrowseKind.FEED, "", refresh = false)
    }

    /** 搜索结果独立成会话，连续同词搜索复用近期结果。 */
    fun search(keyword: String) {
        val query = keyword.trim()
        if (query.isNotEmpty()) loadList(BrowseKind.SEARCH, query, refresh = false)
    }

    /** 刷新实际所在的推荐或搜索。错误页优先重试失败的请求。 */
    fun refresh() {
        val current = state.value
        val (kind, query) = if (current.listFailed || current.listRequest != null) listTarget else session.kind to session.query
        if (kind != BrowseKind.SAVED) loadList(kind, query, refresh = true)
    }

    /** 按当前会话过滤已加载项目，不向 MCP 发送请求。 */
    fun filter(value: String) {
        val query = value.trim()
        if (query == session.filter) return
        refreshJob?.cancel()
        session = session.copy(filter = query, listAnchor = ViewAnchor())
        visible = emptyList()
        cancelPrefetch()
        mutableState.value = state.value.copy(filter = query)
    }

    /** 导航队列与当前列表筛选保持一致。 */
    fun queue(current: ReaderState = state.value): List<FeedItem> =
        if (current.filter.isBlank()) current.items else current.items.filter {
            it.title.contains(current.filter, true) || it.author.contains(current.filter, true) ||
                it.summary?.contains(current.filter, true) == true
        }

    /** 返回原列表并保留选中笔记、评论和滚动状态。 */
    fun back() {
        cancelPrefetch()
        mutableState.value = state.value.copy(reading = false)
    }

    /** 接收列表当前可见的条目，滚动时撤销尚未开始的摘要任务。 */
    fun setVisible(sessionId: Long, ids: List<String>) {
        if (sessionId != session.id) return
        val idSet = ids.toSet()
        val items = queue().filter { it.id in idSet }.take(MAX_VISIBLE)
        val changed = visible != items
        visible = items
        if (changed) {
            idleJob?.cancel()
            scheduleIdle()
        }
    }

    /** 鼠标或键盘在可见卡片停留后只预取这一篇，滚动掠过不发请求。 */
    fun warmCard(id: String) {
        val current = state.value
        if (!current.options.prefetchNext || !canReadInBackground(current)) return
        val item = visible.firstOrNull { it.id == id } ?: return
        refreshJob?.cancel()
        if (notes[item.key] != null || firstDetails.isNotEmpty() || replyFlight?.job?.isActive == true) return
        if (!attemptedPrefetch.add(item.key)) return
        LOG.info("CodeFish 卡片预加载 noteId=$id")
        firstDetail(item, background = true)
    }

    /** 接收正在看的一级评论，空闲时提前取它们的回复。 */
    fun setVisibleComments(ids: List<String>) {
        if (ids == visibleComments) return
        visibleComments = ids
        val needed = state.value.note?.let(::nextReplies) != null
        if (!needed) return
        // 滚动时复用已有调度，避免下一篇因视区变化一直推迟。
        scheduleIdle()
    }

    /** 预算用完后允许用户为当前列表再补一批摘要。 */
    fun continueSummaries() {
        session.summaryAttempts.clear()
        scheduleIdle()
    }

    /** 返回列表最先可恢复的正文来源。 */
    fun summary(item: FeedItem): String? {
        item.summary?.let { return excerpt(it) }
        val note = notes[item.key] ?: return null
        return if (note.content.isBlank()) {
            null
        } else excerpt(note.content)
    }

    /** 保存经过规范化的摘要，按 Unicode 字符边界截取。 */
    private fun excerpt(text: String): String {
        val normalized = text.replace(WHITESPACE, " ").trim()
        val count = normalized.codePointCount(0, normalized.length)
        if (count <= EXCERPT_LENGTH) return normalized
        return normalized.substring(0, normalized.offsetByCodePoints(0, EXCERPT_LENGTH)) + "…"
    }

    /** 记住实际滚到的卡片，以及笔记内的滚动与展开状态。 */
    fun saveAnchor(sessionId: Long, noteId: String?, anchor: ViewAnchor) {
        if (sessionId != session.id) return
        if (noteId == null) {
            refreshJob?.cancel()
            session = session.copy(listAnchor = anchor)
        } else {
            val key = session.items.firstOrNull { it.id == noteId }?.key ?: return
            session.noteAnchors[key] = anchor
        }
    }

    /** 恢复列表及其当前笔记的阅读位置。 */
    fun anchors(current: ReaderState): Pair<ViewAnchor, ViewAnchor> =
        session.listAnchor to (current.items.getOrNull(current.index)?.key?.let(session.noteAnchors::get) ?: ViewAnchor())

    /** 先复用详情缓存或同一篇已开始的请求，再按需读取 MCP。 */
    fun open(index: Int, retry: Boolean = false, navigating: Boolean = false) {
        val started = TimeSource.Monotonic.markNow()
        refreshJob?.cancel()
        val current = state.value
        val item = current.items.getOrNull(index) ?: return
        if (!navigating) direction = 1
        if (!retry && current.index == index && (current.note != null || current.noteRequest != null)) {
            mutableState.value = current.copy(reading = true)
            scheduleIdle()
            return
        }

        rememberNoteView()
        detailJob?.cancel()
        cancelForegroundDetail(current)
        commentsJob?.cancel()
        cancelPrefetch()
        cancelOtherBackground(item.key)
        replyFlight?.job?.cancel()
        visibleComments = emptyList()
        attemptedReplies.clear()
        attemptedPrefetch.clear()
        val remembered = session.noteViews[item.key]
        val nextState = current.copy(
            index = index, reading = true, note = null, noteStatus = "", detailFailed = false, noteRequest = null,
            showComments = remembered?.showComments ?: (current.depth != ReadingDepth.QUICK && current.options.showComments),
            visibleComments = remembered?.visibleComments ?: COMMENTS_PER_PAGE,
            loadingMoreComments = false, commentsStatus = "", commentsRequest = null, repliesKey = null, repliesStatus = "",
        )
        exhaustedReplies.clear()
        val cached = if (retry) null else notes[item.key]
        if (cached != null) {
            LOG.info("CodeFish 详情缓存命中 noteId=${item.id}")
            session.visited.add(item.key)
            mutableState.value = nextState.copy(note = cached)
            loadInitialComments(cached)
            scheduleIdle()
            return
        }

        val requestId = ++nextId
        mutableState.value = nextState.copy(noteStatus = "正在加载笔记…", noteRequest = requestId)
        detailJob = scope.launch(Dispatchers.EDT) {
            try {
                // 只有连续按键切换且尚未预取时才防抖。等待期间可能已经填好缓存。
                if (navigating && firstDetails[item.key] == null) delay(120.milliseconds)
                val preloaded = if (retry) null else notes[item.key] ?: firstDetails[item.key]?.result?.await()?.getOrNull()
                val note = preloaded ?: firstDetail(item, retry = retry).await()?.getOrThrow() ?: return@launch
                LOG.info("CodeFish 正文就绪 noteId=${item.id} shared=${preloaded != null} elapsedMs=${started.elapsedNow().inWholeMilliseconds}")
                if (state.value.noteRequest != requestId) return@launch
                session.visited.add(item.key)
                checkedLogin = true
                mutableState.value = state.value.copy(note = note, noteStatus = "", noteRequest = null, connection = Connection.CONNECTED)
                loadInitialComments(note)
            } catch (error: XhsApiException) {
                if (state.value.noteRequest != requestId) return@launch
                handleFailure(error)
                mutableState.value = state.value.copy(noteStatus = error.message.orEmpty(), detailFailed = true, noteRequest = null)
            } finally {
                scheduleIdle()
            }
        }
    }

    /** 按会话和笔记平台校验前端打开动作。 */
    fun openById(sessionId: Long, id: String) {
        val current = state.value
        if (sessionId == session.id && queue(current).any { it.id == id }) open(current.items.indexOfFirst { it.id == id })
    }

    /** 合并预取、可见摘要和阅读器的首批详情请求。 */
    private fun firstDetail(item: FeedItem, background: Boolean = false, retry: Boolean = false): Deferred<Result<Note>?> {
        firstDetails[item.key]?.let { return it.result }
        val generation = cacheGeneration
        val result = scope.async(Dispatchers.EDT, start = CoroutineStart.LAZY) {
            try {
                // 主动重试需要重新打开页面，普通点击和预取可复用近期已打开的正文。
                val detail = withContext(Dispatchers.IO) { provider.getNoteDetail(item, background = background, noteOnly = true, reusePage = !retry) }
                if (detail == null || cacheGeneration != generation) {
                    attemptedPrefetch.remove(item.key)
                    LOG.info("CodeFish 跳过预加载 noteId=${item.id} busy=${detail == null}")
                    null
                } else Result.success(detail.also {
                    notes.put(item.key, it)
                    // 仅提前准备首图，避免图集占满当前阅读页的下载通道。
                    if (background && readerActive && state.value.options.loadImages && state.value.options.prefetchNext) {
                        val image = it.images.firstOrNull()
                        if (image != null && warmImageJob?.isActive != true) {
                            warmImageJob = scope.launch(Dispatchers.EDT) { images.load(image.thumbnailUrl, WEB_THUMBNAIL_SIZE, ImagePriority.NOTE) }
                        }
                    }
                    // 前台在 open 中一次性发布完整正文，后台只在列表可见时更新摘要。
                    val current = state.value
                    if (background && current.noteRequest == null && (!current.reading || current.layout != Layout.COMPACT)) {
                        mutableState.value = current.copy(contentRevision = current.contentRevision + 1)
                    }
                })
            } catch (error: XhsApiException) {
                Result.failure(error)
            } finally {
                val flight = firstDetails[item.key]
                if (flight?.result == coroutineContext[Job]) firstDetails.remove(item.key)
            }
        }
        firstDetails[item.key] = DetailFlight(result, background)
        result.start()
        return result
    }

    /** 读者离开后撤掉旧详情排队，保留同一篇已启动的共享预取。 */
    private fun cancelForegroundDetail(current: ReaderState) {
        val key = current.items.getOrNull(current.index)?.key ?: return
        val flight = firstDetails[key] ?: return
        if (flight.background) return
        firstDetails.remove(key)
        flight.result.cancel()
    }

    /** 用户点开别的笔记时，撤掉还在跑的预加载，让前台请求马上拿到通道。 */
    private fun cancelOtherBackground(key: NoteKey?) {
        firstDetails.filter { it.key != key && it.value.background }.forEach { (other, flight) ->
            attemptedPrefetch.remove(other)
            firstDetails.remove(other)
            flight.result.cancel()
            LOG.debug("CodeFish 取消预加载 noteId=${other.id}")
        }
    }

    /** 正文先显示，评论未到时接着补；深入模式直接按上限读取。 */
    private fun loadInitialComments(note: Note) {
        if (state.value.depth == ReadingDepth.DEEP) showMoreComments(deep = true)
        else if (note.commentsPending && state.value.showComments) showMoreComments()
    }

    /** 空闲时先考虑下一篇，再按可见范围和预算补摘要。 */
    private fun scheduleIdle() {
        if (!connected || !readerActive || idleJob?.isActive == true) return
        val current = state.value
        if (!canReadInBackground(current)) return
        idleJob = scope.launch(Dispatchers.EDT) {
            try {
                delay(PREFETCH_IDLE_MILLIS.milliseconds)
                firstDetails.values.filter { it.background }.forEach { it.result.join() }
                replyFlight?.job?.join()
                if (!canReadInBackground(state.value)) return@launch
                val reading = state.value
                // 首页只在首张卡片停留且尚未选择笔记时预取一次，滚动不会逐条打开整批推荐。
                if (!reading.reading && reading.index < 0 && reading.kind == BrowseKind.FEED && reading.filter.isBlank() &&
                    reading.options.prefetchNext && refreshJob?.isActive != true && attemptedPrefetch.isEmpty()) {
                    val first = reading.items.firstOrNull()
                    if (first != null && first == visible.firstOrNull() && notes[first.key] == null) {
                        attemptedPrefetch += first.key
                        LOG.info("CodeFish 首页首条预取 session=${reading.sessionId} noteId=${first.id}")
                        val result = firstDetail(first, background = true).await()
                        if (result == null || result.isFailure) return@launch
                    }
                }
                if (reading.reading && reading.note != null && reading.options.prefetchNext) {
                    // 沿最后一次 J/K 导航方向预取，每轮都确认前台仍空闲
                    for (offset in 1..PREFETCH_COUNT) {
                        val next = queueNext(reading, direction * offset) ?: break
                        if (next.key in attemptedPrefetch || notes[next.key] != null) continue
                        if (!canReadInBackground(state.value)) return@launch
                        attemptedPrefetch += next.key
                        LOG.info("CodeFish 预加载 noteId=${next.id} offset=${direction * offset}")
                        val result = firstDetail(next, background = true).await()
                        if (result == null || result.isFailure) break
                    }
                }
                // 保持回复和摘要的原有空闲触发，不再让多条回复挡住下一篇。
                prefetchReplies()
                delay((IDLE_MILLIS - PREFETCH_IDLE_MILLIS).milliseconds)
                while (canReadInBackground(state.value) && session.summaryAttempts.size < state.value.options.summaryBudget) {
                    val candidate = visible.firstOrNull {
                        it.summary == null && it.key !in session.summaryAttempts && notes[it.key] == null
                    } ?: break
                    val snapshotId = session.id
                    mutableState.value = state.value.copy(summaryKey = candidate.key)
                    val result = firstDetail(candidate, background = true).await()
                    if (result == null || snapshotId != session.id) break
                    session.summaryAttempts.add(candidate.key)
                    LOG.debug("CodeFish 可见摘要完成 noteId=${candidate.id} success=${result.isSuccess}")
                    if (result.isFailure) break
                    delay(350.milliseconds)
                }
            } finally {
                if (state.value.summaryKey != null) mutableState.value = state.value.copy(summaryKey = null)
            }
        }
    }

    /** 逐条补齐眼前评论的首批回复，每条只自动取一次。 */
    private suspend fun prefetchReplies() {
        while (state.value.reading && state.value.showComments && canReadInBackground(state.value)) {
            val item = state.value.items.getOrNull(state.value.index) ?: return
            val comment = state.value.note?.let(::nextReplies) ?: return
            val commentId = comment.id ?: return
            attemptedReplies += commentId
            // 同一条回复由前台复用，其他前台操作可以取消这次预取。
            val job = scope.launch(Dispatchers.EDT) { loadReplies(item, comment, commentId) }
            replyFlight = ReplyFlight(commentId, job)
            job.join()
            delay(350.milliseconds)
        }
    }

    /** 眼前评论里第一条还没预取回复的。 */
    private fun nextReplies(note: Note): Comment? {
        val byId = note.comments.associateBy(Comment::id)
        return visibleComments.firstNotNullOfOrNull { id ->
            byId[id]?.takeIf { id !in attemptedReplies && canLoadReplies(it) }
        }
    }

    /** 后台取一批回复并合并到当前笔记，失败时留给用户点开重试。 */
    private suspend fun loadReplies(item: FeedItem, comment: Comment, commentId: String) {
        val generation = cacheGeneration
        try {
            val fresh = withContext(Dispatchers.IO) { provider.getNoteDetail(item, background = true, replyOf = commentId, known = listOf(comment)) }
            if (fresh == null) {
                // 通道正忙，下次空闲再取
                attemptedReplies -= commentId
                idleJob?.cancel()
                LOG.info("CodeFish 预取回复跳过，通道忙 noteId=${item.id} commentId=$commentId")
                return
            }
            val current = state.value
            val note = current.note ?: return
            if (generation != cacheGeneration || current.items.getOrNull(current.index)?.key != item.key) return
            val expanded = note.copy(comments = mergeComments(note.comments, fresh.comments), emojis = note.emojis + fresh.emojis)
            val count = expanded.comments.firstOrNull { it.id == commentId }?.replies?.size ?: 0
            if (count <= comment.replies.size) exhaustedReplies += commentId
            notes.put(item.key, expanded)
            LOG.info("CodeFish 预取回复 noteId=${item.id} commentId=$commentId before=${comment.replies.size} after=$count")
            mutableState.value = current.copy(note = expanded)
        } catch (error: XhsApiException) {
            idleJob?.cancel()
            LOG.info("CodeFish 预取回复失败 noteId=${item.id} commentId=$commentId")
        }
    }

    /** 前台请求优先，隐藏工具窗口时不调度图片摘要或下一篇。 */
    private fun canReadInBackground(current: ReaderState): Boolean =
        readerActive && current.connection == Connection.CONNECTED && current.listRequest == null && current.noteRequest == null &&
            current.commentsRequest == null && ToolWindowManager.getInstance(project).getToolWindow("CodeFish")?.isVisible == true

    /** 停止排队中的低优先级工作，已发出的详情仍可被前台复用。 */
    fun cancelPrefetch() {
        idleJob?.cancel()
        idleJob = null
        if (state.value.summaryKey != null) mutableState.value = state.value.copy(summaryKey = null)
    }

    /** 工具窗销毁后停止等待，请求缓存仍受项目生命周期管理。 */
    fun closePanel() {
        connected = false
        refreshJob?.cancel()
        warmImageJob?.cancel()
        visible = emptyList()
        cancelWaiting()
        firstDetails.values.toList().forEach { it.result.cancel() }
        firstDetails.clear()
        replyFlight?.job?.cancel()
    }

    /** 切换评论显示并记在当前阅读位置。 */
    fun toggleComments() {
        val current = state.value
        if (current.note != null) {
            if (current.showComments && current.commentsRequest == null) replyFlight?.job?.cancel()
            mutableState.value = current.copy(showComments = !current.showComments)
            if (!current.showComments && current.note.commentsPending) showMoreComments()
            rememberNoteView()
        }
    }

    /** Quick 折叠评论；Deep 由读者主动选择，最多额外显示并加载固定上限。 */
    fun setDepth(depth: ReadingDepth) {
        if (depth == ReadingDepth.DEEP && !provider.platform.moreComments) return
        val current = state.value
        mutableState.value = current.copy(depth = depth, showComments = depth != ReadingDepth.QUICK)
        if (depth == ReadingDepth.DEEP && current.note != null) showMoreComments(deep = true)
        else if (depth == ReadingDepth.STANDARD && current.note?.commentsPending == true) showMoreComments()
        rememberNoteView()
    }

    /** 切换布局只更新视图，不重开推荐或阅读会话。 */
    fun setLayout(layout: Layout) {
        mutableState.value = state.value.copy(layout = layout)
    }

    /** 先显示本地已有评论，需要更多时才按服务端已有的上限接口加载。 */
    fun showMoreComments(deep: Boolean = false, revealLoaded: Boolean = false) {
        val current = state.value
        val note = current.note ?: return
        val item = current.items.getOrNull(current.index) ?: return
        if (current.loadingMoreComments) return
        val target = when {
            revealLoaded -> maxOf(current.visibleComments, note.comments.size)
            deep -> maxOf(current.visibleComments, DEEP_COMMENT_LIMIT)
            note.commentsPending -> COMMENTS_PER_PAGE
            else -> current.visibleComments + COMMENTS_PER_PAGE
        }
        if (target <= note.comments.size || !note.hasMoreComments || revealLoaded || !provider.platform.moreComments) {
            mutableState.value = current.copy(showComments = true, visibleComments = minOf(target, note.comments.size), commentsStatus = "")
            rememberNoteView()
            return
        }

        cancelPrefetch()
        cancelOtherBackground(item.key)
        replyFlight?.job?.cancel()
        val requestId = ++nextId
        // 首批评论不必滚动页面，按普通详情读取，也不改变用户的展开状态。
        val firstBatch = note.commentsPending && !deep
        mutableState.value = current.copy(repliesKey = null, repliesStatus = "", showComments = firstBatch.not() || current.showComments, visibleComments = note.comments.size, loadingMoreComments = true,
            commentsStatus = "", commentsRequest = requestId)
        commentsJob = scope.launch(Dispatchers.EDT) {
            try {
                val fresh = withContext(Dispatchers.IO) { provider.getNoteDetail(item, commentLimit = target.takeUnless { firstBatch }, known = note.comments) } ?: return@launch
                if (state.value.commentsRequest != requestId) return@launch
                // 等待期间预取可能已补上回复，以最新内容为准
                val latest = state.value.note ?: return@launch
                // MCP 详情没有游标入参，保留顺序并合并新返回的回复。
                val merged = mergeComments(latest.comments, fresh.comments)
                val expanded = latest.copy(comments = merged, hasMoreComments = fresh.hasMoreComments, commentCount = fresh.commentCount ?: latest.commentCount,
                    commentsPending = false, emojis = latest.emojis + fresh.emojis)
                notes.put(item.key, expanded)
                val status = if (merged.size == note.comments.size && fresh.hasMoreComments) "暂未加载到新评论，可重试。" else ""
                LOG.info("CodeFish 加载更多评论 noteId=${item.id} requested=$target returned=${merged.size}")
                mutableState.value = state.value.copy(note = expanded, visibleComments = minOf(target, merged.size),
                    loadingMoreComments = false, commentsStatus = status, commentsRequest = null)
                rememberNoteView()
            } catch (error: XhsApiException) {
                if (state.value.commentsRequest != requestId) return@launch
                handleFailure(error)
                mutableState.value = state.value.copy(loadingMoreComments = false, commentsStatus = error.message.orEmpty(), commentsRequest = null)
            } finally {
                runPendingReplies()
                scheduleIdle()
            }
        }
    }

    /** 展开一级评论的回复，每次请求让页面多返回一批。 */
    fun showReplies(commentId: String) {
        val current = state.value
        val note = current.note ?: return
        val item = current.items.getOrNull(current.index) ?: return
        val comment = note.comments.firstOrNull { it.id == commentId } ?: return
        if (!canLoadReplies(comment)) return
        if (current.commentsRequest != null) {
            // 正在加载评论时先记下，等这一批结束再补发
            pendingReplies = item.key to commentId
            mutableState.value = current.copy(repliesKey = commentId, repliesStatus = "")
            LOG.info("CodeFish 回复排队 noteId=${item.id} commentId=$commentId")
            return
        }

        cancelPrefetch()
        cancelOtherBackground(item.key)
        if (replyFlight?.commentId != commentId) replyFlight?.job?.cancel()
        val requestId = ++nextId
        mutableState.value = current.copy(commentsRequest = requestId, loadingMoreComments = true,
            repliesKey = commentId, repliesStatus = "")
        commentsJob = scope.launch(Dispatchers.EDT) {
            try {
                // 正好在预取这条时等它的结果，拿到了就不再请求
                val flight = replyFlight?.takeIf { it.commentId == commentId && it.job.isActive }
                if (flight != null) {
                    flight.job.join()
                    if (state.value.commentsRequest != requestId) return@launch
                    val loaded = state.value.note?.comments?.firstOrNull { it.id == commentId }?.replies?.size ?: 0
                    if (loaded > comment.replies.size) {
                        LOG.info("CodeFish 使用预取的回复 noteId=${item.id} commentId=$commentId count=$loaded")
                        mutableState.value = state.value.copy(commentsRequest = null, loadingMoreComments = false, repliesKey = null)
                        return@launch
                    }
                }
                val fresh = withContext(Dispatchers.IO) { provider.getNoteDetail(item, replyOf = commentId, known = listOf(comment)) } ?: return@launch
                if (state.value.commentsRequest != requestId) return@launch
                val latest = state.value.note ?: return@launch
                val expanded = latest.copy(comments = mergeComments(latest.comments, fresh.comments), emojis = latest.emojis + fresh.emojis)
                val count = expanded.comments.firstOrNull { it.id == commentId }?.replies?.size ?: 0
                // 评论总数可能包含已删除的回复，没有新增就不再显示入口
                if (count <= comment.replies.size) exhaustedReplies += commentId
                notes.put(item.key, expanded)
                LOG.info("CodeFish 加载回复 noteId=${item.id} commentId=$commentId before=${comment.replies.size} after=$count")
                mutableState.value = state.value.copy(note = expanded, commentsRequest = null, loadingMoreComments = false, repliesKey = null)
            } catch (error: XhsApiException) {
                if (state.value.commentsRequest != requestId) return@launch
                handleFailure(error)
                mutableState.value = state.value.copy(commentsRequest = null, loadingMoreComments = false,
                    repliesStatus = error.message.orEmpty())
            } finally {
                runPendingReplies()
                scheduleIdle()
            }
        }
    }

    /** 补发排队的回复请求，已经换了笔记就丢弃。 */
    private fun runPendingReplies() {
        val (key, commentId) = pendingReplies ?: return
        val current = state.value
        if (current.items.getOrNull(current.index)?.key != key) {
            pendingReplies = null
            return
        }
        if (current.commentsRequest != null) return
        pendingReplies = null
        mutableState.value = current.copy(repliesKey = null)
        showReplies(commentId)
    }

    /** 还有未加载的回复且上次请求有新增时，允许继续展开。 */
    fun canLoadReplies(comment: Comment): Boolean =
        !comment.id.isNullOrBlank() && comment.id !in exhaustedReplies && comment.replies.size < (comment.replyCount ?: 0)

    /** 保留已有顺序，合并同一条评论新返回的回复。 */
    private fun mergeComments(current: List<Comment>, fresh: List<Comment>): List<Comment> {
        val newer = fresh.associateBy(Comment::key)
        return (current.map { old ->
            val latest = newer[old.key()] ?: return@map old
            latest.copy(replies = (old.replies + latest.replies).distinctBy(Comment::key))
        } + fresh).distinctBy(Comment::key)
    }

    /** 停止 UI 等待并使旧响应失效。 */
    fun cancelRequest(id: Long) {
        val current = state.value
        when (id) {
            current.listRequest -> {
                listJob?.cancel()
                mutableState.value = current.copy(listStatus = "已停止等待，可重试。", listFailed = true, listRequest = null,
                    connection = if (checkedLogin) Connection.CONNECTED else Connection.UNKNOWN)
            }
            current.noteRequest -> {
                detailJob?.cancel()
                cancelForegroundDetail(current)
                mutableState.value = current.copy(noteStatus = "已停止等待，可重试。", detailFailed = true, noteRequest = null)
            }
            current.commentsRequest -> {
                pendingReplies = null
                commentsJob?.cancel()
                mutableState.value = if (current.repliesKey != null) {
                    current.copy(repliesStatus = "已停止等待，可重试。", commentsRequest = null, loadingMoreComments = false)
                } else {
                    current.copy(commentsStatus = "已停止等待，可重试。", commentsRequest = null, loadingMoreComments = false)
                }
            }
        }
    }

    /** 列表重绘只读取内存里的图片。 */
    fun cachedImage(url: String, size: Int): ImageIcon? = images.cached(url, size)

    /** 大图回调允许在模态窗口打开时更新预览组件。 */
    fun loadImage(url: String, size: Int, priority: ImagePriority, onComplete: (ImageIcon?) -> Unit): Job {
        val dispatcher = if (priority == ImagePriority.ORIGINAL) {
            Dispatchers.EDT + ModalityState.any().asContextElement()
        } else Dispatchers.EDT
        return scope.launch(dispatcher) { onComplete(images.load(url, size, priority)) }
    }

    /** WebView 缩略图与预加载共用同一尺寸和内存缓存。 */
    fun loadThumbnail(url: String, onComplete: (ImageIcon?) -> Unit): Job = loadImage(url, WEB_THUMBNAIL_SIZE, ImagePriority.NOTE, onComplete)

    /** 面板内展开的原图按需编码，图片地址留在 Kotlin 内。 */
    fun loadImageData(url: String, priority: ImagePriority, size: Int = WEB_THUMBNAIL_SIZE, onComplete: (String?) -> Unit): Job = scope.launch(Dispatchers.EDT) {
        val icon = images.load(url, size, priority)
        val png = icon?.let {
            withContext(Dispatchers.IO) {
                // 已编码的缩略图直接交给 JCEF，原图仍按原路径编码。
                val bytes = (it as? ReaderThumbnail)?.png ?: ByteArrayOutputStream().use { output ->
                    ImageIO.write(it.image as BufferedImage, "png", output)
                    output.toByteArray()
                }
                "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes)
            }
        }
        onComplete(png)
    }

    /** 按筛选后的浏览队列前后切换。 */
    fun navigate(offset: Int) {
        val current = state.value
        val item = queueNext(current, offset) ?: return
        direction = if (offset < 0) -1 else 1
        open(current.items.indexOfFirst { it.key == item.key }, navigating = true)
    }

    /** 读取相邻笔记，确保没有选中项或队列越界时保持当前页面。 */
    private fun queueNext(current: ReaderState, offset: Int): FeedItem? {
        val selected = current.items.getOrNull(current.index)?.key ?: return null
        val queue = queue(current)
        val index = queue.indexOfFirst { it.key == selected }
        return if (index < 0) null else queue.getOrNull(index + offset)
    }

    /** 收集项目状态并在 EDT 更新界面。 */
    fun observe(render: (ReaderState) -> Unit): Job = scope.launch(Dispatchers.EDT) {
        state.collect { render(it) }
    }

    /** 返回只含会话信息的历史，当前项目关闭后随之释放。 */
    fun historyEntries(): List<HistoryEntry> = (history.values + currentSession()).asReversed()
        .filter { it.id != 0L }.map { HistoryEntry(it.id, it.kind, it.query, it.createdAt, it.items.size, it.visited.size) }

    /** 历史恢复已有结果；详情缓存过期时按正常打开流程重新取详情。 */
    fun restore(id: Long, openReader: Boolean = true) {
        val previous = if (id == session.id) currentSession() else history.remove(id) ?: return
        activate(previous)
        if (openReader && previous.reading) {
            val index = previous.items.indexOfFirst { it.key == previous.selected }
            if (index >= 0) open(index)
        }
    }

    /** 在项目内收藏或取消收藏，永远只改变本地集合。 */
    fun toggleSaved(id: String? = null) {
        val current = state.value
        val item = if (id == null) current.items.getOrNull(current.index) ?: return else current.items.firstOrNull { it.id == id } ?: return
        if (saved.remove(item.key) == null) {
            saved[item.key] = item
            if (saved.size > SAVED_LIMIT) saved.remove(saved.keys.first())
        }
        LOG.info("CodeFish 本地收藏 session=${session.id} noteId=${item.id} saved=${item.key in saved}")
        mutableState.value = current.copy(contentRevision = current.contentRevision + 1)
    }

    /** 已打开的收藏队列维持稳定，重新点收藏入口时取得最新列表。 */
    fun showSaved() = activate(BrowseSession(++nextId, BrowseKind.SAVED, "", saved.values.toList()))

    /** 按当前会话标记已读，后台预取不计入。 */
    fun isVisited(key: NoteKey): Boolean = key in session.visited

    fun isSaved(key: NoteKey?): Boolean = key != null && key in saved
    fun canContinueSummaries(): Boolean = visible.any { it.summary == null && notes[it.key] == null } &&
        session.summaryAttempts.size >= state.value.options.summaryBudget && state.value.options.summaryBudget > 0

    /** 清理历史快照，保留当前正在阅读的会话。 */
    fun clearHistory() {
        history.clear()
        mutableState.value = state.value.copy(contentRevision = state.value.contentRevision + 1)
    }

    /** 用户主动清空当前阅读区；列表和历史可以继续使用。 */
    fun clearView() {
        rememberNoteView()
        val current = state.value
        current.noteRequest?.let(::cancelRequest)
        current.commentsRequest?.let(::cancelRequest)
        cancelPrefetch()
        mutableState.value = state.value.copy(index = -1, reading = false, note = null, noteStatus = "", detailFailed = false)
    }

    /** 清除详情、搜索和图片缓存，旧的后台详情完成后不会回填。 */
    fun clearCaches() {
        state.value.noteRequest?.let(::cancelRequest)
        state.value.commentsRequest?.let(::cancelRequest)
        cancelPrefetch()
        cacheGeneration++
        refreshJob?.cancel()
        warmImageJob?.cancel()
        replyFlight?.job?.cancel()
        attemptedPrefetch.clear()
        disk.invalidate()
        val previousClear = diskClearJob
        diskClearJob = scope.launch(Dispatchers.IO) {
            previousClear?.join()
            disk.clear()
        }
        firstDetails.values.toList().forEach { it.result.cancel() }
        firstDetails.clear()
        notes.clear()
        searches.clear()
        images.clear()
        val current = state.value
        mutableState.value = current.copy(contentRevision = current.contentRevision + 1, imageRevision = current.imageRevision + 1)
    }

    /** 当前会话的筛选、选中项与已读状态随快照保存。 */
    private fun currentSession(): BrowseSession {
        val current = state.value
        return session.copy(selected = current.items.getOrNull(current.index)?.key, reading = current.reading)
    }

    /** 将每篇笔记的评论显示状态留在当前会话中。 */
    private fun rememberNoteView() {
        val current = state.value
        if (current.note != null) current.items.getOrNull(current.index)?.key?.let {
            session.noteViews[it] = ReadingView(current.showComments, current.visibleComments)
        }
    }

    /** 使用已有快照进入新会话，清理上一个会话的前台等待。 */
    private fun activate(next: BrowseSession, preserveReader: Boolean = false) {
        rememberNoteView()
        if (session.id != 0L && session.id != next.id) {
            history[session.id] = currentSession()
            if (history.size >= HISTORY_LIMIT) history.remove(history.keys.first())
        }
        cancelWaiting()
        val current = state.value
        if (next.id != session.id) refreshJob?.cancel()
        session = next
        visible = emptyList()
        attemptedPrefetch.clear()
        val index = next.items.indexOfFirst { it.key == next.selected }
        val kept = preserveReader && index >= 0
        mutableState.value = ReaderState(
            items = next.items, index = index, note = current.note.takeIf { kept }, listStatus = if (next.items.isEmpty()) "暂无笔记" else "",
            options = current.options, showComments = if (kept) current.showComments else current.options.showComments,
            sessionId = next.id, kind = next.kind, query = next.query, filter = next.filter, reading = kept && next.reading,
            connection = current.connection, depth = current.depth, layout = current.layout, contentRevision = current.contentRevision,
            visibleComments = if (kept) current.visibleComments else COMMENTS_PER_PAGE,
        )
    }

    /** 同一时刻只采纳最新列表请求；刷新失败时保留已有列表和阅读位置。 */
    private fun loadList(kind: BrowseKind, query: String, refresh: Boolean) {
        if (listJob?.isActive == true && listTarget == (kind to query)) return
        listJob?.cancel()
        refreshJob?.cancel()
        cancelPrefetch()
        if (state.value.commentsRequest == null) replyFlight?.job?.cancel()
        // 已被前台复用的预取保留到列表实际切换。
        val pending = state.value.takeIf { it.noteRequest != null }
        cancelOtherBackground(pending?.items?.getOrNull(pending.index)?.key)
        listTarget = kind to query
        val requestId = ++nextId
        val action = if (kind == BrowseKind.FEED) "推荐" else "搜索"
        val current = state.value
        mutableState.value = current.copy(listStatus = "正在加载$action…", listFailed = false, listRequest = requestId,
            connection = if (checkedLogin) Connection.CONNECTED else Connection.CHECKING)
        listJob = scope.launch(Dispatchers.EDT) {
            try {
                val key = provider.platform.id to query
                val cached = if (kind == BrowseKind.SEARCH && !refresh) searches[key] else null
                val generation = disk.generation
                val started = TimeSource.Monotonic.markNow()
                diskClearJob?.join()
                val previous = if (kind == BrowseKind.FEED && !refresh) withContext(Dispatchers.IO) { disk.snapshot() } else null
                val result = if (cached == null) withContext(Dispatchers.IO) { fetchList(kind, query, previous, refresh) } else null
                val restored = previous != null && previous === result
                // 用户在校验期间清缓存时，改为读新列表，避免旧快照重新显示。
                if (kind == BrowseKind.FEED && !refresh && generation != disk.generation) {
                    mutableState.value = state.value.copy(listRequest = null, listStatus = "")
                    listJob = null
                    recommend()
                    return@launch
                }
                val items = cached ?: requireNotNull(result).items
                ensureActive()
                if (state.value.listRequest != requestId) return@launch
                checkedLogin = true
                mutableState.value = state.value.copy(connection = Connection.CONNECTED)
                if (cached == null && kind == BrowseKind.SEARCH) searches.put(key, items)
                val snapshot = currentSession()
                mutableState.value = state.value.copy(listRequest = null)
                val same = snapshot.id != 0L && snapshot.kind == kind && snapshot.query == query
                if (same) {
                    snapshot.summaryAttempts.clear()
                    activate(snapshot.copy(items = items), preserveReader = true)
                    val selection = state.value.index
                    if (snapshot.reading && selection >= 0 && state.value.note == null) open(selection)
                } else {
                    activate(BrowseSession(++nextId, kind, query, items))
                }
                LOG.info("CodeFish 列表已加载 kind=$kind count=${items.size} cacheHit=${cached != null || restored} elapsedMs=${started.elapsedNow().inWholeMilliseconds}")
                if (kind == BrowseKind.FEED && generation == disk.generation && result != null) {
                    if (restored) refreshWhenIdle(session.id, generation)
                    else withContext(Dispatchers.IO) { disk.save(result, generation) }
                }
            } catch (error: XhsApiException) {
                if (state.value.listRequest != requestId) return@launch
                handleFailure(error, list = true)
                mutableState.value = state.value.copy(listStatus = error.message.orEmpty(), listFailed = true, listRequest = null)
            }
        }
    }

    /** 只替换无人操作的首页。点击、滚动、搜索或切换会话时让出浏览器。 */
    private fun refreshWhenIdle(sessionId: Long, generation: Long) {
        refreshJob = scope.launch(Dispatchers.EDT) {
            delay(IDLE_MILLIS.milliseconds)
            if (!canReadInBackground(state.value) || state.value.reading || session.id != sessionId || firstDetails.isNotEmpty()) return@launch
            try {
                val fresh = withContext(Dispatchers.IO) { provider.getFeeds(null) }
                if (generation != disk.generation || sessionId != session.id || state.value.reading || fresh.items.isEmpty()) return@launch
                activate(session.copy(items = fresh.items))
                LOG.info("CodeFish 空闲更新推荐 session=$sessionId count=${fresh.items.size}")
                withContext(Dispatchers.IO) { disk.save(fresh, generation) }
            } catch (error: XhsApiException) {
                if (error.loginRequired) handleFailure(error, list = true)
                LOG.info("CodeFish 后台更新推荐失败 session=$sessionId loginRequired=${error.loginRequired}")
            }
        }
    }

    /** 直接读取列表，失败时再查登录状态，省去每次打开的登录检查。 */
    private suspend fun fetchList(kind: BrowseKind, query: String, snapshot: FeedSnapshot?, refresh: Boolean): FeedSnapshot = try {
        if (kind == BrowseKind.FEED) provider.getFeeds(snapshot, refresh) else FeedSnapshot(provider.search(query), "", System.currentTimeMillis())
    } catch (error: XhsApiException) {
        if (checkedLogin || error.loginRequired || error.serviceUnavailable) throw error
        LOG.info("CodeFish 列表读取失败，检查登录状态 kind=$kind")
        // 登录检查自身失败时，仍报告原来的列表错误
        val loggedIn = try { provider.isLoggedIn() } catch (_: XhsApiException) { throw error }
        if (!loggedIn) throw XhsApiException("小红书尚未登录。请通过上游工具扫码后重试。", loginRequired = true)
        throw error
    }

    /** 只在登录失效时废弃旧详情，网络异常仍可读取缓存。 */
    private fun handleFailure(error: XhsApiException, list: Boolean = false) {
        if (error.loginRequired || error.serviceUnavailable) {
            checkedLogin = false
            if (error.loginRequired) clearCaches()
            mutableState.value = state.value.copy(connection = if (error.loginRequired) Connection.LOGIN_REQUIRED else Connection.UNAVAILABLE)
        } else if (list) {
            // MCP 返回应用错误时保留已确认的登录状态，重试推荐只重取列表。
            mutableState.value = state.value.copy(connection = Connection.SERVICE_ERROR)
        }
    }

    /** 离开会话时撤销前台任务和尚未开始的低优先级工作。 */
    private fun cancelWaiting() {
        val current = state.value
        current.listRequest?.let(::cancelRequest)
        current.noteRequest?.let(::cancelRequest)
        current.commentsRequest?.let(::cancelRequest)
        cancelPrefetch()
    }

    /** J/K 跟随列表与阅读器焦点，普通 GoLand 编辑器继续使用自身键位。 */
    fun registerNavigation(component: JComponent, parent: Disposable) {
        registerNavigationKey(component, parent, KeyEvent.VK_K, -1)
        registerNavigationKey(component, parent, KeyEvent.VK_J, 1)
    }

    /** 只在列表或阅读器焦点内注册快捷键。 */
    fun registerShortcut(component: JComponent, parent: Disposable, key: Int, enabled: () -> Boolean, perform: () -> Unit) {
        val action = object : AnAction() {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT

            override fun update(event: AnActionEvent) {
                event.presentation.isEnabled = enabled()
            }

            override fun actionPerformed(event: AnActionEvent) = perform()
        }
        action.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(key, 0)), component, parent)
    }

    /** 按当前列表位置决定 J/K 是否可用。 */
    private fun registerNavigationKey(component: JComponent, parent: Disposable, key: Int, offset: Int) =
        registerShortcut(component, parent, key, {
            val current = state.value
            queueNext(current, offset) != null
        }, { navigate(offset) })

    private companion object {
        val LOG = Logger.getInstance(ReaderStore::class.java)
        val WHITESPACE = Regex("[\\p{Z}\\s]+")
        const val EXCERPT_LENGTH = 100
        const val MAX_VISIBLE = 24
        const val PREFETCH_IDLE_MILLIS = 400L
        const val IDLE_MILLIS = 1200L
        const val WEB_THUMBNAIL_SIZE = 112
    }
}

/** 项目内存缓存，仅由 EDT 读写，按最近使用顺序清理。 */
private class TimedCache<K, V>(private var capacity: Int, private val ttl: Duration) {
    private data class Entry<V>(val value: V, val insertedAt: TimeMark)

    private val entries = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)

    /** 到期结果不能成为新请求的缓存命中。 */
    operator fun get(key: K): V? {
        val entry = entries[key] ?: return null
        if (entry.insertedAt.elapsedNow() < ttl) return entry.value
        entries.remove(key)
        return null
    }

    /** 写入结果并控制缓存最大条数。 */
    fun put(key: K, value: V) {
        entries[key] = Entry(value, TimeSource.Monotonic.markNow())
        if (entries.size > capacity) entries.remove(entries.keys.first())
    }

    /** 设置改变后立即遵守新容量，优先清理最久未访问的条目。 */
    fun resize(newCapacity: Int) {
        capacity = newCapacity
        while (entries.size > capacity) entries.remove(entries.keys.first())
    }

    /** 会话检查失败后移除旧会话的数据。 */
    fun clear() = entries.clear()
}

/** Claude 对话里的一条内容。kind 为 user、text 或 tool，tool 的 text 是输出或改动。 */
@Serializable
internal data class ClaudeItem(
    val id: String, val kind: String, val text: String = "", val name: String = "", val target: String = "",
    val running: Boolean = false, val error: Boolean = false, val attachments: Int = 0, val files: List<FilePatch> = emptyList(),
)

/** 单次调用可能修改多份文件，路径和补丁始终成对传输。 */
@Serializable
internal data class FilePatch(val path: String, val diff: String)

@Serializable
internal data class ClaudeChange(val index: Int, val item: ClaudeItem)

@Serializable
internal data class ClaudeOption(val label: String, val description: String)

@Serializable
internal data class ClaudeQuestion(val question: String, val multi: Boolean, val options: List<ClaudeOption>)

/** 等用户决定的一件事，可能是操作授权，也可能是 Claude 的提问。 */
@Serializable
internal data class ClaudeAsk(val id: String, val tool: String, val detail: String, val questions: List<ClaudeQuestion>, val files: List<FilePatch> = emptyList())

@Serializable
internal data class ClaudeModel(val value: String, val name: String, val description: String, val efforts: List<String>)

@Serializable
internal data class ClaudeCommand(val name: String, val description: String)

/** status 是占用这个会话的其他进程的状态，没有进程占用时为空。 */
@Serializable
internal data class ClaudeSessionInfo(val id: String, val title: String, val time: Long, val status: String)

/** 页面用的增量快照。reset 为 true 时先清空旧内容，列表类字段为 null 表示没有变化。 */
@Serializable
internal data class ClaudeView(
    val reset: Boolean, val total: Int, val changes: List<ClaudeChange>, val session: String, val title: String,
    val busy: Boolean, val since: Long, val outcome: String, val notice: String, val live: String,
    val model: String, val effort: String, val mode: String, val jump: Boolean, val ask: ClaudeAsk?, val context: String, val accepted: String, val sending: Boolean,
    val models: List<ClaudeModel>?, val commands: List<ClaudeCommand>?, val sessions: List<ClaudeSessionInfo>?, val files: List<String>?,
)

/** 在项目目录里运行本机 Claude，并读取桌面端和终端留下的会话。所有状态只在 EDT 上改。 */
@Service(Service.Level.PROJECT)
internal class ClaudeStore(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private class Run(val process: Process) {
        val outbox = Channel<String>(Channel.UNLIMITED)
        @Volatile var errors = ""
    }

    private data class Pending(val ask: ClaudeAsk, val input: JsonObject)

    private val preferences = PropertiesComponent.getInstance()
    private val starting = Mutex()
    private var run: Run? = null
    private var listener: ((String) -> Unit)? = null
    private var flushJob: Job? = null
    private var pollJob: Job? = null
    private var filesJob: Job? = null

    private val items = mutableListOf<ClaudeItem>()
    private val changed = sortedSetOf<Int>()
    private var reset = true
    private var nextItem = 0
    // 正在逐字输出的那条回答，-1 表示没有
    private var streaming = -1
    private val pending = LinkedHashMap<String, Pending>()
    private var sessionId = ""
    private var title = ""
    private var busy = false
    private var since = 0L
    private var outcome = ""
    private var notice = ""
    private var live = ""
    private var stopping = false
    private var restart = false
    // 会话记录已读到的位置
    private var offset = 0L

    private var models: List<ClaudeModel>? = null
    private var commands: List<ClaudeCommand>? = null
    private var sessions: List<ClaudeSessionInfo>? = null
    private var files: List<String>? = null
    private var freshLists = false
    private var freshSessions = false
    private var freshFiles = false

    private var model = preferences.getValue("codefish.claude.model", "")
    private var effort = preferences.getValue("codefish.claude.effort", "")
    private var mode = preferences.getValue("codefish.claude.mode", "")
    private var context = ""
    private var accepted = ""
    private var sending = false
    private var jump = preferences.getBoolean("codefish.claude.jump", true)

    /** 页面就绪时接上，先发一份完整内容。 */
    fun attach(render: (String) -> Unit) {
        listener = render
        reset = true
        freshLists = models != null
        freshSessions = sessions != null
        publish()
    }

    fun detach() {
        listener = null
    }

    /** 打开 Claude 界面时准备模型、命令和会话列表。启动进程不会发消息，也不产生用量。 */
    fun open() {
        loadSessions()
        if (models == null) scope.launch(Dispatchers.EDT) { ensure() }
    }

    /** 从当前项目取上下文，只保留在发送前可移除的附件栏里。 */
    fun attachSelection(remove: Boolean) {
        context = if (remove) "" else runCatching { editorContext(project) }.getOrNull().orEmpty()
        notice = if (!remove && context.isEmpty()) "Select a project file or a shorter selection." else ""
        LOG.info("Claude 编辑器上下文 session=$sessionId remove=$remove attached=${context.isNotEmpty()}")
        publish()
    }

    /** 打开回答里的文件，项目外链接在面板内提示。 */
    fun openFile(path: String) {
        scope.launch(Dispatchers.EDT) {
            runCatching { openProjectFile(project, path) }.onFailure {
                notice = "Cannot open this file in the current project."
                LOG.warn("Claude 跳转失败 session=$sessionId type=${it.javaClass.simpleName}")
                publish()
            }
        }
    }

    /** 桌面端正在工作时拒绝追加，界面等到本地进程接收后再清空草稿。 */
    fun send(text: String, images: List<String>, expected: String, ticket: String) {
        val prompt = text.trim()
        if (prompt.isEmpty() && images.isEmpty()) return
        if (expected != sessionId || (run == null && live == "busy") || pending.isNotEmpty() || sending) {
            notice = "Wait for Claude or check the selected conversation before sending."
            LOG.info("Claude 跳过发送 session=$sessionId live=$live sending=$sending")
            publish()
            return
        }
        notice = ""
        outcome = ""
        sending = true
        startWork()
        publish()
        scope.launch(Dispatchers.EDT) {
            val current = ensure()
            sending = false
            if (current == null || !current.process.isAlive) {
                busy = false
                outcome = "failed"
                notice = "Could not start Claude. Your draft is still here."
                publish()
                return@launch
            }
            // 无图时沿用原来的字符串协议，有图时才发送 Claude 内容块。
            val message = buildJsonObject {
                put("type", "user")
                putJsonObject("message") {
                    put("role", "user")
                    if (images.isEmpty()) put("content", prompt) else put("content", JsonArray(buildList {
                        images.forEach { image -> add(buildJsonObject { put("type", "image"); put("source", imageSource(image)) }) }
                        if (prompt.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", prompt) })
                    }))
                }
                put("session_id", sessionId)
                put("parent_tool_use_id", null as String?)
            }
            if (!current.outbox.trySend(message.toString()).isSuccess) {
                notice = "Claude disconnected. Please retry."
                finishWork("failed")
                publish()
                return@launch
            }
            accepted = ticket
            context = ""
            if (title.isEmpty()) title = prompt.lineSequence().first().take(TITLE_LENGTH).ifEmpty { "Image" }
            add(ClaudeItem(newId(), "user", prompt, attachments = images.size))
            LOG.info("Claude 任务已发出 session=$sessionId length=${prompt.length} images=${images.size}")
            publish()
        }
    }

    /** 打断当前任务，会话保留。 */
    fun stop() {
        val current = run ?: return
        if (!busy) return
        stopping = true
        pending.clear()
        control(current, "interrupt") {}
        LOG.info("Claude 任务请求停止 session=$sessionId")
        publish()
    }

    /** 开一个空白对话。任务还在跑时不切换，免得看不到它的结果。 */
    fun newChat() {
        if (blockedByWork()) return
        closeRun()
        show("", "")
        publish()
        open()
    }

    /** 打开一个已有会话，桌面端和终端里的都可以。 */
    fun select(id: String) {
        if (!SESSION_ID.matches(id) || id == sessionId || blockedByWork()) return
        closeRun()
        show(id, sessions?.find { it.id == id }?.title.orEmpty())
        publish()
        poll()
    }

    /** 模型和强度在下次发消息时生效，权限模式立即生效。 */
    fun configure(key: String, value: String) {
        when (key) {
            "model" -> if (models.orEmpty().any { it.value == value }) model = value else return
            "effort" -> if (value in EFFORTS) effort = value else return
            "mode" -> if (value in MODES) mode = value else return
            "jump" -> jump = value == "true"
            else -> return
        }
        preferences.setValue("codefish.claude.$key", value, if (key == "jump") "true" else "")
        val current = run
        if (current != null && key == "mode") control(current, "set_permission_mode") { put("mode", value) }
        if (current != null && (key == "model" || key == "effort")) {
            if (busy) restart = true else closeRun()
        }
        publish()
    }

    /** 回复授权或提问。只有用户在界面上点了才会走到这里。 */
    fun answer(raw: String) {
        val reply = parse(raw) ?: return
        val id = reply.text("id")
        val request = pending.remove(id) ?: return
        val current = run ?: return
        val allow = reply.text("allow") == "true"
        val answers = reply["answers"] as? JsonObject
        write(current, buildJsonObject {
            put("type", "control_response")
            putJsonObject("response") {
                put("subtype", "success")
                put("request_id", id)
                putJsonObject("response") {
                    put("behavior", if (allow) "allow" else "deny")
                    if (allow) put("updatedInput", if (answers == null) request.input else JsonObject(request.input + ("answers" to answers)))
                    else put("message", reply.text("feedback").ifBlank { "The user declined this in the IDE." })
                }
            }
        })
        LOG.info("Claude 请求已回复 tool=${request.ask.tool} allow=$allow session=$sessionId")
        publish()
    }

    /** 把当前会话交给 Claude 桌面端，交出去后这里只跟着看。 */
    fun openInApp() {
        if (blockedByWork()) return
        val id = sessionId
        val directory = project.basePath
        if (id.isEmpty() || directory == null) {
            notice = "Send a message first."
            publish()
            return
        }
        closeRun()
        scope.launch(Dispatchers.EDT) {
            val opened = withContext(Dispatchers.IO) {
                runCatching {
                    val binary = findClaude() ?: return@runCatching false
                    // 这个命令要求有终端，所以用伪终端启动
                    val process = PtyCommandLine(listOf(binary, "--desktop", "--resume", id)).withWorkDirectory(directory)
                        .withEnvironment(claudeEnvironment()).createProcess()
                    if (!process.waitFor(APP_WAIT_SECONDS, TimeUnit.SECONDS)) process.destroy()
                    true
                }.onFailure { LOG.warn("Claude 会话交给桌面端失败 session=$id", it) }.getOrDefault(false)
            }
            LOG.info("Claude 会话交给桌面端 session=$id opened=$opened")
            if (!opened) notice = "Could not open the Claude app."
            publish()
        }
    }

    /** 看过结果后清掉完成提示。 */
    fun seen() {
        if (outcome.isEmpty()) return
        outcome = ""
        publish()
    }

    /** 按名字找项目文件，供输入框里 @ 引用。空关键词给出已打开的文件。 */
    fun findFiles(query: String) {
        filesJob?.cancel()
        filesJob = scope.launch(Dispatchers.EDT) {
            files = projectFiles(project, query, MAX_FILES)
            freshFiles = true
            publish()
        }
    }

    /** 面板可见时每秒调用一次，跟进桌面端或终端正在写的会话。 */
    fun poll() {
        if (run != null || sessionId.isEmpty() || pollJob?.isActive == true) return
        val id = sessionId
        val from = offset
        pollJob = scope.launch(Dispatchers.EDT) {
            val (lines, end, status) = withContext(Dispatchers.IO) {
                val (lines, end) = readTranscript(id, from)
                Triple(lines, end, liveSessions()[id].orEmpty())
            }
            // 等待读盘时可能已切走，或用户刚发了新消息
            if (id != sessionId || run != null || (busy && live != "busy")) return@launch
            offset = end
            val first = from == 0L
            for (line in lines) accept(line)
            if (first) trimHistory()
            if (lines.isEmpty() && status == live && !first) return@launch
            if (status == "busy" && live != "busy") startWork()
            if (status != "busy" && live == "busy") finishWork("done")
            live = status
            publish()
        }
    }

    /** 列出当前项目最近的会话。 */
    fun loadSessions() {
        scope.launch(Dispatchers.EDT) {
            sessions = withContext(Dispatchers.IO) {
                val running = liveSessions()
                transcripts().listFiles { file -> file.extension == "jsonl" && SESSION_ID.matches(file.nameWithoutExtension) }.orEmpty()
                    .sortedByDescending(File::lastModified).take(MAX_SESSIONS)
                    .mapNotNull { file -> readTitle(file)?.let { ClaudeSessionInfo(file.nameWithoutExtension, it, file.lastModified(), running[file.nameWithoutExtension].orEmpty()) } }
            }
            freshSessions = true
            publish()
        }
    }

    override fun dispose() {
        listener = null
        run?.process?.destroy()
        run = null
    }

    private fun blockedByWork(): Boolean {
        if (!sending && (run == null || !busy)) return false
        notice = "Claude is still working. Stop it or wait for it to finish."
        publish()
        return true
    }

    private fun startWork() {
        if (!busy) since = System.currentTimeMillis()
        busy = true
        stopping = false
    }

    private fun finishWork(result: String) {
        busy = false
        streaming = -1
        outcome = if (stopping) "" else result
        stopping = false
        pending.clear()
        items.indices.filter { items[it].running }.forEach { replace(it, items[it].copy(running = false)) }
    }

    /** 换到另一个会话的空白起点。 */
    private fun show(id: String, name: String) {
        context = ""
        sessionId = id
        title = name
        items.clear()
        changed.clear()
        pending.clear()
        reset = true
        offset = 0
        streaming = -1
        busy = false
        outcome = ""
        notice = ""
        live = ""
    }

    /** 没有进程就启动一个，同时只启动一次。 */
    private suspend fun ensure(): Run? = starting.withLock {
        run?.let { return it }
        val directory = project.basePath ?: return null
        val id = sessionId
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val binary = findClaude() ?: return@runCatching null
                val command = mutableListOf(binary, "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose",
                    "--include-partial-messages", "--permission-prompt-tool", "stdio")
                if (id.isNotEmpty()) command += listOf("--resume", id)
                val fork = id.isNotEmpty() && id in liveSessions()
                if (fork) command += "--fork-session"
                if (model.isNotEmpty()) command += listOf("--model", model)
                if (effort.isNotEmpty()) command += listOf("--effort", effort)
                if (mode.isNotEmpty()) command += listOf("--permission-mode", if (mode == "default") "manual" else mode)
                val process = ProcessBuilder(command).directory(File(directory))
                process.environment().clear()
                process.environment().putAll(claudeEnvironment())
                Run(process.start()) to fork
            }.onFailure { LOG.warn("Claude 启动失败", it) }.getOrNull()
        }
        if (result == null) {
            notice = "Could not start Claude. Check that the claude command is installed."
            publish()
            return null
        }
        val (started, forked) = result
        if (forked) notice = "This session is open in the Claude app, so this continues in a copy."
        live = ""
        run = started
        listen(started)
        write(started, buildJsonObject {
            put("type", "control_request")
            put("request_id", INITIALIZE)
            putJsonObject("request") { put("subtype", "initialize") }
        })
        LOG.info("Claude 已启动 pid=${started.process.pid()} resume=${id.isNotEmpty()} fork=$forked")
        publish()
        started
    }

    /** 读写各用一个协程，写入严格按顺序。 */
    private fun listen(current: Run) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                current.process.outputStream.bufferedWriter().use { writer ->
                    for (line in current.outbox) {
                        writer.write(line)
                        writer.newLine()
                        writer.flush()
                    }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            runCatching { current.process.errorStream.bufferedReader().forEachLine { current.errors = (current.errors + "\n" + it).takeLast(MAX_ERROR) } }
        }
        scope.launch(Dispatchers.IO) {
            runCatching {
                current.process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val message = parse(line) ?: continue
                        withContext(Dispatchers.EDT) { if (run === current) receive(current, message) }
                    }
                }
            }
            withContext(Dispatchers.EDT) { exited(current) }
        }
    }

    /** 进程自己退出。任务没做完就提示原因。 */
    private fun exited(current: Run) {
        current.outbox.close()
        if (run !== current) return
        run = null
        skipTranscript()
        LOG.info("Claude 进程已退出 session=$sessionId busy=$busy")
        if (busy) {
            finishWork("failed")
            notice = current.errors.trim().ifEmpty { "Claude exited unexpectedly." }
        }
        publish()
    }

    private fun closeRun() {
        val current = run ?: return
        run = null
        restart = false
        current.outbox.close()
        current.process.destroy()
        skipTranscript()
    }

    /** 自己跑出来的内容已经在界面上，之后只读新增部分。 */
    private fun skipTranscript() {
        if (sessionId.isNotEmpty()) offset = File(transcripts(), "$sessionId.jsonl").length().coerceAtLeast(1)
    }

    private fun write(current: Run, message: JsonObject) {
        current.outbox.trySend(message.toString())
    }

    private fun control(current: Run, subtype: String, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
        write(current, buildJsonObject {
            put("type", "control_request")
            put("request_id", newId())
            putJsonObject("request") {
                put("subtype", subtype)
                body()
            }
        })
    }

    /** 处理进程发来的一条消息。 */
    private fun receive(current: Run, message: JsonObject) {
        when (message.text("type")) {
            "control_response" -> {
                val response = message["response"] as? JsonObject ?: return
                if (response.text("subtype") != "success") LOG.warn("Claude 设置未生效 id=${response.text("request_id")} error=${response.text("error")}")
                if (response.text("request_id") == INITIALIZE) (response["response"] as? JsonObject)?.let(::readCapabilities)
            }
            "control_request" -> requested(current, message)
            "control_cancel_request" -> pending.remove(message.text("request_id"))
            "system" -> when (message.text("subtype")) {
                "init" -> {
                    sessionId = message.text("session_id")
                    mode = message.text("permissionMode").ifEmpty { mode }
                }
                "session_title_changed" -> title = message.text("title").ifEmpty { title }
                "status" -> mode = message.text("permissionMode").ifEmpty { mode }
                else -> return
            }
            "stream_event" -> if (message.text("parent_tool_use_id").isEmpty()) stream(message["event"] as? JsonObject ?: return) else return
            "assistant", "user" -> accept(message)
            "result" -> {
                val failed = message.text("is_error") == "true" && !stopping
                LOG.info("Claude 任务结束 session=$sessionId subtype=${message.text("subtype")} failed=$failed")
                finishWork(if (failed) "failed" else "done")
                if (failed) notice = message.text("result").ifEmpty { "Claude stopped with an error." }.take(MAX_ERROR)
                if (restart) closeRun()
                loadSessions()
            }
            else -> return
        }
        publish()
    }

    /** 读取可用的模型、强度和命令。 */
    private fun readCapabilities(response: JsonObject) {
        models = response.list("models").mapNotNull { entry ->
            val value = entry.text("value").ifEmpty { return@mapNotNull null }
            if (entry.text("overflow") == "true") return@mapNotNull null
            ClaudeModel(value, entry.text("displayName"), entry.text("description"),
                (entry["supportedEffortLevels"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull })
        }
        commands = response.list("commands").map { ClaudeCommand(it.text("name"), it.text("description").take(MAX_DESCRIPTION)) }
        if (mode.isEmpty()) mode = response.text("current_permission_mode")
        freshLists = true
    }

    /** Claude 要用户授权或回答问题。其他类型的请求这里处理不了，直接回绝。 */
    private fun requested(current: Run, message: JsonObject) {
        val id = message.text("request_id")
        val request = message["request"] as? JsonObject ?: return
        if (request.text("subtype") != "can_use_tool") {
            write(current, buildJsonObject {
                put("type", "control_response")
                putJsonObject("response") {
                    put("subtype", "error")
                    put("request_id", id)
                    put("error", "Not supported by this client")
                }
            })
            return
        }
        val tool = request.text("tool_name")
        val input = request["input"] as? JsonObject ?: JsonObject(emptyMap())
        val questions = if (tool == "AskUserQuestion") input.list("questions").map { question ->
            ClaudeQuestion(question.text("question"), question.text("multiSelect") == "true",
                question.list("options").map { ClaudeOption(it.text("label"), it.text("description")) })
        } else emptyList()
        val detail = when {
            questions.isNotEmpty() -> ""
            input.text("plan").isNotEmpty() -> input.text("plan")
            input.text("command").isNotEmpty() -> input.text("command")
            else -> listOf(input.text("file_path"), changes(input, approval = true)).filter(String::isNotEmpty).joinToString("\n").ifEmpty { input.toString() }
        }
        pending[id] = Pending(ClaudeAsk(id, tool, detail, questions), input)
        LOG.info("Claude 等待确认 tool=$tool session=$sessionId")
    }

    /** 逐字输出先拼在一条回答里，完整消息到了再替换。 */
    private fun stream(event: JsonObject) {
        when (event.text("type")) {
            "message_start" -> startWork()
            "content_block_start" -> {
                streaming = -1
                if ((event["content_block"] as? JsonObject)?.text("type") == "text") streaming = add(ClaudeItem(newId(), "text"))
            }
            "content_block_delta" -> {
                val text = (event["delta"] as? JsonObject)?.text("text").orEmpty()
                if (streaming >= 0 && text.isNotEmpty()) replace(streaming, items[streaming].copy(text = items[streaming].text + text))
            }
        }
    }

    /** 处理一条对话消息，实时输出和会话记录的格式相同。 */
    private fun accept(message: JsonObject) {
        when (message.text("type")) {
            "custom-title" -> title = message.text("customTitle").ifEmpty { title }
            "ai-title" -> if (title.isEmpty()) title = message.text("aiTitle")
        }
        // 子任务和系统补充的内容不属于主对话
        if (message.text("isSidechain") == "true" || message.text("isMeta") == "true" || message.text("parent_tool_use_id").isNotEmpty()) return
        val body = message["message"] as? JsonObject ?: return
        val blocks = when (val content = body["content"]) {
            is JsonArray -> content.filterIsInstance<JsonObject>()
            is JsonPrimitive -> listOf(buildJsonObject {
                put("type", "text")
                put("text", content.contentOrNull.orEmpty())
            })
            else -> return
        }
        val assistant = message.text("type") == "assistant"
        for (block in blocks) when (block.text("type")) {
            "text" -> {
                val text = block.text("text")
                if (assistant) {
                    if (streaming >= 0) replace(streaming, items[streaming].copy(text = text)) else if (text.isNotBlank()) add(ClaudeItem(newId(), "text", text))
                    streaming = -1
                } else if (run == null) userText(text)?.let { add(ClaudeItem(newId(), "user", it)) }
            }
            "image" -> if (!assistant && run == null) add(ClaudeItem(newId(), "user", attachments = 1))
            "tool_use" -> {
                val input = block["input"] as? JsonObject ?: JsonObject(emptyMap())
                add(ClaudeItem(block.text("id"), "tool", changes(input), block.text("name"), target(input), running = true))
            }
            "tool_result" -> {
                val index = items.indexOfLast { it.id == block.text("tool_use_id") }
                if (index >= 0) {
                    val output = when (val content = block["content"]) {
                        is JsonPrimitive -> content.contentOrNull.orEmpty()
                        is JsonArray -> content.filterIsInstance<JsonObject>().joinToString("\n") { it.text("text") }
                        else -> ""
                    }
                    val item = items[index]
                    // 改文件的步骤保留改动内容，比返回的提示更有用
                    replace(index, item.copy(running = false, error = block.text("is_error") == "true", text = item.text.ifEmpty { output.take(MAX_OUTPUT) }))
                }
            }
        }
    }

    /** 去掉系统插入的内容，只留用户真正说的话。 */
    private fun userText(raw: String): String? {
        val command = COMMAND.find(raw)?.groupValues?.get(1)
        if (command != null) return "$command ${COMMAND_ARGS.find(raw)?.groupValues?.get(1).orEmpty()}".trim()
        return raw.replace(REMINDER, "").trim().takeUnless { it.isEmpty() || it.startsWith("<") || it.startsWith("[SYSTEM NOTIFICATION") }
    }

    /** 工具调用的一行说明。 */
    private fun target(input: JsonObject): String {
        val file = input.text("file_path").ifEmpty { input.text("notebook_path") }
        if (file.isNotEmpty()) return file.removePrefix(project.basePath.orEmpty() + "/")
        return TARGET_KEYS.firstNotNullOfOrNull { key -> input.text(key).takeIf(String::isNotEmpty) }.orEmpty().lineSequence().first().take(MAX_TARGET)
    }

    /** 把改文件的参数写成增删行。 */
    private fun changes(input: JsonObject, approval: Boolean = false): String {
        val before = input.text("old_string")
        val after = input.text("new_string").ifEmpty { input.text("content") }
        if (input.text("file_path").isEmpty() || before.isEmpty() && after.isEmpty()) return ""
        val patch = (before.takeIf(String::isNotEmpty)?.lines().orEmpty().map { "- $it" } + after.takeIf(String::isNotEmpty)?.lines().orEmpty().map { "+ $it" })
            .joinToString("\n")
        // 审批前必须展示全部待写入内容，历史里超出预算的部分显式标记。
        return if (approval || patch.length <= MAX_OUTPUT) patch else patch.take(MAX_OUTPUT) + "\n… truncated"
    }

    private fun add(item: ClaudeItem): Int {
        items += item
        changed += items.lastIndex
        return items.lastIndex
    }

    private fun replace(index: Int, item: ClaudeItem) {
        if (index !in items.indices || items[index] == item) return
        items[index] = item
        changed += index
    }

    /** 长会话只展示最近一段。 */
    private fun trimHistory() {
        if (items.size > MAX_ITEMS) items.subList(0, items.size - MAX_ITEMS).clear()
        reset = true
    }

    /** 合并短时间内的多次变化再发给页面。 */
    private fun publish() {
        if (flushJob?.isActive == true) return
        flushJob = scope.launch(Dispatchers.EDT) {
            delay(FLUSH_MILLIS.milliseconds)
            flush()
        }
    }

    private fun flush() {
        val render = listener ?: return
        val indices = if (reset) items.indices.toList() else changed.filter { it in items.indices }
        val view = ClaudeView(
            reset, items.size, indices.map { ClaudeChange(it, items[it]) }, sessionId, title, busy, since, outcome, notice, live,
            model, effort, mode, jump, pending.values.firstOrNull()?.ask, context, accepted, sending,
            models.takeIf { freshLists }, commands.takeIf { freshLists }, sessions.takeIf { freshSessions }, files.takeIf { freshFiles },
        )
        reset = false
        changed.clear()
        freshLists = false
        freshSessions = false
        freshFiles = false
        // flush 在协程里执行，先清掉标记，渲染时的新变化才能再次排上
        flushJob = null
        render(JSON.encodeToString(view))
    }

    private fun newId() = "i${++nextItem}"

    /** 桌面端和终端启动时带的标记会影响新进程，去掉它们。 */
    private fun claudeEnvironment(): Map<String, String> = EnvironmentUtil.getEnvironmentMap() - HOST_VARIABLES

    /** IDE 从程序坞启动时 PATH 不全，用登录 shell 的 PATH 找命令。 */
    private fun findClaude(): String? {
        val home = System.getProperty("user.home")
        val folders = claudeEnvironment()["PATH"].orEmpty().split(File.pathSeparator) + listOf("$home/.local/bin", "/opt/homebrew/bin", "/usr/local/bin")
        return folders.filter(String::isNotEmpty).map { File(it, "claude") }.firstOrNull(File::canExecute)?.path
    }

    private fun claudeHome() = File(System.getProperty("user.home"), ".claude")

    /** Claude 按项目路径存会话，非字母数字的字符都换成短横线。 */
    private fun transcripts() = File(claudeHome(), "projects/" + project.basePath.orEmpty().replace(NOT_WORD, "-"))

    /** 正被其他 Claude 进程占用的会话及其状态。 */
    private fun liveSessions(): Map<String, String> = buildMap {
        val own = run?.process?.pid()
        for (file in File(claudeHome(), "sessions").listFiles { file -> file.extension == "json" }.orEmpty()) {
            val entry = runCatching { parse(file.readText()) }.getOrNull() ?: continue
            val pid = entry.text("pid").toLongOrNull() ?: continue
            if (pid == own || ProcessHandle.of(pid).map { !it.isAlive }.orElse(true)) continue
            put(entry.text("sessionId"), entry.text("status").ifEmpty { "idle" })
        }
    }

    /** 从上次的位置往后读会话记录，首次只读末尾一段。 */
    private fun readTranscript(id: String, from: Long): Pair<List<JsonObject>, Long> {
        val file = File(transcripts(), "$id.jsonl")
        if (!file.isFile) return emptyList<JsonObject>() to from
        val start = if (from == 0L) (file.length() - MAX_TRANSCRIPT).coerceAtLeast(0) else from
        val size = (file.length() - start).coerceAtMost(MAX_TRANSCRIPT)
        if (size <= 0) return emptyList<JsonObject>() to from
        val bytes = ByteArray(size.toInt())
        RandomAccessFile(file, "r").use {
            it.seek(start)
            it.readFully(bytes)
        }
        // 最后一行可能还没写完，留到下次
        val end = bytes.lastIndexOf('\n'.code.toByte()) + 1
        val lines = String(bytes, 0, end).lineSequence().drop(if (from == 0L && start > 0) 1 else 0)
            .filter { MESSAGE_MARKS.any(it::contains) }.mapNotNull(::parse).filter { it.text("type") in MESSAGE_TYPES }.toList()
        return lines to (start + end).coerceAtLeast(1)
    }

    /** 会话标题，没有标题时用第一句话。没有内容的会话返回 null。 */
    private fun readTitle(file: File): String? = runCatching {
        RandomAccessFile(file, "r").use { input ->
            fun part(start: Long): String {
                input.seek(start)
                return ByteArray((input.length() - start).coerceIn(0, TITLE_SCAN).toInt()).also(input::readFully).decodeToString()
            }
            val named = TITLE.findAll(part((input.length() - TITLE_SCAN).coerceAtLeast(0))).lastOrNull()?.groupValues?.get(1)
            if (named != null) JSON.decodeFromString<String>("\"$named\"")
            else part(0).lineSequence().filter { "\"type\":\"user\"" in it }.mapNotNull(::parse).filter { it.text("isMeta") != "true" }
                .mapNotNull { (it["message"] as? JsonObject)?.text("content")?.let(::userText) }.firstOrNull()?.lineSequence()?.first()?.take(TITLE_LENGTH)
        }
    }.getOrNull()

    private fun parse(text: String): JsonObject? = runCatching { JSON.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.list(key: String): List<JsonObject> = (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private companion object {
        val LOG = Logger.getInstance(ClaudeStore::class.java)
        val JSON = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        const val INITIALIZE = "initialize"
        const val FLUSH_MILLIS = 80L
        const val APP_WAIT_SECONDS = 20L
        const val MAX_ITEMS = 200
        const val MAX_SESSIONS = 25
        const val MAX_FILES = 12
        const val MAX_OUTPUT = 4_000
        const val MAX_ERROR = 500
        const val MAX_TARGET = 160
        const val MAX_DESCRIPTION = 120
        const val TITLE_LENGTH = 40
        const val TITLE_SCAN = 65_536L
        const val MAX_TRANSCRIPT = 3_000_000L
        // 不提供跳过所有授权的模式
        val MODES = setOf("default", "acceptEdits", "plan", "auto")
        val EFFORTS = setOf("low", "medium", "high", "xhigh", "max")
        val HOST_VARIABLES = setOf("CLAUDECODE", "CLAUDE_CODE_ENTRYPOINT", "CLAUDE_CODE_SESSION_ID")
        val TARGET_KEYS = listOf("command", "pattern", "query", "url", "skill", "description", "subject", "prompt")
        val MESSAGE_TYPES = setOf("user", "assistant", "custom-title", "ai-title")
        val MESSAGE_MARKS = MESSAGE_TYPES.map { "\"type\":\"$it\"" }
        val SESSION_ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val NOT_WORD = Regex("[^A-Za-z0-9]")
        val REMINDER = Regex("<system-reminder>.*?</system-reminder>", RegexOption.DOT_MATCHES_ALL)
        val COMMAND = Regex("<command-name>(.*?)</command-name>")
        val COMMAND_ARGS = Regex("<command-args>(.*?)</command-args>", RegexOption.DOT_MATCHES_ALL)
        val TITLE = Regex(""""(?:customTitle|aiTitle)":"((?:[^"\\]|\\.)*)"""")
    }
}

/** 只处理对话里用户主动粘贴的截图。两端都使用内联图片，不落盘。 */
private fun imageSource(image: String): JsonObject {
    val type = image.substringBefore(';').removePrefix("data:")
    require(type == "image/png" || type == "image/jpeg")
    val data = image.substringAfter(";base64,", "")
    require(data.isNotEmpty() && image.startsWith("data:$type;base64,"))
    return buildJsonObject { put("type", "base64"); put("media_type", type); put("data", data) }
}

/** 文件链接只允许打开项目内真实文件，两个面板共用相同的路径校验。 */
private suspend fun openProjectFile(project: Project, link: String) = withContext(Dispatchers.IO) {
    val line = Regex("""(?:#L|:)(\d+)(?:C\d+|:\d+|-L?\d+)?$""").find(link)
    val path = if (line == null) link else link.take(line.range.first)
    val root = File(checkNotNull(project.basePath)).canonicalFile
    val file = root.resolve(path).canonicalFile
    check(file.toPath().startsWith(root.toPath()) && file.isFile) { "File not found in this project." }
    val virtual = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)
        ?: error("Cannot open this file in GoLand.")
    val number = line?.groupValues?.get(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
    withContext(Dispatchers.EDT) {
        if (!project.isDisposed) com.intellij.openapi.fileEditor.OpenFileDescriptor(project, virtual, number - 1, 0).navigate(true)
    }
}

/** 只有用户主动添加上下文才读取选区，排除项目之外的文件。 */
private fun editorContext(project: Project): String? {
    val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return null
    val file = editor.virtualFile ?: return null
    val root = project.guessProjectDir() ?: return null
    val path = VfsUtilCore.getRelativePath(file, root) ?: return null
    val selection = editor.selectionModel
    val line = editor.document.getLineNumber(selection.selectionStart) + 1
    // 与 Codex 既有的单次选区预算一致，在复制文本之前检查。
    check(selection.selectionEnd - selection.selectionStart <= 12_000) { "Choose a shorter selection." }
    val text = selection.selectedText.orEmpty()
    return "$path:$line" + if (text.isEmpty()) "" else "\n$text"
}

/** 两个对话面板共用项目文件索引，空关键词只返回已打开的文件。 */
private suspend fun projectFiles(project: Project, query: String, limit: Int): List<String> = readAction {
    val root = project.guessProjectDir() ?: return@readAction emptyList()
    val result = mutableListOf<String>()
    fun path(file: com.intellij.openapi.vfs.VirtualFile) = VfsUtilCore.getRelativePath(file, root)
    if (query.isEmpty()) FileEditorManager.getInstance(project).openFiles.mapNotNullTo(result) { path(it) }
    else ProjectFileIndex.getInstance(project).iterateContent { file ->
        if (!file.isDirectory) path(file)?.takeIf { it.contains(query, ignoreCase = true) }?.let(result::add)
        result.size < limit
    }
    result.take(limit)
}

/** Codex 协议的标量、对象和数组读取，忽略未来版本添加的字段。 */
private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.obj(key: String) = get(key) as? JsonObject
private fun JsonObject.rows(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
private fun JsonObject.strings(key: String) = (get(key) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

/** 本机 Codex 的标准输入输出连接。单个消费者串行发请求，独立读管道避免流式通知阻塞响应。 */
private class CodexConnection(val process: Process) {
    private val writer = process.outputStream.bufferedWriter(Charsets.UTF_8)
    private var serial = 0
    @Volatile private var pending: Pair<String, CompletableDeferred<JsonObject>>? = null

    /** 请求响应直接唤醒调用方，通知和审批由项目服务按顺序处理。 */
    fun listen(receive: (JsonObject?) -> Unit) {
        try {
            process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val frame = Json.parseToJsonElement(line) as? JsonObject ?: continue
                    if ("method" in frame) receive(frame)
                    else pending?.takeIf { it.first == frame.text("id") }?.second?.complete(frame)
                }
            }
        } catch (_: Exception) {
            // 不把含有用户内容的协议原文写进日志。
        } finally {
            pending?.second?.completeExceptionally(IllegalStateException("Codex disconnected"))
            receive(null)
        }
    }

    /** 每帧一行，不经过 shell。 */
    fun write(frame: JsonObject) {
        writer.write(frame.toString())
        writer.newLine()
        writer.flush()
    }

    /** 超时不重放可能已被服务端接收的消息。 */
    suspend fun call(method: String, params: JsonObject = buildJsonObject {}): JsonObject {
        val id = ++serial
        val answer = CompletableDeferred<JsonObject>()
        pending = id.toString() to answer
        try {
            write(buildJsonObject { put("id", id); put("method", method); put("params", params) })
            val reply = withTimeoutOrNull(RPC_TIMEOUT_MS) { answer.await() }
                ?: error("$method timed out. Refresh before retrying.")
            reply.obj("error")?.let { error("$method · " + it.text("message").take(500)) }
            return reply.obj("result") ?: buildJsonObject {}
        } finally { pending = null }
    }

    /** 先由 app-server 刷盘退出，超时只结束本插件的子进程。 */
    fun close() {
        try { writer.close() } catch (_: java.io.IOException) { /* 子进程已关闭管道。 */ }
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroy()
    }

    companion object {
        // 包含本机 MCP 冷启动时间。
        private const val RPC_TIMEOUT_MS = 60_000L
    }
}

/** 复用本机 Codex 的登录、项目配置和原始会话。浏览时不占用写锁。 */
@Service(Service.Level.PROJECT)
internal class CodexStore(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val cwd = project.basePath.orEmpty()
    private val json = Json { encodeDefaults = true }
    private val actions = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    @Volatile private var connection: CodexConnection? = null
    @Volatile private var render: ((String) -> Unit)? = null
    @Volatile private var opened = false
    @Volatile private var polling = false
    private var home = ""
    private var thread = ""
    private var turn = ""
    private var nextPage = ""
    private var previous = ""
    private var latest = ""
    private var forwardCursor = ""
    private var stamp = ""
    private var nextList = 0L
    private var watched = false
    private var externalRunning = false
    private var flush: Job? = null
    private val fields = linkedMapOf<String, JsonElement>()
    private val changes = linkedMapOf<String, JsonElement>()
    private val items = linkedMapOf<String, ClaudeItem>()
    private val dirty = linkedSetOf<String>()
    private val threads = linkedMapOf<String, JsonObject>()
    private val requests = linkedMapOf<String, JsonObject>()
    private var models = emptyList<ClaudeModel>()
    private var skills = emptyList<JsonObject>()
    private var queue = emptyList<JsonObject>()

    init {
        // 进程、游标和面板状态只由此协程修改，磁盘和管道操作不占 EDT。
        scope.launch(Dispatchers.IO) {
            for (action in actions) {
                try {
                    action()
                } catch (e: Exception) {
                    coroutineContext.ensureActive()
                    LOG.warn("Codex 操作失败 thread=$thread turn=$turn type=${e.javaClass.simpleName}")
                    field("notice", e.message?.take(600) ?: "Codex connection failed")
                    field("loading", false); field("sending", false)
                    publish()
                }
            }
        }
    }

    /** JCEF 重建时重放状态，不重复提交。 */
    fun attach(listener: (String) -> Unit) {
        render = listener
        actions.trySend { if (opened) publish(reset = true) }
    }

    /** 隐藏阅读器时保留任务及未决审批。 */
    fun detach() { render = null }

    /** 可见时按已有心跳检查进度，慢请求不累积。 */
    fun poll() {
        if (!opened || polling) return
        polling = true
        actions.trySend {
            try {
                if (connection != null && turn.isEmpty()) {
                    if (System.currentTimeMillis() >= nextList) listThreads()
                    if (thread.isNotEmpty()) sync()
                }
            } finally { polling = false }
        }
    }

    /** 页面只能操作当前项目会话，不接受命令行、任意路径或 RPC 方法。 */
    fun action(type: String, expected: String, value: String, keys: List<String>, images: List<String>) {
        actions.trySend {
            if (type != "codexOpen" && (!opened || expected != thread)) return@trySend
            when (type) {
                "codexOpen" -> open()
                "codexSeen" -> field("outcome", "")
                "codexFile" -> openProjectFile(project, value)
                "codexFiles" -> field("files", projectFiles(project, value.take(500), FILE_LIMIT))
                "codexContext" -> if (value == "remove") field("context", "") else editorContext()
                "codexCopy" -> items[value]?.let { row ->
                    withContext(Dispatchers.EDT) { CopyPasteManager.getInstance().setContents(StringSelection(row.text)) }
                }
                "codexApp" -> if (thread.isNotEmpty()) {
                    LOG.info("Codex 打开桌面端 thread=$thread")
                    java.awt.Desktop.getDesktop().browse(java.net.URI("codex://threads/$thread"))
                }
                "codexMore" -> if (nextPage.isNotEmpty()) listThreads(nextPage)
                "codexOlder" -> if (previous.isNotEmpty()) page(older = true)
                "codexNew", "codexSelect" -> if (turn.isEmpty()) select(if (type == "codexNew") "" else value)
                "codexSend" -> submit(value.trim(), keys, images)
                "codexStop" -> if (turn.isNotEmpty()) {
                    server().call("turn/interrupt", buildJsonObject { put("threadId", thread); put("turnId", turn) })
                    LOG.info("Codex 请求停止 thread=$thread turn=$turn")
                }
                "codexAnswer" -> answer(json.parseToJsonElement(value) as JsonObject)
                "codexCancelQueue" -> if (queue.any { it.text("id") == value }) {
                    server().call("thread/queue/delete", buildJsonObject { put("threadId", thread); put("queuedSubmissionId", value) })
                    readQueue()
                }
                "codexRename" -> if (thread.isNotEmpty() && value.isNotBlank()) {
                    server().call("thread/name/set", buildJsonObject { put("threadId", thread); put("name", value.trim()) })
                    field("title", value.trim())
                    listThreads()
                }
            }
            publish()
        }
    }

    /** 优先用桌面应用配套 CLI，继承用户环境，不读取凭证。 */
    private suspend fun server(): CodexConnection {
        connection?.let { return it }
        check(cwd.isNotBlank()) { "Open a local project first." }
        val env = EnvironmentUtil.getEnvironmentMap()
        val paths = listOf("/Applications/ChatGPT.app/Contents/Resources/codex-cli/bin", "/Applications/Codex.app/Contents/Resources") +
            env["PATH"].orEmpty().split(File.pathSeparator) + listOf(System.getProperty("user.home") + "/.local/bin", "/opt/homebrew/bin", "/usr/local/bin")
        val binary = paths.filter { File(it).isAbsolute }.map { File(it, "codex") }.firstOrNull { it.isFile && it.canExecute() }
            ?: error("Install the Codex CLI or desktop app, then reopen Codex.")
        val builder = ProcessBuilder(binary.path, "app-server", "--stdio").directory(File(cwd)).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply { clear(); putAll(env); remove("CODEX_THREAD_ID") }
        val client = CodexConnection(builder.start())
        connection = client
        scope.launch(Dispatchers.IO) {
            client.listen { frame ->
                actions.trySend {
                    if (client !== connection) return@trySend
                    if (frame != null) event(frame) else {
                        release()
                        field("notice", "Codex disconnected. Refresh before continuing.")
                        field("ready", false)
                        publish()
                    }
                }
            }
        }
        try {
            home = client.call("initialize", buildJsonObject {
                putJsonObject("clientInfo") { put("name", "codefish"); put("title", "CodeFish"); put("version", "2.2.0") }
                putJsonObject("capabilities") { put("experimentalApi", true) }
            }).text("codexHome")
            client.write(buildJsonObject { put("method", "initialized"); putJsonObject("params") {} })
            LOG.info("Codex 已连接 pid=${client.process.pid()} project=${project.name}")
            return client
        } catch (e: Exception) {
            release()
            throw e
        }
    }


    /** 打开时取真实模型和技能，首条消息发出前不创建会话。 */
    private suspend fun open() {
        opened = true
        field("notice", ""); field("project", project.name)
        publish()
        val client = server()
        listThreads()
        if (thread.isNotEmpty() && turn.isEmpty()) sync(force = true)
        if (models.isEmpty()) {
            val config = client.call("config/read", buildJsonObject { put("cwd", cwd) }).obj("config")
            val available = client.call("model/list").rows("data").filter { it.text("hidden") != "true" }
            models = available.map { ClaudeModel(it.text("model"), it.text("displayName"), it.text("description"),
                it.rows("supportedReasoningEfforts").map { entry -> entry.text("reasoningEffort") }) }
            field("models", models)
            field("defaultModel", config?.text("model").orEmpty().ifEmpty { available.find { it.text("isDefault") == "true" }?.text("model").orEmpty() })
            field("defaultEffort", config?.text("model_reasoning_effort").orEmpty())
            field("efforts", available.associate { it.text("model") to it.text("defaultReasoningEffort") })
        }
        field("ready", true)
        publish()
        if (skills.isEmpty()) {
            skills = client.call("skills/list", buildJsonObject { put("cwds", JsonArray(listOf(JsonPrimitive(cwd)))) })
                .rows("data").flatMap { it.rows("skills") }.filter { it.text("enabled") == "true" }.distinctBy { it.text("name") }
            field("skills", skills.map { ClaudeCommand(it.text("name"), it.text("description").take(120)) })
        }
    }

    /** 只查当前账号和目录。首页刷新保留已翻过的页。 */
    private suspend fun listThreads(cursor: String = "") {
        nextList = System.currentTimeMillis() + LIST_INTERVAL_MS
        val response = server().call("thread/list", buildJsonObject {
            put("cwd", cwd); put("currentAccountOnly", true); put("useStateDbOnly", true)
            put("sortKey", "updated_at"); put("limit", PAGE_SIZE)
            if (cursor.isNotEmpty()) put("cursor", cursor)
        })
        val entries = response.rows("data").filter { it.text("cwd") == cwd && THREAD_ID.matches(it.text("id")) }
        val retainPages = cursor.isEmpty() && threads.size > PAGE_SIZE
        if (cursor.isEmpty() && !retainPages) threads.keys.removeAll { it != thread }
        entries.forEach { threads[it.text("id")] = it }
        if (!retainPages) nextPage = response.text("nextCursor")
        field("more", nextPage.isNotEmpty())
        field("sessions", threads.values.sortedByDescending { it.text("updatedAt").toLongOrNull() }.map {
            val id = it.text("id")
            ClaudeSessionInfo(id, title(it), (it.text("updatedAt").toLongOrNull() ?: 0) * 1000, if (locked(id)) "open" else "")
        })
        threads[thread]?.let { field("title", title(it)) }
        publish()
    }

    /** 未命名线程显示第一条用户消息。 */
    private fun title(row: JsonObject) = row.text("name").ifBlank { row.text("preview").take(100).ifBlank { "New chat" } }

    /** 只观察 Codex 自己维护的写锁，实际互斥由 thread/resume 执行。 */
    private fun locked(id: String) = home.isNotEmpty() && File(home, "thread-writer-locks/$id.lock").isFile

    /** 切换时清空旧消息和游标。 */
    private suspend fun select(id: String) {
        if (id.isNotEmpty() && id !in threads) return
        thread = id
        items.clear(); dirty.clear()
        latest = ""; previous = ""; stamp = ""; watched = false; externalRunning = false
        queue = emptyList()
        field("context", ""); field("thread", id); field("title", threads[id]?.let(::title).orEmpty())
        field("model", threads[id]?.text("model").orEmpty()); field("effort", threads[id]?.text("reasoningEffort").orEmpty())
        field("external", false); field("externalRunning", false); field("older", false); field("outcome", ""); field("notice", "")
        field("plan", ""); field("diff", ""); field("usage", ""); field("queued", emptyList<ClaudeCommand>())
        field("loading", id.isNotEmpty())
        publish(reset = true)
        LOG.info("Codex 选择会话 thread=$id")
        if (id.isNotEmpty()) sync(force = true)
    }

    /** 另一进程里的运行状态在本连接可能是 notLoaded。观察落盘变化，有变化才增量读取。 */
    private suspend fun sync(force: Boolean = false) {
        val row = threads[thread] ?: return
        val file = File(row.text("path"))
        val active = locked(thread)
        val key = "${file.lastModified()}/${file.length()}/${row.text("updatedAt")}/$active"
        if (!force && stamp == key) return
        page()
        // 桌面端在空闲时仍可能持锁。其他进程看运行中的轮次会得到 interrupted，且 completedAt 为空。
        val last = if (active || watched) server().call("thread/turns/list", buildJsonObject {
            put("threadId", thread); put("limit", 1); put("itemsView", "notLoaded")
        }).rows("data").firstOrNull() else null
        val running = active && last != null && last.text("completedAt").isEmpty() && last.text("status") in setOf("inProgress", "interrupted")
        if (externalRunning && !running) field("outcome", if (last?.text("status") == "completed") "done" else "failed")
        if (active != watched || running != externalRunning) LOG.info("Codex 外部写入状态 thread=$thread locked=$active running=$running")
        watched = active
        externalRunning = running
        field("external", active); field("externalRunning", running); field("loading", false)
        if (force || queue.isNotEmpty() || !running) readQueue()
        stamp = key
        publish()
    }

    /** 首屏按时间倒序取一页。刷新只读最新几项，跨页才用上一次的反向游标补齐中间消息。 */
    private suspend fun page(older: Boolean = false) {
        val incremental = !older && latest.isNotEmpty()
        val response = historyPage(if (older) previous else "", "desc", if (incremental) TAIL_SIZE else PAGE_SIZE)
        val entries = response.rows("data")
        if (incremental && entries.size == TAIL_SIZE && entries.none { it.obj("item")?.text("id") == latest }) {
            // item 锚点只能在单个 turn 内用，跨轮跟随必须使用服务端返回的 backwardsCursor。
            var cursor = forwardCursor
            while (cursor.isNotEmpty()) {
                val part = historyPage(cursor, "asc", PAGE_SIZE)
                part.rows("data").mapNotNull { it.obj("item")?.let(::display) }.forEach(::update)
                cursor = part.text("nextCursor")
            }
        }
        val batch = entries.asReversed().mapNotNull { it.obj("item")?.let(::display) }
        if (older) {
            val saved = items.toMap()
            items.clear()
            batch.forEach { items[it.id] = it }
            items.putAll(saved)
        } else {
            batch.forEach(::update)
            latest = entries.firstOrNull()?.obj("item")?.text("id").orEmpty()
            forwardCursor = response.text("backwardsCursor")
        }
        if (!incremental) previous = response.text("nextCursor")
        field("older", previous.isNotEmpty())
        publish(reset = older)
    }

    /** 仅通过 app-server 获取历史，不读取或改写会话数据库。 */
    private suspend fun historyPage(cursor: String, direction: String, count: Int) = server().call("thread/items/list", buildJsonObject {
        put("threadId", thread); put("limit", count); put("sortDirection", direction)
        if (cursor.isNotEmpty()) put("cursor", cursor)
        putJsonObject("deferOutput") { put("mcpToolCall", true) }
    })

    /** 队列由 Codex 持久化，用户可在任一端继续处理。 */
    private suspend fun readQueue() {
        queue = server().call("thread/queue/list", buildJsonObject { put("threadId", thread) }).rows("data")
        field("queued", queue.map { ClaudeCommand(it.text("id"), it.rows("input").joinToString(" ") { part -> part.text("text") }.take(160)) })
    }

    /** 用户主动选取上下文，切换会话后不沿用。 */
    private suspend fun editorContext() {
        val context = withContext(Dispatchers.EDT) { editorContext(project) }
        field("context", context.orEmpty())
        if (context == null) field("notice", "Select a file in this project first.")
        LOG.info("Codex 编辑器上下文 thread=$thread attached=${context != null}")
    }

    /** 本地运行中追加指令，其他端占用时只允许显式排队，不自动分叉或重复发消息。 */
    private suspend fun submit(prompt: String, keys: List<String>, images: List<String>) {
        if (prompt.isBlank() && images.isEmpty()) return
        val selected = models.find { it.value == keys.getOrNull(0) }
        val effort = keys.getOrNull(1)?.takeIf { selected?.efforts?.contains(it) == true }
        val plan = keys.getOrNull(2) == "plan"
        val access = keys.getOrNull(3)
        val intent = keys.getOrNull(4)
        val input = JsonArray(buildList {
            // Codex 接收图片 data URL，排队和即时追加沿用相同的输入格式。
            images.forEach { image -> add(buildJsonObject { put("type", "image"); put("url", image) }) }
            if (prompt.isNotBlank()) add(buildJsonObject { put("type", "text"); put("text", prompt); put("text_elements", JsonArray(emptyList())) })
            val names = prompt.split(Regex("\\s+")).filter { it.startsWith('$') }.map { it.drop(1) }.toSet()
            skills.filter { it.text("name") in names }.forEach {
                add(buildJsonObject { put("type", "skill"); put("name", it.text("name")); put("path", it.text("path")) })
            }
        })
        field("notice", ""); field("sending", true)
        publish()
        val client = server()
        val messageId = UUID.randomUUID().toString()
        if (intent == "queue" || intent == "steer") {
            check(thread.isNotEmpty()) { "Select a conversation first." }
            val steer = intent == "steer"
            check(if (steer) turn.isNotEmpty() else locked(thread) || turn.isNotEmpty()) { "Task finished. Send your message again to continue." }
            client.call(if (steer) "turn/steer" else "thread/queue/add", buildJsonObject {
                put("threadId", thread); put("input", input); put("clientUserMessageId", messageId)
                if (steer) put("expectedTurnId", turn)
            })
            field("accepted", messageId); field("sending", false); field("context", "")
            LOG.info("Codex 追加消息 thread=$thread turn=$turn intent=$intent")
            if (!steer) readQueue()
            return
        }
        check(turn.isEmpty() && (thread.isEmpty() || !locked(thread))) { "This chat is in use. Refresh or queue a follow-up." }
        val fresh = thread.isEmpty()
        check(intent != "dequeue" || (!fresh && queue.any { it.text("id") == prompt })) { "This message is no longer queued." }
        try {
            val start = client.call(if (fresh) "thread/start" else "thread/resume", buildJsonObject {
                if (fresh) {
                    put("cwd", cwd); put("threadSource", "user"); put("historyMode", "paginated")
                } else {
                    put("threadId", thread); put("excludeTurns", true)
                }
                if (access == "read-only" || access == "workspace-write") put("sandbox", access)
                if (selected != null) put("model", selected.value)
            })
            val row = checkNotNull(start.obj("thread"))
            val id = row.text("id")
            check(THREAD_ID.matches(id) && (fresh || thread == id) && start.text("cwd") == cwd) { "Codex returned a different thread or project." }
            thread = id
            threads[id] = row

            val model = selected?.value ?: start.text("model")
            val level = effort ?: start.text("reasoningEffort")
            field("model", model); field("effort", level)
            // 在外部窗口退出后，允许用户主动消费原队列，不把草稿再发一遍。
            val response = if (intent == "dequeue") {
                client.call("thread/queue/start", buildJsonObject { put("threadId", thread); put("queuedSubmissionId", prompt) })
            } else client.call("turn/start", buildJsonObject {
                put("threadId", thread); put("input", input); put("clientUserMessageId", messageId)
                if (effort != null) put("effort", effort)
                putJsonObject("collaborationMode") {
                    put("mode", if (plan) "plan" else "default")
                    putJsonObject("settings") {
                        put("model", model); put("developer_instructions", JsonNull)
                        if (level.isBlank()) put("reasoning_effort", JsonNull) else put("reasoning_effort", level)
                    }
                }
            })
            turn = checkNotNull(response.obj("turn")).text("id")
            field("thread", id)
            if (fresh) field("title", prompt.lineSequence().first().take(100).ifEmpty { "Image" })
            if (intent != "dequeue") field("accepted", messageId)
            field("sending", false); field("busy", true)
            field("since", System.currentTimeMillis()); field("outcome", ""); field("external", false); field("externalRunning", false)
            field("diff", ""); field("plan", ""); field("context", "")
            LOG.info("Codex 任务开始 thread=$thread turn=$turn new=$fresh model=$model plan=$plan")
        } catch (e: Exception) {
            if (fresh) thread = ""
            release()
            field("ready", false)
            throw e
        }
    }

    /** 只消费选中会话的可见事件。模型私有推理与原始 MCP 输出不转到页面。 */
    private suspend fun event(frame: JsonObject) {
        val method = frame.text("method")
        val p = frame.obj("params") ?: buildJsonObject {}
        if ("id" in frame) return request(frame, p)
        if (thread.isEmpty() || p.text("threadId") != thread) return
        val id = p.text("itemId")
        when (method) {
            "turn/started" -> turn = p.obj("turn")?.text("id") ?: turn
            "item/started", "item/completed" -> p.obj("item")?.let(::display)?.let {
                update(it)
                if (requests.isNotEmpty()) showRequest()
            }
            "item/agentMessage/delta", "item/plan/delta", "item/commandExecution/outputDelta" -> {
                val row = items[id] ?: return
                val text = row.text + p.text("delta")
                update(row.copy(text = if (row.kind == "tool") text.takeLast(OUTPUT_LIMIT) else text))
            }
            "turn/plan/updated" -> field("plan", p.rows("plan").joinToString("\n") {
                (when (it.text("status")) { "completed" -> "✓ "; "inProgress" -> "◉ "; else -> "○ " }) + it.text("step")
            })
            "turn/diff/updated" -> {
                val patch = p.text("diff")
                field("diff", if (patch.length > DIFF_LIMIT) patch.take(DIFF_LIMIT) + "\n… truncated" else patch)
            }
            "thread/tokenUsage/updated" -> p.obj("tokenUsage")?.let {
                val used = it.obj("last")?.text("totalTokens").orEmpty()
                val window = it.text("modelContextWindow")
                if (used.isNotEmpty() && window.isNotEmpty()) field("usage", "$used / $window tokens")
            }
            "thread/name/updated" -> field("title", p.text("threadName"))
            "thread/queue/changed" -> readQueue()
            "serverRequest/resolved" -> { requests.remove(p.text("requestId")); showRequest() }
            "error" -> if (p.text("willRetry") != "true") field("notice", p.obj("error")?.text("message").orEmpty())
            "turn/completed" -> {
                val result = p.obj("turn") ?: return
                if (turn != result.text("id")) return
                val status = result.text("status")
                LOG.info("Codex 任务结束 thread=$thread turn=$turn status=$status")
                field("outcome", if (status == "completed") "done" else "failed")
                if (status != "completed") field("notice", result.obj("error")?.text("message") ?: status)
                // 已明确排队的消息由原会话执行。队列为空就释放写锁，另一端可以接手。
                val queued = runCatching { readQueue(); queue.firstOrNull() }.getOrNull()
                if (queued != null && status == "completed") {
                    val next = runCatching { server().call("thread/queue/start", buildJsonObject {
                        put("threadId", thread); put("queuedSubmissionId", queued.text("id"))
                    }).obj("turn") }.getOrNull()
                    if (next != null) {
                        turn = next.text("id")
                        field("diff", ""); field("plan", "")
                        field("since", System.currentTimeMillis()); field("outcome", "")
                        readQueue()
                        publish()
                        return
                    }
                }
                release()
                publish()
                server()
                listThreads()
                sync(force = true)
                return
            }
            else -> return
        }
        // 合并 token 和工具输出，避免每个 token 都跨 JCEF 桥。
        if (flush == null) flush = scope.launch {
            delay(FLUSH_MS)
            actions.trySend { flush = null; publish() }
        }
    }

    /** 旧导入会话把工具调用和结果存成整条文本。仅对完整标记折叠，保留原始内容供展开。 */
    private fun agentMessage(id: String, text: String): ClaudeItem {
        if (text.startsWith("[external_agent_tool_")) {
            val first = text.substringBefore('\n')
            val kind = first.substringAfter("[external_agent_tool_").substringBefore(':').removeSuffix("]")
            val end = "[/external_agent_tool_$kind]"
            if ((kind == "call" || kind == "result") && first.endsWith("]") && text.trimEnd().endsWith(end)) {
                val name = first.substringAfter(": ", "").removeSuffix("]")
                val body = text.substringAfter('\n').substringBeforeLast(end).trimEnd()
                return ClaudeItem(id, "tool", body.take(OUTPUT_LIMIT), if (kind == "call") "Tool" else "Output",
                    name, error = name == "error")
            }
        }
        return ClaudeItem(id, "text", text)
    }

    /** 实时和历史共用同一套展示映射。 */
    private fun display(item: JsonObject): ClaudeItem? {
        val id = item.text("id")
        val status = item.text("status")
        return when (val type = item.text("type")) {
            "userMessage" -> ClaudeItem(id, "user", item.rows("content").joinToString("\n") {
                when (it.text("type")) { "text" -> it.text("text"); "skill", "image", "localImage" -> ""; else -> it.text("path").ifBlank { "[attachment]" } }
            }.trim(), attachments = item.rows("content").count { it.text("type") in setOf("image", "localImage") })
            "plan" -> ClaudeItem(id, "text", item.text("text"), "Plan")
            "agentMessage", "exitedReviewMode" -> agentMessage(id, item.text("text").ifEmpty { item.text("review") })
            "commandExecution" -> ClaudeItem(id, "tool", item.text("aggregatedOutput").takeLast(OUTPUT_LIMIT), "Command",
                item.text("command"), status == "inProgress", status == "failed" || status == "declined")
            "fileChange" -> {
                // 按文件分配当前工具的展示预算，隐藏超出部分时明确标注。
                var left = DIFF_LIMIT
                val files = item.rows("changes").map { change ->
                    val raw = change.text("diff")
                    // 新增和删除文件的协议内容是原文，更新文件才是统一 diff。
                    val prefix = when (change.obj("kind")?.text("type")) {
                        "add" -> "+"
                        "delete" -> "-"
                        else -> ""
                    }
                    val patch = if (prefix.isEmpty() || raw.isEmpty()) raw else raw.removeSuffix("\n").lineSequence().joinToString("\n") { prefix + it }
                    val shown = patch.take(left)
                    left -= shown.length
                    FilePatch(change.text("path").removePrefix("$cwd/"), shown + if (shown.length < patch.length) "\n… truncated" else "")
                }
                ClaudeItem(id, "tool", name = "Edited", target = files.joinToString { it.path },
                    running = status == "inProgress", error = status == "failed" || status == "declined", files = files)
            }
            "mcpToolCall", "dynamicToolCall", "collabAgentToolCall" -> ClaudeItem(id, "tool", item.obj("error")?.text("message").orEmpty(),
                item.text("server").ifBlank { "Tool" }, item.text("tool"), status == "inProgress", status == "failed")
            "webSearch", "imageView", "contextCompaction", "subAgentActivity" -> ClaudeItem(id, "tool", name = type,
                target = item.text("query") + item.text("path") + item.text("agentPath"))
            else -> null
        }
    }

    /** 未实现的请求明确拒绝。审批绑定原请求 ID，保留要求确认的具体命令和权限。 */
    private fun request(frame: JsonObject, p: JsonObject) {
        val method = frame.text("method")
        if (thread.isEmpty() || p.text("threadId") != thread || method !in REQUESTS) {
            connection?.write(buildJsonObject {
                put("id", frame.getValue("id"))
                putJsonObject("error") { put("code", -32601); put("message", "Unsupported request in CodeFish") }
            })
            LOG.info("Codex 跳过不支持的请求 thread=$thread method=$method")
            return
        }
        requests[frame.text("id")] = frame
        LOG.info("Codex 等待用户 thread=$thread turn=$turn method=$method")
        showRequest()
        publish()
    }

    /** 审批按到达顺序显示，防止后到的请求覆盖前一个。 */
    private fun showRequest() {
        val frame = requests.values.firstOrNull()
        val p = frame?.obj("params")
        if (frame == null || p == null) {
            field<ClaudeAsk?>("ask", null)
            return
        }
        val detail = listOf(p.text("command"), p.text("cwd"), p.text("reason"), p.text("grantRoot"),
            p.obj("permissions")?.toString(), p.obj("additionalPermissions")?.toString(), p.obj("networkApprovalContext")?.toString(),
            items[p.text("itemId")]?.text).filterNot { it.isNullOrBlank() }.joinToString("\n")
        val questions = p.rows("questions").map { q -> ClaudeQuestion(q.text("question"), false,
            q.rows("options").map { ClaudeOption(it.text("label"), it.text("description")) }) }
        field("ask", ClaudeAsk(frame.text("id"), frame.text("method").split('/')[1], detail, questions, items[p.text("itemId")]?.files.orEmpty()))
    }

    /** 只批准本次，不修改全局权限规则。 */
    private fun answer(response: JsonObject) {
        val id = response.text("id")
        val frame = requests[id] ?: return
        val p = frame.obj("params") ?: return
        val allow = response.text("allow") == "true"
        val result = buildJsonObject {
            when (frame.text("method")) {
                "item/tool/requestUserInput" -> putJsonObject("answers") {
                    if (allow) p.rows("questions").forEach { q ->
                        putJsonObject(q.text("id")) { put("answers", JsonArray(listOf(JsonPrimitive(response.obj("answers")?.text(q.text("question")).orEmpty())))) }
                    }
                }
                "item/permissions/requestApproval" -> {
                    put("permissions", if (allow) p.obj("permissions") ?: buildJsonObject {} else buildJsonObject {})
                    put("scope", "turn")
                }
                else -> put("decision", if (allow) "accept" else "decline")
            }
        }
        connection?.write(buildJsonObject { put("id", frame.getValue("id")); put("result", result) })
        requests.remove(id)
        LOG.info("Codex 已回复 thread=$thread request=$id allow=$allow")
        showRequest()
    }

    /** 关闭自己持有的连接，不结束外部任务。 */
    private fun release() {
        val old = connection
        connection = null
        turn = ""; stamp = ""; latest = ""
        requests.clear(); showRequest()
        field("busy", false); field("sending", false)
        old?.close()
    }

    /** 只传变化的字段。 */
    private inline fun <reified T> field(key: String, value: T) {
        val encoded = json.encodeToJsonElement(value)
        if (fields.put(key, encoded) != encoded) changes[key] = encoded
    }

    /** 同一项的增量和完成事件覆盖原行。 */
    private fun update(row: ClaudeItem) {
        if (items.put(row.id, row) != row) dirty.add(row.id)
    }

    /** 批量发送变更，翻页和重建页面时重放完整视图。 */
    private fun publish(reset: Boolean = false) {
        if (!reset && changes.isEmpty() && dirty.isEmpty()) return
        val listener = render
        if (listener != null) {
            val payload = buildJsonObject {
                (if (reset) fields else changes).forEach { (key, value) -> put(key, value) }
                put("reset", reset)
                put("updates", json.encodeToJsonElement(if (reset) items.values.toList() else dirty.mapNotNull { items[it] }))
            }.toString()
            scope.launch(Dispatchers.EDT) { if (render === listener) listener(payload) }
        }
        changes.clear(); dirty.clear()
    }

    /** 项目关闭时清理子进程和消息通道。 */
    override fun dispose() {
        render = null
        actions.close()
        connection?.process?.destroy()
    }

    companion object {
        private val LOG = Logger.getInstance(CodexStore::class.java)
        private val THREAD_ID = Regex("[a-fA-F0-9-]{36}")
        private val REQUESTS = setOf("item/commandExecution/requestApproval", "item/fileChange/requestApproval", "item/permissions/requestApproval", "item/tool/requestUserInput")
        // UI 分页、刷新和单次渲染预算，不影响服务端历史。
        private const val PAGE_SIZE = 40
        private const val TAIL_SIZE = 8
        private const val FILE_LIMIT = 12
        private const val OUTPUT_LIMIT = 24_000
        private const val DIFF_LIMIT = 120_000
        private const val LIST_INTERVAL_MS = 10_000L
        private const val FLUSH_MS = 80L
    }
}
