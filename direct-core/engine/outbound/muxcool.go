package outbound

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"os"
	"sync"
	"time"

	"github.com/gofrs/uuid/v5"
	vmess "github.com/sagernet/sing-vmess"
	"github.com/sagernet/sing-vmess/vless"
	M "github.com/sagernet/sing/common/metadata"
)

// MuxCarrier multiplexes TCP sessions on a single VLESS command-Mux carrier.
// It deliberately does not support XUDP or Vision; the ordinary outbound
// remains responsible for those. An idle/failed carrier must be replaced by
// its owner. No session ID is ever reused on a carrier.
type MuxCarrier struct {
	wire         net.Conn
	writeGate    chan struct{}
	deadlineMu   sync.Mutex
	activeWriter *muxStream
	activeLimit  time.Time
	mu           sync.Mutex
	sessions     map[uint16]*muxStream
	next         uint32
	max          int
	closed       bool
}

const muxFramePayload = 8192
const muxPendingFrames = 32

// NewMuxCarrier owns transport, already TLS/REALITY authenticated when
// appropriate. UUID is validated explicitly; Vision cannot be negotiated.
func NewMuxCarrier(transport net.Conn, userID, flow string, maxStreams int) (*MuxCarrier, error) {
	if transport == nil {
		return nil, errors.New("nil mux transport")
	}
	if flow != "" {
		return nil, errors.New("mux.cool TCP is incompatible with VLESS flow")
	}
	if maxStreams < 1 || maxStreams > 256 {
		return nil, errors.New("invalid mux stream limit")
	}
	u, err := uuid.FromString(userID)
	if err != nil {
		return nil, err
	}
	carrier := &MuxCarrier{wire: vless.NewConn(transport, u, vmess.CommandMux, vmess.MuxDestination, ""), sessions: make(map[uint16]*muxStream), max: maxStreams, writeGate: make(chan struct{}, 1)}
	go carrier.receive()
	return carrier, nil
}

// Open establishes an independently addressed TCP logical stream.
func (m *MuxCarrier) Open(destination M.Socksaddr) (net.Conn, error) {
	return m.open(context.Background(), destination)
}
func (m *MuxCarrier) available() bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return !m.closed && len(m.sessions) < m.max && m.next < 65536
}
func (m *MuxCarrier) obsolete() bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.closed || (m.next >= 65536 && len(m.sessions) == 0)
}
func (m *MuxCarrier) open(ctx context.Context, destination M.Socksaddr) (net.Conn, error) {
	if !destination.IsValid() || destination.Port == 0 {
		return nil, errors.New("invalid mux destination")
	}
	var metadata bytes.Buffer
	metadata.WriteByte(vmess.NetworkTCP)
	if err := vmess.AddressSerializer.WriteAddrPort(&metadata, destination); err != nil {
		return nil, err
	}
	m.mu.Lock()
	if m.closed {
		m.mu.Unlock()
		return nil, net.ErrClosed
	}
	if len(m.sessions) >= m.max || m.next >= 65536 {
		m.mu.Unlock()
		return nil, errors.New("mux carrier capacity exhausted")
	}
	id := uint16(m.next)
	m.next++
	app, bridge := net.Pipe()
	stream := &muxStream{Conn: app, bridge: bridge, owner: m, id: id, inbound: make(chan []byte, muxPendingFrames), done: make(chan struct{})}
	m.sessions[id] = stream
	m.mu.Unlock()
	if err := m.frame(ctx, nil, id, vmess.StatusNew, 0, metadata.Bytes(), nil); err != nil {
		stream.finish(false)
		return nil, err
	}
	go stream.copyInbound()
	return stream, nil
}

func (m *MuxCarrier) frame(ctx context.Context, stream *muxStream, id uint16, status, option byte, metadata, payload []byte) error {
	frame := make([]byte, 6+len(metadata), 8+len(metadata)+len(payload))
	binary.BigEndian.PutUint16(frame, uint16(4+len(metadata)))
	binary.BigEndian.PutUint16(frame[2:], id)
	frame[4] = status
	frame[5] = option
	copy(frame[6:], metadata)
	if option&vmess.OptionData != 0 {
		frame = binary.BigEndian.AppendUint16(frame, uint16(len(payload)))
		frame = append(frame, payload...)
	}
	limit := time.Now().Add(10 * time.Second)
	if d, ok := ctx.Deadline(); ok && d.Before(limit) {
		limit = d
	}
	// The stream-specific deadline may be tightened independently while
	// another logical session is writing this carrier.
	if stream != nil {
		if d := stream.getWriteDeadline(); !d.IsZero() && d.Before(limit) {
			limit = d
		}
	}
	timer := time.NewTimer(time.Until(limit))
	defer timer.Stop()
	select {
	case m.writeGate <- struct{}{}:
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return os.ErrDeadlineExceeded
	}
	defer func() { <-m.writeGate }()
	if err := ctx.Err(); err != nil {
		return err
	}
	if stream != nil {
		select {
		case <-stream.done:
			return net.ErrClosed
		default:
		}
	}
	if !time.Now().Before(limit) {
		return os.ErrDeadlineExceeded
	}
	m.deadlineMu.Lock()
	m.activeWriter = stream
	m.activeLimit = limit
	if stream != nil {
		if d := stream.getWriteDeadline(); !d.IsZero() && d.Before(limit) {
			limit = d
		}
	}
	_ = m.wire.SetWriteDeadline(limit)
	m.deadlineMu.Unlock()
	// If caller cancels while a frame may be partially written, destroy
	// the carrier: it cannot be safely re-used.
	cancelled := context.AfterFunc(ctx, func() { _ = m.Close() })
	n, err := m.wire.Write(frame)
	cancelled()
	m.deadlineMu.Lock()
	m.activeWriter = nil
	_ = m.wire.SetWriteDeadline(time.Time{})
	m.deadlineMu.Unlock()

	if err == nil && n != len(frame) {
		err = io.ErrShortWrite
	}
	if err != nil {
		_ = m.Close()
	}
	return err
}

func (m *MuxCarrier) receive() {
	defer m.Close()
	for {
		var length [2]byte
		if _, err := io.ReadFull(m.wire, length[:]); err != nil {
			return
		}
		n := int(binary.BigEndian.Uint16(length[:]))
		if n < 4 || n > 512 {
			return
		}
		meta := make([]byte, n)
		if _, err := io.ReadFull(m.wire, meta); err != nil {
			return
		}
		id, status, option := binary.BigEndian.Uint16(meta), meta[2], meta[3]
		if option & ^byte(vmess.OptionData|vmess.OptionError) != 0 {
			return
		}
		var p []byte
		if option&vmess.OptionData != 0 {
			if _, err := io.ReadFull(m.wire, length[:]); err != nil {
				return
			}
			p = make([]byte, int(binary.BigEndian.Uint16(length[:])))
			if _, err := io.ReadFull(m.wire, p); err != nil {
				return
			}
		}
		m.mu.Lock()
		s := m.sessions[id]
		m.mu.Unlock()
		switch status {
		case vmess.StatusKeepAlive:
			continue
		case vmess.StatusKeep, vmess.StatusEnd:
			if s == nil {
				continue
			}
			if len(p) > 0 {
				// Slow readers cannot block the demultiplexer or exhaust carrier memory.
				select {
				case s.inbound <- p:
				case <-s.done:
					continue
				default:
					s.finish(true)
					continue
				}
			}
			if status == vmess.StatusEnd || option&vmess.OptionError != 0 {
				// An ordered nil marker lets all preceding data drain before EOF.
				select {
				case s.inbound <- nil:
				case <-s.done:
				default:
					s.finish(false)
				}
			}
		default:
			return
		}
	}
}

// Close aborts all logical sessions and closes transport.
func (m *MuxCarrier) Close() error {
	m.mu.Lock()
	if m.closed {
		m.mu.Unlock()
		return nil
	}
	m.closed = true
	sessions := m.sessions
	m.sessions = make(map[uint16]*muxStream)
	m.mu.Unlock()
	err := m.wire.Close()
	for _, s := range sessions {
		s.finish(false)
	}
	return err
}

type muxStream struct {
	net.Conn
	bridge        net.Conn
	owner         *MuxCarrier
	id            uint16
	inbound       chan []byte
	done          chan struct{}
	once          sync.Once
	writeMu       sync.Mutex
	deadlineMu    sync.Mutex
	writeDeadline time.Time
}

func (s *muxStream) copyInbound() {
	for {
		select {
		case <-s.done:
			return
		case p := <-s.inbound:
			if p == nil {
				s.finish(false)
				return
			}
			if _, err := s.bridge.Write(p); err != nil {
				s.finish(true)
				return
			}
		}
	}
}

func (s *muxStream) Write(p []byte) (int, error) {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	select {
	case <-s.done:
		return 0, net.ErrClosed
	default:
	}
	total := 0
	for len(p) > 0 {
		n := min(len(p), muxFramePayload)
		if err := s.owner.frame(context.Background(), s, s.id, vmess.StatusKeep, vmess.OptionData, nil, p[:n]); err != nil {
			return total, err
		}
		total += n
		p = p[n:]
	}
	return total, nil
}

func (s *muxStream) finish(notify bool) {
	// Do not invoke carrier.frame inside the once closure: a write failure
	// closes the carrier, which then recursively finishes every stream.
	first := false
	s.once.Do(func() {
		first = true
		close(s.done)
		s.owner.mu.Lock()
		delete(s.owner.sessions, s.id)
		s.owner.mu.Unlock()
		_ = s.Conn.Close()
		_ = s.bridge.Close()
	})
	if first && notify {
		go func() {
			s.writeMu.Lock()
			defer s.writeMu.Unlock()
			_ = s.owner.frame(context.Background(), nil, s.id, vmess.StatusEnd, 0, nil, nil)
		}()
	}
}
func (s *muxStream) Close() error { s.finish(true); return nil }

func (s *muxStream) getWriteDeadline() time.Time {
	s.deadlineMu.Lock()
	defer s.deadlineMu.Unlock()
	return s.writeDeadline
}
func (s *muxStream) SetWriteDeadline(t time.Time) error {
	s.owner.deadlineMu.Lock()
	defer s.owner.deadlineMu.Unlock()
	s.deadlineMu.Lock()
	s.writeDeadline = t
	s.deadlineMu.Unlock()
	if s.owner.activeWriter == s {
		if t.IsZero() || t.After(s.owner.activeLimit) {
			t = s.owner.activeLimit
		}
		return s.owner.wire.SetWriteDeadline(t)
	}
	return nil
}
func (s *muxStream) SetDeadline(t time.Time) error {
	if err := s.SetReadDeadline(t); err != nil {
		return err
	}
	return s.SetWriteDeadline(t)
}
