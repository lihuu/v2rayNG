//go:build with_utls

package outbound

import (
	"context"
	"errors"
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

var (
	errOutboundConfig = errors.New("outbound: invalid configuration")
	errOutboundTarget = errors.New("outbound: invalid target")
	errVisionUDP443   = errors.New("outbound: xtls-rprx-vision does not support UDP target port 443")
)

// Dial opens a VLESS + REALITY connection to a single target. network must be
// "tcp" or "udp". For UDP every Write and Read carries exactly one datagram.
// Domain names in target are sent to the proxy unchanged and are never resolved
// locally.
func Dial(ctx context.Context, cfg Config, network, target string) (net.Conn, error) {
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	if err := validateNetwork(network); err != nil {
		return nil, err
	}
	host, port, err := parseTarget(target)
	if err != nil {
		return nil, err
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

	serverAddr := net.JoinHostPort(cfg.Server, strconv.Itoa(cfg.Port))
	rawConn, err := (&net.Dialer{}).DialContext(dialCtx, "tcp", serverAddr)
	if err != nil {
		return nil, err
	}
	closed := false
	defer func() {
		if !closed {
			_ = rawConn.Close()
		}
	}()

	if deadline, ok := dialCtx.Deadline(); ok {
		_ = rawConn.SetDeadline(deadline)
	}

	tlsConfig, err := tls.NewClientWithOptions(tls.ClientOptions{
		Context:       dialCtx,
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
		return nil, errOutboundConfig
	}

	tlsConn, err := tls.ClientHandshake(dialCtx, rawConn, tlsConfig)
	if err != nil {
		return nil, err
	}

	client, err := vless.NewClient(cfg.UUID, cfg.Flow, logger.NOP())
	if err != nil {
		return nil, errOutboundConfig
	}

	var conn net.Conn
	switch network {
	case networkTCP:
		conn, err = client.DialConn(tlsConn, destination)
		if err != nil {
			if conn != nil {
				_ = conn.Close()
			}
			return nil, err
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
			return nil, err
		}
		_ = conn.SetDeadline(time.Time{})
		closed = true
		return newSafeConn(conn, true), nil
	default:
		return nil, errTargetNetwork
	}
}
