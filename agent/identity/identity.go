package identity

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// KeyConfig 保存在 U 盘 .keywake/key.json 中的预绑定身份钥匙。
type KeyConfig struct {
	KeyID    string `json:"key_id"`
	Secret   string `json:"secret"`
	PadName  string `json:"pad_name"`
	Port     int    `json:"port"`
	RelayURL string `json:"relay_url,omitempty"`
}

// DefaultPort 默认服务端口与广播发现端口。
const (
	DefaultServicePort   = 19731
	DefaultDiscoveryPort = 19730
)

// LoadOrCreate 加载指定路径的 key.json；若不存在则自动铸造一把高熵新钥匙。
func LoadOrCreate(path string) (*KeyConfig, bool, error) {
	if data, err := os.ReadFile(path); err == nil {
		var cfg KeyConfig
		if err := json.Unmarshal(data, &cfg); err == nil && cfg.KeyID != "" && len(cfg.Secret) >= 32 {
			if cfg.Port <= 0 {
				cfg.Port = DefaultServicePort
			}
			if cfg.PadName == "" {
				cfg.PadName = "OPPO Pad Mini"
			}
			return &cfg, false, nil
		}
	}

	cfg, err := Generate("OPPO Pad Mini")
	if err != nil {
		return nil, false, err
	}
	if err := Save(path, cfg); err != nil {
		return nil, false, err
	}
	return cfg, true, nil
}

// Generate 生成一把全新的高熵 KeyWake 钥匙。
func Generate(padName string) (*KeyConfig, error) {
	idBytes := make([]byte, 4)
	if _, err := rand.Read(idBytes); err != nil {
		return nil, err
	}
	secBytes := make([]byte, 32)
	if _, err := rand.Read(secBytes); err != nil {
		return nil, err
	}
	idHex := strings.ToUpper(hex.EncodeToString(idBytes))
	return &KeyConfig{
		KeyID:   fmt.Sprintf("KW-%s-%s", idHex[:4], idHex[4:]),
		Secret:  hex.EncodeToString(secBytes),
		PadName: padName,
		Port:    DefaultServicePort,
	}, nil
}

// Save 将钥匙配置持久化写入磁盘。
func Save(path string, cfg *KeyConfig) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	raw, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(path, raw, 0o600)
}

// SessionToken 派生本次钥匙对应的稳定会话鉴权 Token（用于 HTTP / WebSocket 校验）。
func (c *KeyConfig) SessionToken() string {
	return SignHMAC(c.Secret, "session|"+c.KeyID)
}

// SignBeacon 为局域网认主信标生成防篡改 HMAC-SHA256 签名。
func (c *KeyConfig) SignBeacon(ts int64, port int) string {
	payload := fmt.Sprintf("%s|%d|%d", c.KeyID, ts, port)
	return SignHMAC(c.Secret, payload)
}

// SignHMAC 计算标准十六进制 HMAC-SHA256 签名。
func SignHMAC(secret, message string) string {
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(message))
	return hex.EncodeToString(mac.Sum(nil))
}

// VerifyToken 常量时间校验客户端携带的鉴权令牌。
func (c *KeyConfig) VerifyToken(candidate string) bool {
	expected := c.SessionToken()
	return hmac.Equal([]byte(expected), []byte(strings.TrimSpace(candidate)))
}

// CloudTopic 派生全世界只有本钥匙与绑定 Pad 才知道的隐形公共信令频道名。
func (c *KeyConfig) CloudTopic() string {
	sum := sha256.Sum256([]byte("topic|" + c.KeyID + "|" + c.Secret))
	return "kw-" + hex.EncodeToString(sum[:])[:28]
}

// EncryptSignal 使用由主密钥派生的 AES-256-GCM 密钥对信令明文做端到端加密，输出 Base64。
func (c *KeyConfig) EncryptSignal(plain []byte) (string, error) {
	key := sha256.Sum256([]byte("enc|" + c.Secret))
	block, err := aes.NewCipher(key[:])
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return "", err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	ct := gcm.Seal(nonce, nonce, plain, nil)
	return base64.StdEncoding.EncodeToString(ct), nil
}

// DecryptSignal 解密并校验端到端 AES-256-GCM 密文。
func (c *KeyConfig) DecryptSignal(b64 string) ([]byte, error) {
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(b64))
	if err != nil {
		return nil, err
	}
	key := sha256.Sum256([]byte("enc|" + c.Secret))
	block, err := aes.NewCipher(key[:])
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	ns := gcm.NonceSize()
	if len(raw) < ns+16 {
		return nil, errors.New("ciphertext too short")
	}
	return gcm.Open(nil, raw[:ns], raw[ns:], nil)
}
