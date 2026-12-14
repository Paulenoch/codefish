// CodeFish 在上游版本上修改了阅读流程，来源和变更见仓库 README。
package main

import "github.com/xpzouying/xiaohongshu-mcp/xiaohongshu"

// HTTP API 响应类型

// ErrorResponse 错误响应
type ErrorResponse struct {
	Error   string `json:"error"`
	Code    string `json:"code"`
	Details any    `json:"details,omitempty"`
}

// SuccessResponse 成功响应
type SuccessResponse struct {
	Success bool   `json:"success"`
	Data    any    `json:"data"`
	Message string `json:"message,omitempty"`
}

// MCP 相关类型（用于内部转换）

// MCPToolResult MCP 工具结果（内部使用）
type MCPToolResult struct {
	Content []MCPContent `json:"content"`
	IsError bool         `json:"isError,omitempty"`
}

// MCPContent MCP 内容（内部使用）
type MCPContent struct {
	Type     string `json:"type"`
	Text     string `json:"text"`
	MimeType string `json:"mimeType"`
	Data     string `json:"data"`
}

// CommentLoadConfig 评论加载配置
type CommentLoadConfig struct {
	// 是否点击"更多回复"按钮
	ClickMoreReplies bool `json:"click_more_replies,omitempty"`
	// 回复数量阈值，超过这个数量的"更多"按钮将被跳过（0表示不跳过任何）
	MaxRepliesThreshold int `json:"max_replies_threshold,omitempty"`
	// 最大加载评论数（.parent-comment数量），0表示加载所有
	MaxCommentItems int `json:"max_comment_items,omitempty"`
	// 滚动速度等级: slow(慢速), normal(正常), fast(快速)
	ScrollSpeed string `json:"scroll_speed,omitempty"`
}

// FeedDetailRequest Feed详情请求
type FeedDetailRequest struct {
	// 新 Reader 提交已收到的评论和回复数。未传时沿用完整详情响应。
	KnownComments   map[string]int     `json:"known_comments,omitempty"`
	FeedID          string             `json:"feed_id" binding:"required"`
	XsecToken       string             `json:"xsec_token" binding:"required"`
	LoadAllComments bool               `json:"load_all_comments,omitempty"`
	CommentConfig   *CommentLoadConfig `json:"comment_config,omitempty"`
	// NoteOnly 只要正文：笔记数据一出现就返回，评论留给后续请求。
	NoteOnly bool `json:"note_only,omitempty"`
	// ReusePage 允许在仍停留于该笔记的标签页上接着读评论，不重新打开。
	ReusePage bool `json:"reuse_page,omitempty"`
	// ExpandCommentID 非空时，点开一次该一级评论的「展开回复」后再返回。
	ExpandCommentID string `json:"expand_comment_id,omitempty"`
}

type SearchFeedsRequest struct {
	Keyword string                   `json:"keyword" binding:"required"`
	Filters xiaohongshu.FilterOption `json:"filters,omitempty"`
}

// FeedDetailResponse Feed详情响应
type FeedDetailResponse struct {
	FeedID string `json:"feed_id"`
	Data   any    `json:"data"`
	// CommentsPending 表示本次只返回了正文，评论尚未读取。
	CommentsPending bool `json:"comments_pending,omitempty"`
}

// PostCommentRequest 发表评论请求
type PostCommentRequest struct {
	FeedID    string `json:"feed_id" binding:"required"`
	XsecToken string `json:"xsec_token" binding:"required"`
	Content   string `json:"content" binding:"required"`
}

// PostCommentResponse 发表评论响应
type PostCommentResponse struct {
	FeedID  string `json:"feed_id"`
	Success bool   `json:"success"`
	Message string `json:"message"`
}

// ReplyCommentRequest 回复评论请求
type ReplyCommentRequest struct {
	FeedID    string `json:"feed_id" binding:"required"`
	XsecToken string `json:"xsec_token" binding:"required"`
	CommentID string `json:"comment_id" binding:"required_without=UserID"`
	UserID    string `json:"user_id" binding:"required_without=CommentID"`
	Content   string `json:"content" binding:"required"`
}

// ReplyCommentResponse 回复评论响应
type ReplyCommentResponse struct {
	FeedID          string `json:"feed_id"`
	TargetCommentID string `json:"target_comment_id,omitempty"`
	TargetUserID    string `json:"target_user_id,omitempty"`
	Success         bool   `json:"success"`
	Message         string `json:"message"`
}

// UserProfileRequest 用户主页请求
type UserProfileRequest struct {
	UserID    string `json:"user_id" binding:"required"`
	XsecToken string `json:"xsec_token" binding:"required"`
	Tab       string `json:"tab,omitempty"`
}

// LikeFeedRequest 点赞/取消点赞请求
type LikeFeedRequest struct {
	FeedID    string `json:"feed_id" binding:"required"`
	XsecToken string `json:"xsec_token" binding:"required"`
	Unlike    bool   `json:"unlike,omitempty"` // true 为取消点赞
}

// FavoriteFeedRequest 收藏/取消收藏请求
type FavoriteFeedRequest struct {
	FeedID     string `json:"feed_id" binding:"required"`
	XsecToken  string `json:"xsec_token" binding:"required"`
	Unfavorite bool   `json:"unfavorite,omitempty"` // true 为取消收藏
}

// ActionResult 通用动作响应（点赞/收藏等）
type ActionResult struct {
	FeedID  string `json:"feed_id"`
	Success bool   `json:"success"`
	Message string `json:"message"`
}

// ListNotificationsRequest 通知列表请求
type ListNotificationsRequest struct {
	Tab   string `json:"tab,omitempty"`
	Limit int    `json:"limit,omitempty"`
}

// ReplyNotificationRequest 通知回复请求
type ReplyNotificationRequest struct {
	CommentID string `json:"comment_id" binding:"required"`
	Content   string `json:"content" binding:"required"`
}

// LikeNotificationRequest 通知点赞请求
type LikeNotificationRequest struct {
	CommentID string `json:"comment_id" binding:"required"`
	Unlike    bool   `json:"unlike,omitempty"`
}
