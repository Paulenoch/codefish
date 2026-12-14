package com.codefish

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.net.URI
import javax.swing.JComponent

internal const val DEFAULT_ENDPOINT = "http://127.0.0.1:18060"
private val timeoutChoices = arrayOf(30, 60, 120)
private val cacheChoices = arrayOf(10, 50, 100)
// 鼠标离开面板多久后自动切到工作画面，0 为关闭
private val coverChoices = arrayOf(0, 15, 30, 60, 120)
private val summaryChoices = arrayOf(0, 3, 6, 12)

internal data class CodeFishOptions(
    var endpoint: String = DEFAULT_ENDPOINT,
    var timeoutSeconds: Int = 60,
    var hasToken: Boolean = false,
    var markdownStyle: Boolean = false,
    var showComments: Boolean = true,
    var loadImages: Boolean = true,
    var prefetchNext: Boolean = true,
    var noteCacheCapacity: Int = 50,
    var summaryBudget: Int = 0,
    var nativeReader: Boolean = false,
    var disguise: Boolean = true,
    var coverSeconds: Int = 30,
)

@Service
@State(name = "CodeFishSettings", storages = [Storage("codefish.xml")])
internal class CodeFishSettings : PersistentStateComponent<CodeFishOptions> {
    internal data class Change(val connectionChanged: Boolean)
    private val updates = MutableSharedFlow<Change>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changes = updates.asSharedFlow()

    @Volatile
    private var options = CodeFishOptions()

    override fun getState(): CodeFishOptions = options.copy()

    /** IDE 恢复设置时校验地址与可选数值，保证手工修改 XML 后仍可启动。 */
    override fun loadState(state: CodeFishOptions) {
        options = state.copy(
            endpoint = normalizeEndpoint(state.endpoint) ?: DEFAULT_ENDPOINT,
            timeoutSeconds = state.timeoutSeconds.takeIf { it in timeoutChoices } ?: 60,
            noteCacheCapacity = state.noteCacheCapacity.takeIf { it in cacheChoices } ?: 50,
            summaryBudget = state.summaryBudget.takeIf { it in summaryChoices } ?: 0,
            coverSeconds = state.coverSeconds.takeIf { it in coverChoices } ?: 30,
        )
    }

    /** 凭证按服务地址保存到 IDE PasswordSafe，不进入持久化 XML。 */
    fun getToken(endpoint: String, hasToken: Boolean): String? =
        if (hasToken) PasswordSafe.instance.getPassword(credentials(endpoint)) else null

    /** 应用设置并通知各个项目及时更新阅读器和请求配置。 */
    fun apply(options: CodeFishOptions, token: String) {
        val old = this.options
        val credentialsChanged = getToken(options.endpoint, old.hasToken && old.endpoint == options.endpoint).orEmpty() != token
        if (credentialsChanged) PasswordSafe.instance.setPassword(credentials(options.endpoint), token.ifBlank { null })
        this.options = options.copy(hasToken = token.isNotBlank())
        updates.tryEmit(Change(credentialsChanged || old.endpoint != options.endpoint || old.timeoutSeconds != options.timeoutSeconds))
    }

    /** 将凭证绑定到同一个服务地址，切换地址时不会复用旧 Token。 */
    private fun credentials(endpoint: String) = CredentialAttributes("CodeFish MCP", endpoint)
}

/** MCP 地址只接受带主机的 HTTP(S) 基础地址。 */
internal fun normalizeEndpoint(raw: String): String? {
    val value = raw.trim().trimEnd('/')
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    return value.takeIf {
        uri.scheme in listOf("http", "https") && uri.host != null && uri.userInfo == null &&
            uri.query == null && uri.fragment == null && uri.path in listOf("", "/")
    }
}

class CodeFishConfigurable : Configurable {
    private val settings: CodeFishSettings get() = service()
    private val endpoint = JBTextField(32)
    private val token = JBPasswordField().apply { columns = 32 }
    private val timeout = ComboBox(timeoutChoices)
    private val mode = ComboBox(arrayOf("纯文本", "Markdown 风格"))
    private val comments = JBCheckBox("打开笔记时显示评论")
    private val images = JBCheckBox("自动加载封面和笔记缩略图")
    private val prefetch = JBCheckBox("预加载首页首条、停留的卡片和后续笔记")
    private val capacity = ComboBox(cacheChoices)
    private val summaries = ComboBox(summaryChoices)
    private val nativeReader = JBCheckBox("使用原生 Swing 阅读器")
    private val disguise = JBCheckBox("伪装成 Claude 会话")
    private val coverDelay = ComboBox(coverChoices)
    private var originalToken = ""

    override fun getDisplayName(): String = "CodeFish"

    /** 按 IDE 表单样式组织连接、显示和性能选项。 */
    override fun createComponent(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("MCP 地址", endpoint)
        .addLabeledComponent("请求超时（秒）", timeout)
        .addLabeledComponent("Bearer Token", token)
        .addSeparator()
        .addLabeledComponent("正文样式", mode)
        .addComponent(comments)
        .addComponent(images)
        .addComponent(nativeReader)
        .addComponent(disguise)
        .addLabeledComponent("鼠标离开后自动切到工作画面（秒，0 为关闭）", coverDelay)
        .addSeparator()
        .addComponent(prefetch)
        .addLabeledComponent("详情缓存条数", capacity)
        .addLabeledComponent("每次浏览自动补摘要上限（0 为关闭）", summaries)
        .addComponentFillVertically(javax.swing.JPanel(), 0)
        .panel

    /** 保存按钮只在选项或凭证发生变化时可用。 */
    override fun isModified(): Boolean = form() != settings.state || String(token.password) != originalToken

    /** 检查输入的地址，然后保存到 IDE 全局配置。 */
    override fun apply() {
        val current = form()
        val address = normalizeEndpoint(current.endpoint)
            ?: throw ConfigurationException("请输入有效的 HTTP(S) 服务地址，例如 $DEFAULT_ENDPOINT。")
        val requestedToken = String(token.password).trim()
        if (address != settings.state.endpoint && requestedToken.isNotEmpty() && requestedToken == originalToken) {
            throw ConfigurationException("MCP 地址已变更，请清除旧 Token 或填入新地址的 Token。")
        }
        settings.apply(current.copy(endpoint = address), requestedToken)
        reset()
    }

    /** 打开或重置设置页时载入已保存的值。 */
    override fun reset() {
        val state = settings.state
        endpoint.text = state.endpoint
        timeout.selectedItem = state.timeoutSeconds
        mode.selectedIndex = if (state.markdownStyle) 1 else 0
        comments.isSelected = state.showComments
        images.isSelected = state.loadImages
        prefetch.isSelected = state.prefetchNext
        capacity.selectedItem = state.noteCacheCapacity
        summaries.selectedItem = state.summaryBudget
        nativeReader.isSelected = state.nativeReader
        disguise.isSelected = state.disguise
        coverDelay.selectedItem = state.coverSeconds
        originalToken = settings.getToken(state.endpoint, state.hasToken).orEmpty()
        token.text = originalToken
    }

    /** 将界面各字段映射为可持久化的设置。 */
    private fun form(): CodeFishOptions = CodeFishOptions(
        endpoint = endpoint.text,
        timeoutSeconds = timeout.selectedItem as Int,
        hasToken = token.password.isNotEmpty(),
        markdownStyle = mode.selectedIndex == 1,
        showComments = comments.isSelected,
        loadImages = images.isSelected,
        prefetchNext = prefetch.isSelected,
        noteCacheCapacity = capacity.selectedItem as Int,
        summaryBudget = summaries.selectedItem as Int,
        nativeReader = nativeReader.isSelected,
        disguise = disguise.isSelected,
        coverSeconds = coverDelay.selectedItem as Int,
    )
}
