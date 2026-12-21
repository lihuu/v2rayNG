//go:build with_utls

package outbound

import (
	"context"
	"encoding/base64"
	"io"
	"net"
	"strconv"
	"strings"
	"testing"
	"time"

	serverSS "github.com/sagernet/sing-shadowsocks"
	"github.com/sagernet/sing-shadowsocks/shadowaead"
	"github.com/sagernet/sing-shadowsocks/shadowaead_2022"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type ssEcho struct{ destinations chan string }

func (h *ssEcho) NewConnection(ctx context.Context, c net.Conn, m M.Metadata) error {
	select {
	case h.destinations <- m.Destination.String():
	default:
	}
	defer c.Close()
	_, err := io.Copy(c, c)
	return err
}
func (h *ssEcho) NewPacketConnection(ctx context.Context, c N.PacketConn, m M.Metadata) error {
	select {
	case h.destinations <- m.Destination.String():
	default:
	}
	defer c.Close()
	b := buf.NewPacket()
	dest, err := c.ReadPacket(b)
	if err != nil {
		b.Release()
		return err
	}
	data := append([]byte("udp:"), b.Bytes()...)
	b.Release()
	response := buf.NewSize(4096)
	response.Resize(1024, 0)
	_, _ = response.Write(data)
	return c.WritePacket(response, dest)
}
func (h *ssEcho) NewError(context.Context, error) {}

func newSSEcho(t *testing.T, method, password string) (Config, *ssEcho) {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	udp, err := net.ListenPacket("udp", l.Addr().String())
	if err != nil {
		l.Close()
		t.Fatal(err)
	}
	h := &ssEcho{destinations: make(chan string, 16)}
	var svc serverSS.Service
	if strings.HasPrefix(method, "2022-") {
		svc, err = shadowaead_2022.NewServiceWithPassword(method, password, 10, h, time.Now)
	} else {
		svc, err = shadowaead.NewService(method, nil, password, 10, h)
	}
	if err != nil {
		l.Close()
		udp.Close()
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() { cancel(); l.Close(); udp.Close() })
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				_ = svc.NewConnection(ctx, c, M.Metadata{Source: M.ParseSocksaddr(c.RemoteAddr().String())})
			}()
		}
	}()
	packet := bufio.NewPacketConn(udp)
	go func() {
		for {
			b := buf.NewPacket()
			source, err := packet.ReadPacket(b)
			if err != nil {
				b.Release()
				return
			}
			if err = svc.NewPacket(ctx, packet, b, M.Metadata{Source: source}); err != nil {
				b.Release()
			}
		}
	}()
	return Config{Name: "ss", Protocol: "shadowsocks", Server: "127.0.0.1", Port: l.Addr().(*net.TCPAddr).Port, Method: method, Password: password}, h
}

func TestShadowsocksLandingThroughActualRealityFirstHop(t *testing.T) {
	for _, method := range []string{"aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305", "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305"} {
		t.Run(method, func(t *testing.T) {
			password := "test-only-secret"
			if strings.HasPrefix(method, "2022-") {
				key := strings.Repeat("k", 16) // deterministic local fixture, not a real credential
				if method != "2022-blake3-aes-128-gcm" {
					key += key
				}
				password = base64.StdEncoding.EncodeToString([]byte(key))
			}
			landing, handler := newSSEcho(t, method, password)
			address := net.JoinHostPort(landing.Server, strconv.Itoa(landing.Port))
			first := newTestServerWithForward(t, "xtls-rprx-vision", nil, address)
			landing.Via = "first"
			transport := func(ctx context.Context, network, target string) (net.Conn, error) {
				if target != address {
					t.Fatalf("wrong landing target: %s", target)
				}
				return Dial(ctx, first.cfg, network, target)
			}
			for _, network := range []string{"tcp", "udp"} {
				ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
				c, err := DialVia(ctx, landing, network, "target.example:8443", transport)
				if err != nil {
					cancel()
					t.Fatalf("%s dial: %v", network, err)
				}
				_ = c.SetDeadline(time.Now().Add(5 * time.Second))
				if _, err = c.Write([]byte("ss-chain")); err != nil {
					t.Fatal(err)
				}
				want := "ss-chain"
				if network == "udp" {
					want = "udp:" + want
				}
				b := make([]byte, len(want))
				if _, err = io.ReadFull(c, b); err != nil || string(b) != want {
					t.Fatalf("%s echo %q %v", network, b, err)
				}
				_ = c.Close()
				cancel()
				select {
				case dst := <-first.destinations:
					if dst.String() != address {
						t.Fatal("wrong first destination")
					}
				case <-time.After(time.Second):
					t.Fatal("first hop bypassed")
				}
				select {
				case dst := <-handler.destinations:
					if dst != "target.example:8443" {
						t.Fatalf("wrong landing destination: %s", dst)
					}
				case <-time.After(time.Second):
					t.Fatal("no landing connection")
				}
			}
		})
	}
}

func TestStandaloneShadowsocksTCPAndUDP(t *testing.T) {
	cfg, _ := newSSEcho(t, "aes-256-gcm", "local-test-only")
	for _, network := range []string{"tcp", "udp"} {
		t.Run(network, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			c, err := Dial(ctx, cfg, network, "target.example:8443")
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			_ = c.SetDeadline(time.Now().Add(4 * time.Second))
			if _, err := c.Write([]byte("standalone")); err != nil {
				t.Fatal(err)
			}
			want := "standalone"
			if network == "udp" {
				want = "udp:" + want
			}
			got := make([]byte, len(want))
			if _, err := io.ReadFull(c, got); err != nil || string(got) != want {
				t.Fatalf("echo %q: %v", got, err)
			}
		})
	}
	cfg.Via = "unavailable-first"
	if c, err := Dial(context.Background(), cfg, "tcp", "target.example:8443"); err == nil {
		c.Close()
		t.Fatal("chained Shadowsocks must not directly dial landing")
	}
}
