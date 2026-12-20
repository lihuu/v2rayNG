package outbound

import (
	"encoding/json"
	"strings"
	"testing"
)

const (
	testUUID      = "00000000-0000-4000-8000-000000000001"
	testPublicKey = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE"
)

func validConfig() Config {
	return Config{
		Name:        "primary",
		Server:      "192.0.2.5",
		Port:        443,
		UUID:        testUUID,
		ServerName:  "www.example.org",
		PublicKey:   testPublicKey,
		ShortID:     "0123456789abcdef",
		Fingerprint: "chrome",
		Flow:        "xtls-rprx-vision",
	}
}

func TestConfigValidate(t *testing.T) {
	if err := validConfig().Validate(); err != nil {
		t.Fatalf("valid config rejected: %v", err)
	}
	valid := validConfig()
	valid.Fingerprint = ""
	if err := valid.Validate(); err != nil {
		t.Fatalf("default fingerprint rejected: %v", err)
	}
	valid = validConfig()
	valid.Flow = ""
	if err := valid.Validate(); err != nil {
		t.Fatalf("empty flow rejected: %v", err)
	}
	valid = validConfig()
	valid.Server = "2001:db8::5"
	valid.ShortID = ""
	if err := valid.Validate(); err != nil {
		t.Fatalf("IPv6 server and empty shortId rejected: %v", err)
	}
}

func TestConfigValidateRejectsBadValuesWithoutSecrets(t *testing.T) {
	cases := []struct {
		name   string
		mutate func(*Config)
	}{
		{"empty name", func(c *Config) { c.Name = "" }},
		{"reserved direct", func(c *Config) { c.Name = "direct" }},
		{"reserved reject", func(c *Config) { c.Name = "reject" }},
		{"control name", func(c *Config) { c.Name = "a\nb" }},
		{"hostname server", func(c *Config) { c.Server = "proxy.example.org" }},
		{"bracket server", func(c *Config) { c.Server = "[2001:db8::5]" }},
		{"zone server", func(c *Config) { c.Server = "fe80::1%eth0" }},
		{"port zero", func(c *Config) { c.Port = 0 }},
		{"port high", func(c *Config) { c.Port = 65536 }},
		{"uuid short", func(c *Config) { c.UUID = "secret-value-not-a-uuid" }},
		{"uuid char", func(c *Config) { c.UUID = "00000000-0000-4000-8000-00000000000g" }},
		{"serverName empty", func(c *Config) { c.ServerName = "" }},
		{"serverName ip", func(c *Config) { c.ServerName = "192.0.2.1" }},
		{"serverName label", func(c *Config) { c.ServerName = "-bad.example" }},
		{"publicKey bad encoding", func(c *Config) { c.PublicKey = "secret-key-***" }},
		{"publicKey too short", func(c *Config) { c.PublicKey = "AAAA" }},
		{"publicKey zero", func(c *Config) {
			c.PublicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
		}},
		{"shortId odd", func(c *Config) { c.ShortID = "abc" }},
		{"shortId long", func(c *Config) { c.ShortID = "001122334455667788" }},
		{"shortId nonhex", func(c *Config) { c.ShortID = "zzzz" }},
		{"fingerprint", func(c *Config) { c.Fingerprint = "secret-fingerprint" }},
		{"flow", func(c *Config) { c.Flow = "xtls-rprx-vision-udp443" }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cfg := validConfig()
			tc.mutate(&cfg)
			err := cfg.Validate()
			if err == nil {
				t.Fatal("expected validation error")
			}
			message := err.Error()
			for _, secret := range []string{cfg.UUID, cfg.PublicKey, cfg.ShortID, cfg.Fingerprint, cfg.Flow, cfg.Server} {
				if secret != "" && strings.Contains(message, secret) {
					t.Fatalf("error leaks input value %q: %q", secret, message)
				}
			}
		})
	}
}

func TestConfigJSONTags(t *testing.T) {
	encoded, err := json.Marshal(validConfig())
	if err != nil {
		t.Fatal(err)
	}
	var fields map[string]any
	if err := json.Unmarshal(encoded, &fields); err != nil {
		t.Fatal(err)
	}
	expected := []string{"name", "server", "port", "uuid", "serverName", "publicKey", "shortId", "fingerprint", "flow"}
	if len(fields) != len(expected) {
		t.Fatalf("unexpected field count: %s", encoded)
	}
	for _, key := range expected {
		if _, ok := fields[key]; !ok {
			t.Fatalf("missing JSON field %q in %s", key, encoded)
		}
	}
	var decoded Config
	if err := json.Unmarshal(encoded, &decoded); err != nil {
		t.Fatal(err)
	}
	if decoded != validConfig() {
		t.Fatalf("round trip mismatch: %+v", decoded)
	}
}
