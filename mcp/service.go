// CodeFish 在上游版本上修改了阅读流程，来源和变更见仓库 README。
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"time"

	"github.com/go-rod/rod"
	"github.com/sirupsen/logrus"
	"github.com/xpzouying/headless_browser"
	"github.com/xpzouying/xiaohongshu-mcp/browser"
	"github.com/xpzouying/xiaohongshu-mcp/configs"
	"github.com/xpzouying/xiaohongshu-mcp/cookies"
	"github.com/xpzouying/xiaohongshu-mcp/pkg/downloader"
	"github.com/xpzouying/xiaohongshu-mcp/pkg/xhsutil"
	"github.com/xpzouying/xiaohongshu-mcp/xiaohongshu"
)

// XiaohongshuService 小红书业务服务
type XiaohongshuService struct {
	logins loginSessions
	reads  readPool
}

const (
	// readPageLimit 只读标签页上限：当前笔记、预加载的两篇和上一篇。
	readPageLimit = 4
	// readIdleTimeout 空闲多久后关闭只读浏览器，释放内存。
	readIdleTimeout = 10 * time.Minute
)

// readPool 让推荐、搜索和详情共用一个浏览器，省去每次冷启动和重复下载静态资源。
// 同一时刻只处理一个请求，避免并发访问平台。
type readPool struct {
	sem     chan struct{}
	browser *headless_browser.Browser
	cookies string      // 启动时的登录文件版本
	pages   []*readPage // 最近使用的排在末尾
	idle    *time.Timer
}

// readPage 是池里的一个标签页，feedID 为空表示没有停留在某篇笔记上。
type readPage struct {
	page   *rod.Page
	feedID string
}

// run 取一个标签页执行读取。feedID 非空时优先取仍停留在该笔记的标签页。
func (p *readPool) run(ctx context.Context, feedID string, read func(page *rod.Page) error) error {
	select {
	case p.sem <- struct{}{}:
	case <-ctx.Done():
		return ctx.Err()
	}
	defer func() { <-p.sem }()

	if p.idle != nil {
		p.idle.Stop()
	}
	if p.browser != nil && (p.cookies != cookieVersion() || !p.alive()) {
		logrus.Info("登录状态变化或浏览器已退出，重启只读浏览器")
		p.close()
	}
	if p.browser == nil {
		version := cookieVersion()
		p.browser = newBrowser()
		p.cookies = version
	}
	defer func() { p.idle = time.AfterFunc(readIdleTimeout, p.closeIdle) }()
	// rod 的 Must 系列用 panic 报错：请求取消时标签页还能用，其余情况浏览器状态不可信，直接关掉。
	defer func() {
		if r := recover(); r != nil {
			if ctx.Err() == nil {
				p.close()
			}
			panic(r)
		}
	}()

	slot := p.take(feedID)
	slot.feedID = "" // 读取成功后才重新标记
	// 后台标签页不渲染，滚动和点击会一直等不到响应，先切到前台
	if _, err := slot.page.Context(ctx).Activate(); err != nil {
		return err
	}
	if err := read(slot.page); err != nil {
		return err
	}
	slot.feedID = feedID
	return nil
}

// take 选出标签页并移到末尾：命中同一篇、新开一个、或复用最久没用的。
func (p *readPool) take(feedID string) *readPage {
	index := -1
	for i, slot := range p.pages {
		if feedID != "" && slot.feedID == feedID {
			index = i
		}
	}
	if index < 0 && len(p.pages) < readPageLimit {
		slot := &readPage{page: p.browser.NewPage()}
		p.pages = append(p.pages, slot)
		return slot
	}
	if index < 0 {
		index = 0
	}
	slot := p.pages[index]
	p.pages = append(append(p.pages[:index:index], p.pages[index+1:]...), slot)
	return slot
}

// alive 确认浏览器还能响应。
func (p *readPool) alive() bool {
	if len(p.pages) == 0 {
		return false
	}
	_, err := p.pages[0].page.Browser().Timeout(3 * time.Second).Version()
	return err == nil
}

// close 关闭浏览器并清空标签页，浏览器已崩溃时忽略关闭错误。
func (p *readPool) close() {
	b := p.browser
	p.browser, p.pages = nil, nil
	if b == nil {
		return
	}
	defer func() {
		if r := recover(); r != nil {
			logrus.Warnf("关闭只读浏览器失败: %v", r)
		}
	}()
	b.Close()
}

// closeIdle 空闲到期时关闭浏览器，有请求在跑就跳过，由该请求重新计时。
func (p *readPool) closeIdle() {
	select {
	case p.sem <- struct{}{}:
		defer func() { <-p.sem }()
		logrus.Info("只读浏览器空闲，关闭")
		p.close()
	default:
	}
}

// cookieVersion 用登录文件的修改时间和大小识别登录状态变化。
func cookieVersion() string {
	info, err := os.Stat(cookies.GetCookiesFilePath())
	if err != nil {
		return ""
	}
	return fmt.Sprintf("%d:%d", info.ModTime().UnixNano(), info.Size())
}

// NewXiaohongshuService 创建小红书服务实例
func NewXiaohongshuService() *XiaohongshuService {
	return &XiaohongshuService{reads: readPool{sem: make(chan struct{}, 1)}}
}

// PublishRequest 发布请求
type PublishRequest struct {
	Title         string   `json:"title" binding:"required"`
	Content       string   `json:"content" binding:"required"`
	Images        []string `json:"images" binding:"required,min=1"`
	Tags          []string `json:"tags,omitempty"`
	AtUsers       []string `json:"at_users,omitempty"`        // 需要 @ 的用户昵称列表
	ScheduleAt    string   `json:"schedule_at,omitempty"`     // 定时发布时间，ISO8601格式，为空则立即发布
	IsOriginal    bool     `json:"is_original,omitempty"`     // 是否声明原创
	IsAIGenerated bool     `json:"is_ai_generated,omitempty"` // 是否声明内容含AI合成
	Visibility    string   `json:"visibility,omitempty"`      // 可见范围: "公开可见"(默认), "仅自己可见", "仅互关好友可见"
	Products      []string `json:"products,omitempty"`        // 商品关键词列表，用于绑定带货商品
}

// LoginStatusResponse 登录状态响应
type LoginStatusResponse struct {
	IsLoggedIn bool   `json:"is_logged_in"`
	Username   string `json:"username,omitempty"` // 当前登录账号的昵称
	UserID     string `json:"user_id,omitempty"`  // 用户唯一标识（个人主页 URL 中的 ID）
}

// LoginQrcodeResponse 登录扫码二维码
type LoginQrcodeResponse struct {
	Timeout    string `json:"timeout"`
	IsLoggedIn bool   `json:"is_logged_in"`
	Img        string `json:"img,omitempty"`
}

// PublishResponse 发布响应
type PublishResponse struct {
	Title   string   `json:"title"`
	Content string   `json:"content"`
	Images  int      `json:"images"`
	AtUsers []string `json:"at_users,omitempty"`
	Status  string   `json:"status"`
}

// PublishVideoRequest 发布视频请求（仅支持本地单个视频文件）
type PublishVideoRequest struct {
	Title         string   `json:"title" binding:"required"`
	Content       string   `json:"content" binding:"required"`
	Video         string   `json:"video" binding:"required"`
	Tags          []string `json:"tags,omitempty"`
	ScheduleAt    string   `json:"schedule_at,omitempty"`     // 定时发布时间，ISO8601格式，为空则立即发布
	IsOriginal    bool     `json:"is_original,omitempty"`     // 是否声明原创
	IsAIGenerated bool     `json:"is_ai_generated,omitempty"` // 是否声明内容含AI合成
	Visibility    string   `json:"visibility,omitempty"`      // 可见范围: "公开可见"(默认), "仅自己可见", "仅互关好友可见"
	Products      []string `json:"products,omitempty"`        // 商品关键词列表，用于绑定带货商品
}

// PublishVideoResponse 发布视频响应
type PublishVideoResponse struct {
	Title   string `json:"title"`
	Content string `json:"content"`
	Video   string `json:"video"`
	Status  string `json:"status"`
}

// FeedsListResponse Feeds列表响应
type FeedsListResponse struct {
	CacheScope string             `json:"cacheScope,omitempty"`
	Feeds      []xiaohongshu.Feed `json:"feeds"`
	Count      int                `json:"count"`
}

// UserProfileResponse 用户主页响应
type UserProfileResponse struct {
	UserBasicInfo xiaohongshu.UserBasicInfo      `json:"userBasicInfo"`
	Interactions  []xiaohongshu.UserInteractions `json:"interactions"`
	Feeds         []xiaohongshu.Feed             `json:"feeds"`
}

// DeleteCookies 删除 cookies 文件，用于登录重置
func (s *XiaohongshuService) DeleteCookies(ctx context.Context) error {
	cookiePath := cookies.GetCookiesFilePath()
	cookieLoader := cookies.NewLoadCookie(cookiePath)
	return cookieLoader.DeleteCookies()
}

// CheckLoginStatus 检查登录状态
func (s *XiaohongshuService) CheckLoginStatus(ctx context.Context) (*LoginStatusResponse, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	loginAction := xiaohongshu.NewLogin(page)

	isLoggedIn, err := loginAction.CheckLoginStatus(ctx)
	if err != nil {
		return nil, err
	}

	response := &LoginStatusResponse{
		IsLoggedIn: isLoggedIn,
	}

	// 已登录时从当前页读取真实账号信息；读不到只记 warn，不影响状态返回。
	if isLoggedIn {
		if user, err := loginAction.CurrentUser(ctx); err != nil {
			logrus.Warnf("failed to get current user info: %v", err)
		} else {
			response.Username = user.Nickname
			response.UserID = user.UserID
		}
	}

	return response, nil
}

// GetLoginQrcode 获取登录的扫码二维码
func (s *XiaohongshuService) GetLoginQrcode(ctx context.Context) (*LoginQrcodeResponse, error) {
	b := newBrowser()
	// 建页和取码都可能 panic。只有后台接手扫码后，才由它关闭浏览器。
	handedOff := false
	defer func() {
		if !handedOff {
			b.Close()
		}
	}()

	page := b.NewPage()
	loginAction := xiaohongshu.NewLogin(page)

	img, loggedIn, err := loginAction.FetchQrcodeImage(ctx)
	if err != nil {
		return nil, err
	}

	timeout := 4 * time.Minute

	if !loggedIn {
		s.waitScanInBackground(loginAction, page, b.Close, timeout)
		handedOff = true
	}

	return &LoginQrcodeResponse{
		Timeout: func() string {
			if loggedIn {
				return "0s"
			}
			return timeout.String()
		}(),
		Img:        img,
		IsLoggedIn: loggedIn,
	}, nil
}

// waitScanInBackground 在后台等用户扫码，扫上了就存 cookie。
//
// 浏览器必须一直活着才检测得到扫码，所以这里不能提前关；但也不能任由它堆积——
// 再取一次二维码就会把上一个还在等的会话关掉，同一时刻只留一个。
func (s *XiaohongshuService) waitScanInBackground(
	loginAction *xiaohongshu.LoginAction, page *rod.Page, closeBrowser func(), timeout time.Duration,
) {
	ctxTimeout, cancel := context.WithTimeout(context.Background(), timeout)
	seq := s.logins.start(cancel)
	logrus.Infof("等待扫码登录，会话 #%d，超时 %s", seq, timeout)

	go func() {
		defer closeBrowser()
		defer cancel()
		defer s.logins.finish(seq)

		if loginAction.WaitForLogin(ctxTimeout) {
			if err := saveCookies(page); err != nil {
				logrus.Errorf("扫码成功但保存 cookies 失败，会话 #%d: %v", seq, err)
				return
			}
			logrus.Infof("扫码登录成功，cookies 已保存，会话 #%d", seq)
			return
		}

		// 没等到扫码：要么超时，要么被新取的二维码取代
		logrus.Infof("登录会话 #%d 结束，未检测到扫码（超时或已被新的二维码取代）", seq)
	}()
}

// PublishContent 发布内容
func (s *XiaohongshuService) PublishContent(ctx context.Context, req *PublishRequest) (*PublishResponse, error) {
	// 验证标题长度（小红书限制：最大20个字）
	if xhsutil.CalcTitleLength(req.Title) > 20 {
		return nil, fmt.Errorf("标题长度超过限制")
	}

	imagePaths, err := s.processImages(req.Images)
	if err != nil {
		return nil, err
	}

	var scheduleTime *time.Time
	if req.ScheduleAt != "" {
		t, err := time.Parse(time.RFC3339, req.ScheduleAt)
		if err != nil {
			return nil, fmt.Errorf("定时发布时间格式错误，请使用 ISO8601 格式: %v", err)
		}

		// 校验定时发布时间范围：1小时至14天
		now := time.Now()
		minTime := now.Add(1 * time.Hour)
		maxTime := now.Add(14 * 24 * time.Hour)

		if t.Before(minTime) {
			return nil, fmt.Errorf("定时发布时间必须至少在1小时后，当前设置: %s，最早可选: %s",
				t.Format("2006-01-02 15:04"), minTime.Format("2006-01-02 15:04"))
		}
		if t.After(maxTime) {
			return nil, fmt.Errorf("定时发布时间不能超过14天，当前设置: %s，最晚可选: %s",
				t.Format("2006-01-02 15:04"), maxTime.Format("2006-01-02 15:04"))
		}

		scheduleTime = &t
		logrus.Infof("设置定时发布时间: %s", t.Format("2006-01-02 15:04"))
	}

	content := xiaohongshu.PublishImageContent{
		Title:         req.Title,
		Content:       req.Content,
		Tags:          req.Tags,
		AtUsers:       req.AtUsers,
		ImagePaths:    imagePaths,
		ScheduleTime:  scheduleTime,
		IsOriginal:    req.IsOriginal,
		IsAIGenerated: req.IsAIGenerated,
		Visibility:    req.Visibility,
		Products:      req.Products,
	}

	if err := s.publishContent(ctx, content); err != nil {
		logrus.Errorf("发布内容失败: title=%s %v", content.Title, err)
		return nil, err
	}

	response := &PublishResponse{
		Title:   req.Title,
		Content: req.Content,
		Images:  len(imagePaths),
		AtUsers: req.AtUsers,
		Status:  "发布完成",
	}

	return response, nil
}

// processImages 处理图片列表，支持URL下载和本地路径
func (s *XiaohongshuService) processImages(images []string) ([]string, error) {
	processor := downloader.NewImageProcessor()
	return processor.ProcessImages(images)
}

// publishContent 执行内容发布
func (s *XiaohongshuService) publishContent(ctx context.Context, content xiaohongshu.PublishImageContent) error {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	action, err := xiaohongshu.NewPublishImageAction(page)
	if err != nil {
		return err
	}

	return action.Publish(ctx, content)
}

// PublishVideo 发布视频（本地文件）
func (s *XiaohongshuService) PublishVideo(ctx context.Context, req *PublishVideoRequest) (*PublishVideoResponse, error) {
	// 标题长度校验（小红书限制：最大20个字）
	if xhsutil.CalcTitleLength(req.Title) > 20 {
		return nil, fmt.Errorf("标题长度超过限制")
	}

	// 本地视频文件校验
	if req.Video == "" {
		return nil, fmt.Errorf("必须提供本地视频文件")
	}
	if _, err := os.Stat(req.Video); err != nil {
		return nil, fmt.Errorf("视频文件不存在或不可访问: %v", err)
	}

	var scheduleTime *time.Time
	if req.ScheduleAt != "" {
		t, err := time.Parse(time.RFC3339, req.ScheduleAt)
		if err != nil {
			return nil, fmt.Errorf("定时发布时间格式错误，请使用 ISO8601 格式: %v", err)
		}

		// 校验定时发布时间范围：1小时至14天
		now := time.Now()
		minTime := now.Add(1 * time.Hour)
		maxTime := now.Add(14 * 24 * time.Hour)

		if t.Before(minTime) {
			return nil, fmt.Errorf("定时发布时间必须至少在1小时后，当前设置: %s，最早可选: %s",
				t.Format("2006-01-02 15:04"), minTime.Format("2006-01-02 15:04"))
		}
		if t.After(maxTime) {
			return nil, fmt.Errorf("定时发布时间不能超过14天，当前设置: %s，最晚可选: %s",
				t.Format("2006-01-02 15:04"), maxTime.Format("2006-01-02 15:04"))
		}

		scheduleTime = &t
		logrus.Infof("设置定时发布时间: %s", t.Format("2006-01-02 15:04"))
	}

	content := xiaohongshu.PublishVideoContent{
		Title:         req.Title,
		Content:       req.Content,
		Tags:          req.Tags,
		VideoPath:     req.Video,
		ScheduleTime:  scheduleTime,
		IsOriginal:    req.IsOriginal,
		IsAIGenerated: req.IsAIGenerated,
		Visibility:    req.Visibility,
		Products:      req.Products,
	}

	if err := s.publishVideo(ctx, content); err != nil {
		return nil, err
	}

	resp := &PublishVideoResponse{
		Title:   req.Title,
		Content: req.Content,
		Video:   req.Video,
		Status:  "发布完成",
	}
	return resp, nil
}

// publishVideo 执行视频发布
func (s *XiaohongshuService) publishVideo(ctx context.Context, content xiaohongshu.PublishVideoContent) error {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	action, err := xiaohongshu.NewPublishVideoAction(page)
	if err != nil {
		return err
	}

	return action.PublishVideo(ctx, content)
}

// ListFeeds 获取Feeds列表
func (s *XiaohongshuService) ListFeeds(ctx context.Context) (*FeedsListResponse, error) {
	var feeds []xiaohongshu.Feed
	err := s.reads.run(ctx, "", func(page *rod.Page) (err error) {
		feeds, err = xiaohongshu.NewFeedsListAction(page).GetFeedsList(ctx)
		return err
	})
	if err != nil {
		logrus.Errorf("获取 Feeds 列表失败: %v", err)
		return nil, err
	}

	response := &FeedsListResponse{
		Feeds: feeds,
		Count: len(feeds),
	}

	return response, nil
}

func (s *XiaohongshuService) SearchFeeds(ctx context.Context, keyword string, filters ...xiaohongshu.FilterOption) (*FeedsListResponse, error) {
	var feeds []xiaohongshu.Feed
	err := s.reads.run(ctx, "", func(page *rod.Page) (err error) {
		feeds, err = xiaohongshu.NewSearchAction(page).Search(ctx, keyword, filters...)
		return err
	})
	if err != nil {
		return nil, err
	}

	response := &FeedsListResponse{
		Feeds: feeds,
		Count: len(feeds),
	}

	return response, nil
}

// GetFeedDetail 获取Feed详情
func (s *XiaohongshuService) GetFeedDetail(ctx context.Context, feedID, xsecToken string, loadAllComments bool) (*FeedDetailResponse, error) {
	return s.GetFeedDetailWithConfig(ctx, feedID, xsecToken, loadAllComments, xiaohongshu.DefaultCommentLoadConfig())
}

// GetFeedNote 只获取笔记正文，标签页留在该笔记上供后续读取评论。
func (s *XiaohongshuService) GetFeedNote(ctx context.Context, feedID, xsecToken string) (*FeedDetailResponse, error) {
	var result *xiaohongshu.FeedDetailResponse
	err := s.reads.run(ctx, feedID, func(page *rod.Page) (err error) {
		result, err = xiaohongshu.NewFeedDetailAction(page).GetFeedNote(ctx, feedID, xsecToken)
		return err
	})
	if err != nil {
		return nil, err
	}
	return &FeedDetailResponse{FeedID: feedID, Data: result, CommentsPending: true}, nil
}

// GetFeedDetailWithConfig 使用配置获取Feed详情
func (s *XiaohongshuService) GetFeedDetailWithConfig(ctx context.Context, feedID, xsecToken string, loadAllComments bool, config xiaohongshu.CommentLoadConfig) (*FeedDetailResponse, error) {
	var result *xiaohongshu.FeedDetailResponse
	err := s.reads.run(ctx, feedID, func(page *rod.Page) (err error) {
		result, err = xiaohongshu.NewFeedDetailAction(page).GetFeedDetailWithConfig(ctx, feedID, xsecToken, loadAllComments, config)
		return err
	})
	if err != nil {
		return nil, err
	}

	response := &FeedDetailResponse{
		FeedID: feedID,
		Data:   result,
	}

	return response, nil
}

// UserProfile 获取用户信息
func (s *XiaohongshuService) UserProfile(ctx context.Context, userID, xsecToken, tab string) (*UserProfileResponse, error) {
	parsed, err := xiaohongshu.ParseProfileTab(tab)
	if err != nil {
		return nil, err
	}

	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	action := xiaohongshu.NewUserProfileAction(page)

	result, err := action.UserProfile(ctx, userID, xsecToken, parsed)
	if err != nil {
		return nil, err
	}
	response := &UserProfileResponse{
		UserBasicInfo: result.UserBasicInfo,
		Interactions:  result.Interactions,
		Feeds:         result.Feeds,
	}

	return response, nil

}

// PostCommentToFeed 发表评论到Feed
func (s *XiaohongshuService) PostCommentToFeed(ctx context.Context, feedID, xsecToken, content string) (*PostCommentResponse, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	action := xiaohongshu.NewCommentFeedAction(page)

	if err := action.PostComment(ctx, feedID, xsecToken, content); err != nil {
		return nil, err
	}

	return &PostCommentResponse{FeedID: feedID, Success: true, Message: "评论发表成功"}, nil
}

// LikeFeed 点赞笔记
func (s *XiaohongshuService) LikeFeed(ctx context.Context, feedID, xsecToken string) (*ActionResult, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	action := xiaohongshu.NewLikeAction(page)
	if err := action.Like(ctx, feedID, xsecToken); err != nil {
		return nil, err
	}
	return &ActionResult{FeedID: feedID, Success: true, Message: "点赞成功或已点赞"}, nil
}

// UnlikeFeed 取消点赞笔记
func (s *XiaohongshuService) UnlikeFeed(ctx context.Context, feedID, xsecToken string) (*ActionResult, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	action := xiaohongshu.NewLikeAction(page)
	if err := action.Unlike(ctx, feedID, xsecToken); err != nil {
		return nil, err
	}
	return &ActionResult{FeedID: feedID, Success: true, Message: "取消点赞成功或未点赞"}, nil
}

// FavoriteFeed 收藏笔记
func (s *XiaohongshuService) FavoriteFeed(ctx context.Context, feedID, xsecToken string) (*ActionResult, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	action := xiaohongshu.NewFavoriteAction(page)
	if err := action.Favorite(ctx, feedID, xsecToken); err != nil {
		return nil, err
	}
	return &ActionResult{FeedID: feedID, Success: true, Message: "收藏成功或已收藏"}, nil
}

// UnfavoriteFeed 取消收藏笔记
func (s *XiaohongshuService) UnfavoriteFeed(ctx context.Context, feedID, xsecToken string) (*ActionResult, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	action := xiaohongshu.NewFavoriteAction(page)
	if err := action.Unfavorite(ctx, feedID, xsecToken); err != nil {
		return nil, err
	}
	return &ActionResult{FeedID: feedID, Success: true, Message: "取消收藏成功或未收藏"}, nil
}

// ReplyCommentToFeed 回复指定评论
func (s *XiaohongshuService) ReplyCommentToFeed(ctx context.Context, feedID, xsecToken, commentID, userID, content string) (*ReplyCommentResponse, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	action := xiaohongshu.NewCommentFeedAction(page)

	if err := action.ReplyToComment(ctx, feedID, xsecToken, commentID, userID, content); err != nil {
		return nil, err
	}

	return &ReplyCommentResponse{
		FeedID:          feedID,
		TargetCommentID: commentID,
		TargetUserID:    userID,
		Success:         true,
		Message:         "评论回复成功",
	}, nil
}

// GetUnreadCount 获取通知未读数
func (s *XiaohongshuService) GetUnreadCount(ctx context.Context) (*xiaohongshu.NotificationCount, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	return xiaohongshu.NewNotificationAction(page).UnreadCount(ctx)
}

// ListNotifications 获取指定分区的通知列表
func (s *XiaohongshuService) ListNotifications(ctx context.Context, tab string, limit int) (*xiaohongshu.NotificationList, error) {
	parsed, err := xiaohongshu.ParseNotificationTab(tab)
	if err != nil {
		return nil, err
	}

	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	return xiaohongshu.NewNotificationAction(page).List(ctx, parsed, limit)
}

// GetCreatorStats 获取创作者中心数据看板
func (s *XiaohongshuService) GetCreatorStats(ctx context.Context, days int) (*xiaohongshu.CreatorStats, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	return xiaohongshu.NewCreatorStatsAction(page).Overview(ctx, days)
}

// GetNoteStats 获取单篇笔记的数据详情
func (s *XiaohongshuService) GetNoteStats(ctx context.Context, noteID string) (*xiaohongshu.NoteStats, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	return xiaohongshu.NewCreatorStatsAction(page).Note(ctx, noteID)
}

// LikeNotification 给通知里的评论点赞或取消点赞
func (s *XiaohongshuService) LikeNotification(ctx context.Context, commentID string, unlike bool) (*xiaohongshu.NotificationLikeResult, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	return xiaohongshu.NewNotificationAction(page).Like(ctx, commentID, unlike)
}

// ReplyNotification 在通知页就地回复评论
func (s *XiaohongshuService) ReplyNotification(ctx context.Context, commentID, content string) (*xiaohongshu.NotificationReplyResult, error) {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	return xiaohongshu.NewNotificationAction(page).Reply(ctx, commentID, content)
}

// 不要再 defer page.Close()：rod 的 Page.Close 用不带超时的 ctx 等 TargetDestroyed，
// 页面卡住时会永远等下去，b.Close() 就轮不到执行（#932）。
func newBrowser() *headless_browser.Browser {
	return browser.NewBrowser(configs.IsHeadless(),
		browser.WithFingerprintSeed(configs.FingerprintSeed()),
		browser.WithProxy(configs.Proxy()),
	)
}

func saveCookies(page *rod.Page) error {
	cks, err := page.Browser().GetCookies()
	if err != nil {
		return err
	}

	data, err := json.Marshal(cks)
	if err != nil {
		return err
	}

	cookieLoader := cookies.NewLoadCookie(cookies.GetCookiesFilePath())
	return cookieLoader.SaveCookies(data)
}

// withBrowserPage 执行需要浏览器页面的操作的通用函数
func withBrowserPage(fn func(*rod.Page) error) error {
	b := newBrowser()
	defer b.Close()

	page := b.NewPage()

	return fn(page)
}

// GetMyProfile 获取当前登录用户的个人信息
func (s *XiaohongshuService) GetMyProfile(ctx context.Context, tab string) (*UserProfileResponse, error) {
	parsed, err := xiaohongshu.ParseProfileTab(tab)
	if err != nil {
		return nil, err
	}

	var result *xiaohongshu.UserProfileResponse

	err = withBrowserPage(func(page *rod.Page) error {
		action := xiaohongshu.NewUserProfileAction(page)
		result, err = action.GetMyProfileViaSidebar(ctx, parsed)
		return err
	})

	if err != nil {
		return nil, err
	}

	response := &UserProfileResponse{
		UserBasicInfo: result.UserBasicInfo,
		Interactions:  result.Interactions,
		Feeds:         result.Feeds,
	}

	return response, nil
}
