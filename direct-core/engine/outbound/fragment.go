package outbound

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
)

const (
	DefaultTLSFragmentSize = 128
	MinTLSFragmentSize     = 16
	MaxTLSFragmentSize     = 2048
	maxTLSFragmentWrites   = 64
	maxTLSFragmentBytes    = 16 * 1024
)

// WrapInitialTLSFragments optionally splits the initial TLS ClientHello record
// into bounded TCP writes. It does not alter TLS bytes or records and does not
// guarantee TCP packet boundaries (the transport may coalesce writes). No
// artificial delay is imposed. Call before the TLS handshake; ctx governs the
// fragmented write only, not the connection's subsequent lifetime.
func WrapInitialTLSFragments(ctx context.Context, conn net.Conn, enabled bool, size int) (net.Conn, error) {
	if !enabled {
		return conn, nil
	}
	if size == 0 {
		size = DefaultTLSFragmentSize
	}
	if size < MinTLSFragmentSize || size > MaxTLSFragmentSize {
		return nil, errors.New("TLS fragment size must be between 16 and 2048 bytes")
	}
	if conn == nil {
		return nil, errors.New("TLS fragmentation requires a connection")
	}
	if ctx == nil {
		ctx = context.Background()
	}
	return &initialTLSFragmentConn{Conn: conn, ctx: ctx, size: size}, nil
}

type initialTLSFragmentConn struct {
	net.Conn
	ctx  context.Context
	size int
	mu   sync.Mutex
	done atomic.Bool
}

// Permit the network library to recover the TCP fast path after the one-shot
// write. Do not expose the underlying writer until the initial write finishes.
func (c *initialTLSFragmentConn) Upstream() any           { return c.Conn }
func (c *initialTLSFragmentConn) ReaderReplaceable() bool { return true }
func (c *initialTLSFragmentConn) WriterReplaceable() bool { return c.done.Load() }

func (c *initialTLSFragmentConn) Write(p []byte) (int, error) {
	if c.done.Load() {
		return c.Conn.Write(p)
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.done.Load() || len(p) == 0 {
		return c.Conn.Write(p)
	}
	defer c.done.Store(true)
	// A normal TLS/uTLS handshake begins with a plaintext handshake record.
	// Do not fragment arbitrary or ambiguous writes (e.g. a partial header).
	if len(p) < 6 || p[0] != 22 || p[1] != 3 || p[2] < 1 || p[2] > 3 || p[5] != 1 {
		return c.Conn.Write(p)
	}
	recordLen := int(binary.BigEndian.Uint16(p[3:5]))
	if recordLen < 4 || recordLen > maxTLSFragmentBytes {
		return c.Conn.Write(p)
	}
	limit := min(len(p), 5+recordLen, maxTLSFragmentBytes, c.size*maxTLSFragmentWrites)
	written := 0
	for written < limit {
		if err := c.ctx.Err(); err != nil {
			return written, err
		}
		end := min(written+c.size, limit)
		n, err := c.Conn.Write(p[written:end])
		written += n
		if err != nil {
			return written, err
		}
		if written != end {
			return written, io.ErrShortWrite
		}
	}
	if written < len(p) {
		if err := c.ctx.Err(); err != nil {
			return written, err
		}
		n, err := c.Conn.Write(p[written:])
		written += n
		if err != nil {
			return written, err
		}
		if written != len(p) {
			return written, io.ErrShortWrite
		}
	}
	return written, nil
}
