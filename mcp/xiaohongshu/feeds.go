// CodeFish 在上游版本上修改了阅读流程，来源和变更见仓库 README。
package xiaohongshu

import (
	"context"
	"encoding/json"
	"fmt"
	"time"

	"github.com/go-rod/rod"
	"github.com/sirupsen/logrus"
	"github.com/xpzouying/xiaohongshu-mcp/errors"
)

type FeedsListAction struct {
	page *rod.Page
}

// NewFeedsListAction 只保留标签页，导航和等待都跟随本次请求取消。
func NewFeedsListAction(page *rod.Page) *FeedsListAction {
	return &FeedsListAction{page: page}
}

// GetFeedsList 等新文档中出现可打开的推荐卡片，不等整页图片和动画稳定。
func (f *FeedsListAction) GetFeedsList(ctx context.Context) ([]Feed, error) {
	started := time.Now()
	page := f.page.Context(ctx).Timeout(60 * time.Second)
	// 标签页可能还留着上次推荐的数据，导航切换期间不能读旧文档。
	old, err := page.Eval(`() => performance.timeOrigin`)
	if err != nil {
		return nil, err
	}
	// 与登录和导航入口一致，直接进入发现页，省去站点根路径跳转。
	if err := page.Navigate("https://www.xiaohongshu.com/explore"); err != nil {
		return nil, err
	}
	navigated := time.Since(started)
	const pollInterval = 100 * time.Millisecond
	// 保留原先的数据等待上限，未得到有效卡片时及时返回供前台重试。
	deadline := time.NewTimer(feedReadyTimeout)
	defer deadline.Stop()
	ticker := time.NewTicker(pollInterval)
	defer ticker.Stop()
	for {
		result, err := page.Eval(`previous => {
            if (performance.timeOrigin === previous) return "";
            const feeds = window.__INITIAL_STATE__?.feed?.feeds;
            const rows = feeds?.value ?? feeds?._value ?? feeds;
            return Array.isArray(rows) && rows.some(row => row?.modelType === "note" && row.id && row.xsecToken && row.noteCard)
                ? JSON.stringify(rows) : "";
        }`, old.Value.Num())
		// 页面跳转时 JS 上下文会重建，短暂读取失败后重试。
		if err == nil && result.Value.Str() != "" {
			if err := CheckPageBlocked(page); err != nil {
				return nil, err
			}
			var feeds []Feed
			if err := json.Unmarshal([]byte(result.Value.Str()), &feeds); err != nil {
				return nil, fmt.Errorf("failed to unmarshal feeds: %w", err)
			}
			notes := onlyNotes(feeds)
			logrus.Infof("推荐已就绪 count=%d navigationMs=%d totalMs=%d", len(notes), navigated.Milliseconds(), time.Since(started).Milliseconds())
			return notes, nil
		}
		if err := CheckPageBlocked(page); err != nil {
			return nil, err
		}
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-deadline.C:
			return nil, errors.ErrNoFeeds
		case <-page.GetContext().Done():
			return nil, errors.ErrNoFeeds
		case <-ticker.C:
		}
	}
}
