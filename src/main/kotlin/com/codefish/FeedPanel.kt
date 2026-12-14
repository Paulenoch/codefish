package com.codefish

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.icons.AllIcons
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.ui.JBColor
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.ui.jcef.utils.JBCefLocalRequestHandler
import com.intellij.ui.jcef.utils.JBCefStreamResourceHandler
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.network.CefRequest
import java.awt.datatransfer.StringSelection
import java.beans.PropertyChangeListener
import javax.swing.Timer
import javax.swing.UIManager

import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowType
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.EmptyIcon
import java.awt.BorderLayout
import java.awt.MouseInfo
import java.awt.Point
import java.awt.FlowLayout
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.AbstractAction
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import kotlinx.coroutines.Job

class CodeFishToolWindowFactory : ToolWindowFactory, DumbAware {
    /** 启动时就换好侧栏的名字和图标，不等面板打开。 */
    override fun init(toolWindow: ToolWindow) = dressToolWindow(toolWindow, service<CodeFishSettings>().state.disguise)

    /** 将推荐与搜索面板绑定到当前项目的 Tool Window 生命周期。 */
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val store = project.service<ReaderStore>()
        val panel = ReaderHost(project, store, toolWindow)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
        sizeReadingPane(toolWindow, panel)
        store.connect()
    }

    /** 首次展开时让右侧面板占约半宽，随后交给 IDE 正常拖动调整。 */
    private fun sizeReadingPane(toolWindow: ToolWindow, panel: JComponent) {
        val dock = toolWindow as? ToolWindowEx ?: return
        panel.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) {
                val window = SwingUtilities.getWindowAncestor(panel) ?: return
                if (!panel.isShowing || panel.width <= 0) return
                panel.removeComponentListener(this)
                SwingUtilities.invokeLater {
                    if (panel.isShowing && toolWindow.type == ToolWindowType.DOCKED) {
                        dock.stretchWidth(window.width / 2 - toolWindow.component.width)
                    }
                }
            }
        })
    }
}

/** 伪装时工具窗口显示为 Claude，关闭伪装后恢复原名。 */
private fun dressToolWindow(toolWindow: ToolWindow, disguise: Boolean) {
    toolWindow.stripeTitle = if (disguise) "Claude" else "CodeFish"
    toolWindow.setIcon(if (disguise) IconLoader.getIcon("/icons/claude.svg", CodeFishToolWindowFactory::class.java) else AllIcons.Actions.Preview)
}

/** 原生宿主只保留一个活动视图，JCEF 不可用时使用已有 Swing 阅读器。 */
private class ReaderHost(private val project: Project, private val store: ReaderStore, toolWindow: ToolWindow) : JPanel(BorderLayout()), Disposable {
    private var view: JComponent? = null
    private var nativePreference = store.state.value.options.nativeReader
    private var disguise = store.state.value.options.disguise
    private val observation: Job

    init {
        mount(nativePreference)
        observation = store.observe {
            if (disguise != it.options.disguise) {
                disguise = it.options.disguise
                dressToolWindow(toolWindow, disguise)
            }
            if (nativePreference != it.options.nativeReader) {
                nativePreference = it.options.nativeReader
                mount(nativePreference)
            }
        }
    }

    /** 同一个项目服务继续提供列表和详情；重挂组件不重建缓存。 */
    private fun mount(native: Boolean) {
        view?.let { old ->
            remove(old)
            Disposer.dispose(old as Disposable)
        }
        view = if (native) FeedPanel(project, store) else {
            try {
                WebReader.create(project, store) { if (!project.isDisposed && view is WebReader) mount(true) }
                    ?: FeedPanel(project, store)
            } catch (error: LinkageError) {
                LOG.info("CodeFish JCEF 模块不可用，使用 Swing", error)
                FeedPanel(project, store)
            } catch (error: RuntimeException) {
                LOG.warn("CodeFish JCEF 初始化失败，使用 Swing", error)
                FeedPanel(project, store)
            }
        }
        add(view, BorderLayout.CENTER)
        store.connect()
        revalidate()
        repaint()
    }

    /** 关闭工具窗内容时回收订阅和当前视图。 */
    override fun dispose() {
        observation.cancel()
        (view as? Disposable)?.let(Disposer::dispose)
        store.closePanel()
    }

    private companion object {
        val LOG = Logger.getInstance(ReaderHost::class.java)
    }
}

@Serializable
private data class WebAction(
    val version: Int, val id: Long, val page: String, val type: String,
    val session: Long? = null, val note: String? = null, val value: String? = null,
    val images: List<String> = emptyList(), val keys: List<String> = emptyList(), val number: Long? = null, val anchor: ViewAnchor? = null,
)

@Serializable
private data class WebPlatform(val id: String, val title: String, val enabled: Boolean, val moreComments: Boolean)

@Serializable
private data class WebCard(
    val id: String, val title: String, val author: String, val cover: Boolean, val summary: String?,
    val liked: String?, val comments: String?, val collected: String?, val visited: Boolean, val saved: Boolean,
)

@Serializable
private data class WebComment(
    val key: String, val author: String, val content: String, val liked: String?, val replyCount: Int?,
    val replyTo: String?, val replies: List<WebComment>, val moreReplies: Boolean, val pictures: Int,
)

@Serializable
private data class WebNote(
    val title: String, val author: String, val body: String, val liked: String, val images: Int,
    val comments: List<WebComment>, val loaded: Int, val total: String?, val moreComments: Boolean,
)

@Serializable
private data class WebHistory(val id: Long, val kind: BrowseKind, val query: String, val time: Long, val count: Int, val visited: Int)

@Serializable
private data class WebState(
    val version: Int, val revision: Long, val session: Long, val kind: BrowseKind, val query: String, val filter: String,
    val platforms: List<WebPlatform>, val platform: String, val connection: Connection, val depth: ReadingDepth, val layout: Layout,
    val dark: Boolean, val scale: Float, val autoImages: Boolean, val markdown: Boolean, val imageRevision: Long,
    val cards: List<WebCard>, val reading: Boolean, val selected: String?, val position: Int, val visited: Int,
    val note: WebNote?, val saved: Boolean, val showComments: Boolean,
    val listStatus: String, val listFailed: Boolean, val listRequest: Long?,
    val noteStatus: String, val noteFailed: Boolean, val noteRequest: Long?,
    val commentsStatus: String, val commentsRequest: Long?, val repliesKey: String?, val repliesStatus: String,
    val summary: String?, val continueSummaries: Boolean,
    val history: List<WebHistory>, val listAnchor: ViewAnchor, val noteAnchor: ViewAnchor, val disguise: Boolean,
)

/** 工作画面用到的已打开文件，只发给面板内的本地页面。line 是光标行，start 是 lines 第一行的行号。 */
@Serializable
private data class WebWork(val file: String, val line: Int, val sources: List<WebSource>)

@Serializable
private data class WebSource(val file: String, val start: Int, val lines: List<String>)

@Serializable
private data class WebImage(val session: Long, val note: String?, val key: String, val data: String?, val revision: Long)

private class WebReader(
    private val project: Project, private val store: ReaderStore, private val browser: JBCefBrowser,
    private val resources: Map<String, ByteArray>, onFailed: () -> Unit,
) : JPanel(BorderLayout()), Disposable {
    private val query = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val client = browser.jbCefClient
    private val cef = browser.cefBrowser
    private val imageJobs = mutableMapOf<String, Job>()
    // 只保留已校验的缩略图字节。JCEF 请求线程与 EDT 共用，访问键不带 CDN 地址或登录参数。
    private val thumbnails = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, ByteArray>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>) = size > ReaderDiskCache.PREVIEW_LIMIT
    })
    private var disposed = false
    private var ready = false
    private var revision = 0L
    private var lastAction = 0L
    @Volatile private var page = ""
    private var current = store.state.value
    private var shownNote: String? = null
    private var mediaWanted = false
    private val timeout = Timer(15_000) { if (!ready && isShowing) onFailed() }.apply { isRepeats = false }
    // 切换列表、加载态和正文时 JCEF 偶尔漏画整屏，稍后补一次完整重绘
    private val redraw = Timer(250) { if (!disposed) cef.invalidate() }.apply { isRepeats = false }
    private var shownView = ""
    private var workKey = ""
    private val claude = project.service<ClaudeStore>()
    private val codex = project.service<CodexStore>()
    private var covered = false
    private var lastInside = System.currentTimeMillis()
    private val watcher = Timer(1_000) { watch() }
    private val observation: Job
    private val themeListener = PropertyChangeListener {
        SwingUtilities.invokeLater { if (!disposed && ready) publish() }
    }

    init {
        val handler = object : JBCefLocalRequestHandler("https", HOST) {
            /** 缩略图通过当前面板的内存资源读取，其他地址继续由原白名单处理。 */
            override fun getResourceRequestHandler(browser: CefBrowser?, frame: CefFrame?, request: CefRequest?, isNavigation: Boolean, isDownload: Boolean, requestInitiator: String?, disableDefaultHandling: org.cef.misc.BoolRef?): org.cef.handler.CefResourceRequestHandler {
                val url = request?.url.orEmpty()
                val bytes = if (url.startsWith(THUMBNAIL_PREFIX)) thumbnails[url] else null
                if (bytes == null) return super.getResourceRequestHandler(browser, frame, request, isNavigation, isDownload, requestInitiator, disableDefaultHandling)
                disableDefaultHandling?.set(true)
                return object : org.cef.handler.CefResourceRequestHandlerAdapter() {
                    override fun getResourceHandler(browser: CefBrowser, frame: CefFrame, request: CefRequest): org.cef.handler.CefResourceHandler =
                        JBCefStreamResourceHandler(bytes.inputStream(), "image/png", this@WebReader.browser, mapOf("Cache-Control" to "no-store"))
                }
            }

            override fun onBeforeBrowse(
                browser: CefBrowser, frame: CefFrame, request: CefRequest, userGesture: Boolean, isRedirect: Boolean,
            ): Boolean = !frame.isMain || request.url != PAGE
            override fun onOpenURLFromTab(browser: CefBrowser, frame: CefFrame, targetUrl: String, userGesture: Boolean): Boolean = true
        }
        resources.forEach { (path, bytes) ->
            val type = when {
                path.endsWith(".js") -> "text/javascript"
                path.endsWith(".css") -> "text/css"
                else -> "text/html"
            }
            handler.addResource(path) {
                JBCefStreamResourceHandler(bytes.inputStream(), type, browser, HTTP_HEADERS)
            }
        }
        client.addRequestHandler(handler, cef)
        client.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onBeforePopup(browser: CefBrowser, frame: CefFrame, url: String, name: String): Boolean = true
        }, cef)

        query.addHandler { raw ->
            val action = if (raw.length <= MAX_ACTION_SIZE + IMAGE_BUDGET) runCatching { JSON.decodeFromString<WebAction>(raw) }.getOrNull() else null
            if (action == null || action.version != VERSION || action.page != page || action.type !in ACTIONS ||
                (raw.length > MAX_ACTION_SIZE && action.images.isEmpty() && action.type !in setOf("agentDiff", "agentCopy")) ||
                (action.images.isNotEmpty() && (action.type !in setOf("claudeSend", "codexSend") ||
                    action.images.sumOf { it.length } > IMAGE_BUDGET || action.images.size > MAX_IMAGES ||
                    action.images.any { it.endsWith(",") || (!it.startsWith("data:image/png;base64,") && !it.startsWith("data:image/jpeg;base64,")) }))) {
                JBCefJSQuery.Response(null, 1, "Unsupported CodeFish action")
            } else {
                ApplicationManager.getApplication().invokeLater({
                    if (!disposed && !project.isDisposed && action.page == page && action.id > lastAction) {
                        lastAction = action.id
                        dispatch(action)
                    }
                }, ModalityState.defaultModalityState())
                JBCefJSQuery.Response("accepted")
            }
        }
        client.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(browser: CefBrowser, frame: CefFrame, statusCode: Int) {
                if (!frame.isMain || frame.url != PAGE || statusCode !in 200..299) return
                val instance = java.util.UUID.randomUUID().toString()
                val send = query.inject("payload")
                ApplicationManager.getApplication().invokeLater({
                    if (!disposed && cef.url == PAGE) {
                        page = instance
                        lastAction = 0
                        ready = false
                        cancelImages()
                        execute("window.codefishAttach?.(payload => { $send }, \"$instance\");")
                    }
                }, ModalityState.defaultModalityState())
            }
        }, cef)

        UIManager.addPropertyChangeListener(themeListener)
        add(browser.component, BorderLayout.CENTER)
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() == 0L) return@addHierarchyListener
            store.setReaderActive(isShowing && !covered)
            if (isShowing) {
                if (!ready) timeout.restart() else {
                    execute("window.codefishVisible?.();")
                    syncInlineImages()
                }
            } else {
                timeout.stop()
                cancelImages()
                store.setVisible(current.sessionId, emptyList())
                store.cancelPrefetch()
            }
        }
        watcher.start()
        observation = store.observe { updated ->
            val id = updated.items.getOrNull(updated.index)?.id
            if (updated.sessionId != current.sessionId || updated.imageRevision != current.imageRevision) {
                thumbnails.clear()
                cancelImages()
                mediaWanted = false
            } else if (id != shownNote) {
                cancelImages("note:")
                cancelImages("inline:")
                cancelImages("full:")
                mediaWanted = false
            }
            shownNote = id
            current = updated
            val screen = "${updated.reading}/$id/${updated.note != null}/${updated.note?.comments?.size}/${updated.listRequest}/${updated.commentsRequest}"
            if (screen != shownView) {
                shownView = screen
                redraw.restart()
            }
            if (ready) publish()
        }
        browser.loadURL(PAGE)
    }

    /** 先验证会话和阅读目标，再将固定动作交给 Kotlin 服务。 */
    private fun dispatch(action: WebAction) {
        if (action.type == "ready") {
            ready = true
            timeout.stop()
            covered = false
            store.setReaderActive(isShowing)
            workKey = ""
            publish()
            syncWork()
            codex.attach { view -> execute("window.codefishCodex?.(" + view.scriptJson() + ");") }
            claude.attach { view -> execute("window.codefishClaude?.(" + view.scriptJson() + ");") }
            LOG.info("CodeFish JCEF 页面已就绪")
            return
        }
        if (!ready) return
        val value = action.value.orEmpty()
        // 仅响应用户点击的复制和对比操作，内容不作为文件路径或命令执行。
        if (action.type == "agentCopy") {
            CopyPasteManager.getInstance().setContents(StringSelection(value))
            return
        }
        if (action.type == "agentDiff") return compare(action)
        if (action.type.startsWith("codex")) {
            lastInside = System.currentTimeMillis()
            if (value.length <= MAX_PROMPT && action.keys.size <= MAX_VISIBLE) {
                codex.action(action.type, action.note.orEmpty(), value, action.keys, action.images)
            }
            return
        }
        if (action.type.startsWith("claude")) return dispatchClaude(action, value)
        if (value.length > MAX_INPUT || action.keys.size > MAX_VISIBLE || action.note.orEmpty().length > MAX_INPUT) return
        val live = store.state.value
        val validSession = action.session == live.sessionId
        val item = live.items.getOrNull(live.index)
        val validNote = validSession && action.note != null && action.note == item?.id
        if (action.type in USER_ACTIONS) lastInside = System.currentTimeMillis()
        when (action.type) {
            "cover", "uncover" -> {
                covered = action.type == "cover"
                store.setReaderActive(isShowing && !covered)
                // 隐藏时不让图片请求占用网络，恢复后按当前视图重新订阅。
                if (covered) {
                    cancelImages("cover:")
                    cancelImages("note:")
                    cancelImages("inline:")
                } else {
                    execute("window.codefishVisible?.();")
                    syncInlineImages()
                }
                lastInside = System.currentTimeMillis()
                redraw.restart()
                LOG.info("CodeFish 切换视图 view=$value covered=$covered")
            }
            "repaint" -> redraw.restart()
            // DOM 更新后跨过一帧再上报，区别于 HTTP 和 Kotlin 状态就绪耗时。
            "painted" -> if (validSession && action.number != null) {
                if (value == "list") LOG.info("CodeFish 推荐首帧 session=${live.sessionId} elapsedMs=${action.number}")
                if (value == "preview" && validNote) LOG.info("CodeFish 笔记预览首帧 noteId=${item.id} elapsedMs=${action.number}")
                if (value == "note" && validNote) LOG.info("CodeFish 正文首帧 noteId=${item.id} elapsedMs=${action.number}")
            }
            "home" -> store.home()
            "back" -> if (validSession) store.back()
            "refresh" -> store.refresh()
            "search" -> store.search(value)
            "filter" -> if (validSession) store.filter(value)
            "warmCard" -> if (validSession && isShowing && !covered && action.note != null) store.warmCard(action.note)
            "open" -> if (validSession && action.note != null) store.openById(live.sessionId, action.note)
            "next" -> if (validNote) store.navigate(1)
            "previous" -> if (validNote) store.navigate(-1)
            "retryNote" -> if (validNote && live.detailFailed) store.open(live.index, retry = true)
            "comments" -> if (validNote) store.toggleComments()
            "moreComments" -> if (validNote) store.showMoreComments()
            "replies" -> if (validNote) store.showReplies(value)
            "visibleComments" -> if (validNote) store.setVisibleComments(action.keys)
            "revealLoaded" -> if (validNote) store.showMoreComments(revealLoaded = true)
            "preview" -> if (validNote) {
                val media = live.note?.images.orEmpty()
                val index = action.number?.takeIf { it >= 0 && it < media.size }?.toInt() ?: return
                if (live.options.disguise) return showInline("full:$index", media[index], live.sessionId, item.id)
                PictureDialog(project, store, media, index).show()
            }
            "commentPicture" -> if (validNote) {
                val pictures = shownComments(live)[value]?.pictures.orEmpty()
                val index = action.number?.takeIf { it >= 0 && it < pictures.size }?.toInt() ?: return
                if (live.options.disguise) return showInline("full:$value:$index", pictures[index], live.sessionId, item.id)
                PictureDialog(project, store, pictures, index).show()
            }
            "media" -> if (validNote && !covered) {
                mediaWanted = value == "open" && isShowing
                syncImages(if (mediaWanted) live.note?.images.orEmpty().mapIndexed { index, media -> index.toString() to media.thumbnailUrl }.toMap()
                    else emptyMap(), live.sessionId, item.id)
            }
            "visible" -> if (validSession && isShowing && !covered) {
                store.setVisible(live.sessionId, action.keys)
                val keys = action.keys.toSet()
                val urls = if (live.options.loadImages) store.queue(live).filter { it.id in keys }
                    .mapNotNull { card -> card.coverUrl?.let { card.id to it } }.toMap() else emptyMap()
                syncImages(urls, live.sessionId, null)
                if (store.canContinueSummaries()) publish()
            }
            "continueSummaries" -> if (validSession) store.continueSummaries()
            "anchor" -> if (validSession) action.anchor?.takeIf {
                it.key.length <= MAX_INPUT && it.offset in -100_000..10_000_000 && it.folds.size <= MAX_FOLDS && it.folds.all { fold -> fold.length <= MAX_INPUT }
            }?.let {
                if (action.note == null || validNote) store.saveAnchor(live.sessionId, action.note, it)
            }
            "layout" -> enumValues<Layout>().find { it.name == value }?.let(store::setLayout)
            "depth" -> enumValues<ReadingDepth>().find { it.name == value }?.let(store::setDepth)
            "cancel" -> action.number?.let(store::cancelRequest)
            "restore" -> action.number?.let(store::restore)
            "save" -> if (validNote) store.toggleSaved()
            "saveCard" -> if (validSession && action.note != null) store.toggleSaved(action.note)
            "saved" -> store.showSaved()
            "clearView" -> if (validSession) store.clearView()
            "clearHistory" -> store.clearHistory()
            "clearCaches" -> store.clearCaches()
            "settings" -> ShowSettingsUtil.getInstance().showSettingsDialog(project, CodeFishConfigurable::class.java)
            "copy" -> if (validNote && live.note != null) {
                val text = if (value == "post") live.note.content else live.note.comments.mapIndexed { index, comment ->
                    comment.toWeb(index.toString())
                }.firstNotNullOfOrNull { comment ->
                    if (comment.key == value) comment.content else comment.replies.firstOrNull { it.key == value }?.content
                }
                text?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) }
            }
            // 平台和远端账号操作无法从桥接层创建写请求。
            "platform", "permission" -> Unit
        }
    }

    /** 用 IDE 的左右对比视图展示补丁片段。两侧均为内存文本，审查历史不会改动工作区。 */
    private fun compare(action: WebAction) {
        val file = action.note.orEmpty().substringAfterLast('/').take(MAX_INPUT)
        val claude = action.keys.singleOrNull() == "claude"
        val before = mutableListOf<String>()
        val after = mutableListOf<String>()
        var inHunk = false
        for (line in action.value.orEmpty().lineSequence()) {
            when {
                claude && line.startsWith("- ") -> before.add(line.drop(2))
                claude && line.startsWith("+ ") -> after.add(line.drop(2))
                claude -> continue
                line.startsWith("@@") -> {
                    if (inHunk) { before.add("⋯"); after.add("⋯") }
                    inHunk = true
                }
                !inHunk && (line.startsWith("--- ") || line.startsWith("+++ ")) -> continue
                line.startsWith("-") -> before.add(line.drop(1))
                line.startsWith("+") -> after.add(line.drop(1))
                line.startsWith(" ") -> { before.add(line.drop(1)); after.add(line.drop(1)) }
            }
        }
        val factory = com.intellij.diff.DiffContentFactory.getInstance()
        val type = com.intellij.openapi.fileTypes.FileTypeManager.getInstance().getFileTypeByFileName(file)
        val request = com.intellij.diff.requests.SimpleDiffRequest(
            "Review changes · $file", factory.create(project, before.joinToString("\n"), type),
            factory.create(project, after.joinToString("\n"), type), "Before · excerpt", "After · excerpt",
        )
        com.intellij.diff.DiffManager.getInstance().showDiff(project, request)
        LOG.info("CodeFish 打开差异审查 action=${action.id} before=${before.size} after=${after.size}")
    }

    /** Claude 界面的动作，不涉及小红书的会话校验。 */
    private fun dispatchClaude(action: WebAction, value: String) {
        val type = action.type
        if (value.length > MAX_PROMPT) return
        lastInside = System.currentTimeMillis()
        when (type) {
            "claudeOpen" -> claude.open()
            "claudeSend" -> claude.send(value, action.images, action.note.orEmpty(), action.keys.firstOrNull().orEmpty())
            "claudeContext" -> claude.attachSelection(value == "remove")
            "claudeFile" -> claude.openFile(value)
            "claudeStop" -> claude.stop()
            "claudeNew" -> claude.newChat()
            "claudeSelect" -> claude.select(value)
            "claudeConfig" -> claude.configure(value.substringBefore('='), value.substringAfter('=', ""))
            "claudeAnswer" -> claude.answer(value)
            "claudeApp" -> claude.openInApp()
            "claudeFiles" -> claude.findFiles(value.take(MAX_INPUT))
            "claudeSeen" -> claude.seen()
        }
    }

    /** 发送无 Token、Cookie、URL 或内部引用的单向快照。 */
    private fun publish() {
        val state = store.state.value
        val items = store.queue(state)
        val selected = state.items.getOrNull(state.index)
        val (listAnchor, noteAnchor) = store.anchors(state)
        val history = store.historyEntries()
        val note = state.note?.let { note ->
            WebNote(note.title, note.author, note.content, note.likedCount, note.images.size,
                note.comments.take(state.visibleComments).mapIndexed { index, comment -> comment.toWeb(index.toString()) },
                note.comments.size, note.commentCount, note.hasMoreComments)
        }
        val view = WebState(
            VERSION, ++revision, state.sessionId, state.kind, state.query, state.filter,
            Platforms.entries.map { WebPlatform(it.id, it.title, it.enabled, it.moreComments) }, Platforms.xiaohongshu.id,
            state.connection, state.depth, state.layout, !JBColor.isBright(), JBUI.scale(100) / 100f,
            state.options.loadImages, state.options.markdownStyle, state.imageRevision,
            items.map { WebCard(it.id, it.title, it.author, it.coverUrl != null, store.summary(it), it.likedCount, it.commentCount, it.collectedCount, store.isVisited(it.key), store.isSaved(it.key)) },
            state.reading, selected?.id, items.indexOfFirst { it.key == selected?.key } + 1,
            history.firstOrNull { it.id == state.sessionId }?.visited ?: 0,
            note, store.isSaved(selected?.key), state.showComments,
            state.listStatus, state.listFailed, state.listRequest, state.noteStatus, state.detailFailed, state.noteRequest,
            state.commentsStatus, state.commentsRequest, state.repliesKey, state.repliesStatus, state.summaryKey?.id, store.canContinueSummaries(),
            history.map { WebHistory(it.id, it.kind, it.query, it.time, it.count, it.visited) }, listAnchor, noteAnchor, state.options.disguise,
        )
        execute("window.codefishState?.(" + JSON.encodeToString(view).scriptJson() + ");")
        syncInlineImages()
    }

    /** 每秒检查一次：同步当前文件，鼠标离开太久就切到工作画面。 */
    private fun watch() {
        if (disposed || project.isDisposed || !ready || !isShowing) {
            lastInside = System.currentTimeMillis()
            return
        }
        claude.poll()
        codex.poll()
        val options = store.state.value.options
        if (!options.disguise) return
        syncWork()
        val now = System.currentTimeMillis()
        if (covered || pointerInside()) lastInside = now
        else if (options.coverSeconds > 0 && now - lastInside >= options.coverSeconds * 1_000L) {
            lastInside = now
            LOG.info("CodeFish 鼠标离开 ${options.coverSeconds} 秒，切到工作画面")
            execute("window.codefishCover?.();")
        }
    }

    /** IDE 窗口在前台且鼠标在面板内才算正在看。 */
    private fun pointerInside(): Boolean {
        if (SwingUtilities.getWindowAncestor(this)?.isActive != true) return false
        val point = MouseInfo.getPointerInfo()?.location?.let(::Point) ?: return false
        SwingUtilities.convertPointFromScreen(point, this)
        return contains(point)
    }

    /** 当前文件或光标行变化时更新工作画面的素材。 */
    private fun syncWork() {
        val editors = FileEditorManager.getInstance(project)
        val editor = editors.selectedTextEditor
        val name = editor?.virtualFile?.name?.takeUnless { it.startsWith(".") }
        val key = if (editor == null || name == null) "none" else "${editor.virtualFile?.path}:${editor.caretModel.logicalPosition.line}:${editor.document.modificationStamp}"
        if (key == workKey) return
        workKey = key
        val work = if (editor == null || name == null) null else buildWork(editor, name)
        execute("window.codefishWork?.(" + JSON.encodeToString(work).scriptJson() + ");")
    }

    /** 当前文件加上其他已打开的本地文件，供工作画面连续展示。 */
    private fun buildWork(editor: Editor, name: String): WebWork? {
        val caret = editor.caretModel.logicalPosition.line
        val source = webSource(name, editor.document, caret, WORK_LINES) ?: return null
        val documents = FileDocumentManager.getInstance()
        // 只用 IDE 已载入的文档，不为这个画面额外读盘。点开头的配置文件不展示
        val others = FileEditorManager.getInstance(project).openFiles.asSequence()
            .filter { it.isInLocalFileSystem && it != editor.virtualFile && !it.name.startsWith(".") }
            .mapNotNull { file -> documents.getCachedDocument(file)?.let { webSource(file.name, it, 0, WORK_OTHER_LINES) } }
            .take(WORK_OTHERS).toList()
        return WebWork(name, caret + 1, listOf(source) + others)
    }

    /** 截取光标附近的一段，限制行数和行宽，避免一次传太多。 */
    private fun webSource(name: String, document: Document, caret: Int, limit: Int): WebSource? {
        if (document.textLength > MAX_WORK_TEXT || document.lineCount == 0) return null
        val first = (caret - limit / 2).coerceIn(0, (document.lineCount - limit).coerceAtLeast(0))
        val lines = document.immutableCharSequence.lineSequence().drop(first).take(limit).map { it.take(MAX_WORK_LINE) }.toList()
        return WebSource(name, first + 1, lines)
    }

    /** 只加载当前可见封面或已展开的附件，并按页面校验迟到的结果。 */
    private fun syncImages(urls: Map<String, String>, sessionId: Long, noteId: String?, inline: Boolean = false) {
        val prefix = if (noteId == null) "cover:" else if (inline) "inline:" else "note:"
        val iterator = imageJobs.iterator()
        while (iterator.hasNext()) {
            val (key, job) = iterator.next()
            if (key.startsWith(prefix) && key.removePrefix(prefix) !in urls) {
                job.cancel()
                iterator.remove()
            }
        }
        for ((key, url) in urls) {
            val jobKey = prefix + key
            if (jobKey in imageJobs) continue
            val generation = current.imageRevision
            // 封面、正文和评论缩略图都走 JCEF 内存资源，每次只传递短地址。
            val deliver: (ImageIcon?) -> Unit = deliver@{ icon ->
                if (!ready || disposed || covered || !isShowing || sessionId != current.sessionId || generation != current.imageRevision) return@deliver
                if (noteId != null && (noteId != shownNote || !inline && !mediaWanted)) return@deliver
                val source = (icon as? ReaderThumbnail)?.let { (THUMBNAIL_PREFIX + it.resourceId).also { path -> thumbnails[path] = it.png } }
                val payload = WebImage(sessionId, noteId, key, source, generation)
                execute("window.codefishImage?.(" + JSON.encodeToString(payload).scriptJson() + ");")
            }
            imageJobs[jobKey] = if (noteId == null) store.loadImage(url, COVER_SIZE, ImagePriority.COVER, deliver)
                else store.loadThumbnail(url, deliver)
        }
    }

    /** 伪装时大图在面板里展开，不弹窗。 */
    private fun showInline(key: String, image: NoteImage, sessionId: Long, noteId: String) {
        if (imageJobs[key]?.isActive == true) return
        val generation = current.imageRevision
        imageJobs[key] = store.loadImageData(image.fullUrl, ImagePriority.ORIGINAL, INLINE_IMAGE_SIZE) { data ->
            if (ready && !disposed && sessionId == current.sessionId && generation == current.imageRevision && noteId == shownNote) {
                if (data == null) LOG.warn("CodeFish 面板大图加载失败 noteId=$noteId key=$key")
                else LOG.info("CodeFish 面板大图已加载 noteId=$noteId key=$key")
                execute("window.codefishImage?.(" + JSON.encodeToString(WebImage(sessionId, noteId, key, data, generation)).scriptJson() + ");")
                redraw.restart()
            }
        }
    }

    /** 结束所有等待在当前视图上的图片更新。 */
    private fun cancelImages(prefix: String = "") {
        val iterator = imageJobs.iterator()
        while (iterator.hasNext()) {
            val (key, job) = iterator.next()
            if (key.startsWith(prefix)) {
                job.cancel()
                iterator.remove()
            }
        }
    }

    /** 数据只通过 JSON 进入脚本参数，代码固定由插件打包。 */
    private fun execute(script: String) {
        if (!disposed && cef.url == PAGE) cef.executeJavaScript(script, PAGE, 0)
    }

    private fun String.scriptJson(): String = replace(0x2028.toChar().toString(), "\\u2028").replace(0x2029.toChar().toString(), "\\u2029")

    /** 优先使用真实评论 ID，分页后可继续恢复同一楼层。 */
    private fun Comment.toWeb(path: String): WebComment =
        WebComment(webKey(path), author, content, likedCount, replyCount, replyTo,
            replies.mapIndexed { index, reply -> reply.toWeb("$path/$index") }, store.canLoadReplies(this), pictures.size)

    private fun Comment.webKey(path: String): String = id?.takeIf(String::isNotBlank) ?: path

    /** 按前端使用的键列出已显示的评论和回复。 */
    private fun shownComments(state: ReaderState): Map<String, Comment> = buildMap {
        state.note?.comments.orEmpty().take(state.visibleComments).forEachIndexed { index, comment ->
            put(comment.webKey(index.toString()), comment)
            comment.replies.forEachIndexed { child, reply -> put(reply.webKey("$index/$child"), reply) }
        }
    }

    /** 加载正文和评论里用到的表情，以及评论附带的图片。 */
    private fun syncInlineImages() {
        val state = store.state.value
        val note = state.note ?: return
        val noteId = state.items.getOrNull(state.index)?.id ?: return
        if (!ready || !isShowing || covered) return
        val comments = if (state.showComments) shownComments(state) else emptyMap()
        val urls = buildMap {
            for (text in listOf(note.title, note.content) + comments.values.map(Comment::content)) {
                EMOJI.findAll(text).forEach { match -> note.emojis[match.value]?.let { put("e:${match.value}", it) } }
            }
            if (state.options.loadImages) comments.forEach { (key, comment) ->
                comment.pictures.forEachIndexed { index, picture -> put("p:$key:$index", picture.thumbnailUrl) }
            }
        }
        syncImages(urls, state.sessionId, noteId, inline = true)
    }

    /** 释放监听、查询对象和当前浏览器，保留同一项目的数据服务。 */
    override fun dispose() {
        disposed = true
        claude.detach()
        codex.detach()
        timeout.stop()
        redraw.stop()
        watcher.stop()
        observation.cancel()
        thumbnails.clear()
        cancelImages()
        store.setVisible(current.sessionId, emptyList())
        store.cancelPrefetch()
        UIManager.removePropertyChangeListener(themeListener)
        client.removeAllHandlers(cef)
        Disposer.dispose(query)
        Disposer.dispose(browser)
    }

    companion object {
        private val LOG = Logger.getInstance(WebReader::class.java)
        private val JSON = Json { encodeDefaults = true }
        private const val VERSION = 1
        private const val HOST = "codefish.invalid"
        private const val PAGE = "https://$HOST/index.html"
        private const val THUMBNAIL_PREFIX = "https://$HOST/thumbnails/"
        // 列表封面高度 88 CSS 像素，保留双倍分辨率。
        private const val COVER_SIZE = 176
        // 只给显式发送的截图预留内联传输空间，普通操作仍走原来的上限。
        private const val IMAGE_BUDGET = 4 * 1024 * 1024
        private const val MAX_IMAGES = 4
        private const val MAX_ACTION_SIZE = 65_536
        private const val MAX_INPUT = 500
        private const val MAX_PROMPT = 20_000
        private const val MAX_VISIBLE = 24
        private const val INLINE_IMAGE_SIZE = 1200
        private const val MAX_FOLDS = 128
        // 工作画面展示的代码量，够铺满面板即可
        private const val WORK_LINES = 400
        private const val WORK_OTHER_LINES = 200
        private const val WORK_OTHERS = 2
        private const val MAX_WORK_LINE = 160
        private const val MAX_WORK_TEXT = 500_000
        // 用户主动操作，视为仍在阅读
        private val USER_ACTIONS = setOf("open", "next", "previous", "back", "home", "search", "filter", "refresh", "saveCard", "replies", "comments", "anchor")
        private val EMOJI = Regex("""\[[^\[\]\s]{1,12}]""")
        private val ASSETS = Regex("""(?:src|href)="\./(assets/[\w.-]+\.(?:js|css))"""")
        private val HTTP_HEADERS = mapOf("Content-Security-Policy" to
            "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
            "X-Content-Type-Options" to "nosniff", "Referrer-Policy" to "no-referrer")
        private val ACTIONS = setOf(
            "ready", "home", "back", "refresh", "search", "filter", "open", "warmCard", "next", "previous", "retryNote", "comments",
            "moreComments", "replies", "visibleComments", "revealLoaded", "preview", "commentPicture", "media", "visible", "continueSummaries", "anchor", "layout", "depth",
            "cancel", "restore", "save", "saveCard", "saved", "clearView", "clearHistory", "clearCaches", "settings", "copy", "platform", "permission", "cover", "uncover", "repaint", "painted",
            "codexOpen", "codexSelect", "codexNew", "codexOlder", "codexMore", "codexApp", "codexSend", "codexStop",
            "codexAnswer", "codexFiles", "codexContext", "codexFile", "codexSeen", "codexCancelQueue", "codexRename", "codexCopy",
            "agentCopy", "agentDiff",
            "claudeOpen", "claudeSend", "claudeContext", "claudeFile", "claudeStop", "claudeNew", "claudeSelect", "claudeConfig", "claudeAnswer", "claudeApp", "claudeFiles", "claudeSeen",
        )

        /** 仅注册插件包里的构建资源，IDE 缺少 JCEF 时交还原生视图。 */
        fun create(project: Project, store: ReaderStore, onFailed: () -> Unit): WebReader? {
            if (!JBCefApp.isSupported()) return null
            fun read(path: String): ByteArray? = WebReader::class.java.getResourceAsStream("/reader-ui/$path")?.use { it.readBytes() }
            val index = read("index.html") ?: return null
            val assets = ASSETS.findAll(index.decodeToString()).map { it.groupValues[1] }.toSet()
            if (assets.none { it.endsWith(".js") } || assets.none { it.endsWith(".css") }) return null
            val resources = mutableMapOf("index.html" to index)
            for (path in assets) resources[path] = read(path) ?: return null
            val browser = JBCefBrowser.createBuilder().setEnableOpenDevToolsMenuItem(false).build()
            return try {
                WebReader(project, store, browser, resources, onFailed)
            } catch (error: RuntimeException) {
                Disposer.dispose(browser)
                throw error
            }
        }
    }
}

private class FeedPanel(project: Project, private val store: ReaderStore) : SimpleToolWindowPanel(true), Disposable {
    private val keyword = JBTextField().apply {
        emptyText.text = store.wording("Ask Claude to edit…", "搜索笔记")
        accessibleContext.accessibleName = "搜索关键词"
    }
    private val status = JBLabel()
    private val model = DefaultListModel<FeedItem>()
    private val list = JBList(model)
    private val scroll = JBScrollPane(list)
    private val coverSize = JBUI.scale(48)
    private val coverJobs = mutableMapOf<String, Job>()
    private var showCovers = false
    private val reader = NoteReader(project, store)
    private var displayedItems: List<FeedItem> = emptyList()
    private val observation: Job

    init {
        val search = JButton(store.wording("Send", "搜索")).apply { addActionListener { store.search(keyword.text) } }
        keyword.addActionListener { store.search(keyword.text) }
        val refresh = JButton(store.wording("Refresh", "刷新推荐")).apply {
            addActionListener { refreshRecommendation() }
        }
        val buttons = JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
            add(search)
            add(refresh)
        }
        toolbar = JPanel(BorderLayout(JBUI.scale(6), JBUI.scale(6))).apply {
            border = JBUI.Borders.empty(8)
            add(keyword, BorderLayout.CENTER)
            add(buttons, BorderLayout.EAST)
            add(status, BorderLayout.SOUTH)
        }

        list.accessibleContext.accessibleName = "笔记列表"
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.cellRenderer = object : ColoredListCellRenderer<FeedItem>() {
            override fun customizeCellRenderer(
                list: JList<out FeedItem>, value: FeedItem?, index: Int, selected: Boolean, hasFocus: Boolean,
            ) {
                if (value == null) return
                icon = if (showCovers) {
                    value.coverUrl?.let { store.cachedImage(it, coverSize) } ?: EmptyIcon.create(coverSize)
                } else null
                append(value.title)
                if (value.author.isNotBlank()) append("  ·  ${value.author}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        // 方向键可以先浏览列表，单击或按 Enter 时才加载详情。
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.button != MouseEvent.BUTTON1 || event.clickCount != 1) return
                val index = list.locationToIndex(event.point)
                if (index >= 0 && list.getCellBounds(index, index)?.contains(event.point) == true) openNote(index)
            }
        })
        list.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "codefish.openNote")
        list.actionMap.put("codefish.openNote", object : AbstractAction() {
            override fun actionPerformed(event: ActionEvent) = openNote(list.selectedIndex)
        })
        store.registerNavigation(list, this)
        store.registerNavigation(reader, this)
        for (target in listOf(list, reader)) {
            store.registerShortcut(target, this, KeyEvent.VK_S, { true }) { keyword.requestFocusInWindow() }
            store.registerShortcut(target, this, KeyEvent.VK_R, { true }, ::refreshRecommendation)
            store.registerShortcut(target, this, KeyEvent.VK_C, { store.state.value.note != null }, store::toggleComments)
            store.registerShortcut(target, this, KeyEvent.VK_I, { reader.hasImages() }, { reader.openImages() })
        }
        Disposer.register(this, reader)
        scroll.viewport.addChangeListener { loadVisibleCovers() }
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                loadVisibleCovers()
                if (!isShowing) store.cancelPrefetch()
            }
        }
        setContent(JBSplitter(true, 0.30f).apply {
            firstComponent = scroll
            secondComponent = reader
        })
        observation = store.observe(::render)
    }

    /** 同步列表与阅读位置，程序设置选中项时只更新界面。 */
    private fun render(state: ReaderState) {
        val items = store.queue(state)
        status.text = state.listStatus.ifBlank {
            val title = when (state.kind) {
                BrowseKind.FEED -> store.wording("Recent", "推荐")
                BrowseKind.SEARCH -> store.wording("Results", "搜索")
                BrowseKind.SAVED -> store.wording("Starred", "本地收藏")
            }
            "$title · ${items.size}${store.wording("", " 篇")}"
        }
        status.toolTipText = status.text
        showCovers = state.options.loadImages
        val cellHeight = if (showCovers) coverSize + JBUI.scale(6) else -1
        if (list.fixedCellHeight != cellHeight) list.fixedCellHeight = cellHeight
        if (displayedItems != items) {
            displayedItems = items
            model.clear()
            model.addAll(displayedItems)
        }
        val selected = state.items.getOrNull(state.index)?.key
        val index = items.indexOfFirst { it.key == selected }
        if (list.selectedIndex != index) {
            list.selectedIndex = index
            if (index >= 0) list.ensureIndexIsVisible(index)
        }
        loadVisibleCovers()
    }

    /** 从推荐或搜索列表打开笔记，焦点留在右侧阅读器。 */
    private fun openNote(index: Int) {
        val item = displayedItems.getOrNull(index) ?: return
        store.openById(store.state.value.sessionId, item.id)
        reader.focusReader()
    }

    /** 刷新按钮和局部快捷键共用一个入口。 */
    private fun refreshRecommendation() {
        keyword.text = ""
        store.filter("")
        store.recommend()
    }

    /** 按可见行加载封面，滚出视口的任务及时取消。 */
    private fun loadVisibleCovers() {
        val first = list.firstVisibleIndex
        val last = list.lastVisibleIndex
        val active = if (showCovers && list.isShowing && first >= 0 && last >= first) {
            (first..last).mapNotNull { displayedItems.getOrNull(it)?.coverUrl }.toSet()
        } else emptySet()
        val iterator = coverJobs.iterator()
        while (iterator.hasNext()) {
            val (url, job) = iterator.next()
            if (url !in active) {
                job.cancel()
                iterator.remove()
            }
        }
        for (url in active) {
            if (url !in coverJobs && store.cachedImage(url, coverSize) == null) {
                coverJobs[url] = store.loadImage(url, coverSize, ImagePriority.COVER) { if (it != null) list.repaint() }
            }
        }
    }

    /** 工具窗口销毁时停止请求、图片任务和状态订阅。 */
    override fun dispose() {
        observation.cancel()
        coverJobs.values.forEach(Job::cancel)
    }
}
