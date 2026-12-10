package router

import (
	"net/http"

	"daidai-panel/handler"
	"daidai-panel/middleware"

	"github.com/gin-gonic/gin"
)

const (
	CapabilityDisabled    = "disabled"
	CapabilityEnabled     = "enabled"
	CapabilityUnsupported = "unsupported"

	CapabilityTaskExecution        = "task_execution"
	CapabilityScriptExecution      = "script_execution"
	CapabilityDependencyMutation   = "dependency_mutation"
	CapabilitySubscriptionPull     = "subscription_pull"
	CapabilitySystemUpdate         = "system_update"
	CapabilitySystemRestart        = "system_restart"
	CapabilityBackupMutation       = "backup_mutation"
	CapabilityRuntimeMutation      = "runtime_mutation"
	CapabilityNotificationDispatch = "notification_dispatch"
)

type CapabilityState struct {
	State      string `json:"state"`
	ReasonCode string `json:"reasonCode,omitempty"`
	AdapterID  string `json:"adapterId,omitempty"`
}

type CapabilitySnapshot struct {
	Version      int                        `json:"version"`
	Capabilities map[string]CapabilityState `json:"capabilities"`
}

type MobilePlatform interface {
	Capability(string) CapabilityState
}

type immutableMobilePlatform struct {
	capabilities map[string]CapabilityState
}

func NewMobilePlatform(snapshot CapabilitySnapshot) MobilePlatform {
	capabilities := make(map[string]CapabilityState, len(snapshot.Capabilities))
	for id, state := range snapshot.Capabilities {
		capabilities[id] = state
	}
	return immutableMobilePlatform{capabilities: capabilities}
}

func (platform immutableMobilePlatform) Capability(id string) CapabilityState {
	state, ok := platform.capabilities[id]
	if !ok || state.State == "" {
		return CapabilityState{State: CapabilityDisabled, ReasonCode: "NOT_DECLARED"}
	}
	return state
}

// registerMobileHandlers 是移动端注册业务路由的入口。移动端（Android 本机 Kotlin 面板经 Go Core 跑）
// 与桌面服务端共用同一份注册清单：路由集合必须逐条一致，否则 App 拿不到上游新接口，
// 契约检查（contracts/backend-api-mobile.json）也会判为漂移。实现见 router.go 的 registerBusinessRoutes。
// 保留这个变量是为了让测试可以替换注册实现。
var registerMobileHandlers = registerBusinessRoutes

func SetupMobileFull(engine *gin.Engine, security ManagementSecurity, platform MobilePlatform) {
	if platform == nil {
		platform = NewMobilePlatform(CapabilitySnapshot{Version: 1})
	}
	engine.Use(managementSecurityMiddleware(security))
	engine.Use(mobileCapabilityMiddleware(platform))
	engine.Use(middleware.CORS())
	engine.Use(middleware.SecurityHeaders())
	registerMobileHandlers(engine)
	registerMetadataRoutes(engine)
	security.Browser.Register(engine)
}

func CloseMobileTerminalSessions() { handler.CloseTerminalSessions() }

func mobileCapabilityMiddleware(platform MobilePlatform) gin.HandlerFunc {
	return func(c *gin.Context) {
		capability := mobileRouteCapability(c.Request.Method, c.FullPath())
		if capability == "" {
			c.Next()
			return
		}
		if metadata, ok := MetadataForRoute(c.Request.Method, c.FullPath()); ok && metadata.AuthContract == "jwt" {
			if !middleware.AuthenticateAccessToken(c) {
				return
			}
		}

		state := platform.Capability(capability)
		if state.State == CapabilityEnabled {
			c.Next()
			return
		}

		reasonCode := state.ReasonCode
		if reasonCode == "" {
			reasonCode = "CAPABILITY_DISABLED"
		}
		c.AbortWithStatusJSON(http.StatusConflict, gin.H{
			"errorCode":  "PLATFORM_CAPABILITY",
			"capability": capability,
			"state":      state.State,
			"reasonCode": reasonCode,
		})
	}
}
