//go:build !with_utls

package outbound

import (
	"context"
	"net"
	"time"
)

// HandshakeTimeout is defined for API parity with the with_utls build.
// Dial requires -tags with_utls because REALITY and VLESS Vision depend on uTLS.
const HandshakeTimeout = 10 * time.Second

// Dial validates its arguments and reports ErrUnsupportedBuild unless the
// engine is compiled with -tags with_utls.
func Dial(ctx context.Context, cfg Config, network, target string) (net.Conn, error) {
	return DialVia(ctx, cfg, network, target, nil)
}

func DialVia(ctx context.Context, cfg Config, network, target string, transport TransportDialer) (net.Conn, error) {
	if err := cfg.Validate(); err != nil {
		return nil, wrapStage("config", err)
	}
	if cfg.Protocol == "shadowsocks" {
		return dialShadowsocks(ctx, cfg, network, target, transport)
	}
	if err := validateNetwork(network); err != nil {
		return nil, wrapStage("target", err)
	}
	if _, _, err := parseTarget(target); err != nil {
		return nil, wrapStage("target", err)
	}
	return nil, ErrUnsupportedBuild
}

func DialMuxTransport(ctx context.Context, cfg Config) (net.Conn, error) {
	return DialMuxTransportVia(ctx, cfg, nil)
}
func DialMuxTransportVia(ctx context.Context, cfg Config, transport TransportDialer) (net.Conn, error) {
	return nil, ErrUnsupportedBuild
}
