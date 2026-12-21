package outbound

import (
	"context"
	"errors"
	"io"
	"net"
	"strconv"
	"time"

	shadowsocks "github.com/sagernet/sing-shadowsocks2"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
)

// Allow only authenticated SS methods known to the selected library.
// Deprecated stream ciphers and "none" cannot be silently substituted.
func validateShadowsocks(cfg Config) error {
	switch cfg.Method {
	case "aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
		"2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305":
	default:
		return errors.New("outbound: unsupported Shadowsocks method")
	}
	if cfg.Password == "" {
		return errors.New("outbound: missing Shadowsocks password")
	}
	if _, err := shadowsocks.CreateMethod(context.Background(), cfg.Method, shadowsocks.MethodOptions{Password: cfg.Password}); err != nil {
		return errors.New("outbound: invalid Shadowsocks credential")
	}
	return nil
}

// TCP runs over the preceding TCP connection; SS datagrams run over the
// preceding hop's UDP connection (e.g. VLESS XUDP). Neither uses a direct
// socket when Via is set.
func dialShadowsocks(ctx context.Context, cfg Config, network, target string, transport TransportDialer) (net.Conn, error) {
	if err := validateNetwork(network); err != nil {
		return nil, wrapStage("target", err)
	}
	host, port, err := parseTarget(target)
	if err != nil {
		return nil, wrapStage("target", err)
	}
	dest := M.ParseSocksaddrHostPort(host, port)
	if !dest.IsValid() {
		return nil, errOutboundTarget
	}
	if ctx == nil {
		ctx = context.Background()
	}
	ctx, cancel := context.WithTimeout(ctx, HandshakeTimeout)
	defer cancel()
	method, err := shadowsocks.CreateMethod(ctx, cfg.Method, shadowsocks.MethodOptions{Password: cfg.Password})
	if err != nil {
		return nil, wrapStage("config", errOutboundConfig)
	}
	if transport == nil {
		if cfg.Via != "" {
			return nil, wrapStage("config", errOutboundConfig)
		}
		transport = (&net.Dialer{}).DialContext
	}
	raw, err := transport(ctx, network, net.JoinHostPort(cfg.Server, strconv.Itoa(cfg.Port)))
	if err != nil || raw == nil {
		if raw != nil {
			_ = raw.Close()
		}
		if err == nil {
			err = errOutboundConfig
		}
		return nil, wrapStage("network", err)
	}
	ok := false
	defer func() {
		if !ok {
			_ = raw.Close()
		}
	}()
	if deadline, exists := ctx.Deadline(); exists {
		_ = raw.SetDeadline(deadline)
	}
	var conn net.Conn
	if network == networkTCP {
		conn, err = method.DialConn(raw, dest)
		if err != nil {
			return nil, wrapStage("shadowsocks", err)
		}
	} else {
		conn = &ssDatagramConn{Conn: bufio.NewBindPacketConn(method.DialPacketConn(raw), dest)}
	}
	if err = conn.SetDeadline(time.Time{}); err != nil {
		return nil, wrapStage("network", err)
	}
	ok = true
	return newSafeConn(conn, network == networkUDP), nil
}

// The SS packet reader receives encrypted datagrams into the supplied buffer.
// Reserve room for protocol overhead before returning plaintext to callers.
type ssDatagramConn struct {
	net.Conn
	scratch []byte
}

func (c *ssDatagramConn) Read(p []byte) (int, error) {
	if c.scratch == nil {
		c.scratch = make([]byte, 65535)
	}
	n, err := c.Conn.Read(c.scratch)
	if err != nil {
		return 0, err
	}
	copied := copy(p, c.scratch[:n])
	if copied != n {
		return copied, io.ErrShortBuffer
	}
	return copied, nil
}
