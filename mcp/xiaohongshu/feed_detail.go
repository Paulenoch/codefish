// CodeFish 在上游版本上修改了阅读流程，来源和变更见仓库 README。
package xiaohongshu

import (
	"context"
	"encoding/json"
	"fmt"
	"math/rand"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/avast/retry-go/v4"
	"github.com/go-rod/rod"
	"github.com/go-rod/rod/lib/proto"
	"github.com/sirupsen/logrus"
	"github.com/xpzouying/xiaohongshu-mcp/errors"
	"github.com/xpzouying/xiaohongshu-mcp/humanize"
)

// ========== 配置常量 ==========
const (
	defaultMaxAttempts   = 500
	stagnantLimit        = 20
	minScrollDelta       = 10
	maxClickPerRound     = 3
	largeScrollTrigger   = 5 // 停滞多少次后触发大滚动
	buttonClickInterval  = 3 // 每隔多少次尝试点击一次按钮
	finalSprintPushCount = 15

	// 以下三个只用于查找单条评论，与批量加载的 defaultMaxAttempts 不共用
	maxSearchScrolls  = 25               // 最多下滚轮数
	maxExpandRounds   = 5                // 最多连续展开而不下滚的轮数
	maxSearchDuration = 90 * time.Second // 单次查找的墙钟上限
)

// ========== 数据结构 ==========

type CommentLoadConfig struct {
	ClickMoreReplies    bool
	MaxRepliesThreshold int
	MaxCommentItems     int
	ScrollSpeed         string
	// ReusePage 为 true 且页面仍停留在该笔记时，跳过导航，接着读评论。
	ReusePage bool
	// ExpandCommentID 非空时，展开一次该一级评论的回复。
	ExpandCommentID string
	// 仅增量请求提供本地已有的一级评论 ID 和已加载的回复数。
	KnownComments map[string]int
}

// 未显式指定时的默认值。
const (
	defaultMaxCommentItems     = 20
	defaultMaxRepliesThreshold = 10
	defaultScrollSpeed         = "normal"
)

func DefaultCommentLoadConfig() CommentLoadConfig {
	return CommentLoadConfig{
		ClickMoreReplies:    false,
		MaxRepliesThreshold: defaultMaxRepliesThreshold,
		MaxCommentItems:     defaultMaxCommentItems,
		ScrollSpeed:         defaultScrollSpeed,
	}
}

// normalize 把零值字段填回默认值。零值一律按「未设置」处理，不再按「无上限」。
//
// 之所以必须在这一层做：配置从 MCP 和 HTTP 两条路进来，字段名和结构都不一样，
// 漏传很容易发生。HTTP 侧要的是嵌套的 comment_config，传扁平字段会被
// ShouldBindJSON 静默丢掉，于是 MaxCommentItems=0；而 0 以前表示「无上限」，
// 一次详情请求就会滚满 defaultMaxAttempts(500) 轮。放在 action 层而不是某个
// handler 里，两条路径和以后新增的调用方都能覆盖到。
//
// 真要拉更多评论，显式传一个大的 MaxCommentItems。
func (c CommentLoadConfig) normalize() CommentLoadConfig {
	if c.MaxCommentItems <= 0 {
		c.MaxCommentItems = defaultMaxCommentItems
	}
	if c.MaxRepliesThreshold <= 0 {
		c.MaxRepliesThreshold = defaultMaxRepliesThreshold
	}
	if c.ScrollSpeed == "" {
		c.ScrollSpeed = defaultScrollSpeed
	}
	return c
}

type FeedDetailAction struct {
	page *rod.Page
}

func NewFeedDetailAction(page *rod.Page) *FeedDetailAction {
	return &FeedDetailAction{page: page}
}

// ========== 主要业务逻辑 ==========

func (f *FeedDetailAction) GetFeedDetail(ctx context.Context, feedID, xsecToken string, loadAllComments bool, config CommentLoadConfig) (*FeedDetailResponse, error) {
	return f.GetFeedDetailWithConfig(ctx, feedID, xsecToken, loadAllComments, config)
}

func (f *FeedDetailAction) GetFeedDetailWithConfig(ctx context.Context, feedID, xsecToken string, loadAllComments bool, config CommentLoadConfig) (*FeedDetailResponse, error) {
	config = config.normalize()

	page := f.page.Context(ctx).Timeout(10 * time.Minute)
	defer page.CancelTimeout()
	if config.ReusePage && feedNoteReady(page, feedID) {
		logrus.Infof("复用已打开的详情页: %s", feedID)
		// 首批评论数据到了就能读，不必等图片和视频下载完
		if !waitFirstComments(ctx, page, feedID, loadAllComments) {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			waitFeedPageReady(page)
		}
		// 同一页只读取已经到达的首批评论，不重复等待导航。滚动、展开回复仍沿用原节奏。
		return f.readOpenedFeed(ctx, page, feedID, loadAllComments, config)
	}

	url := makeFeedDetailURL(feedID, xsecToken)

	logrus.Infof("打开 feed 详情页: %s", feedID)
	logrus.Infof("配置: 点击更多=%v, 回复阈值=%d, 最大评论数=%d, 滚动速度=%s",
		config.ClickMoreReplies, config.MaxRepliesThreshold, config.MaxCommentItems, config.ScrollSpeed)

	// 使用retry-go处理页面导航和DOM稳定等待
	err := retry.Do(
		func() error {
			if err := page.Navigate(url); err != nil {
				return err
			}
			// 续读时旧页可能已回收，首批评论就绪即可继续，避免等待所有媒体。
			if config.ReusePage && waitFirstComments(ctx, page, feedID, loadAllComments) {
				return nil
			}
			if err := ctx.Err(); err != nil {
				return err
			}
			waitFeedPageReady(page)
			return nil
		},
		retry.Context(ctx),
		retry.Attempts(3),
		retry.Delay(500*time.Millisecond),
		retry.MaxJitter(1000*time.Millisecond),
		retry.OnRetry(func(n uint, err error) {
			logrus.Debugf("页面导航重试 #%d: %v", n, err)
		}),
	)
	if err != nil {
		logrus.Errorf("页面导航失败: %v", err)
		return nil, err
	}
	if !config.ReusePage {
		humanize.Delay(ctx, humanize.AfterNavigate)
	}
	return f.readOpenedFeed(ctx, page, feedID, loadAllComments, config)
}

// 续读时容器一出现就交给滚动逻辑。仅取首批时，滚到已挂载的评论区触发懒加载，仍要等数据就绪。
func waitFirstComments(ctx context.Context, page *rod.Page, feedID string, willScroll bool) bool {
	started := time.Now()
	positioned := false
	for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline) && ctx.Err() == nil; {
		res, err := page.Eval(`(id, positioned) => {
			const detail = window.__INITIAL_STATE__?.note?.noteDetailMap?.[id];
			if (detail?.note?.noteId !== id) return "";
			const comments = detail?.comments;
			if (comments?.firstRequestFinish === true || comments?.list?.length > 0) return "ready";
			return !positioned && document.querySelector(".comments-container") ? "container" : "";
		}`, feedID, positioned)
		if err == nil {
			switch res.Value.Str() {
			case "ready":
				logrus.Infof("首批评论就绪 noteId=%s elapsedMs=%d", feedID, time.Since(started).Milliseconds())
				return true
			case "container":
				if willScroll {
					return true
				}
				positioned = true
				if el, err := page.Timeout(2 * time.Second).Element(".comments-container"); err == nil {
					_ = el.ScrollIntoView()
				}
			}
		}
		select {
		case <-ctx.Done():
			return false
		case <-time.After(100 * time.Millisecond):
		}
	}
	return false
}

// feedNoteState 读取页面里指定笔记的正文数据，尚未就绪时返回空串。
func feedNoteState(page *rod.Page, feedID string, includeReady bool, maxAge time.Duration) (string, error) {
	res, err := page.Eval(`(id, includeReady, maxAge) => {
		// 只允许复用仍停在目标笔记的近期文档，不能取页面中残留的其他笔记。
		if (maxAge > 0 && (performance.now() >= maxAge || location.pathname !== "/explore/" + id)) return "";
		const entry = window.__INITIAL_STATE__?.note?.noteDetailMap?.[id];
		if (entry?.note?.noteId !== id) return "";
		// 与 waitFirstComments 一致，非空时直接使用，空列表必须确认加载完成。
		const ready = includeReady && Array.isArray(entry.comments?.list) &&
			(entry.comments.firstRequestFinish === true || entry.comments.list.length > 0);
		return JSON.stringify({note: entry.note, comments: ready ? entry.comments : null});
	}`, feedID, includeReady, maxAge.Milliseconds())
	if err != nil {
		return "", err
	}
	return res.Value.Str(), nil
}

// feedNoteReady 判断页面当前是否已有该笔记的正文数据。
func feedNoteReady(page *rod.Page, feedID string) bool {
	// 频繁检查只返回布尔值，不把整篇笔记、图集和视频元数据传回 Go。
	res, err := page.Eval(`id => window.__INITIAL_STATE__?.note?.noteDetailMap?.[id]?.note?.noteId === id`, feedID)
	return err == nil && res.Value.Bool()
}

// GetFeedNote 打开笔记，正文数据一出现就返回，不等图片、评论等其余内容。
func (f *FeedDetailAction) GetFeedNote(ctx context.Context, feedID, xsecToken string, includeReady bool, maxAge time.Duration) (*FeedDetailResponse, error) {
	page := f.page.Context(ctx).Timeout(30 * time.Second)
	defer page.CancelTimeout()

	// 页面已打开时直接读取最新正文与评论，其他情况仍通过原链接导航。
	var state string
	if maxAge > 0 {
		state, _ = feedNoteState(page, feedID, includeReady, maxAge)
	}
	if state != "" {
		logrus.Infof("复用已打开的正文 noteId=%s", feedID)
	} else {
		logrus.Infof("打开 feed 正文: %s", feedID)
		if err := page.Navigate(makeFeedDetailURL(feedID, xsecToken)); err != nil {
			return nil, err
		}
	}

	deadline := time.Now().Add(feedReadyTimeout)
	for {
		// 导航过程中执行环境会重建，读取报错时下一轮再试
		if state == "" {
			state, _ = feedNoteState(page, feedID, includeReady, 0)
		}
		if state != "" {
			if err := CheckPageBlocked(page); err != nil {
				return nil, err
			}
			var initial struct {
				Note     FeedDetail
				Comments *CommentList
			}
			if err := json.Unmarshal([]byte(state), &initial); err != nil {
				return nil, fmt.Errorf("failed to unmarshal note: %w", err)
			}
			detail := &FeedDetailResponse{Note: initial.Note}
			if initial.Comments != nil {
				detail.Comments = *initial.Comments
				logrus.Infof("正文带回首批评论 noteId=%s count=%d", feedID, len(detail.Comments.List))
			}
			detail.Emojis = readEmojis(page, detail)
			return detail, nil
		}
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if err := CheckPageBlocked(page); err != nil {
			return nil, err
		}
		if time.Now().After(deadline) {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}

	if err := checkPageAccessible(page); err != nil {
		return nil, err
	}
	return nil, errors.ErrNoFeedDetail
}

// readOpenedFeed 在已打开的详情页上按需加载评论并提取数据。
func (f *FeedDetailAction) readOpenedFeed(ctx context.Context, page *rod.Page, feedID string, loadAllComments bool, config CommentLoadConfig) (*FeedDetailResponse, error) {
	// 正文已就绪说明笔记可访问；否则才去等错误提示（正常页面上会白等两秒多）
	if !feedNoteReady(page, feedID) {
		if err := checkPageAccessible(page); err != nil {
			return nil, err
		}
	}

	if loadAllComments {
		if err := f.loadAllCommentsWithConfig(ctx, page, feedID, config); err != nil {
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			logrus.Warnf("加载全部评论失败: %v", err)
		}
	}

	if id := config.ExpandCommentID; id != "" {
		// 后台预取已展开时直接把增量交给前台，不重复点击下一批。
		if known, ok := config.KnownComments[id]; ok && replyCount(page, feedID, id) > known {
			logrus.Infof("复用页面已有回复 noteId=%s commentId=%s", feedID, id)
		} else if err := expandCommentReplies(ctx, page, feedID, id); err != nil {
			return nil, err
		}
	}

	// ctx 已取消时直接返回，避免在已取消的 page 上执行 MustEval 触发 panic
	if err := ctx.Err(); err != nil {
		return nil, err
	}

	detail, err := f.extractFeedDetail(page, feedID, config)
	if err != nil {
		return nil, err
	}
	detail.Emojis = readEmojis(page, detail)
	return detail, nil
}

// emojiRegex 匹配 [笑哭R] 这样的表情代号。
var emojiRegex = regexp.MustCompile(`\[[^\[\]\s]{1,12}\]`)

// readEmojis 从页面的表情表里取出正文和评论用到的表情地址。
// 表情只影响展示，读不到时返回空，调用方按原文显示。
func readEmojis(page *rod.Page, detail *FeedDetailResponse) map[string]string {
	used := map[string]bool{}
	collect := func(text string) {
		for _, name := range emojiRegex.FindAllString(text, -1) {
			used[name] = true
		}
	}
	collect(detail.Note.Title)
	collect(detail.Note.Desc)
	for _, comment := range detail.Comments.List {
		collect(comment.Content)
		for _, reply := range comment.SubComments {
			collect(reply.Content)
		}
	}
	if len(used) == 0 {
		return nil
	}

	names := make([]string, 0, len(used))
	for name := range used {
		names = append(names, name)
	}
	res, err := page.Eval(`(names) => {
		const raw = window.__INITIAL_STATE__?.emojiData?.emojiParseMap;
		const map = (raw?.__v_isRef ? raw.value : raw) || {};
		return JSON.stringify(Object.fromEntries(names.filter(n => map[n]).map(n => [n, map[n]])));
	}`, names)
	if err != nil {
		logrus.Debugf("读取表情表失败: %v", err)
		return nil
	}
	var emojis map[string]string
	if err := json.Unmarshal([]byte(res.Value.Str()), &emojis); err != nil {
		logrus.Debugf("解析表情表失败: %v", err)
		return nil
	}
	return emojis
}

// ========== 评论加载器 ==========

type commentLoader struct {
	page   *rod.Page
	feedID string
	config CommentLoadConfig
	stats  *loadStats
	state  *loadState
}

type loadStats struct {
	totalClicked int
	totalSkipped int
	attempts     int
}

type loadState struct {
	lastCount      int
	lastScrollTop  int
	stagnantChecks int
}

func (f *FeedDetailAction) loadAllCommentsWithConfig(ctx context.Context, page *rod.Page, feedID string, config CommentLoadConfig) error {
	loader := &commentLoader{
		page:   page,
		feedID: feedID,
		config: config,
		stats:  &loadStats{},
		state:  &loadState{},
	}

	return loader.load(ctx)
}

// 续读时只要指定笔记的数据已够或已明确到底，就不再滚动或等待。展开回复仍走完整流程。
func (cl *commentLoader) pageReady() bool {
	if !cl.config.ReusePage || cl.config.ClickMoreReplies {
		return false
	}
	ready, err := cl.page.Eval(`(id, target) => {
		const entry = window.__INITIAL_STATE__?.note?.noteDetailMap?.[id];
		const comments = entry?.comments;
		return entry?.note?.noteId === id && Array.isArray(comments?.list) &&
			(comments.list.length >= target || (comments.firstRequestFinish === true && comments.hasMore === false));
	}`, cl.feedID, cl.config.MaxCommentItems)
	if err != nil || !ready.Value.Bool() {
		return false
	}
	logrus.Infof("页面评论已就绪 noteId=%s target=%d", cl.feedID, cl.config.MaxCommentItems)
	return true
}

func (cl *commentLoader) load(ctx context.Context) error {
	maxAttempts := cl.calculateMaxAttempts()

	if cl.pageReady() {
		return nil
	}
	// 已经显示了一级评论时从末条继续，避免每一批都先滚回评论区开头。
	if cl.config.ReusePage && !cl.config.ClickMoreReplies && getCommentCount(cl.page) > 0 {
		logrus.Infof("从末条续读评论 noteId=%s known=%d", cl.feedID, len(cl.config.KnownComments))
	} else {
		scrollToCommentsArea(cl.page)
		humanize.Delay(ctx, humanize.BetweenScroll)
		if cl.checkNoComments() {
			return nil
		}
	}

	for cl.stats.attempts = 0; cl.stats.attempts < maxAttempts; cl.stats.attempts++ {
		// 协作取消点：ctx 取消后干净退出，避免空转直到撞上 MustEval panic
		if err := ctx.Err(); err != nil {
			logrus.Infof("上下文已取消，停止加载评论: %v", err)
			return err
		}

		logrus.Debugf("=== 尝试 %d/%d ===", cl.stats.attempts+1, maxAttempts)

		if cl.checkComplete(ctx) {
			return nil
		}

		if cl.shouldClickButtons() {
			cl.clickButtonsWithRetry(ctx)
		}

		currentCount := getCommentCount(cl.page)
		cl.updateState(currentCount)

		if cl.shouldStopAtTarget(currentCount) {
			return nil
		}

		if cl.performScroll(ctx, currentCount) {
			return ctx.Err()
		}
		cl.handleStagnation(ctx)

		humanize.Delay(ctx, humanize.BetweenScroll)
	}

	cl.performFinalSprint(ctx)
	return nil
}

func (cl *commentLoader) calculateMaxAttempts() int {
	if cl.config.MaxCommentItems > 0 {
		return cl.config.MaxCommentItems * 3
	}
	return defaultMaxAttempts
}

func (cl *commentLoader) checkNoComments() bool {
	if checkNoCommentsArea(cl.page) {
		logrus.Infof("✓ 检测到无评论区域（这是一片荒地），跳过加载")
		return true
	}
	return false
}

func (cl *commentLoader) checkComplete(ctx context.Context) bool {
	if !checkEndContainer(cl.page) {
		return false
	}

	// 到底之后再展开一轮：评论区不用怎么滚就能到底时，循环第一轮就走到这里，
	// 主流程里的展开步骤根本没机会执行。点开了就先不算加载完，让下一轮重新判断
	// （展开会露出新的按钮）；一个都没点开就收工，避免被阈值跳过的按钮卡住。
	if cl.config.ClickMoreReplies && cl.clickButtonsWithRetry(ctx) > 0 {
		return false
	}

	currentCount := getCommentCount(cl.page)
	logrus.Infof("✓ 检测到 'THE END' 元素，已滑动到底部")
	logrus.Infof("✓ 加载完成: %d 条评论, 尝试次数: %d, 点击: %d, 跳过: %d",
		currentCount, cl.stats.attempts+1, cl.stats.totalClicked, cl.stats.totalSkipped)
	return true
}

func (cl *commentLoader) shouldClickButtons() bool {
	return cl.config.ClickMoreReplies && cl.stats.attempts%buttonClickInterval == 0
}

// clickButtonsWithRetry 展开当前页上的回复按钮，返回本次点开的个数。
func (cl *commentLoader) clickButtonsWithRetry(ctx context.Context) int {
	clicked, skipped := clickShowMoreButtonsSmart(ctx, cl.page, cl.config.MaxRepliesThreshold)
	if clicked == 0 && skipped == 0 {
		return 0
	}

	cl.stats.totalClicked += clicked
	cl.stats.totalSkipped += skipped
	logrus.Infof("点击'更多': %d 个, 跳过: %d 个, 累计点击: %d, 累计跳过: %d",
		clicked, skipped, cl.stats.totalClicked, cl.stats.totalSkipped)

	humanize.Delay(ctx, humanize.Reading)

	// 重试一轮
	clicked2, skipped2 := clickShowMoreButtonsSmart(ctx, cl.page, cl.config.MaxRepliesThreshold)
	if clicked2 > 0 || skipped2 > 0 {
		cl.stats.totalClicked += clicked2
		cl.stats.totalSkipped += skipped2
		logrus.Infof("第 2 轮: 点击 %d, 跳过 %d", clicked2, skipped2)
		humanize.Delay(ctx, humanize.Reading)
	}

	return clicked + clicked2
}

func (cl *commentLoader) updateState(currentCount int) {
	logrus.Debugf("当前评论: %d, 目标: %d", currentCount, cl.config.MaxCommentItems)

	if currentCount != cl.state.lastCount {
		logrus.Infof("✓ 评论增加: %d -> %d (+%d)",
			cl.state.lastCount, currentCount, currentCount-cl.state.lastCount)
		cl.state.lastCount = currentCount
		cl.state.stagnantChecks = 0
	} else {
		cl.state.stagnantChecks++
		if cl.state.stagnantChecks%5 == 0 {
			logrus.Debugf("评论停滞 %d 次", cl.state.stagnantChecks)
		}
	}
}

func (cl *commentLoader) shouldStopAtTarget(currentCount int) bool {
	// 如果未设置最大评论数，或者还未达到目标，继续加载
	if cl.config.MaxCommentItems <= 0 {
		return false
	}

	// 如果已达到或超过目标评论数，立即停止
	if currentCount >= cl.config.MaxCommentItems {
		logrus.Infof("✓ 已达到目标评论数: %d/%d, 停止加载",
			currentCount, cl.config.MaxCommentItems)
		return true
	}

	return false
}

// 定位到末条可能已触发下一批加载，完成后省去额外的滚轮操作和等待。
func (cl *commentLoader) performScroll(ctx context.Context, currentCount int) bool {
	if currentCount > 0 {
		scrollToLastComment(cl.page)
		select {
		case <-ctx.Done():
			return true
		case <-time.After(400 * time.Millisecond): // 等 scrollIntoView 动画落位
		}
		if cl.pageReady() {
			return true
		}
	}

	largeMode := cl.state.stagnantChecks >= largeScrollTrigger
	pushCount := 1
	if largeMode {
		pushCount = 3 + rand.Intn(3)
	}

	_, scrollDelta, currentScrollTop := humanScroll(ctx, cl.page, cl.config.ScrollSpeed, largeMode, pushCount)
	if ctx.Err() != nil || cl.pageReady() {
		return true
	}

	if scrollDelta < minScrollDelta || currentScrollTop == cl.state.lastScrollTop {
		cl.state.stagnantChecks++
		if cl.state.stagnantChecks%5 == 0 {
			logrus.Debugf("滚动停滞 %d 次", cl.state.stagnantChecks)
		}
	} else {
		cl.state.stagnantChecks = 0
		cl.state.lastScrollTop = currentScrollTop
	}
	return false
}

func (cl *commentLoader) handleStagnation(ctx context.Context) {
	if cl.state.stagnantChecks >= stagnantLimit {
		logrus.Infof("停滞过多，尝试大冲刺...")
		humanScroll(ctx, cl.page, cl.config.ScrollSpeed, true, 10)
		cl.state.stagnantChecks = 0

		if checkEndContainer(cl.page) {
			currentCount := getCommentCount(cl.page)
			logrus.Infof("✓ 到达底部，评论数: %d", currentCount)
		}
	}
}

func (cl *commentLoader) performFinalSprint(ctx context.Context) {
	logrus.Infof("达到最大尝试次数，最后冲刺...")
	humanScroll(ctx, cl.page, cl.config.ScrollSpeed, true, finalSprintPushCount)

	currentCount := getCommentCount(cl.page)
	hasEnd := checkEndContainer(cl.page)
	logrus.Infof("✓ 加载结束: %d 条评论, 点击: %d, 跳过: %d, 到达底部: %v",
		currentCount, cl.stats.totalClicked, cl.stats.totalSkipped, hasEnd)
}

// ========== 按钮点击 ==========

func clickShowMoreButtonsSmart(ctx context.Context, page *rod.Page, maxRepliesThreshold int) (clicked, skipped int) {
	elements, err := page.Elements(".show-more")
	if err != nil {
		return 0, 0
	}

	replyCountRegex := regexp.MustCompile(`展开\s*(\d+)\s*条回复`)
	maxClick := maxClickPerRound + rand.Intn(maxClickPerRound)
	clickedInRound := 0

	for _, el := range elements {
		if clickedInRound >= maxClick {
			break
		}

		if !isElementClickable(el) {
			continue
		}

		text, err := el.Text()
		if err != nil {
			continue
		}

		if !isSafeExpandButton(el, text) {
			continue
		}

		if shouldSkipButton(text, maxRepliesThreshold, replyCountRegex) {
			skipped++
			continue
		}

		if clickElementWithHumanBehavior(ctx, page, el, text) {
			clicked++
			clickedInRound++
		}
	}

	return clicked, skipped
}

// expandCommentReplies 点开一次指定一级评论的「展开回复」，等新回复写入页面数据。
// 按钮不存在说明回复已全部展开，不算失败。
func expandCommentReplies(ctx context.Context, page *rod.Page, feedID, commentID string) error {
	el := lookupComment(page, commentID, "")
	if el == nil {
		var err error
		if el, err = findCommentElement(ctx, page, commentID, ""); err != nil {
			return err
		}
	}

	// 查找时带了 2 秒超时，后续点击要换回页面自己的上下文
	parents, err := el.Context(page.GetContext()).Parents(".parent-comment")
	if err != nil || len(parents) == 0 {
		return fmt.Errorf("未找到评论 %s 的回复区", commentID)
	}
	buttons, err := parents[0].Elements(".show-more")
	if err != nil {
		return err
	}

	for _, button := range buttons {
		text, err := button.Text()
		if err != nil || !isSafeExpandButton(button, text) {
			continue
		}
		before := replyCount(page, feedID, commentID)
		if !clickElementWithHumanBehavior(ctx, page, button, text) {
			return fmt.Errorf("展开评论 %s 的回复失败", commentID)
		}
		for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline) && ctx.Err() == nil; {
			if replyCount(page, feedID, commentID) > before {
				return nil
			}
			time.Sleep(100 * time.Millisecond)
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		logrus.Warnf("点开评论 %s 的回复后没有新数据", commentID)
		return nil
	}
	return nil
}

// replyCount 读取页面数据里某条一级评论已加载的回复数。
func replyCount(page *rod.Page, feedID, commentID string) int {
	res, err := page.Eval(`(feed, comment) => {
		const list = window.__INITIAL_STATE__?.note?.noteDetailMap?.[feed]?.comments?.list || [];
		return list.find(c => c.id === comment)?.subComments?.length || 0;
	}`, feedID, commentID)
	if err != nil {
		return 0
	}
	return res.Value.Int()
}

// expandNearbyReplies 展开视口附近的「展开 N 条回复」，返回本轮点开的个数。
// 限定在视口附近，避免 ScrollIntoView 把页面拽回顶部、与向下滚动互相抵消。
func expandNearbyReplies(ctx context.Context, page *rod.Page) int {
	elements, err := page.Elements(".show-more")
	if err != nil || len(elements) == 0 {
		return 0
	}

	maxClick := maxClickPerRound + rand.Intn(maxClickPerRound)
	clicked := 0

	for _, el := range elements {
		if clicked >= maxClick {
			break
		}

		if !isElementClickable(el) || !isNearViewport(page, el) {
			continue
		}

		text, err := el.Text()
		if err != nil {
			continue
		}

		if !isSafeExpandButton(el, text) {
			continue
		}

		if clickElementWithHumanBehavior(ctx, page, el, text) {
			clicked++
		}
	}

	return clicked
}

// isSafeExpandButton 判断 .show-more 是不是展开回复按钮。
func isSafeExpandButton(el *rod.Element, text string) bool {
	if !isExpandRepliesButton(text) {
		logrus.Debugf("跳过展开按钮：文案不匹配 %q", text)
		return false
	}

	if !hasReadableSize(el) {
		logrus.Debugf("跳过展开按钮：尺寸过小 %q", text)
		return false
	}

	return true
}

// 两种文案：「展开 N 条回复」，以及点开一次后不带数字的「展开更多回复」。
var expandRepliesTextRegex = regexp.MustCompile(`^展开\s*(\d+\s*条|更多)回复$`)

func isExpandRepliesButton(text string) bool {
	return expandRepliesTextRegex.MatchString(strings.TrimSpace(text))
}

// hasReadableSize 判断元素尺寸是否达到按钮的量级。
func hasReadableSize(el *rod.Element) bool {
	const minWidth, minHeight = 24, 10

	shape, err := el.Shape()
	if err != nil || len(shape.Quads) == 0 {
		return false
	}

	q := shape.Quads[0] // 四个角点，左上 (q0,q1) 右下 (q4,q5)
	return q[4]-q[0] >= minWidth && q[5]-q[1] >= minHeight
}

// isNearViewport 判断元素是否落在视口上下各一屏的范围内。上下各留一屏是为了重叠，
// 滚动后刚划出去的元素下一轮还能被捡回来。
func isNearViewport(page *rod.Page, el *rod.Element) bool {
	shape, err := el.Shape()
	if err != nil || len(shape.Quads) == 0 {
		return false
	}

	// quads 是相对视口的 CSS 像素
	top := shape.Quads[0][1]
	height := float64(page.MustEval(`() => window.innerHeight`).Int())

	return top > -height && top < 2*height
}

func isElementClickable(el *rod.Element) bool {
	visible, err := el.Visible()
	if err != nil || !visible {
		return false
	}

	box, err := el.Shape()
	return err == nil && len(box.Quads) > 0
}

func shouldSkipButton(text string, threshold int, regex *regexp.Regexp) bool {
	if threshold <= 0 {
		return false
	}

	matches := regex.FindStringSubmatch(text)
	if len(matches) > 1 {
		if replyCount, err := strconv.Atoi(matches[1]); err == nil && replyCount > threshold {
			logrus.Debugf("跳过'%s'（回复数 %d > 阈值 %d）", text, replyCount, threshold)
			return true
		}
	}
	return false
}

func clickElementWithHumanBehavior(ctx context.Context, page *rod.Page, el *rod.Element, text string) bool {
	var clickSuccess bool

	// 使用retry-go进行点击操作重试
	err := retry.Do(
		func() error {
			// 滚动到元素
			if err := el.ScrollIntoView(); err != nil {
				return err
			}

			humanize.Delay(ctx, humanize.Reading)

			// 点击（humanize.Click 自己取落点并移动过去）
			if err := humanize.Click(el); err != nil {
				return err // 返回错误以触发重试
			}

			humanize.Delay(ctx, humanize.Reading)
			clickSuccess = true
			return nil
		},
		retry.Attempts(3),
		retry.Delay(100*time.Millisecond),
		retry.MaxJitter(200*time.Millisecond),
		retry.OnRetry(func(n uint, err error) {
			logrus.Debugf("点击重试 #%d: %s, 错误: %v", n, text, err)
		}),
	)

	if err != nil {
		logrus.Debugf("点击失败 '%s': %v", text, err)
		return false
	}

	if clickSuccess {
		logrus.Debugf("点击了'%s'", text)
	}

	return clickSuccess
}

// ========== 滚动相关 ==========

func humanScroll(ctx context.Context, page *rod.Page, speed string, largeMode bool, pushCount int) (bool, int, int) {
	beforeTop := getScrollTop(page)
	viewportHeight := page.MustEval(`() => window.innerHeight`).Int()

	baseRatio := getScrollRatio(speed)
	if largeMode {
		baseRatio *= 2.0
	}

	scrolled := false
	actualDelta := 0
	currentScrollTop := beforeTop

	for i := 0; i < max(1, pushCount); i++ {
		scrollDelta := calculateScrollDelta(viewportHeight, baseRatio)
		smartScroll(page, scrollDelta)

		time.Sleep(150 * time.Millisecond) // 技术 settle：等滚动后懒加载渲染，再读 scrollTop

		currentScrollTop = getScrollTop(page)
		deltaThisTime := currentScrollTop - beforeTop
		actualDelta += deltaThisTime

		if deltaThisTime > 5 {
			scrolled = true
		}

		beforeTop = currentScrollTop

		if i < pushCount-1 {
			humanize.Delay(ctx, humanize.BetweenScroll)
		}
	}

	// 兜底：常规幅度没推动，加大力度再滚一次。
	// 不用 window.scrollTo：详情页评论在容器内滚动，window 的 scrollTop 恒为 0
	// （见 getScrollTop）。实测滚 window 推不动评论容器，读回来的位移也不是它的。
	if !scrolled && pushCount > 0 {
		smartScroll(page, float64(viewportHeight)*3)
		time.Sleep(400 * time.Millisecond) // 技术 settle：等滚动落位
		currentScrollTop = getScrollTop(page)
		actualDelta += currentScrollTop - beforeTop
		scrolled = actualDelta > 5
	}

	if scrolled {
		logrus.Debugf("滚动: %d -> %d (Δ%d, large=%v, push=%d)",
			beforeTop-actualDelta, currentScrollTop, actualDelta, largeMode, pushCount)
	}

	return scrolled, actualDelta, currentScrollTop
}

func getScrollRatio(speed string) float64 {
	switch speed {
	case "slow":
		return 0.5
	case "fast":
		return 0.9
	default: // normal
		return 0.7
	}
}

func calculateScrollDelta(viewportHeight int, baseRatio float64) float64 {
	scrollDelta := float64(viewportHeight) * (baseRatio + rand.Float64()*0.2)
	if scrollDelta < 400 {
		scrollDelta = 400
	}
	return scrollDelta + float64(rand.Intn(100)-50)
}

func scrollToCommentsArea(page *rod.Page) {
	logrus.Info("滚动到评论区...")

	// 先定位到评论区
	if el, err := page.Timeout(2 * time.Second).Element(".comments-container"); err == nil {
		el.MustScrollIntoView()
	}
	// 等 scrollIntoView 动画落位
	time.Sleep(400 * time.Millisecond)

	// 触发一次小滚动，激活懒加载机制
	smartScroll(page, 100)
}

// smartScroll 向下滚动 delta 像素，触发评论区懒加载。
// 按滚轮格逐格发送，每格幅度小幅浮动、格间留间隔。
func smartScroll(page *rod.Page, delta float64) {
	// 指针落在评论滚动容器上，滚轮才只作用于评论区（否则会滚整页）
	moveToCommentScroller(page)

	for remain := delta; remain > 0; {
		notch := scrollNotchSize()
		if notch > remain {
			notch = remain
		}

		if err := page.Mouse.Scroll(0, notch, 1); err != nil {
			return
		}
		remain -= notch

		if remain > 0 {
			time.Sleep(scrollNotchInterval())
		}
	}
}

// scrollNotchSize 单格滚轮的幅度，围绕标准的 120px 浮动。
func scrollNotchSize() float64 {
	return 100 + rand.Float64()*40
}

// scrollNotchInterval 连续滚轮格之间的间隔。
func scrollNotchInterval() time.Duration {
	return time.Duration(20+rand.Intn(45)) * time.Millisecond
}

// commentScrollerSelectors 评论区滚动容器，按优先级排列。
// 滚动与测量位移必须指向同一个容器，因此共用这一份定义。
var commentScrollerSelectors = []string{".note-scroller", ".comments-container"}

// moveToCommentScroller 把指针移到评论滚动容器内；找不到则退回视口中心。
// 指针已在容器内时不再移动，避免重复落到同一点。
func moveToCommentScroller(page *rod.Page) {
	for _, sel := range commentScrollerSelectors {
		el, err := page.Timeout(2 * time.Second).Element(sel)
		if err != nil {
			continue
		}
		shape, err := el.Shape()
		if err != nil || len(shape.Quads) == 0 {
			continue
		}
		q := shape.Quads[0]
		left, top, right, bottom := q[0], q[1], q[4], q[5]

		if pos := page.Mouse.Position(); pos.X > left && pos.X < right && pos.Y > top && pos.Y < bottom {
			return
		}

		// 落点在容器中心附近随机偏移，不固定在几何中心
		cx, cy := (left+right)/2, (top+bottom)/2
		_ = humanize.MoveTo(page, proto.Point{
			X: cx + (rand.Float64()-0.5)*(right-left)*0.3,
			Y: cy + (rand.Float64()-0.5)*(bottom-top)*0.3,
		})
		return
	}
	vw := page.MustEval(`() => window.innerWidth`).Int()
	vh := page.MustEval(`() => window.innerHeight`).Int()
	_ = humanize.MoveTo(page, proto.Point{X: float64(vw) / 2, Y: float64(vh) / 2})
}

// 在页面内定位末条，避免把每条评论都转换为跨进程的元素句柄。
func scrollToLastComment(page *rod.Page) {
	if _, err := page.Eval(`() => {
		const list = document.querySelectorAll(".parent-comment");
		list[list.length - 1]?.scrollIntoView({block: "nearest"});
	}`); err != nil && page.GetContext().Err() == nil {
		logrus.Debugf("定位末条评论失败，继续常规滚动: %v", err)
	}
}

// ========== DOM 查询 ==========

func getScrollTop(page *rod.Page) int {
	var result int

	// 使用retry-go来处理可能的DOM查询失败
	err := retry.Do(
		func() error {
			evalResult := page.MustEval(`(sels) => {
				// 详情页的评论是在容器内滚动的，window 的 scrollTop 恒为 0，
				// 必须读实际滚动的那个容器；容器不可滚时才退回 window。
				for (const sel of sels) {
					const el = document.querySelector(sel);
					if (el && el.scrollHeight > el.clientHeight) {
						return el.scrollTop;
					}
				}
				return window.pageYOffset || document.documentElement.scrollTop || document.body.scrollTop || 0;
			}`, commentScrollerSelectors)

			result = evalResult.Int()
			return nil
		},
		retry.Attempts(3),
		retry.Delay(100*time.Millisecond),
		retry.MaxJitter(200*time.Millisecond),
		retry.OnRetry(func(n uint, err error) {
			logrus.Debugf("获取滚动位置重试 #%d: %v", n, err)
		}),
	)

	if err != nil {
		logrus.Warnf("获取滚动位置失败: %v", err)
		return 0 // 失败时返回0
	}

	return result
}

func getCommentCount(page *rod.Page) int {
	var result int

	// 使用retry-go来处理可能的DOM查询失败
	err := retry.Do(
		func() error {
			// 每次计数只传回一个数字，避免逐条获取 DOM 节点。
			count, err := page.Timeout(2 * time.Second).Eval(`() => document.querySelectorAll(".parent-comment").length`)
			if err != nil {
				return err
			}
			result = count.Value.Int()
			return nil
		},
		retry.Context(page.GetContext()),
		retry.Attempts(3),
		retry.Delay(100*time.Millisecond),
		retry.MaxJitter(200*time.Millisecond),
		retry.OnRetry(func(n uint, err error) {
			logrus.Debugf("获取评论计数重试 #%d: %v", n, err)
		}),
	)

	if err != nil {
		logrus.Warnf("获取评论计数失败: %v", err)
		return 0 // 失败时返回0
	}

	return result
}

func checkNoCommentsArea(page *rod.Page) bool {
	// 已经有评论就不用等无评论提示
	if getCommentCount(page) > 0 {
		return false
	}

	// 查找无评论区域
	noCommentsEl, err := page.Timeout(2 * time.Second).Element(".no-comments-text")
	if err != nil {
		// 未找到无评论元素，说明有评论或评论区正常
		return false
	}

	// 获取文本内容
	text, err := noCommentsEl.Text()
	if err != nil {
		return false
	}

	// 检查是否包含"这是一片荒地"等关键词
	text = strings.TrimSpace(text)
	return strings.Contains(text, "这是一片荒地")
}

func checkEndContainer(page *rod.Page) bool {
	var result bool

	// 使用retry-go来处理可能的DOM查询失败
	err := retry.Do(
		func() error {
			// 加载循环每轮都会检查，这里只看当前有没有，不等待
			found, endEl, err := page.Has(".end-container")
			if err != nil {
				return err
			}
			if !found {
				result = false
				return nil
			}

			// 获取文本内容
			text, err := endEl.Text()
			if err != nil {
				result = false
				return nil
			}

			// 转换为大写并检查
			textUpper := strings.ToUpper(strings.TrimSpace(text))
			result = strings.Contains(textUpper, "THE END") || strings.Contains(textUpper, "THEEND")
			return nil
		},
		retry.Attempts(3),
		retry.Delay(100*time.Millisecond),
		retry.MaxJitter(200*time.Millisecond),
		retry.OnRetry(func(n uint, err error) {
			logrus.Debugf("检查结束容器重试 #%d: %v", n, err)
		}),
	)

	if err != nil {
		logrus.Warnf("检查结束容器失败: %v", err)
		return false // 失败时返回false
	}

	return result
}

// ========== 页面检查 ==========

func checkPageAccessible(page *rod.Page) error {
	// 等错误提示 UI 渲染出来再检查
	time.Sleep(500 * time.Millisecond)

	// 查找错误提示容器
	wrapperEl, err := page.Timeout(2 * time.Second).Element(".access-wrapper, .error-wrapper, .not-found-wrapper, .blocked-wrapper")
	if err != nil {
		// 未找到错误容器，说明页面可访问
		return nil
	}

	// 获取文本内容
	text, err := wrapperEl.Text()
	if err != nil {
		// 无法获取文本，假设页面可访问
		return nil
	}

	// 检查关键词
	keywords := []string{
		"当前笔记暂时无法浏览",
		"该内容因违规已被删除",
		"该笔记已被删除",
		"内容不存在",
		"笔记不存在",
		"已失效",
		"私密笔记",
		"仅作者可见",
		"因用户设置，你无法查看",
		"因违规无法查看",
	}

	for _, kw := range keywords {
		if strings.Contains(text, kw) {
			logrus.Warnf("笔记不可访问: %s", kw)
			return fmt.Errorf("笔记不可访问: %s", kw)
		}
	}

	// 如果有文本但不匹配关键词，返回未知错误
	trimmedText := strings.TrimSpace(text)
	if trimmedText != "" {
		logrus.Warnf("笔记不可访问（未知原因）: %s", trimmedText)
		return fmt.Errorf("笔记不可访问: %s", trimmedText)
	}

	return nil
}

// ========== 数据提取 ==========

func (f *FeedDetailAction) extractFeedDetail(page *rod.Page, feedID string, config CommentLoadConfig) (*FeedDetailResponse, error) {
	var detail FeedDetailResponse
	// 页面可能保留多篇笔记。只读取指定 ID，增量响应只带评论计数及新增、已展开的评论。
	err := retry.Do(func() error {
		res, err := page.Eval(`(id, known, focus) => {
			const entry = window.__INITIAL_STATE__?.note?.noteDetailMap?.[id];
			if (entry?.note?.noteId !== id) return "";
			const {note, comments} = entry;
			if (!known) return JSON.stringify({note, comments});
			const list = (comments?.list || []).filter(c => focus ? c.id === focus :
				!c.id || !Object.hasOwn(known, c.id) || (c.subComments?.length || 0) > known[c.id]);
			return JSON.stringify({note: {noteId: id, interactInfo: note.interactInfo},
				comments: {list, hasMore: comments?.hasMore, cursor: comments?.cursor}});
		}`, feedID, config.KnownComments, config.ExpandCommentID)
		if err != nil {
			return err
		}
		if res.Value.Str() == "" {
			return fmt.Errorf("页面未包含指定笔记 %s", feedID)
		}
		return json.Unmarshal([]byte(res.Value.Str()), &detail)
	}, retry.Context(page.GetContext()), retry.Attempts(3), retry.Delay(200*time.Millisecond), retry.MaxJitter(300*time.Millisecond))
	if err != nil {
		return nil, fmt.Errorf("提取笔记失败 noteId=%s: %w", feedID, err)
	}
	logrus.Infof("提取评论 noteId=%s incremental=%t count=%d", feedID, config.KnownComments != nil, len(detail.Comments.List))
	return &detail, nil
}

func makeFeedDetailURL(feedID, xsecToken string) string {
	return fmt.Sprintf("https://www.xiaohongshu.com/explore/%s?xsec_token=%s&xsec_source=pc_feed", feedID, xsecToken)
}
