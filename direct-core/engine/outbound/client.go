//go:build with_utls

package outbound

import (
	"context"
	"net"
	"strconv"
	"time"

	"github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-vmess/vless"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
)

// HandshakeTimeout bounds TCP connect, REALITY/uTLS handshake and initial VLESS
// request setup.
const HandshakeTimeout = 10 * time.Second

// Dial opens a VLESS + REALITY connection to a single target. network must be
// "tcp" or "udp". For UDP every Write and Read carries exactly one datagram.
// Domain names in target are sent to the proxy unchanged and are never resolved
// locally.
func Dial(ctx context.Context, cfg Config, network, target string) (net.Conn, error) {
	return DialVia(ctx, cfg, network, target, nil)
}

// DialVia negotiates the hop over an explicitly supplied transport. A chained
// hop must never fall back to a direct physical socket.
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
	host, port, err := parseTarget(target)
	if err != nil {
		return nil, wrapStage("target", err)
	}
	if network == networkUDP && cfg.Flow == "xtls-rprx-vision" && port == 443 {
		return nil, errVisionUDP443
	}

	destination := M.ParseSocksaddrHostPort(host, port)
	if !destination.IsValid() {
		return nil, errOutboundTarget
	}

	dialCtx := ctx
	if dialCtx == nil {
		dialCtx = context.Background()
	}
	var cancel context.CancelFunc
	dialCtx, cancel = context.WithTimeout(dialCtx, HandshakeTimeout)
	defer cancel()

	tlsConn, err := dialRealityTransport(dialCtx, cfg, transport)
	if err != nil {
		return nil, err
	}
	closed := false
	defer func() {
		if !closed {
			_ = tlsConn.Close()
		}
	}()

	client, err := vless.NewClient(cfg.UUID, cfg.Flow, logger.NOP())
	if err != nil {
		return nil, wrapStage("config", errOutboundConfig)
	}

	var conn net.Conn
	switch network {
	case networkTCP:
		conn, err = client.DialConn(tlsConn, destination)
		if err != nil {
			if conn != nil {
				_ = conn.Close()
			}
			return nil, wrapStage("vless", err)
		}
		_ = conn.SetDeadline(time.Time{})
		closed = true
		return newSafeConn(conn, false), nil
	case networkUDP:
		conn, err = client.DialEarlyXUDPPacketConn(tlsConn, destination)
		if err != nil {
			if conn != nil {
				_ = conn.Close()
			}
			return nil, wrapStage("vless", err)
		}
		_ = conn.SetDeadline(time.Time{})
		closed = true
		return newSafeConn(conn, true), nil
	default:
		return nil, errTargetNetwork
	}
}

// DialMuxTransport negotiates one underlying REALITY connection for a plain
// VLESS Mux.cool carrier. Ordinary Vision TCP must never use this path.
func DialMuxTransport(ctx context.Context, cfg Config) (net.Conn, error) {
	return DialMuxTransportVia(ctx, cfg, nil)
}

func DialMuxTransportVia(ctx context.Context, cfg Config, transport TransportDialer) (net.Conn, error) {
	if err := cfg.Validate(); err != nil {
		return nil, wrapStage("config", err)
	}
	if cfg.Flow != "" || cfg.Protocol == "shadowsocks" {
		return nil, wrapStage("config", errOutboundConfig)
	}
	if ctx == nil {
		ctx = context.Background()
	}
	ctx, cancel := context.WithTimeout(ctx, HandshakeTimeout)
	defer cancel()
	conn, err := dialRealityTransport(ctx, cfg, transport)
	if err != nil {
		return nil, err
	}
	if err = conn.SetDeadline(time.Time{}); err != nil {
		_ = conn.Close()
		return nil, err
	}
	return conn, nil
}

func dialRealityTransport(ctx context.Context, cfg Config, transport TransportDialer) (net.Conn, error) {
	serverAddr := net.JoinHostPort(cfg.Server, strconv.Itoa(cfg.Port))
	if transport == nil {
		if cfg.Via != "" {
			return nil, wrapStage("config", errOutboundConfig)
		}
		transport = (&net.Dialer{}).DialContext
	}
	rawConn, err := transport(ctx, "tcp", serverAddr)
	if err != nil || rawConn == nil {
		if err == nil {
			err = errOutboundConfig
		}
		if rawConn != nil {
			_ = rawConn.Close()
		}
		return nil, wrapStage("network", err)
	}
	closed := false
	defer func() {
		if !closed {
			_ = rawConn.Close()
		}
	}()

	if deadline, ok := ctx.Deadline(); ok {
		_ = rawConn.SetDeadline(deadline)
	}

	tlsConfig, err := tls.NewClientWithOptions(tls.ClientOptions{
		Context:       ctx,
		Logger:        logger.NOP(),
		ServerAddress: cfg.Server,
		Options: option.OutboundTLSOptions{
			Enabled:    true,
			ServerName: cfg.ServerName,
			UTLS: &option.OutboundUTLSOptions{
				Enabled:     true,
				Fingerprint: effectiveFingerprint(cfg.Fingerprint),
			},
			Reality: &option.OutboundRealityOptions{
				Enabled:   true,
				PublicKey: cfg.PublicKey,
				ShortID:   cfg.ShortID,
			},
		},
	})
	if err != nil {
		return nil, wrapStage("config", errOutboundConfig)
	}

	fragmentConn, err := WrapInitialTLSFragments(ctx, rawConn, cfg.FragmentEnabled, 0)
	if err != nil {
		return nil, wrapStage("config", err)
	}
	tlsConn, err := tls.ClientHandshake(ctx, fragmentConn, tlsConfig)
	if err != nil {
		return nil, wrapStage("tls", err)
	}

	closed = true
	return tlsConn, nil
}
