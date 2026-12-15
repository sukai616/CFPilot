package server

// 定时优选任务的对外通知事件。
//
// 桌面版不注册回调（托盘自己有一套进度显示）；
// 安卓版在 cfpilot-android 启动时注册，经 JNI 转到 Java 通知栏：
//   - start/progress → 更新常驻前台通知
//   - done/fail      → 恢复常驻通知 + 发一条完成通知
//
// 事件从调度器 goroutine 发出，回调实现必须自己保证线程安全。

import (
	"encoding/json"
	"sync"

	"github.com/xmwengxing/cfpilot/packages/desktop/internal/scan"
)

// ScheduleEvent 是一次定时任务的通知事件（JSON 字段与 Java 侧约定一致）。
type ScheduleEvent struct {
	Type       string `json:"type"`
	Task       string `json:"task"`
	TaskID     string `json:"taskId"`
	Message    string `json:"message"`
	Percent    int    `json:"percent"`
	Count      int    `json:"count"`
	DurationMs int64  `json:"durationMs"`
}

// JSON 把事件编成一行 JSON（供 JNI 传给 Java）。
func (e ScheduleEvent) JSON() string {
	raw, err := json.Marshal(e)
	if err != nil {
		return "{}"
	}
	return string(raw)
}

var (
	scheduleNotifyMu sync.RWMutex
	scheduleNotifyFn func(ScheduleEvent)
)

// SetScheduleNotifier 注册外部通知回调（仅安卓版使用）。
func SetScheduleNotifier(fn func(ScheduleEvent)) {
	scheduleNotifyMu.Lock()
	scheduleNotifyFn = fn
	scheduleNotifyMu.Unlock()
}

// notifySchedule 分发事件；未注册时静默丢弃。
func notifySchedule(ev ScheduleEvent) {
	scheduleNotifyMu.RLock()
	fn := scheduleNotifyFn
	scheduleNotifyMu.RUnlock()
	if fn != nil {
		fn(ev)
	}
}

// scheduleProgressPercent 把扫描阶段进度折算成 0–100。
//
// 权重按各阶段的大致耗时分配：TCP 30% / TLS 30% / 探针 25% / 测速 15%。
func scheduleProgressPercent(p scan.Progress) int {
	ratio := 0.0
	if p.Total > 0 {
		ratio = float64(p.Done) / float64(p.Total)
		if ratio > 1 {
			ratio = 1
		}
	}
	switch p.Stage {
	case "tcp":
		return int(ratio * 30)
	case "tls":
		return 30 + int(ratio*30)
	case "probe":
		return 60 + int(ratio*25)
	case "speed":
		return 85 + int(ratio*15)
	default:
		return int(ratio * 100)
	}
}
