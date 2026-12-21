//go:build with_utls

package outbound

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"errors"
	"io"
	"math/big"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	boxtls "github.com/sagernet/sing-box/common/tls"
	boxlog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-vmess/vless"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/bufio"
	"github.com/sagernet/sing/common/json/badoption"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

const (
	testServerName = "www.example.org"
	testShortID    = "0123456789abcdef"
)

type testHandler struct {
	banner    []byte
	forwardTo string
	server    *testServer
	destMu    sync.Mutex
	destSeen  []M.Socksaddr
}

func (h *testHandler) recordDestination(destination M.Socksaddr) {
	h.destMu.Lock()
	h.destSeen = append(h.destSeen, destination)
	h.destMu.Unlock()
	select {
	case h.server.destinations <- destination:
	default:
	}
}

func (h *testHandler) NewConnectionEx(ctx context.Context, conn net.Conn, source M.Socksaddr, destination M.Socksaddr, onClose N.CloseHandlerFunc) {
	h.recordDestination(destination)
	go func() {
		defer conn.Close()
		if onClose != nil {
			defer onClose(nil)
		}
		if h.forwardTo != "" {
			if destination.String() != h.forwardTo {
				return
			}
			upstream, err := (&net.Dialer{}).DialContext(ctx, "tcp", h.forwardTo)
			if err != nil {
				return
			}
			defer upstream.Close()
			done := make(chan struct{})
			go func() { _, _ = io.Copy(upstream, conn); _ = upstream.Close(); close(done) }()
			_, _ = io.Copy(conn, upstream)
			_ = conn.Close()
			<-done
			return
		}
		if len(h.banner) > 0 {
			if _, err := conn.Write(h.banner); err != nil {
				return
			}
		}
		_, _ = io.Copy(conn, conn)
	}()
}

func (h *testHandler) NewPacketConnectionEx(ctx context.Context, conn N.PacketConn, source M.Socksaddr, destination M.Socksaddr, onClose N.CloseHandlerFunc) {
	h.recordDestination(destination)
	go func() {
		defer conn.Close()
		if onClose != nil {
			defer onClose(nil)
		}
		for {
			packet := buf.NewPacket()
			packetDestination, err := conn.ReadPacket(packet)
			if err != nil {
				packet.Release()
				return
			}
			var payload []byte
			if h.forwardTo != "" {
				if destination.String() != h.forwardTo {
					packet.Release()
					return
				}
				upstream, err := (&net.Dialer{}).DialContext(ctx, "udp", h.forwardTo)
				if err != nil {
					packet.Release()
					return
				}
				_ = upstream.SetDeadline(time.Now().Add(3 * time.Second))
				_, err = upstream.Write(packet.Bytes())
				if err == nil {
					b := make([]byte, 65535)
					n, e := upstream.Read(b)
					err = e
					payload = b[:n]
				}
				_ = upstream.Close()
				if err != nil {
					packet.Release()
					return
				}
			} else {
				payload = append([]byte("udp:"), packet.Bytes()...)
			}
			packet.Release()
			if !packetDestination.IsValid() {
				packetDestination = destination
			}
			if _, err := bufio.WritePacketBuffer(conn, buf.As(payload), packetDestination); err != nil {
				return
			}
		}
	}()
}

type testServer struct {
	listener     net.Listener
	fallback     net.Listener
	cancel       context.CancelFunc
	destinations chan M.Socksaddr
	cfg          Config
	uuid         string
	flow         string
	handler      *testHandler
}

func startFallbackTLSServer(t *testing.T, serverName string) net.Listener {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: serverName},
		DNSNames:     []string{serverName},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	certificate := tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go func() {
				tlsConn := tls.Server(conn, &tls.Config{Certificates: []tls.Certificate{certificate}})
				ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
				_ = tlsConn.HandshakeContext(ctx)
				cancel()
				_ = tlsConn.Close()
			}()
		}
	}()
	t.Cleanup(func() { _ = listener.Close() })
	return listener
}

func newTestServer(t *testing.T, flow string, banner []byte) *testServer {
	return newTestServerWithForward(t, flow, banner, "")
}
func newTestServerWithForward(t *testing.T, flow string, banner []byte, forwardTo string) *testServer {
	t.Helper()
	privateKey, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	publicKey := privateKey.PublicKey().Bytes()
	fallback := startFallbackTLSServer(t, testServerName)
	fallbackPort := uint16(fallback.Addr().(*net.TCPAddr).Port)

	ctx, cancel := context.WithCancel(context.Background())
	tlsConfig, err := boxtls.NewServerWithOptions(boxtls.ServerOptions{
		Context: ctx,
		Logger:  boxlog.NewNOPFactory().Logger(),
		Options: option.InboundTLSOptions{
			Enabled:    true,
			ServerName: testServerName,
			Reality: &option.InboundRealityOptions{
				Enabled:    true,
				PrivateKey: base64.RawURLEncoding.EncodeToString(privateKey.Bytes()),
				ShortID:    badoption.Listable[string]{testShortID},
				Handshake: option.InboundRealityHandshakeOptions{
					ServerOptions: option.ServerOptions{
						Server:     "127.0.0.1",
						ServerPort: fallbackPort,
					},
				},
			},
		},
	})
	if err != nil {
		cancel()
		t.Fatalf("create reality server: %v", err)
	}

	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		cancel()
		t.Fatal(err)
	}
	server := &testServer{
		listener:     listener,
		fallback:     fallback,
		cancel:       cancel,
		destinations: make(chan M.Socksaddr, 16),
		uuid:         testUUID,
		flow:         flow,
	}
	handler := &testHandler{banner: banner, server: server, forwardTo: forwardTo}
	server.handler = handler
	service := vless.NewService[int](logger.NOP(), handler)
	service.UpdateUsers([]int{0}, []string{testUUID}, []string{flow})

	go func() {
		for {
			rawConn, err := listener.Accept()
			if err != nil {
				return
			}
			go func() {
				tlsConn, err := boxtls.ServerHandshake(ctx, rawConn, tlsConfig)
				if err != nil {
					_ = rawConn.Close()
					return
				}
				source := M.ParseSocksaddr(rawConn.RemoteAddr().String())
				serveErr := service.NewConnection(ctx, tlsConn, source, func(error) { _ = tlsConn.Close() })
				if serveErr != nil {
					_ = tlsConn.Close()
				}
			}()
		}
	}()
	t.Cleanup(func() {
		cancel()
		_ = listener.Close()
		_ = tlsConfig.Close()
	})
	port := listener.Addr().(*net.TCPAddr).Port
	server.cfg = Config{
		Name:        "primary",
		Server:      "127.0.0.1",
		Port:        port,
		UUID:        testUUID,
		ServerName:  testServerName,
		PublicKey:   base64.RawURLEncoding.EncodeToString(publicKey),
		ShortID:     testShortID,
		Fingerprint: "chrome",
		Flow:        flow,
	}
	return server
}

func TestDialTCPVisionDomainEchoBidirectional(t *testing.T) {
	server := newTestServer(t, "xtls-rprx-vision", []byte("server-first\n"))
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, err := Dial(ctx, server.cfg, "tcp", net.JoinHostPort("video.example.cn", "8443"))
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))

	banner := make([]byte, len("server-first\n"))
	if _, err := io.ReadFull(conn, banner); err != nil {
		t.Fatalf("read server banner: %v", err)
	}
	if string(banner) != "server-first\n" {
		t.Fatalf("unexpected banner %q", banner)
	}
	if _, err := conn.Write([]byte("hello-vision")); err != nil {
		t.Fatalf("write: %v", err)
	}
	echo := make([]byte, len("hello-vision"))
	if _, err := io.ReadFull(conn, echo); err != nil {
		t.Fatalf("read echo: %v", err)
	}
	if string(echo) != "hello-vision" {
		t.Fatalf("unexpected echo %q", echo)
	}
	select {
	case destination := <-server.destinations:
		if !destination.IsFqdn() || destination.Fqdn != "video.example.cn" || destination.Port != 8443 {
			t.Fatalf("server saw destination %v", destination)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("server did not receive destination")
	}
}

func TestDialTCPBareRealityDefaultChrome(t *testing.T) {
	server := newTestServer(t, "", nil)
	server.cfg.Fingerprint = ""
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, err := Dial(ctx, server.cfg, "tcp", net.JoinHostPort("bare.example.cn", "80"))
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
	payload := []byte("hello-bare-reality")
	if _, err := conn.Write(payload); err != nil {
		t.Fatalf("write: %v", err)
	}
	echo := make([]byte, len(payload))
	if _, err := io.ReadFull(conn, echo); err != nil {
		t.Fatalf("read: %v", err)
	}
	if !bytes.Equal(echo, payload) {
		t.Fatalf("unexpected echo %q", echo)
	}
	select {
	case destination := <-server.destinations:
		if destination.Fqdn != "bare.example.cn" || destination.Port != 80 {
			t.Fatalf("server saw destination %v", destination)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("server did not receive destination")
	}
}

func testUDPExchange(t *testing.T, server *testServer, flow string, targetPort string) {
	t.Helper()
	server.cfg.Flow = flow
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	targetHost := "video.example.cn"
	conn, err := Dial(ctx, server.cfg, "udp", net.JoinHostPort(targetHost, targetPort))
	if err != nil {
		t.Fatalf("dial udp: %v", err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))

	messages := [][]byte{[]byte("first-datagram"), []byte("second-datagram-with-more-bytes")}
	for _, message := range messages {
		if _, err := conn.Write(message); err != nil {
			t.Fatalf("write udp: %v", err)
		}
		response := make([]byte, 1024)
		n, err := conn.Read(response)
		if err != nil {
			t.Fatalf("read udp: %v", err)
		}
		expected := append([]byte("udp:"), message...)
		if !bytes.Equal(response[:n], expected) {
			t.Fatalf("udp response %q, want %q", response[:n], expected)
		}
	}
	select {
	case destination := <-server.destinations:
		if !destination.IsFqdn() || destination.Fqdn != targetHost {
			t.Fatalf("server saw UDP destination %v", destination)
		}
		expectedPort := uint16(0)
		for _, c := range targetPort {
			expectedPort = expectedPort*10 + uint16(c-'0')
		}
		if destination.Port != expectedPort {
			t.Fatalf("server saw UDP port %d, want %d", destination.Port, expectedPort)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("server did not receive UDP destination")
	}
}

func TestDialUDPXUDPBareReality(t *testing.T) {
	server := newTestServer(t, "", nil)
	testUDPExchange(t, server, "", "5353")
}

func TestDialUDPXUDPVision(t *testing.T) {
	server := newTestServer(t, "xtls-rprx-vision", nil)
	testUDPExchange(t, server, "xtls-rprx-vision", "8443")
}

func TestDialUDPVisionRejectsPort443(t *testing.T) {
	cfg := validConfig()
	_, err := Dial(context.Background(), cfg, "udp", "example.cn:443")
	if !errors.Is(err, errVisionUDP443) {
		t.Fatalf("expected Vision UDP/443 rejection, got %v", err)
	}
	if got := ClassifyError(err); got != "vision_udp443" {
		t.Fatalf("ClassifyError = %q", got)
	}
}

func TestDialAuthenticationFailures(t *testing.T) {
	t.Run("wrong uuid", func(t *testing.T) {
		server := newTestServer(t, "xtls-rprx-vision", nil)
		cfg := server.cfg
		cfg.UUID = "00000000-0000-4000-8000-000000000002"
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		conn, err := Dial(ctx, cfg, "tcp", "example.cn:80")
		if err == nil {
			defer conn.Close()
			_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
			_, _ = conn.Write([]byte("ping"))
			buffer := make([]byte, 4)
			_, err = conn.Read(buffer)
		}
		if err == nil {
			t.Fatal("expected authentication failure")
		}
	})

	t.Run("wrong public key", func(t *testing.T) {
		server := newTestServer(t, "xtls-rprx-vision", nil)
		otherKey, err := ecdh.X25519().GenerateKey(rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		cfg := server.cfg
		cfg.PublicKey = base64.RawURLEncoding.EncodeToString(otherKey.PublicKey().Bytes())
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		conn, err := Dial(ctx, cfg, "tcp", "example.cn:80")
		if err == nil {
			_ = conn.Close()
			t.Fatal("expected REALITY authentication failure")
		}
	})

	t.Run("wrong short id", func(t *testing.T) {
		server := newTestServer(t, "xtls-rprx-vision", nil)
		cfg := server.cfg
		cfg.ShortID = "0011223344556677"
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		conn, err := Dial(ctx, cfg, "tcp", "example.cn:80")
		if err == nil {
			_ = conn.Close()
			t.Fatal("expected REALITY shortId failure")
		}
	})
}

func TestDialHandshakeTimeoutAndCancel(t *testing.T) {
	blackhole, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer blackhole.Close()
	accepted := make(chan net.Conn, 4)
	go func() {
		for {
			conn, err := blackhole.Accept()
			if err != nil {
				return
			}
			accepted <- conn
		}
	}()
	cfg := validConfig()
	cfg.Server = "127.0.0.1"
	cfg.Port = blackhole.Addr().(*net.TCPAddr).Port
	ctx, cancel := context.WithTimeout(context.Background(), 150*time.Millisecond)
	defer cancel()
	start := time.Now()
	conn, err := Dial(ctx, cfg, "tcp", "example.cn:80")
	elapsed := time.Since(start)
	if err == nil {
		_ = conn.Close()
		t.Fatal("expected handshake timeout")
	}
	if elapsed > 2*time.Second {
		t.Fatalf("handshake timeout took too long: %v", elapsed)
	}
	select {
	case raw := <-accepted:
		_ = raw.Close()
	default:
	}
}

func TestDialInvalidParameters(t *testing.T) {
	cfg := validConfig()
	if _, err := Dial(context.Background(), cfg, "udp", "example.cn:99999"); err == nil {
		t.Fatal("expected invalid port error")
	}
	if _, err := Dial(context.Background(), cfg, "sctp", "example.cn:80"); err == nil {
		t.Fatal("expected invalid network error")
	}
	if _, err := Dial(context.Background(), cfg, "tcp", "example.cn"); err == nil {
		t.Fatal("expected invalid target error")
	}
	cfg.Flow = "bad"
	if _, err := Dial(context.Background(), cfg, "tcp", "example.cn:80"); err == nil || strings.Contains(err.Error(), cfg.UUID) {
		t.Fatalf("expected validation error without UUID, got %v", err)
	}
}

func TestConcurrentDialAndUDPWrites(t *testing.T) {
	server := newTestServer(t, "", nil)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	const workers = 4
	var wait sync.WaitGroup
	errs := make(chan error, workers)
	for i := 0; i < workers; i++ {
		wait.Add(1)
		go func() {
			defer wait.Done()
			conn, err := Dial(ctx, server.cfg, "tcp", "parallel.example.cn:8080")
			if err != nil {
				errs <- err
				return
			}
			defer conn.Close()
			_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
			payload := []byte("parallel-tcp")
			if _, err := conn.Write(payload); err != nil {
				errs <- err
				return
			}
			echo := make([]byte, len(payload))
			if _, err := io.ReadFull(conn, echo); err != nil {
				errs <- err
				return
			}
			if !bytes.Equal(echo, payload) {
				errs <- errors.New("unexpected tcp echo")
			}
		}()
	}
	wait.Wait()
	close(errs)
	for err := range errs {
		t.Fatalf("parallel tcp: %v", err)
	}

	udpConn, err := Dial(ctx, server.cfg, "udp", "parallel.example.cn:5353")
	if err != nil {
		t.Fatalf("dial udp: %v", err)
	}
	defer udpConn.Close()
	_ = udpConn.SetDeadline(time.Now().Add(5 * time.Second))
	var writeWait sync.WaitGroup
	udpErrs := make(chan error, workers)
	for i := 0; i < workers; i++ {
		message := []byte("parallel-udp-" + string(rune('0'+i)))
		writeWait.Add(1)
		go func() {
			defer writeWait.Done()
			if _, err := udpConn.Write(message); err != nil {
				udpErrs <- err
			}
		}()
	}
	writeWait.Wait()
	close(udpErrs)
	for err := range udpErrs {
		t.Fatalf("parallel udp write: %v", err)
	}
	responses := make(map[string]bool)
	for i := 0; i < workers; i++ {
		buffer := make([]byte, 1024)
		n, err := udpConn.Read(buffer)
		if err != nil {
			t.Fatalf("parallel udp read: %v", err)
		}
		response := string(buffer[:n])
		if strings.HasPrefix(response, "udp:parallel-udp-") {
			responses[response] = true
		} else {
			t.Fatalf("unexpected udp response %q", response)
		}
	}
	if len(responses) != workers {
		t.Fatalf("got %d distinct UDP responses, want %d", len(responses), workers)
	}
}
