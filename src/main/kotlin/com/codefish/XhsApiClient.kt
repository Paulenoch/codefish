package com.codefish

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.application.PathManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import com.intellij.openapi.application.EDT
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.io.ByteArrayOutputStream
import com.twelvemonkeys.imageio.plugins.webp.WebPImageReaderSpi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CompletionException
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.swing.ImageIcon
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil
import kotlin.math.roundToInt

internal interface ContentProvider {
    val platform: Platform
    suspend fun checkHealth()
    suspend fun isLoggedIn(): Boolean
    suspend fun getFeeds(snapshot: FeedSnapshot?, refresh: Boolean = true): FeedSnapshot
    suspend fun search(keyword: String): List<FeedItem>
    suspend fun getNoteDetail(item: FeedItem, commentLimit: Int? = null, background: Boolean = false, noteOnly: Boolean = false, replyOf: String? = null, known: List<Comment> = emptyList(), reusePage: Boolean = true): Note?
}

internal data class Platform(val id: String, val title: String, val enabled: Boolean, val moreComments: Boolean = false)

internal object Platforms {
    val xiaohongshu = Platform("xiaohongshu", "小红书 / Xiaohongshu", enabled = true, moreComments = true)
    val entries = listOf(xiaohongshu, Platform("zhihu", "知乎 / Zhihu", enabled = false))

    /** 只有已注册的平台才能创建客户端。 */
    fun provider(id: String, settings: CodeFishSettings): ContentProvider? =
        if (id == xiaohongshu.id) XhsApiClient(settings) else null
}

@Serializable
internal data class NoteKey(val platform: String, val id: String)

@Serializable
internal data class FeedItem(
    val key: NoteKey, val token: String, val title: String, val author: String, val coverUrl: String?,
    val summary: String?, val likedCount: String?, val commentCount: String?, val collectedCount: String?,
) {
    val id: String get() = key.id
}

// 只保存推荐卡片及打开笔记所需的引用，MCP 鉴权信息不进入缓存。
@Serializable
internal data class FeedSnapshot(val items: List<FeedItem>, val cacheScope: String, val createdAt: Long)

internal data class NoteImage(val thumbnailUrl: String, val fullUrl: String)

internal data class Note(
    val title: String,
    val author: String,
    val content: String,
    val likedCount: String,
    val images: List<NoteImage>,
    val comments: List<Comment>,
    val hasMoreComments: Boolean,
    val commentCount: String?,
    val commentsPending: Boolean = false,
    val emojis: Map<String, String> = emptyMap(),
)

internal data class Comment(
    val id: String?, val author: String, val content: String, val replies: List<Comment>,
    val likedCount: String?, val replyCount: Int?, val replyTo: String?,
    val pictures: List<NoteImage> = emptyList(),
) {
    /** 兼容省略评论 ID 的旧响应。 */
    fun key(): Any = id?.takeIf(String::isNotBlank) ?: (author to content)
}

internal class XhsApiException(
    message: String, val loginRequired: Boolean = false, val serviceUnavailable: Boolean = false,
) : IOException(message)

internal class XhsApiClient(private val settings: CodeFishSettings) : ContentProvider {
    override val platform = Platforms.xiaohongshu
    private val json = Json { ignoreUnknownKeys = true }
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    /** 确认本机服务可以接收 REST 请求。 */
    override suspend fun checkHealth() {
        request<HealthDto>("/health")
    }

    /** 使用服务端的登录状态，插件不接触小红书 Cookie。 */
    override suspend fun isLoggedIn(): Boolean =
        browserLane.withPermit { request<LoginDto>("/api/v1/login/status").loggedIn }

    /** 取得推荐结果并保留打开笔记所需的 ID 和 token。 */
    override suspend fun getFeeds(snapshot: FeedSnapshot?, refresh: Boolean): FeedSnapshot {
        // 老版本忽略请求头并正常返回列表。新版本在登录文件未变化时才允许复用。
        // 缓存校验和恢复不在本地等待预取，服务端合并同一登录会话的恢复请求。
        val result = request<FeedsDto>("/api/v1/feeds/list", feedScope = snapshot?.cacheScope, feedMode = if (refresh) "refresh" else "restore")
        if (snapshot != null && result.reuseCached) return snapshot
        val items = result.toItems()
        LOG.info("CodeFish 推荐返回 refresh=$refresh count=${items.size} summaries=${items.count { it.summary != null }}")
        return FeedSnapshot(items, result.cacheScope, result.createdAt ?: System.currentTimeMillis())
    }

    /** 用 JSON 发送关键词，复用推荐列表的数据映射。 */
    override suspend fun search(keyword: String): List<FeedItem> =
        browserLane.withPermit { request<FeedsDto>("/api/v1/feeds/search", json.encodeToString(SearchRequest(keyword))).toItems() }

    /** 读取正文与首批评论，保留上游已返回的二级回复。 */
    override suspend fun getNoteDetail(item: FeedItem, commentLimit: Int?, background: Boolean, noteOnly: Boolean, replyOf: String?, known: List<Comment>, reusePage: Boolean): Note? {
        if (!background) return browserLane.withPermit { fetchDetail(item, commentLimit, noteOnly, replyOf, known, false, reusePage) }
        // 低优先级任务只使用空闲通道，不排在主动操作前面。
        if (!browserLane.tryAcquire()) return null
        return try {
            fetchDetail(item, commentLimit, noteOnly, replyOf, known, true, reusePage)
        } finally {
            browserLane.release()
        }
    }

    /** 优先取正文，已就绪的评论随正文返回。旧 MCP 忽略增量参数，继续合并完整结果。 */
    private suspend fun fetchDetail(item: FeedItem, commentLimit: Int?, noteOnly: Boolean, replyOf: String?, known: List<Comment>, background: Boolean, reusePage: Boolean): Note? {
        // 仅传 ID 和已有回复数，允许旧 MCP 忽略字段后返回完整列表。
        val counts = buildMap { for (comment in known) comment.id?.let { put(it, comment.replies.size) } }
        val config = commentLimit?.let(::CommentLoadRequest)
        val body = json.encodeToString(DetailRequest(item.id, item.token, config != null, config, noteOnly, reusePage = reusePage, expandCommentId = replyOf, knownComments = counts))
        val detail = request<DetailEnvelopeDto>("/api/v1/feeds/detail", body, item.id, background = background)
        if (detail.feedId != item.id) throw XhsApiException("服务返回了另一篇笔记，请重试。")
        if (background && detail.skipped) return null
        val data = detail.data ?: throw XhsApiException("服务未返回笔记，请重试。")
        val note = data.note
        return Note(
            title = note.title.orEmpty().ifBlank { item.title },
            author = note.user.name().ifBlank { item.author },
            content = note.desc.orEmpty(),
            likedCount = note.interactInfo?.likedCount.orEmpty(),
            images = note.images.orEmpty().mapNotNull(ImageDto::toNoteImage),
            comments = data.comments?.list.orEmpty().map { it.toComment(includeReplies = true) },
            // 评论未读时保留加载入口
            hasMoreComments = detail.commentsPending || data.comments?.hasMore == true,
            commentCount = note.interactInfo?.commentCount?.takeIf(String::isNotBlank),
            commentsPending = detail.commentsPending,
            emojis = data.emojis.orEmpty(),
        )
    }

    /** 取消等待时中断 HTTP，MCP 随之停止读取，通道立即让给下一个请求。 */
    private suspend fun send(request: HttpRequest): HttpResponse<String> = suspendCancellableCoroutine { waiting ->
        val future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        waiting.invokeOnCancellation { future.cancel(true) }
        future.whenComplete { response, error ->
            if (error == null) waiting.resume(response)
            else waiting.resumeWithException((error as? CompletionException)?.cause ?: error)
        }
    }

    /** 统一处理 HTTP 状态和响应结构。日志保留定位字段，省略账号、请求体和上游响应内容。 */
    private suspend inline fun <reified T> request(path: String, body: String? = null, noteId: String? = null, feedScope: String? = null, feedMode: String? = null, background: Boolean = false): T {
        val options = settings.state
        val request = HttpRequest.newBuilder(URI.create(options.endpoint).resolve(path))
            .timeout(Duration.ofSeconds(options.timeoutSeconds.toLong()))
            .header("Accept", "application/json")
            .apply {
                if (background) header("X-CodeFish-Priority", "prefetch")
                if (feedMode != null) header("X-CodeFish-Feed-Mode", feedMode)
                if (feedScope != null) header("X-CodeFish-Feed-Scope", feedScope)
                if (path != "/health") {
                    settings.getToken(options.endpoint, options.hasToken)?.let { header("Authorization", "Bearer $it") }
                }
                if (body != null) {
                    header("Content-Type", "application/json")
                    POST(HttpRequest.BodyPublishers.ofString(body))
                }
            }.build()

        val operation = if (noteId == null) path else "$path noteId=$noteId"
        val startedAt = System.nanoTime()
        try {
            val response = send(request)
            val status = response.statusCode()
            if (status !in 200..299) {
                val error = runCatching { json.decodeFromString<ApiErrorDto>(response.body()) }.getOrNull()
                val code = error?.code
                LOG.warn("CodeFish HTTP $operation status=$status code=$code")
                // 当前 MCP 将登录重定向原因包在 detail 文本里，详情不写日志。
                if (error?.details?.contains("登录态已失效：请求被重定向到登录页") == true) {
                    throw XhsApiException("小红书登录已失效，请重新扫码登录。", loginRequired = true)
                }
                throw XhsApiException(
                    when {
                        status == 401 -> "本地 MCP 鉴权失败（HTTP 401）。"
                        code == "LIST_FEEDS_FAILED" -> "MCP 暂未取得推荐笔记。可重试或直接搜索。"
                        path == "/api/v1/login/status" -> "MCP 无法检查登录状态（HTTP $status），请重试。"
                        else -> "MCP 请求失败（HTTP $status${code?.let { " · $it" }.orEmpty()}）。"
                    }
                )
            }

            val envelope = json.decodeFromString<ApiEnvelopeDto>(response.body())
            val data = envelope.data
            if (!envelope.success || data == null) throw SerializationException("missing successful response")
            val result = json.decodeFromJsonElement<T>(data)
            LOG.info("CodeFish HTTP $operation status=$status elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
            return result
        } catch (error: CancellationException) {
            LOG.debug("CodeFish HTTP $operation cancelled")
            throw error
        } catch (error: HttpTimeoutException) {
            LOG.warn("CodeFish HTTP $operation timeout")
            throw XhsApiException("请求超时，请重试。", serviceUnavailable = true)
        } catch (error: ConnectException) {
            LOG.warn("CodeFish HTTP $operation connection refused")
            throw XhsApiException("无法连接 MCP，请确认 ${options.endpoint} 上的服务已启动。", serviceUnavailable = true)
        } catch (error: SerializationException) {
            LOG.warn("CodeFish HTTP $operation invalid response shape")
            throw XhsApiException("MCP 响应格式不匹配，请检查服务版本。")
        } catch (error: IOException) {
            if (error is XhsApiException) throw error
            LOG.warn("CodeFish HTTP $operation ${error.javaClass.simpleName}")
            throw XhsApiException("本地 MCP 请求中断，请重试。", serviceUnavailable = true)
        }
    }

    /** 跳过无法打开的记录并按笔记 ID 去重，保留服务端顺序。 */
    private fun FeedsDto.toItems(): List<FeedItem> = feeds.orEmpty().mapNotNull { feed ->
        val id = feed.id?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val token = feed.token?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        if (feed.modelType != null && feed.modelType != "note") return@mapNotNull null
        val card = feed.card ?: return@mapNotNull null
        FeedItem(
            NoteKey(platform.id, id), token, card.title.orEmpty().ifBlank { "无标题" }, card.user.name(),
            card.cover?.thumbnailUrl(), card.summary?.takeIf(String::isNotBlank) ?: card.desc?.takeIf(String::isNotBlank),
            card.interactInfo?.likedCount?.takeIf(String::isNotBlank),
            card.interactInfo?.commentCount?.takeIf(String::isNotBlank),
            card.interactInfo?.collectedCount?.takeIf(String::isNotBlank),
        )
    }.distinctBy(FeedItem::key)

    /** 兼容列表和详情中两种昵称字段。 */
    private fun UserDto?.name(): String = this?.nickname.orEmpty().ifBlank { this?.nickName.orEmpty() }

    /** 将已返回的两级评论转换为阅读器使用的文本模型。 */
    private fun CommentDto.toComment(includeReplies: Boolean): Comment = Comment(
        id, user.name(), content.orEmpty(), if (includeReplies) replies.orEmpty().map { it.toComment(false) } else emptyList(),
        likeCount?.takeIf(String::isNotBlank), subCommentCount?.toIntOrNull()?.takeIf { it >= 0 },
        targetComment?.user.name().takeIf(String::isNotBlank),
        pictures.orEmpty().mapNotNull(ImageDto::toNoteImage),
    )

    private companion object {
        val LOG = Logger.getInstance(XhsApiClient::class.java)
        val browserLane = Semaphore(1)
    }
}

@Serializable
private data class ApiEnvelopeDto(val success: Boolean = false, val data: JsonElement? = null)

@Serializable
private data class ApiErrorDto(val code: String? = null, val details: String? = null)

@Serializable
private data class HealthDto(val status: String)

@Serializable
private data class LoginDto(@SerialName("is_logged_in") val loggedIn: Boolean)

@Serializable
private data class FeedsDto(val feeds: List<FeedDto>? = null, val cacheScope: String = "", val reuseCached: Boolean = false, val createdAt: Long? = null)

@Serializable
private data class FeedDto(
    val id: String? = null,
    @SerialName("xsecToken") val token: String? = null,
    val modelType: String? = null,
    @SerialName("noteCard") val card: CardDto? = null,
)

@Serializable
private data class CardDto(
    @SerialName("displayTitle") val title: String? = null,
    val user: UserDto? = null,
    val cover: ImageDto? = null,
    val desc: String? = null,
    val summary: String? = null,
    val interactInfo: InteractDto? = null,
)

@Serializable
private data class ImageDto(val urlPre: String? = null, val urlDefault: String? = null, val url: String? = null) {
    /** 列表优先使用预览尺寸，兼容只返回默认地址的卡片。 */
    fun thumbnailUrl(): String? = firstUrl(urlPre, urlDefault, url)

    /** 保留两种尺寸，站点只返回一种时复用该地址。 */
    fun toNoteImage(): NoteImage? {
        val thumbnail = thumbnailUrl() ?: return null
        return NoteImage(thumbnail, firstUrl(urlDefault, urlPre, url) ?: thumbnail)
    }

    private fun firstUrl(vararg urls: String?): String? = urls.firstOrNull { !it.isNullOrBlank() }
}

@Serializable
private data class UserDto(val nickname: String? = null, val nickName: String? = null)

@Serializable
private data class SearchRequest(val keyword: String)

@Serializable
private data class DetailRequest(
    @SerialName("feed_id") val feedId: String,
    @SerialName("xsec_token") val token: String,
    @SerialName("load_all_comments") val loadAllComments: Boolean = false,
    @SerialName("comment_config") val commentConfig: CommentLoadRequest? = null,
    @SerialName("note_only") val noteOnly: Boolean = false,
    @SerialName("reuse_page") val reusePage: Boolean = false,
    @SerialName("expand_comment_id") val expandCommentId: String? = null,
    @SerialName("known_comments") val knownComments: Map<String, Int>,
)

@Serializable
private data class CommentLoadRequest(@SerialName("max_comment_items") val maxCommentItems: Int)

@Serializable
private data class DetailEnvelopeDto(@SerialName("feed_id") val feedId: String, val data: NoteWithCommentsDto? = null, val skipped: Boolean = false,
    @SerialName("comments_pending") val commentsPending: Boolean = false,
)

@Serializable
private data class NoteWithCommentsDto(val note: NoteDto, val comments: CommentsDto? = null, val emojis: Map<String, String>? = null)

@Serializable
private data class NoteDto(
    val title: String? = null,
    val desc: String? = null,
    val user: UserDto? = null,
    val interactInfo: InteractDto? = null,
    @SerialName("imageList") val images: List<ImageDto>? = null,
)

@Serializable
private data class InteractDto(val likedCount: String? = null, val commentCount: String? = null, val collectedCount: String? = null)

@Serializable
private data class CommentsDto(val list: List<CommentDto>? = null, val hasMore: Boolean = false)

@Serializable
private data class CommentDto(
    val id: String? = null,
    val content: String? = null,
    @SerialName("userInfo") val user: UserDto? = null,
    @SerialName("subComments") val replies: List<CommentDto>? = null,
    val likeCount: String? = null,
    val subCommentCount: String? = null,
    val targetComment: CommentDto? = null,
    val pictures: List<ImageDto>? = null,
)

internal enum class ImagePriority { COVER, NOTE, ORIGINAL }

/** 项目级短期缓存。文件读写只在 IO 线程上进行，清理时拒绝旧请求回填。 */
internal class ReaderDiskCache(projectHash: String) {
    private val directory = PathManager.getSystemDir().resolve("codefish").resolve(digest(projectHash))
    private val feed = directory.resolve("feed.json")
    private val thumbnails by lazy {
        // 启动时只扫描一次，之后按写入顺序淘汰。
        Files.createDirectories(directory)
        Files.newDirectoryStream(directory, "*.png").use { paths ->
            paths.sortedBy { it.toFile().lastModified() }.toCollection(linkedSetOf())
        }
    }
    @Volatile var generation = 0L
        private set

    /** 文件名不包含项目路径和 CDN 签名参数。 */
    private fun digest(value: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

    /** 缓存不可写、损坏或版本不兼容时仍然走正常网络请求。 */
    private inline fun <T> optional(action: () -> T): T? = try {
        action()
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        LOG.info("CodeFish 跳过磁盘缓存 reason=${error.javaClass.simpleName}")
        null
    }

    /** 跨重启只恢复近期推荐，过期时间沿用详情缓存。 */
    @Synchronized fun snapshot(): FeedSnapshot? = optional {
        if (!Files.isRegularFile(feed) || Files.size(feed) > MAX_FEED_BYTES) return null
        val cached = Json.decodeFromString<FeedSnapshot>(Files.readString(feed))
        cached.takeIf { it.items.isNotEmpty() && it.cacheScope.matches(SCOPE) && System.currentTimeMillis() - it.createdAt in 0 until TTL_MS }
    }

    /** 手动刷新后替换快照，旧 MCP 没有会话标记时不落盘。 */
    @Synchronized fun save(snapshot: FeedSnapshot, expected: Long) {
        if (expected != generation) return
        optional {
            val bytes = Json.encodeToString(snapshot).toByteArray()
            if (snapshot.items.isEmpty() || !snapshot.cacheScope.matches(SCOPE) || bytes.size > MAX_FEED_BYTES) Files.deleteIfExists(feed)
            else write(feed, bytes)
        }
    }

    /** 用完整 URL 和尺寸匹配缩略图，原图不持久化。 */
    @Synchronized fun thumbnail(url: String, size: Int): ByteArray? = optional {
        val path = directory.resolve(digest("$size:$url") + ".png")
        if (path !in thumbnails || Files.size(path) > MAX_THUMB_BYTES) null else Files.readAllBytes(path)
    }

    /** 只缓存已经缩放并重新编码的小图，磁盘条目上限与内存一致。 */
    @Synchronized fun saveThumbnail(url: String, size: Int, bytes: ByteArray, expected: Long) {
        if (expected != generation || bytes.size > MAX_THUMB_BYTES) return
        optional {
            val path = directory.resolve(digest("$size:$url") + ".png")
            write(path, bytes)
            thumbnails.add(path)
            while (thumbnails.size > PREVIEW_LIMIT) {
                val oldest = thumbnails.first()
                Files.deleteIfExists(oldest)
                thumbnails.remove(oldest)
            }
        }
    }

    /** 同目录原子替换，异常退出时不留下半份推荐或图片。 */
    private fun write(path: Path, bytes: ByteArray) {
        Files.createDirectories(directory)
        val temp = Files.createTempFile(directory, "reader-", ".tmp")
        try {
            Files.write(temp, bytes)
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** 在主线程立即作废旧任务，磁盘清理由后台完成。 */
    fun invalidate() { generation++ }

    /** 只删除阅读器拥有的快照和缩略图。 */
    @Synchronized fun clear() {
        optional {
            Files.deleteIfExists(feed)
            thumbnails.forEach { Files.deleteIfExists(it) }
            thumbnails.clear()
        }
    }

    companion object {
        private val LOG = Logger.getInstance(ReaderDiskCache::class.java)
        private val SCOPE = Regex("[a-f0-9]{64}")
        private val TTL_MS = Duration.ofMinutes(15).toMillis()
        private const val MAX_FEED_BYTES = 2 * 1024 * 1024
        private const val MAX_THUMB_BYTES = 128 * 1024
        const val PREVIEW_LIMIT = 128
    }
}

/** Swing 复用解码后的像素，JCEF 复用同一小图的 PNG。 */
internal class ReaderThumbnail(icon: ImageIcon, val png: ByteArray) : ImageIcon(icon.image) {
    // 相同缩略图滚回视区时保持 URL 稳定，避免浏览器重复加载。
    val resourceId by lazy { java.util.UUID.randomUUID().toString() }
}

/** 从 CDN 加载图片，限制并发与解码尺寸，避免滚动列表时占用 IDE 线程。 */
internal class ReaderImages(private val scope: CoroutineScope, private val disk: ReaderDiskCache) {
    private data class Key(val url: String, val size: Int)

    private val coverPermits = Semaphore(3)
    private val notePermits = Semaphore(3)
    private val fullImagePermit = Semaphore(1)
    private val previews = object : LinkedHashMap<Key, ImageIcon>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, ImageIcon>): Boolean = size > ReaderDiskCache.PREVIEW_LIMIT
    }

    /** 返回已解码的缩略图，列表绘制时不启动网络请求。 */
    fun cached(url: String, size: Int): ImageIcon? = previews[Key(url, size)]

    private class Flight(val result: Deferred<ImageIcon?>, var users: Int = 0)
    private val pending = mutableMapOf<Key, Flight>()

    /** 旧请求不再提供给清理后的读者，已取消的界面任务自行退出。 */
    fun clear() {
        previews.clear()
        pending.clear()
    }

    /** 合并预加载和前台相同缩略图的请求，最后一个使用者离开时取消排队。 */
    suspend fun load(url: String, size: Int, priority: ImagePriority): ImageIcon? {
        if (priority == ImagePriority.ORIGINAL) return fetch(url, size, priority)
        cached(url, size)?.let { return it }
        val key = Key(url, size)
        val flight = pending.getOrPut(key) { Flight(scope.async(Dispatchers.EDT) { fetch(url, size, priority) }) }
        flight.users++
        try {
            val icon = flight.result.await()
            if (icon != null && pending[key] === flight) previews[key] = icon
            return icon
        } finally {
            if (--flight.users == 0) {
                pending.remove(key, flight)
                flight.result.cancel()
            }
        }
    }

    /** 先读已缩放的图片，缺失时才访问 CDN。大图保持独立并发限制。 */
    private suspend fun fetch(url: String, size: Int, priority: ImagePriority): ImageIcon? {
        val generation = disk.generation
        val preview = priority != ImagePriority.ORIGINAL
        val permits = when (priority) {
            ImagePriority.COVER -> coverPermits
            ImagePriority.NOTE -> notePermits
            ImagePriority.ORIGINAL -> fullImagePermit
        }
        return permits.withPermit {
            withContext(Dispatchers.IO) {
                if (preview) {
                    val bytes = disk.thumbnail(url, size)
                    if (bytes != null) {
                        val icon = try { decode(bytes, size) } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
                        if (icon != null) return@withContext ReaderThumbnail(icon, bytes)
                    }
                }
                try {
                    val icon = decode(download(url), size) ?: return@withContext null
                    if (preview) {
                        val output = ByteArrayOutputStream()
                        try {
                            if (ImageIO.write(icon.image as BufferedImage, "png", output)) {
                                val bytes = output.toByteArray()
                                disk.saveThumbnail(url, size, bytes, generation)
                                return@withContext ReaderThumbnail(icon, bytes)
                            }
                        } catch (_: IOException) {
                            LOG.debug("CodeFish 跳过缩略图写入")
                        }
                    }
                    icon
                } catch (error: IOException) {
                    LOG.debug("CodeFish 图片加载失败：${error.javaClass.simpleName}")
                    null
                } catch (error: IllegalArgumentException) {
                    LOG.debug("CodeFish 图片地址或格式无效")
                    null
                }
            }
        }
    }

    /** 只读取小红书图片 CDN，禁止重定向并限制单次响应体积。 */
    private fun download(rawUrl: String): ByteArray {
        val uri = URI.create(rawUrl)
        val host = uri.host?.lowercase().orEmpty()
        if (uri.scheme !in listOf("https", "http") || uri.userInfo != null || uri.port != -1 ||
            !host.endsWith(".xhscdn.com") && host != EMOJI_HOST
        ) throw IOException("unsupported image URL")
        val connection = uri.toURL().openConnection() as HttpURLConnection
        // 正常读完并关闭响应流后让 JDK 复用 CDN 连接；异常或超限时才断开。
        var complete = false
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 8_000
            connection.setRequestProperty("Accept", "image/webp,image/*")
            if (connection.responseCode !in 200..299) throw IOException("image HTTP status")
            if (connection.contentType?.startsWith("image/", ignoreCase = true) != true) throw IOException("unsupported image type")
            if (connection.contentLengthLong > MAX_IMAGE_BYTES) throw IOException("image too large")
            return connection.inputStream.use { input ->
                input.readNBytes(MAX_IMAGE_BYTES + 1).also { if (it.size > MAX_IMAGE_BYTES) throw IOException("image too large") }
            }.also { complete = true }
        } finally {
            if (!complete) connection.disconnect()
        }
    }

    /** 上游常返回 WebP，优先使用对应解码器，其他常见格式由 JDK 处理。 */
    private fun decode(bytes: ByteArray, size: Int): ImageIcon? {
        MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            val webp = WebPImageReaderSpi()
            val reader = if (webp.canDecodeInput(input)) webp.createReaderInstance()
                else ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.setInput(input, true, true)
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width < 1 || height < 1 || width.toLong() * height > MAX_SOURCE_PIXELS) return null
                val sample = ceil(maxOf(width, height) / (size * 2.0)).toInt().coerceAtLeast(1)
                val parameters = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
                val source = reader.read(0, parameters)
                val ratio = minOf(1.0, size.toDouble() / maxOf(source.width, source.height))
                if (ratio == 1.0) return ImageIcon(source)
                val scaled = BufferedImage(
                    (source.width * ratio).roundToInt().coerceAtLeast(1),
                    (source.height * ratio).roundToInt().coerceAtLeast(1),
                    BufferedImage.TYPE_INT_ARGB,
                )
                val graphics = scaled.createGraphics()
                try {
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    graphics.drawImage(source, 0, 0, scaled.width, scaled.height, null)
                } finally {
                    graphics.dispose()
                }
                return ImageIcon(scaled)
            } finally {
                reader.dispose()
            }
        }
    }

    private companion object {
        val LOG = Logger.getInstance(ReaderImages::class.java)
        // 小红书表情图片所在的静态资源域名
        const val EMOJI_HOST = "picasso-static.xiaohongshu.com"
        const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
        const val MAX_SOURCE_PIXELS = 24_000_000
    }
}
