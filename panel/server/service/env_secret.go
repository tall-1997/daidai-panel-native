package service

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"strings"

	"daidai-panel/model"
)

const RedactedEnvSecretValue = "********"

// SealEnvVarValue 无条件密封：调用方已经确定这条值必须密文落库（如 SSH 私钥类场景）。
func SealEnvVarValue(ctx context.Context, env *model.EnvVar, value string) error {
	if env == nil {
		return nil
	}
	if ctx == nil {
		ctx = context.Background()
	}
	sealed, err := RuntimeSecretStoreInstance().Seal(ctx, "env:"+env.Name, []byte(value))
	if err != nil {
		env.Value = ""
		env.Secret = false
		env.Sealed = ""
		return fmt.Errorf("seal env var value: %w", err)
	}
	payload, err := json.Marshal(struct {
		Provider string `json:"provider"`
		Cipher   string `json:"cipher"`
	}{Provider: sealed.Provider, Cipher: base64.StdEncoding.EncodeToString(sealed.Cipher)})
	if err != nil {
		return err
	}
	env.Value = ""
	env.Secret = true
	env.Sealed = string(payload)
	return nil
}

// SealEnvVarForWrite 按「这条环境变量是否标记为 secret」决定落库形态：
//   - secret：走 SealEnvVarValue 密文落库，库里不留明文；
//   - 普通变量：明文直接写 value 列，同时清掉可能残留的 sealed 载荷与 secret 标记。
//     普通环境变量本来就是脚本要读的值，网页/APP 也要能回显与编辑，不该被当成机密。
func SealEnvVarForWrite(ctx context.Context, env *model.EnvVar, value string) error {
	if env == nil {
		return nil
	}
	if env.Secret {
		return SealEnvVarValue(ctx, env, value)
	}
	env.Value = value
	env.Sealed = ""
	return nil
}

func OpenEnvVarValue(ctx context.Context, env *model.EnvVar) string {
	opened, err := OpenEnvVarValueStrict(ctx, env)
	if err != nil {
		return ""
	}
	return opened
}

func OpenEnvVarValueStrict(ctx context.Context, env *model.EnvVar) (string, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if env == nil || !env.Secret {
		if env == nil {
			return "", nil
		}
		return env.Value, nil
	}
	if strings.TrimSpace(env.Sealed) == "" {
		return "", fmt.Errorf("sealed env var %s is empty", env.Name)
	}
	var payload struct {
		Provider string `json:"provider"`
		Cipher   string `json:"cipher"`
	}
	if err := json.Unmarshal([]byte(env.Sealed), &payload); err != nil {
		return "", fmt.Errorf("parse sealed env var %s: %w", env.Name, err)
	}
	ciphertext, err := base64.StdEncoding.DecodeString(payload.Cipher)
	if err != nil {
		return "", fmt.Errorf("decode sealed env var %s: %w", env.Name, err)
	}
	opened, err := RuntimeSecretStoreInstance().Open(ctx, "env:"+env.Name, SealedValue{Provider: payload.Provider, Cipher: ciphertext})
	if err != nil {
		return "", fmt.Errorf("open sealed env var %s: %w", env.Name, err)
	}
	return string(opened), nil
}

func OpenEnvVarForResponse(env *model.EnvVar) map[string]interface{} {
	if env == nil {
		return map[string]interface{}{}
	}
	clone := *env
	// 只有「用户标记为 secret」的变量才遮蔽（与上游口径一致）：普通环境变量是脚本要读的明文，
	// 一律遮蔽会让网页/APP 的变量编辑页看不到自己填的值，也让 /envs/:id、export-all 失去语义。
	// 带 sealed 载荷的变量说明值是密封存的，同样遮蔽，避免密文或还原后的明文出现在响应里。
	if clone.Secret || strings.TrimSpace(clone.Sealed) != "" {
		clone.Value = RedactedEnvSecretValue
	}
	return clone.ToDict()
}

func OpenEnvVarsForRuntime(ctx context.Context, envs []model.EnvVar) []model.EnvVar {
	opened := make([]model.EnvVar, 0, len(envs))
	for i := range envs {
		value, err := OpenEnvVarValueStrict(ctx, &envs[i])
		if err != nil {
			continue
		}
		env := envs[i]
		env.Value = value
		opened = append(opened, env)
	}
	return opened
}
