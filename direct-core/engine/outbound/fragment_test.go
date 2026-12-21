package outbound

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"testing"

	N "github.com/sagernet/sing/common/network"
)

type fragmentRecordingConn struct {
	net.Conn
	writes     [][]byte
	shortAt    int
	writeErr   error
	afterWrite func()
}

func (c *fragmentRecordingConn) Write(p []byte) (int, error) {
	n := len(p)
	if c.shortAt > 0 && len(c.writes)+1 == c.shortAt {
		n /= 2
	}
	c.writes = append(c.writes, bytes.Clone(p[:n]))
	if c.afterWrite != nil {
		c.afterWrite()
	}
	if n != len(p) {
		return n, c.writeErr
	}
	return n, nil
}

func clientHelloRecord(payloadLen int) []byte {
	p := make([]byte, 5+payloadLen)
	p[0], p[1], p[2], p[5] = 22, 3, 1, 1
	binary.BigEndian.PutUint16(p[3:5], uint16(payloadLen))
	for i := 6; i < len(p); i++ {
		p[i] = byte(i)
	}
	return p
}

func TestInitialTLSFragmentExactOnce(t *testing.T) {
	underlying := &fragmentRecordingConn{}
	ctx, cancel := context.WithCancel(context.Background())
	conn, err := WrapInitialTLSFragments(ctx, underlying, true, 16)
	if err != nil {
		t.Fatal(err)
	}
	if N.UnwrapWriter(conn) != conn {
		t.Fatal("writer exposed before first write")
	}
	if N.UnwrapReader(conn) != underlying {
		t.Fatal("reader fast path not preserved")
	}
	p := append(clientHelloRecord(50), []byte("next TLS record")...)
	if n, err := conn.Write(p); n != len(p) || err != nil {
		t.Fatalf("Write: %d %v", n, err)
	}
	want := []int{16, 16, 16, 7, len("next TLS record")}
	if len(underlying.writes) != len(want) {
		t.Fatalf("writes = %d", len(underlying.writes))
	}
	for i, size := range want {
		if len(underlying.writes[i]) != size {
			t.Fatalf("write %d length=%d want %d", i, len(underlying.writes[i]), size)
		}
	}
	if !bytes.Equal(bytes.Join(underlying.writes, nil), p) {
		t.Fatal("payload differs")
	}
	if N.UnwrapWriter(conn) != underlying {
		t.Fatal("writer fast path not restored")
	}
	cancel()
	if n, err := conn.Write(p); n != len(p) || err != nil {
		t.Fatalf("post-handshake Write: %d %v", n, err)
	}
	if len(underlying.writes) != len(want)+1 {
		t.Fatal("second write was split")
	}
}

func TestInitialTLSFragmentCap(t *testing.T) {
	underlying := &fragmentRecordingConn{}
	conn, err := WrapInitialTLSFragments(nil, underlying, true, 16)
	if err != nil {
		t.Fatal(err)
	}
	p := clientHelloRecord(4000)
	if n, err := conn.Write(p); n != len(p) || err != nil {
		t.Fatalf("Write: %d %v", n, err)
	}
	if len(underlying.writes) != maxTLSFragmentWrites+1 {
		t.Fatalf("bounded writes=%d", len(underlying.writes))
	}
	if !bytes.Equal(bytes.Join(underlying.writes, nil), p) {
		t.Fatal("payload differs")
	}
}

func TestInitialTLSFragmentShortWrite(t *testing.T) {
	for _, injected := range []error{nil, io.ErrClosedPipe} {
		underlying := &fragmentRecordingConn{shortAt: 2, writeErr: injected}
		conn, err := WrapInitialTLSFragments(nil, underlying, true, 16)
		if err != nil {
			t.Fatal(err)
		}
		p := clientHelloRecord(50)
		n, err := conn.Write(p)
		wantErr := injected
		if wantErr == nil {
			wantErr = io.ErrShortWrite
		}
		if n != 24 || !errors.Is(err, wantErr) || len(underlying.writes) != 2 {
			t.Fatalf("Write: %d %v, calls %d", n, err, len(underlying.writes))
		}
		if !bytes.Equal(bytes.Join(underlying.writes, nil), p[:n]) {
			t.Fatal("wrong byte count")
		}
	}
}

func TestInitialTLSFragmentCancelled(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	underlying := &fragmentRecordingConn{afterWrite: cancel}
	conn, err := WrapInitialTLSFragments(ctx, underlying, true, 16)
	if err != nil {
		t.Fatal(err)
	}
	n, err := conn.Write(clientHelloRecord(100))
	if n != 16 || !errors.Is(err, context.Canceled) {
		t.Fatalf("Write: %d %v", n, err)
	}
}

func TestInitialTLSFragmentPassthrough(t *testing.T) {
	for _, p := range [][]byte{[]byte("not TLS"), {22, 3, 1}, {22, 3, 1, 0, 4, 2, 0, 0, 0}} {
		underlying := &fragmentRecordingConn{}
		conn, err := WrapInitialTLSFragments(nil, underlying, true, 16)
		if err != nil {
			t.Fatal(err)
		}
		if n, err := conn.Write(p); n != len(p) || err != nil {
			t.Fatalf("Write: %d %v", n, err)
		}
		if len(underlying.writes) != 1 || !bytes.Equal(underlying.writes[0], p) {
			t.Fatal("non-ClientHello modified")
		}
	}
	underlying := &fragmentRecordingConn{}
	if conn, err := WrapInitialTLSFragments(nil, underlying, false, -1); conn != underlying || err != nil {
		t.Fatal("disabled must return original connection")
	}
	for _, size := range []int{-1, 1, MaxTLSFragmentSize + 1} {
		if _, err := WrapInitialTLSFragments(nil, underlying, true, size); err == nil {
			t.Fatalf("size %d accepted", size)
		}
	}
}
