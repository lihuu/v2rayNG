package route

import (
	"context"
	"encoding/binary"
	"golang.org/x/net/dns/dnsmessage"
	"io"
	"net"
	"net/netip"
	"strings"
	"testing"
	"time"
	"v2raynew/engine/outbound"
)

func TestCoreOptionsRealDNSAndRouting(t *testing.T) {
	input := basicConfig("192.0.2.53:53", 60, `{"domain":"real.example","outbound":"primary"},{"cidr":"192.0.2.0/24","outbound":"direct"}`)
	input = strings.Replace(input, `"ttl":60`, `"ttl":60,"fakeIP":false,"remote":"192.0.2.54:53"`, 1)
	input = strings.Replace(input, `"version":2`, `"version":2,"fragment":true,"sniffing":true`, 1)
	e := mustNewWithDialer(t, input, func(_ context.Context, cfg outbound.Config, network, target string) (net.Conn, error) {
		if !cfg.FragmentEnabled || network != "tcp" || target != "192.0.2.54:53" {
			t.Errorf("wrong selected DNS transport / options")
		}
		c, s := net.Pipe()
		go func() {
			defer s.Close()
			var prefix [2]byte
			if _, err := io.ReadFull(s, prefix[:]); err != nil {
				return
			}
			raw := make([]byte, binary.BigEndian.Uint16(prefix[:]))
			if _, err := io.ReadFull(s, raw); err != nil {
				return
			}
			answer, err := realTestAnswer(raw, nil)
			if err != nil {
				return
			}
			binary.BigEndian.PutUint16(prefix[:], uint16(len(answer)))
			_, _ = s.Write(append(prefix[:], answer...))
		}()
		return c, nil
	})
	if e.fakeIPEnabled || !e.sniffing || strings.Contains(e.NativePlan(), "192.0.2.0/24 direct") {
		t.Fatal("options bypassed native route")
	}
	data, err := e.handleDNSQuery(buildDNSQuery(t, 123, "real.example", dnsmessage.TypeA))
	if err != nil {
		t.Fatal(err)
	}
	var response dnsmessage.Message
	if err = response.Unpack(data); err != nil || len(response.Answers) != 1 {
		t.Fatalf("real DNS not returned: %v", err)
	}
	if a := response.Answers[0].Body.(*dnsmessage.AResource).A; a != [4]byte{192, 0, 2, 7} {
		t.Fatal("expected real IP")
	}
	dec, err := e.decideConnection("tcp", "192.0.2.7", 443)
	if err != nil || dec.dest.kind != actionProxy || dec.resolvedHost != "real.example" {
		t.Fatal("domain-selected proxy must preserve DNS hostname")
	}
	e.realAssociations.record(netip.MustParseAddr("192.0.2.7"), "other.example", time.Minute)
	dec, err = e.decideConnection("tcp", "192.0.2.7", 443)
	if err != nil || dec.dest.kind != actionDirect || dec.resolvedHost != "192.0.2.7" {
		t.Fatal("shared IP must use IP route")
	}
	dec, err = e.decideConnection("tcp", "198.18.0.1", 443)
	if err != nil || dec.dest.kind != actionReject {
		t.Fatal("stale fake IP must reject")
	}
}

func TestCoreMuxOnlyPlainVLESS(t *testing.T) {
	base := basicConfig("192.0.2.53:53", 60, "")
	base = strings.Replace(base, `"version":2`, `"version":2,"mux":true`, 1)
	vision := mustNew(t, base)
	if vision.defaultDest.proxy.MuxEnabled {
		t.Fatal("Vision silently uses TCP Mux")
	}
	plain := mustNew(t, strings.Replace(base, `"flow":"xtls-rprx-vision"`, `"flow":""`, 1))
	if !plain.defaultDest.proxy.MuxEnabled {
		t.Fatal("plain VLESS Mux not enabled")
	}
}

func TestCoreSniffRouteOnlyReplay(t *testing.T) {
	input := basicConfig("192.0.2.53:53", 60, `{"domain":"sniff.example","outbound":"primary"},{"cidr":"192.0.2.0/24","outbound":"direct"}`)
	input = strings.Replace(input, `"version":2`, `"version":2,"sniffing":true`, 1)
	payload := []byte("GET / HTTP/1.1\r\nHost: sniff.example\r\n\r\n")
	observed := make(chan string, 1)
	e := mustNewWithDialer(t, input, func(_ context.Context, cfg outbound.Config, network, target string) (net.Conn, error) {
		observed <- target
		a, b := net.Pipe()
		go func() {
			defer b.Close()
			msg := make([]byte, len(payload))
			if _, err := io.ReadFull(b, msg); err == nil {
				_, _ = b.Write(msg)
			}
		}()
		return a, nil
	})
	client, local := net.Pipe()
	defer client.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- e.Serve(ctx, "tcp", "192.0.2.7:80", local) }()
	_ = client.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := client.Write(payload); err != nil {
		t.Fatal(err)
	}
	echo := make([]byte, len(payload))
	if _, err := io.ReadFull(client, echo); err != nil || string(echo) != string(payload) {
		t.Fatalf("snippet replay failed: %v", err)
	}
	select {
	case target := <-observed:
		if target != "192.0.2.7:80" {
			t.Fatalf("sniff changed destination: %s", target)
		}
	case <-ctx.Done():
		t.Fatal("did not select domain proxy")
	}
	_ = client.Close()
	<-done
}
