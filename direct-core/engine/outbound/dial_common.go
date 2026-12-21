package outbound

import (
	"context"
	"errors"
	"net"
	"strconv"
	"sync"
)

// TransportDialer opens a TCP stream to a hop through its preceding hop.
type TransportDialer func(context.Context, string, string) (net.Conn, error)

const (
	networkTCP = "tcp"
	networkUDP = "udp"
)

var (
	// ErrUnsupportedBuild reports that the engine was compiled without the
	// with_utls tag required by REALITY and VLESS Vision.
	ErrUnsupportedBuild = errors.New("outbound: built without with_utls; rebuild with -tags with_utls")
	errDatagramTooLarge = errors.New("outbound: UDP datagram exceeds 65535 bytes")
	errOutboundConfig   = errors.New("outbound: invalid configuration")
	errOutboundTarget   = errors.New("outbound: invalid target")
	errVisionUDP443     = errors.New("outbound: xtls-rprx-vision does not support UDP target port 443")
	errTargetPort       = errors.New("outbound: target port out of range")
	errTargetNetwork    = errors.New("outbound: network must be tcp or udp")
	errTargetFormat     = errors.New("outbound: target must be host:port")
	errTargetHost       = errors.New("outbound: target host is invalid")
)

func validateNetwork(network string) error {
	if network != networkTCP && network != networkUDP {
		return errTargetNetwork
	}
	return nil
}

func parseTarget(target string) (string, uint16, error) {
	host, portString, err := net.SplitHostPort(target)
	if err != nil || host == "" || portString == "" {
		return "", 0, errTargetFormat
	}
	for i := 0; i < len(portString); i++ {
		if portString[i] < '0' || portString[i] > '9' {
			return "", 0, errTargetFormat
		}
	}
	portValue, err := strconv.Atoi(portString)
	if err != nil || portValue < 1 || portValue > 65535 {
		return "", 0, errTargetPort
	}
	for i := 0; i < len(host); i++ {
		if host[i] < 0x21 || host[i] == 0x7f {
			return "", 0, errTargetHost
		}
	}
	if len(host) > 253 && net.ParseIP(host) == nil {
		return "", 0, errTargetHost
	}
	return host, uint16(portValue), nil
}

type safeConn struct {
	net.Conn
	readMu  sync.Mutex
	writeMu sync.Mutex
	udp     bool
}

func newSafeConn(conn net.Conn, udp bool) net.Conn {
	return &safeConn{Conn: conn, udp: udp}
}

func (c *safeConn) Read(p []byte) (int, error) {
	c.readMu.Lock()
	defer c.readMu.Unlock()
	return c.Conn.Read(p)
}

func (c *safeConn) Write(p []byte) (int, error) {
	if c.udp && len(p) > 65535 {
		return 0, errDatagramTooLarge
	}
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	return c.Conn.Write(p)
}

func (c *safeConn) CloseWrite() error {
	type closeWriter interface {
		CloseWrite() error
	}
	if conn, ok := c.Conn.(closeWriter); ok {
		return conn.CloseWrite()
	}
	return c.Conn.Close()
}
