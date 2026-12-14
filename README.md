# CodeFish

![CodeFish · 摸鱼的异步非阻塞实现。Claude 和 Codex 写代码，你刷小红书。](docs/images/hero.png)

CodeFish 把 **Claude Code、Codex 和小红书阅读器**放进 GoLand 的同一个侧栏。让 Claude 查一段调用链，切到 Reader 看两条笔记，等图标亮起再回去看结果。切换页面时，阅读位置和会话草稿都留在原处。

[安装插件](#安装插件) · [接入小红书](#接入小红书) · [第一次使用](#第一次使用) · [阅读命令](#阅读命令) · [常见问题](#常见问题) · [参与贡献](#参与贡献)

## 安装插件

下面以 **macOS Apple Silicon + GoLand 2026.3.1** 为例。插件最低支持 GoLand 2026.2（构建号 262），完整的三页界面需要 IDE 自带的 JCEF。CodeFish 是独立项目，与 OpenAI、Anthropic、JetBrains 和小红书均无官方关联。

### 1. 从源码构建

安装 GoLand、Git、JDK 25 和带 npm 的 Node.js（20.19+ 或 22.12+）。下面直接用 GoLand 自带的 JBR 25。首次构建需要联网，Gradle Wrapper 会下载 Gradle，前端依赖由锁文件安装。

```sh
git clone https://github.com/Paulenoch/codefish.git
cd codefish
export JAVA_HOME=/Applications/GoLand.app/Contents/jbr/Contents/Home
./gradlew check buildPlugin
```

如果 GoLand 装在别处，同时调整 `JAVA_HOME`，并给 Gradle 命令加上 `-PgolandHome=/实际路径/GoLand.app`。

### 2. 在 GoLand 安装 ZIP

1. 打开 **Settings → Plugins**，点齿轮菜单里的 **Install Plugin from Disk…**。
2. 选择 `build/distributions/codefish-2.4.1.zip`，保留 ZIP 格式，按 IDE 提示重启。
3. 打开一个 Go 项目，在右侧工具栏找到 **Claude**。看不到时，打开 **View → Tool Windows** 找到对应窗口。默认开启伪装，关闭后窗口叫 **CodeFish**。

**只用 AI 会话可以跳过小红书配置。** 只看笔记也无需登录任何 AI 账号。

## 接入小红书

Reader 通过仓库自带的 [小红书 MCP](mcp/) 读取推荐、笔记和评论。插件 ZIP 和本地服务分别运行。准备好 [Go](https://go.dev/dl/)（版本见 [go.mod](mcp/go.mod)，当前为 1.27.4）。内置浏览器提供 macOS arm64、Linux amd64、Windows amd64 版本，首次运行会自动下载并校验。

### 1. 编译并扫码登录

在仓库根目录执行以下命令。登录工具和服务使用同一个会话文件，以后正常启动只需要下一步。

```sh
mkdir -p build/mcp
(cd mcp && go build -o ../build/mcp/login ./cmd/login && go build -o ../build/mcp/xiaohongshu-mcp .)
export COOKIES_PATH="$PWD/build/mcp/session.json"
./build/mcp/login
```

用小红书 App 扫码，等终端显示登录成功。这个文件包含登录凭证，别分享，也别提交到 Git。清理 `build/` 会清掉它，需要长期保留时可将两处 `COOKIES_PATH` 都指向仓库外的同一私有路径。

### 2. 启动本机服务

从仓库根目录运行，保持终端打开。以后重启服务也用这条命令。

```sh
COOKIES_PATH="$PWD/build/mcp/session.json" ./build/mcp/xiaohongshu-mcp -port 127.0.0.1:18060
```

在 **Settings → CodeFish** 确认 MCP 地址为 `http://127.0.0.1:18060`，地址末尾无需加 `/mcp`。如果设置了环境变量 `AUTH_TOKEN`，在 **Bearer Token** 填同一个值，IDE 会存入 PasswordSafe。回到 Reader 点 **Recent** 右侧的刷新图标，看到推荐标题和封面就连通了。

> Reader 只提供阅读和本地收藏。独立 MCP 服务还包含发布、评论等写入接口，请只监听本机回环地址，不要把端口暴露到公网。

## 第一次使用

<p align="center">
  <img src="docs/images/agents.png" width="49%" alt="任务提交后，主线程先下班。Claude 和 Codex 在忙，你先看帖。">
  <img src="docs/images/reader.png" width="49%" alt="标题即提问，评论即回答。点开一条笔记，像读一段对话。">
</p>

### 让 Claude 或 Codex 接手一个任务

先在终端确认你想用的客户端已安装并登录。插件复用本机账号和项目配置，不用再给 CodeFish 填模型密钥。

| 入口 | 首次准备 | 在面板里试一下 |
| --- | --- | --- |
| Claude · 橙色星形 | 安装 [Claude Code](https://code.claude.com/docs/en/quickstart)，在项目目录运行 `claude` 完成登录 | 点 `+` 附加选区，问「梳理这段代码的调用关系，只解释，先别改文件」 |
| Codex · 终端图标 | 安装 [Codex](https://developers.openai.com/codex/cli/)，打开桌面端登录或运行 `codex login` | 用 `@` 选择项目文件，输入「列出这里最容易遗漏的边界条件」 |

Claude 的 **⋯ → Return to reader after sending** 控制发送后是否自动回到阅读页。Codex 可以手动切回 Reader。左上角的角标提示任务进行中、等待确认或完成，悬停看状态，点对应图标回到会话。遇到审批请求，先检查命令和文件范围。

两个面板都能粘贴截图、查看 Markdown、展开工具记录、复制代码和跳转到项目文件。出现补丁时，点 **Compare in GoLand** 只读对比变更。主动附加的图片、文件位置和选区会随请求发送给相应模型，请先检查是否含敏感信息。

### 在 Reader 里看一篇笔记

点左上角第一个图标进入 **Reader**。试着输入 `/search 周末徒步`，打开一条结果，再输入 `/find 路线`。如果命中楼中楼，对应回复会展开。点输入框下方的箭头可以逐个跳转。

- **推荐列表**左侧显示标题、已有摘要和作者，右侧显示封面。读过的标题会变淡。悬停或用键盘聚焦后可点书签，在当前项目内收藏。
- **预加载**开启时，首页停留后会提前读取首条推荐。进入阅读页后沿 J/K 方向最多准备后续两篇。若正文还在加载，先显示已有的封面和作者。可在设置中关闭预加载。
- **标题和正文**按对话排版。点 `Read screenshot-1.png` 收起或展开图片，点缩略图看大图。
- **评论和回复**从 `Task review` 开始。点击带 `lines` 的工具行展开回复，继续下滚加载更多评论。
- **Effort** 控制阅读深度。Low 默认折叠评论，Medium 展示首批评论，High 主动请求最多 30 条一级评论。
- **⋯ → Layout** 提供单页、上下分栏和左右分栏。宽度不足 700 CSS 像素时，左右分栏自动改成上下排列。

Reader 的输入框沿用 Claude 外观。默认直接输入文字会搜索小红书，盾牌菜单可切换筛选和页内查找。这里的文字只交给阅读器处理。

## 阅读命令

点击输入框下方的 `/`，或者直接在输入框里键入命令。按 Enter 提交，Shift + Enter 换行。单键快捷键在阅读区生效，输入文字时不会触发。

| 想做什么 | 命令示例 | 快捷键 |
| --- | --- | --- |
| 返回推荐或刷新列表 | `/feed`、`/refresh` | `R` 刷新 |
| 重新搜索小红书 | `/search 咖啡` | `S` 聚焦搜索 |
| 只筛选已加载的列表 | `/filter 上海` | 点筛选词旁的 × 清除 |
| 在正文、评论和回复中查找 | `/find 豆子` | Enter 跳到下一处 |
| 下一篇、上一篇 | `/next`、`/prev` | `J`、`K` |
| 切换评论、图片 | `/comments`、`/images` | `C`、`I` |
| 切换本地收藏、打开历史 | `/save`、`/history` | 可从 `+` 查看 Starred |
| 打开设置、清空当前阅读视图 | `/settings`、`/clear` | 清空视图保留历史 |

## 一键切换

![阅读页按 Esc 切到工作画面，再按一次回到原来的阅读位置。](docs/images/escape.png)

在 Reader 按 **Esc** 或点右上角的代码图标。若有任务在运行，优先显示 Codex，其次是 Claude。没有运行中的任务时，会根据 IDE 已加载的代码片段在本地演示检查过程，不执行命令、不写文件、不请求模型，也不进入会话历史。

- 再按 Esc 或点 Reader 回到刚才的位置。菜单打开时，第一次 Esc 会先关闭菜单。主动切到 AI 面板后，点 Reader 返回。
- 鼠标离开面板默认 30 秒后自动切换。在 **Settings → CodeFish** 中将秒数改为 `0` 可关闭自动切换。取消勾选「伪装成 Claude 会话」可恢复经典阅读界面。

## 常见问题

<details>
<summary>推荐列表为空，或者总提示重新登录</summary>

检查服务进程、端口、Bearer Token 和两处 `COOKIES_PATH`。会话过期时先停止服务，用同一路径重新扫码登录，再启动服务并刷新列表。登录文件和图片缓存是两回事，清空图片缓存不会重新登录。

</details>

<details>
<summary>找不到 AI 面板，或桌面会话只能查看</summary>

确认使用带 JCEF 的 GoLand，并在设置中取消「使用原生 Swing 阅读器」。Swing 回退仅支持阅读。若找不到客户端，先在项目终端检查 `claude --version` 或 `codex --version`。Codex 面板使用本机 app-server，本版验证过 0.177.1。

外部客户端持有 Codex 会话写锁时，插件能跟随落盘进度和排队，停止和审批仍在原客户端处理。锁释放后可点 **Run** 继续。正在 Claude 桌面端打开的会话，从插件发送时会在副本里接续。

</details>

<details>
<summary>哪些阅读数据会保留？</summary>

本地收藏和浏览历史只在当前项目打开期间保留，不同步到小红书。推荐快照在 IDE 系统缓存中保存 15 分钟，重新打开时校验登录文件版本。新版 MCP 在内存中按登录会话保留最近一批推荐，最多 15 分钟，供其他项目首次打开时复用。手动刷新会重新获取推荐。

无头模式下检测到登录文件时，MCP 启动后会提前打开一个空白页，收到请求后才访问小红书。Reader 可复用 15 分钟内打开的同一篇笔记页面，主动重试时重新打开。只读浏览器空闲 10 分钟后保留最近一页，再空闲 15 分钟后关闭。缩略图最多缓存 128 张，原图不落盘。可在菜单中清理当前项目的缓存，或在设置中调整自动加载图片、预加载和详情缓存。知乎入口目前尚未开放。

</details>

## 参与贡献

欢迎从 [Issues](https://github.com/Paulenoch/codefish/issues) 反馈问题，或 Fork 本仓库后向 `main` 提交 [Pull Request](https://github.com/Paulenoch/codefish/pulls)。请说明复现步骤、修改动机和验证结果，界面改动可附脱敏截图。请勿上传 Cookie、Token、私人会话或工作项目源码。

[所有文件](.github/CODEOWNERS) 均由 [@Paulenoch](https://github.com/Paulenoch) 审核。外部 PR 需要仓库所有者批准后才能合并，追加代码后需要重新审核。

```sh
# 构建插件与 MCP，检查本机 GoLand 兼容性
./gradlew check buildCodeFish verifyPlugin

# 只预览前端，使用内置示例数据
npm --prefix frontend ci
npm --prefix frontend run dev
```

多版本 Go 环境可用 `-PgoExecutable=/path/to/go` 指定 Go 1.27.4。前端预览地址可加 `?theme=light`、`?theme=dark` 或 `?skin=classic`。正式插件从本地资源包加载页面。

### 上游项目

`mcp/` 基于 [xpzouying/xiaohongshu-mcp](https://github.com/xpzouying/xiaohongshu-mcp/tree/9d5ce63c38050aa8ffd0c56737563127e39b9f2f)，保留其独立 Go 模块与 [Apache 2.0 许可证](mcp/LICENSE)。本仓库对该服务的修改包括复用浏览器与标签页、优先读取正文、增量加载评论和回复、展示表情及校验推荐快照。
