package route

import (
	"context"
	"net"
	"v2raynew/engine/outbound"
)

// Each activation owns its carrier pool. Never share across engine revisions,
// credentials or nodes. Independent UDP continues to use XUDP.
func (e *Engine) dialOutbound(ctx context.Context, cfg outbound.Config, network, target string) (net.Conn, error) {
	if !cfg.MuxEnabled || cfg.Flow != "" || network != "tcp" {
		return outbound.Dial(ctx, cfg, network, target)
	}
	e.muxMu.Lock()
	if e.muxClosed {
		e.muxMu.Unlock()
		return nil, errClosed
	}
	pool := e.muxPools[cfg]
	if pool == nil {
		var err error
		pool, err = outbound.NewMuxPool(func(ctx context.Context) (net.Conn, error) {
			return outbound.DialMuxTransport(ctx, cfg)
		}, cfg.UUID, cfg.Flow, 8)
		if err != nil {
			e.muxMu.Unlock()
			return nil, err
		}
		if e.muxPools == nil {
			e.muxPools = make(map[outbound.Config]*outbound.MuxPool)
		}
		e.muxPools[cfg] = pool
	}
	e.muxMu.Unlock()
	return pool.Dial(ctx, target)
}

func (e *Engine) closeMuxPools() {
	e.muxMu.Lock()
	e.muxClosed = true
	pools := e.muxPools
	e.muxPools = nil
	e.muxMu.Unlock()
	for _, pool := range pools {
		_ = pool.Close()
	}
}
