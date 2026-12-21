package outbound

import (
	"crypto/ecdh"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"net/netip"
	"strings"
)

// Config is one VLESS + REALITY outbound endpoint. JSON field names are part
// of the engine configuration contract.
type Config struct {
	Name            string `json:"name"`
	Protocol        string `json:"protocol,omitempty"`
	Method          string `json:"method,omitempty"`
	Password        string `json:"password,omitempty"`
	Server          string `json:"server"`
	Port            int    `json:"port"`
	UUID            string `json:"uuid"`
	ServerName      string `json:"serverName"`
	PublicKey       string `json:"publicKey"`
	ShortID         string `json:"shortId"`
	Fingerprint     string `json:"fingerprint"`
	Flow            string `json:"flow"`
	Via             string `json:"via,omitempty"`
	FragmentEnabled bool   `json:"-"`
	MuxEnabled      bool   `json:"-"`
}

const defaultFingerprint = "chrome"

var allowedFingerprints = map[string]struct{}{
	"chrome":                     {},
	"chrome_psk":                 {},
	"chrome_psk_shuffle":         {},
	"chrome_padding_psk_shuffle": {},
	"chrome_pq":                  {},
	"chrome_pq_psk":              {},
	"firefox":                    {},
	"edge":                       {},
	"safari":                     {},
	"360":                        {},
	"qq":                         {},
	"ios":                        {},
	"android":                    {},
	"random":                     {},
	"randomized":                 {},
}

// Validate checks that the endpoint can be used by the VLESS + REALITY client.
// Errors identify the invalid field but never include key material or input
// values.
func (c Config) Validate() error {
	if err := validateName(c.Name); err != nil {
		return err
	}
	server, err := parseLiteralAddr(c.Server)
	if err != nil {
		// Inner endpoint domain is intentionally sent to the previous proxy
		// for resolution. The first hop still requires a resolved literal.
		if c.Via == "" || validateServerName(c.Server) != nil {
			return errors.New("outbound: server must be a literal IP address or chained domain")
		}
	} else if server.IsUnspecified() || server.Zone() != "" {
		return errors.New("outbound: server must be a literal IP address")
	}
	if c.Port < 1 || c.Port > 65535 {
		return errors.New("outbound: port out of range")
	}
	if c.Protocol == "shadowsocks" {
		if c.UUID != "" || c.ServerName != "" || c.PublicKey != "" || c.ShortID != "" || c.Fingerprint != "" || c.Flow != "" {
			return errors.New("outbound: incompatible Shadowsocks options")
		}
		return validateShadowsocks(c)
	}
	if c.Protocol != "" && c.Protocol != "vless" {
		return errors.New("outbound: unsupported protocol")
	}
	if c.Method != "" || c.Password != "" {
		return errors.New("outbound: incompatible VLESS options")
	}
	if !validUUID(c.UUID) {
		return errors.New("outbound: uuid is invalid")
	}
	if err := validateServerName(c.ServerName); err != nil {
		return err
	}
	if err := validatePublicKey(c.PublicKey); err != nil {
		return err
	}
	if err := validateShortID(c.ShortID); err != nil {
		return err
	}
	if err := validateFingerprint(c.Fingerprint); err != nil {
		return err
	}
	if err := validateFlow(c.Flow); err != nil {
		return err
	}
	return nil
}

func validateName(name string) error {
	if name == "" {
		return errors.New("outbound: name is required")
	}
	if name == "direct" || name == "reject" {
		return errors.New("outbound: name is reserved")
	}
	for i := 0; i < len(name); i++ {
		if name[i] < 0x20 || name[i] == 0x7f {
			return errors.New("outbound: name contains control character")
		}
	}
	return nil
}

func parseLiteralAddr(s string) (netip.Addr, error) {
	if s == "" || strings.ContainsAny(s, "[]/% ") {
		return netip.Addr{}, errors.New("invalid literal address")
	}
	addr, err := netip.ParseAddr(s)
	if err != nil {
		return netip.Addr{}, err
	}
	return addr.Unmap(), nil
}

func validUUID(s string) bool {
	if len(s) != 36 {
		return false
	}
	for i := 0; i < len(s); i++ {
		switch i {
		case 8, 13, 18, 23:
			if s[i] != '-' {
				return false
			}
		default:
			c := s[i]
			if (c < '0' || c > '9') && (c < 'a' || c > 'f') && (c < 'A' || c > 'F') {
				return false
			}
		}
	}
	return true
}

func validateServerName(name string) error {
	if name == "" {
		return errors.New("outbound: serverName is required")
	}
	if len(name) > 253 || strings.HasPrefix(name, ".") || strings.HasSuffix(name, ".") {
		return errors.New("outbound: serverName is invalid")
	}
	if _, err := netip.ParseAddr(name); err == nil {
		return errors.New("outbound: serverName must be a domain name")
	}
	labels := strings.Split(name, ".")
	for _, label := range labels {
		if len(label) == 0 || len(label) > 63 {
			return errors.New("outbound: serverName is invalid")
		}
		if label[0] == '-' || label[len(label)-1] == '-' {
			return errors.New("outbound: serverName is invalid")
		}
		for i := 0; i < len(label); i++ {
			c := label[i]
			if !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-') {
				return errors.New("outbound: serverName is invalid")
			}
		}
	}
	return nil
}

func validatePublicKey(encoded string) error {
	if encoded == "" {
		return errors.New("outbound: publicKey is required")
	}
	publicKey, err := base64.RawURLEncoding.DecodeString(encoded)
	if err != nil || len(publicKey) != 32 {
		return errors.New("outbound: publicKey must be an unpadded base64url X25519 key")
	}
	allZero := true
	for _, b := range publicKey {
		if b != 0 {
			allZero = false
			break
		}
	}
	if allZero {
		return errors.New("outbound: publicKey is invalid")
	}
	if _, err := ecdh.X25519().NewPublicKey(publicKey); err != nil {
		return errors.New("outbound: publicKey is invalid")
	}
	return nil
}

func validateShortID(shortID string) error {
	if shortID == "" {
		return nil
	}
	if len(shortID) > 16 || len(shortID)%2 != 0 {
		return errors.New("outbound: shortId must be 0 to 8 bytes of hex")
	}
	if _, err := hex.DecodeString(shortID); err != nil {
		return errors.New("outbound: shortId must be hex")
	}
	return nil
}

func validateFingerprint(fingerprint string) error {
	if fingerprint == "" {
		return nil
	}
	if _, ok := allowedFingerprints[fingerprint]; !ok {
		return errors.New("outbound: unsupported fingerprint")
	}
	return nil
}

func validateFlow(flow string) error {
	switch flow {
	case "", "xtls-rprx-vision":
		return nil
	default:
		return errors.New("outbound: unsupported flow")
	}
}

func effectiveFingerprint(fingerprint string) string {
	if fingerprint == "" {
		return defaultFingerprint
	}
	return fingerprint
}
