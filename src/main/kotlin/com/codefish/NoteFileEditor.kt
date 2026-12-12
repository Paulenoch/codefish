package com.codefish

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.SeparatorPlacement
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.Job
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.HierarchyEvent
import javax.swing.Action
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants
import kotlin.math.roundToInt

/** 原生只读 Editor 嵌在右侧工具窗口内。 */
internal class NoteReader(private val project: Project, private val store: ReaderStore) : JPanel(BorderLayout()), Disposable {
    private data class ReplyFold(val key: Any, val start: Int, val end: Int, val count: Int)
    private data class AuthorMark(val start: Int, val end: Int, val newGroup: Boolean)
    private data class RenderedNote(
        val text: String,
        val folds: List<ReplyFold> = emptyList(),
        val authors: List<AuthorMark> = emptyList(),
    )

    private val factory = EditorFactory.getInstance()
    private val document = factory.createDocument("")
    private val viewer = factory.createViewer(document, project)
    private val position = JBLabel()
    private val previous = JButton("上一篇").apply {
        toolTipText = "上一篇（K）"
        addActionListener { store.navigate(-1) }
    }
    private val next = JButton("下一篇").apply {
        toolTipText = "下一篇（J）"
        addActionListener { store.navigate(1) }
    }
    private val retry = JButton("重试").apply {
        isVisible = false
        addActionListener { store.open(store.state.value.index, retry = true) }
    }
    private val comments = JButton(store.wording("Task", "评论")).apply {
        toolTipText = store.wording("C", "显示或隐藏评论（C）")
        addActionListener { store.toggleComments() }
    }
    private val pictures = JButton("图片").apply {
        toolTipText = "打开图片（I）"
        addActionListener { openImages() }
    }
    private val imageStrip = JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(4), JBUI.scale(2)))
    private val imageScroll = JBScrollPane(
        imageStrip, ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
    ).apply { border = JBUI.Borders.empty() }
    private val thumbnailSize = JBUI.scale(64)
    private val thumbnailJobs = mutableListOf<Job>()
    private var displayedImages = emptyList<NoteImage>()
    private var automaticImages = false
    private var loadedThumbnails = false
    private var displayedNoteId: String? = null
    private var replyRegions = emptyMap<Any, FoldRegion>()
    private val authorColor = JBColor.namedColor("CodeFish.CommentAuthor", JBColor(Color(0x316389), Color(0x89B6D8)))
    private val separatorColor = JBColor.namedColor("CodeFish.CommentSeparator", JBColor(Color(0xe5eaee), Color(0x343a43)))
    private val commentMarkup = mutableListOf<RangeHighlighter>()
    private val more = JButton(store.wording("Continue", "显示更多评论")).apply { addActionListener { store.showMoreComments() } }
    private val commentStatus = JBLabel()
    private val commentActions = JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(4), JBUI.scale(4))).apply {
        add(more)
        add(commentStatus)
        isVisible = false
    }
    private var displayedText = RenderedNote("")
    private val observation: Job

    init {
        viewer.settings.apply {
            isLineNumbersShown = false
            isUseSoftWraps = true
            isFoldingOutlineShown = true
            isRightMarginShown = false
            isCaretRowShown = false
        }
        val actions = JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(4), JBUI.scale(4))).apply {
            add(previous)
            add(next)
            add(retry)
            add(comments)
            add(pictures)
            add(position)
        }
        add(JPanel(BorderLayout()).apply {
            add(actions, BorderLayout.NORTH)
            add(imageScroll, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(viewer.component, BorderLayout.CENTER)
        add(commentActions, BorderLayout.SOUTH)
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                if (isShowing) loadThumbnails() else cancelThumbnails()
            }
        }
        observation = store.observe(::render)
    }

    /** 列表选择后将 J/K 等阅读快捷键留在插件区域。 */
    fun focusReader() {
        viewer.contentComponent.requestFocusInWindow()
    }

    /** 图片按钮只在当前笔记有图片时可用。 */
    fun hasImages(): Boolean = displayedImages.isNotEmpty()

    /** 按用户选中的缩略图打开图片浏览器。 */
    fun openImages(index: Int = 0) {
        if (index in displayedImages.indices) PictureDialog(project, store, displayedImages, index).show()
    }

    /** 同步阅读位置、折叠区域和组图。 */
    private fun render(state: ReaderState) {
        previous.isEnabled = state.index > 0
        next.isEnabled = state.index >= 0 && state.index < state.items.lastIndex
        retry.isVisible = state.detailFailed
        comments.isEnabled = state.note != null
        val images = state.note?.images.orEmpty()
        pictures.isEnabled = images.isNotEmpty()
        pictures.text = if (images.isEmpty()) "图片" else "图片（${images.size}）"
        position.text = if (state.index >= 0) "${state.index + 1} / ${state.items.size}" else ""
        if (displayedImages != images || automaticImages != state.options.loadImages) {
            displayedImages = images
            automaticImages = state.options.loadImages
            rebuildThumbnails()
        }

        val note = state.note
        val canShowMore = note != null && (state.visibleComments < note.comments.size || note.hasMoreComments)
        commentActions.isVisible = state.showComments && (canShowMore || state.commentsStatus.isNotEmpty())
        more.isVisible = canShowMore
        more.isEnabled = !state.loadingMoreComments
        more.text = if (state.loadingMoreComments) store.wording("Reviewing…", "正在加载评论…") else store.wording("Continue", "显示更多评论")
        commentStatus.text = state.commentsStatus

        val layout = note?.let { renderNote(it, state) }
            ?: RenderedNote(if (state.noteRequest != null) store.wording("Thinking…", state.noteStatus) else state.noteStatus.ifBlank { store.wording("Select a session", "请选择一篇笔记。") })
        val selectedId = state.items.getOrNull(state.index)?.id
        val switchedNote = displayedNoteId != selectedId
        displayedNoteId = selectedId
        if (!switchedNote && displayedText == layout) return
        val expanded = if (switchedNote) emptySet() else replyRegions.filterValues { it.isValid && it.isExpanded }.keys
        val scrollOffset = viewer.scrollingModel.verticalScrollOffset
        displayedText = layout
        if (document.text != layout.text) WriteAction.run<RuntimeException> { document.setText(layout.text) }
        val folding = viewer.foldingModel
        folding.runBatchFoldingOperation {
            folding.allFoldRegions.forEach(folding::removeFoldRegion)
            replyRegions = buildMap {
                for (range in layout.folds) {
                    val region = folding.addFoldRegion(range.start, range.end, "展开 ${range.count} 条回复") ?: continue
                    region.isExpanded = range.key in expanded
                    put(range.key, region)
                }
            }
        }
        applyCommentStyles(layout.authors)
        if (switchedNote) {
            viewer.caretModel.moveToOffset(0)
            viewer.scrollingModel.scrollVertically(0)
        } else {
            viewer.scrollingModel.scrollVertically(scrollOffset)
        }
    }

    /** 按每条一级评论建立独立折叠范围，展开时只读取当前文档中的回复。 */
    private fun renderNote(note: Note, state: ReaderState): RenderedNote {
        val folds = mutableListOf<ReplyFold>()
        val authors = mutableListOf<AuthorMark>()
        val text = buildString {
            val prefix = if (state.options.markdownStyle) "# " else ""
            appendLine(prefix + note.title)
            val byline = listOf(note.author, note.likedCount.takeIf(String::isNotBlank)?.let { it + store.wording("", " 赞") })
                .filterNot { it.isNullOrBlank() }.joinToString(" · ")
            if (byline.isNotEmpty()) appendLine(byline)
            appendLine()
            appendLine(note.content.ifBlank { store.wording("", "这篇笔记没有文字正文。") })
            if (state.showComments) {
                appendLine()
                val commentPrefix = if (state.options.markdownStyle) "## " else ""
                appendLine("$commentPrefix" + minOf(state.visibleComments, note.comments.size).let { store.wording("Task review $it", "评论（显示 $it 条）") })
                if (note.comments.isEmpty()) appendLine(store.wording("No output", "暂无已返回的评论。"))
                for ((index, comment) in note.comments.take(state.visibleComments).withIndex()) {
                    appendLine()
                    appendComment(comment, authors, reply = false, startsGroup = index > 0)
                    if (comment.replies.isNotEmpty()) {
                        val start = length
                        for (reply in comment.replies) {
                            appendComment(reply, authors, reply = true, startsGroup = false)
                        }
                        folds += ReplyFold(comment.key(), start, length - 1, comment.replies.size)
                    }
                }
            }
        }
        return RenderedNote(text, folds, authors)
    }

    /** 记录用户名的字符范围，保留正文纯文本和回复缩进。 */
    private fun StringBuilder.appendComment(
        comment: Comment, authors: MutableList<AuthorMark>, reply: Boolean, startsGroup: Boolean,
    ) {
        if (reply) append("  ")
        val start = length
        append(comment.author.ifBlank { "匿名用户" })
        authors += AuthorMark(start, length, startsGroup)
        append('：')
        appendLine(if (reply) comment.content.replace("\n", "\n  ") else comment.content)
    }

    /** 在一级评论组之间画淡线，并给每一级的用户名使用主题对应颜色。 */
    private fun applyCommentStyles(authors: List<AuthorMark>) {
        val markup = viewer.markupModel
        commentMarkup.forEach(markup::removeHighlighter)
        commentMarkup.clear()
        val attributes = TextAttributes().apply { foregroundColor = authorColor }
        for (author in authors) {
            commentMarkup += markup.addRangeHighlighter(
                author.start, author.end, HighlighterLayer.ADDITIONAL_SYNTAX, attributes, HighlighterTargetArea.EXACT_RANGE,
            )
            if (author.newGroup) {
                val lastBlankLine = (document.getLineNumber(author.start) - 1).coerceAtLeast(0)
                val separator = markup.addLineHighlighter(lastBlankLine, HighlighterLayer.ADDITIONAL_SYNTAX, null)
                separator.lineSeparatorColor = separatorColor
                separator.lineSeparatorPlacement = SeparatorPlacement.TOP
                commentMarkup += separator
            }
        }
    }

    /** 切换笔记时释放旧图片任务，保留点击查看大图的入口。 */
    private fun rebuildThumbnails() {
        cancelThumbnails()
        imageStrip.removeAll()
        imageScroll.isVisible = displayedImages.isNotEmpty() && automaticImages
        imageStrip.revalidate()
        imageStrip.repaint()
        loadThumbnails()
    }

    /** 只为正在显示的笔记加载缩略图。 */
    private fun loadThumbnails() {
        if (!isShowing || !imageScroll.isVisible || loadedThumbnails) return
        loadedThumbnails = true
        imageStrip.removeAll()
        for ((index, image) in displayedImages.withIndex()) {
            val button = JButton("${index + 1}").apply {
                toolTipText = "查看第 ${index + 1} 张图"
                accessibleContext.accessibleName = toolTipText
                preferredSize = JBUI.size(72, 72)
                addActionListener { openImages(index) }
            }
            imageStrip.add(button)
            thumbnailJobs += store.loadImage(image.thumbnailUrl, thumbnailSize, ImagePriority.NOTE) { loaded ->
                if (loaded != null) {
                    button.text = ""
                    button.icon = loaded
                }
            }
        }
        imageStrip.revalidate()
        imageStrip.repaint()
    }

    /** 隐藏或关闭阅读器后取消未完成的缩略图更新。 */
    private fun cancelThumbnails() {
        thumbnailJobs.forEach(Job::cancel)
        thumbnailJobs.clear()
        loadedThumbnails = false
    }

    /** 释放状态订阅、图片任务和 Editor。 */
    override fun dispose() {
        observation.cancel()
        cancelThumbnails()
        commentMarkup.forEach(viewer.markupModel::removeHighlighter)
        commentMarkup.clear()
        factory.releaseEditor(viewer)
    }
}

/** 伪装开启时换成中性文案。 */
internal fun ReaderStore.wording(disguised: String, plain: String): String =
    if (state.value.options.disguise) disguised else plain

/** 原生图片浏览器按当前页加载大图，连续切换时取消旧请求。 */
internal class PictureDialog(project: Project, private val store: ReaderStore, private val images: List<NoteImage>, start: Int) :
    DialogWrapper(project) {
    private val picture = FitPictureLabel().apply { preferredSize = JBUI.size(560, 420) }
    private val status = JBLabel()
    private val previous = JButton("上一张").apply { addActionListener { showPage(index - 1) } }
    private val next = JButton("下一张").apply { addActionListener { showPage(index + 1) } }
    private var index = start
    private var request: Job? = null
    private val controls = JPanel(FlowLayout(FlowLayout.CENTER)).apply {
        add(previous)
        add(status)
        add(next)
    }

    init {
        title = store.wording("Preview", "笔记图片")
        setCancelButtonText("关闭")
        init()
        showPage(start)
    }

    override fun createActions(): Array<Action> = arrayOf(cancelAction)

    /** 图片区域使用 IDE 主题，尺寸超出对话框时可以滚动。 */
    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(JBUI.scale(6), JBUI.scale(6))).apply {
        add(picture, BorderLayout.CENTER)
        add(controls, BorderLayout.SOUTH)
    }

    /** 加载单张大图，失败时使用可读的占位提示。 */
    private fun showPage(index: Int) {
        val image = images.getOrNull(index) ?: return
        this.index = index
        previous.isEnabled = index > 0
        next.isEnabled = index < images.lastIndex
        status.text = "${index + 1} / ${images.size}"
        val thumbnail = store.cachedImage(image.thumbnailUrl, JBUI.scale(64))
        picture.image = thumbnail
        picture.text = if (thumbnail == null) "正在加载图片…" else ""
        status.text += " · 正在加载大图"
        request?.cancel()
        request = store.loadImage(image.fullUrl, JBUI.scale(1200), ImagePriority.ORIGINAL) { loaded ->
            picture.image = loaded ?: thumbnail
            picture.text = if (loaded == null && thumbnail == null) "图片加载失败" else ""
            status.text = "${index + 1} / ${images.size}" + if (loaded == null) " · 大图加载失败" else ""
            if (loaded != null) {
                fitWindow(loaded)
                val visible = picture.visibleImageSize()
                LOG.info(
                    "CodeFish 大图已显示 image=${index + 1}/${images.size} " +
                        "size=${loaded.iconWidth}×${loaded.iconHeight} fitted=${visible.width}×${visible.height}"
                )
            } else {
                LOG.warn("CodeFish 大图加载失败 image=${index + 1}/${images.size}")
            }
        }
    }

    /** 优先按当前图片尺寸调整窗口，给窗口边框与导航按钮保留空间。 */
    private fun fitWindow(image: ImageIcon) {
        val dialog = window ?: return
        val screen = dialog.graphicsConfiguration ?: return
        val bounds = screen.bounds
        val insets = Toolkit.getDefaultToolkit().getScreenInsets(screen)
        val usableWidth = bounds.width - insets.left - insets.right
        val usableHeight = bounds.height - insets.top - insets.bottom
        val frameWidth = (dialog.width - picture.width).coerceAtLeast(0)
        val frameHeight = (dialog.height - picture.height).coerceAtLeast(0)
        val maximumWidth = (usableWidth * 0.88).roundToInt()
        val maximumHeight = (usableHeight * 0.88).roundToInt()
        val fitted = fitPicture(image, maximumWidth - frameWidth, maximumHeight - frameHeight)
        val width = maxOf(fitted.width, controls.preferredSize.width, JBUI.scale(220))
            .plus(frameWidth).coerceAtMost(maximumWidth)
        val height = (fitted.height + frameHeight).coerceAtMost(maximumHeight)
        val left = bounds.x + insets.left
        val top = bounds.y + insets.top
        val x = (dialog.x + (dialog.width - width) / 2).coerceIn(left, left + usableWidth - width)
        val y = (dialog.y + (dialog.height - height) / 2).coerceIn(top, top + usableHeight - height)
        dialog.setBounds(x, y, width, height)
        dialog.validate()
    }

    /** 关闭时取消当前大图请求。 */
    override fun dispose() {
        request?.cancel()
        super.dispose()
    }

    private companion object {
        val LOG = Logger.getInstance(PictureDialog::class.java)
    }
}

/** 在窗口缩小时继续显示整图，绘制过程不创建新的缩放图片。 */
private class FitPictureLabel : JBLabel() {
    var image: ImageIcon? = null
        set(value) {
            field = value
            repaint()
        }

    init {
        horizontalAlignment = SwingConstants.CENTER
        verticalAlignment = SwingConstants.CENTER
    }

    /** 返回画布里实际显示的图片尺寸。 */
    fun visibleImageSize(): Dimension = image?.let { fitPicture(it, width, height) } ?: Dimension()

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val icon = image ?: return
        val size = visibleImageSize()
        if (size.width <= 0 || size.height <= 0) return
        val canvas = graphics.create() as Graphics2D
        try {
            canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            canvas.drawImage(icon.image, (width - size.width) / 2, (height - size.height) / 2, size.width, size.height, this)
        } finally {
            canvas.dispose()
        }
    }
}

/** 按宽高共同计算缩放比例，小图保留原尺寸。 */
private fun fitPicture(image: ImageIcon, maxWidth: Int, maxHeight: Int): Dimension {
    if (maxWidth <= 0 || maxHeight <= 0) return Dimension()
    val ratio = minOf(1.0, maxWidth.toDouble() / image.iconWidth, maxHeight.toDouble() / image.iconHeight)
    return Dimension((image.iconWidth * ratio).roundToInt().coerceAtLeast(1), (image.iconHeight * ratio).roundToInt().coerceAtLeast(1))
}
