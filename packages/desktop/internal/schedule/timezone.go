package schedule

// 本地时区覆盖。
//
// ## 为什么需要它
//
// 安卓（尤其华为等定制 ROM）的 /system/usr/share/zoneinfo 下**只有打包的
// tzdata 文件、没有按城市命名的 zoneinfo 目录树**。Go 的
// time.LoadLocation("Asia/Shanghai") 在这种环境里会失败，time.Local 退回 UTC。
//
// 后果是「运行时刻 09:18」被当成 UTC 09:18（= 北京时间 17:18），
// 任务永远进不了 30 分钟窗口 —— 表现为「到点了但什么都不发生，也没有日志」。
//
// ## 做法
//
// Java 侧从系统拿到当前 UTC 偏移（分钟）与显示名，启动内核时传给 Go，
// 这里用 time.FixedZone 建一个不依赖 tzdata 的 Location。
// 固定偏移不处理夏令时 —— 中国大陆无夏令时，其它地区在手机上跑定时任务
// 的用户可在系统里改时区后重启 App 修正。

import (
	"strings"
	"sync"
	"time"
)

var (
	localLocMu sync.RWMutex
	localLoc   *time.Location
)

// SetTimezone 用固定偏移（分钟）建立本地时区覆盖。
//
// offsetMinutes 是 UTC 东正西负（北京 = 480）。name 只用于显示。
func SetTimezone(offsetMinutes int, name string) {
	name = strings.TrimSpace(name)
	if name == "" {
		name = "Local"
	}
	loc := time.FixedZone(name, offsetMinutes*60)
	localLocMu.Lock()
	localLoc = loc
	localLocMu.Unlock()
	// 顺带把进程级的 time.Local 也换掉：日志时间戳、其它包的
	// time.Now().Format 都会跟着走，排查时不会再出现「日志差 8 小时」。
	time.Local = loc
}

// LocalLocation 返回当前应使用的本地时区。
//
// 未设置覆盖时返回 time.Local（桌面版 / 容器版走这条）。
func LocalLocation() *time.Location {
	localLocMu.RLock()
	loc := localLoc
	localLocMu.RUnlock()
	if loc != nil {
		return loc
	}
	return time.Local
}

// Now 返回带正确时区的当前时刻。
//
// 调度器必须用它而不是 time.Now()：到期判定依赖 now.Location()。
func Now() time.Time {
	return time.Now().In(LocalLocation())
}
