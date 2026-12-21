package outbound

import (
	"context"
	"errors"
	"net"
	"sync"

	"github.com/gofrs/uuid/v5"
	M "github.com/sagernet/sing/common/metadata"
)

// MuxPool owns a single outbound's carriers and must be closed when the
// outbound configuration changes or its engine stops. The callback performs
// only the transport connect/authentication, never a VLESS destination dial.
type MuxPool struct {
	dial       func(context.Context) (net.Conn, error)
	userID     string
	maxStreams int
	gate       chan struct{}
	ctx        context.Context
	cancel     context.CancelFunc
	mu         sync.Mutex
	carriers   []*MuxCarrier
	closed     bool
}

// Bound the pool's wire descriptors and stream buffers even if an application
// issues arbitrarily many distinct concurrent network requests.
const muxMaxCarriers = 16

func NewMuxPool(dial func(context.Context) (net.Conn, error), userID, flow string, maxStreams int) (*MuxPool, error) {
	if dial == nil || maxStreams < 1 || maxStreams > 256 {
		return nil, errors.New("invalid mux pool config")
	}
	if flow != "" {
		return nil, errors.New("mux.cool TCP is incompatible with VLESS flow")
	}
	if _, err := uuid.FromString(userID); err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(context.Background())
	return &MuxPool{dial: dial, userID: userID, maxStreams: maxStreams, gate: make(chan struct{}, 1), ctx: ctx, cancel: cancel}, nil
}

func (p *MuxPool) Dial(ctx context.Context, target string) (net.Conn, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	host, port, err := parseTarget(target)
	if err != nil {
		return nil, err
	}
	dest := M.ParseSocksaddrHostPort(host, port)
	if !dest.IsValid() {
		return nil, errOutboundTarget
	}
	ctx, cancel := context.WithCancel(ctx)
	stop := context.AfterFunc(p.ctx, cancel)
	defer func() { stop(); cancel() }()
	select {
	case p.gate <- struct{}{}:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	defer func() { <-p.gate }()
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return nil, net.ErrClosed
	}
	var ready *MuxCarrier
	live := p.carriers[:0]
	for _, c := range p.carriers {
		if c.obsolete() {
			_ = c.Close()
			continue
		}
		live = append(live, c)
		if ready == nil && c.available() {
			ready = c
		}
	}
	p.carriers = live
	if ready != nil {
		p.mu.Unlock()
		return ready.open(ctx, dest)
	}
	if len(p.carriers) >= muxMaxCarriers {
		p.mu.Unlock()
		return nil, errors.New("mux pool carrier capacity exhausted")
	}
	p.mu.Unlock()
	wire, err := p.dial(ctx)
	if err != nil {
		return nil, err
	}
	carrier, err := NewMuxCarrier(wire, p.userID, "", p.maxStreams)
	if err != nil {
		_ = wire.Close()
		return nil, err
	}
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		_ = carrier.Close()
		return nil, net.ErrClosed
	}
	p.carriers = append(p.carriers, carrier)
	p.mu.Unlock()
	// Never retry NEW on a different carrier: a partially sent frame might
	// already have reached the server.
	return carrier.open(ctx, dest)
}

func (p *MuxPool) Close() error {
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return nil
	}
	p.closed = true
	p.cancel()
	carriers := p.carriers
	p.carriers = nil
	p.mu.Unlock()
	for _, c := range carriers {
		_ = c.Close()
	}
	return nil
}
