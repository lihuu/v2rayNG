package route

import (
	"encoding/binary"
	"net/netip"
	"sync"
	"time"
)

const (
	// maxFakeEntries bounds FakeIP memory and guarantees that an expired
	// address is never recycled to another domain during the engine lifetime.
	maxFakeEntries = 4096
)

var (
	fakeV4Prefix = netip.MustParsePrefix(fakeV4CIDR)
	fakeV6Prefix = netip.MustParsePrefix(fakeV6CIDR)
)

type fakeEntry struct {
	domain  string
	slot    uint32
	expires time.Time
}

type fakePool struct {
	mu         sync.Mutex
	now        func() time.Time
	ttl        time.Duration
	issued     uint32
	entries    map[uint32]*fakeEntry
	domains    map[string]uint32
	cursor     uint32
	maxEntries int
}

func newFakePool(ttl time.Duration, now func() time.Time) (*fakePool, error) {
	if now == nil {
		now = time.Now
	}
	return &fakePool{
		now:        now,
		ttl:        ttl,
		entries:    make(map[uint32]*fakeEntry),
		domains:    make(map[string]uint32),
		cursor:     randomPoolStart(),
		maxEntries: maxFakeEntries,
	}, nil
}

// allocate returns a stable slot for domain. Active mappings are refreshed.
// Expired slots stay marked used so they can never be reassigned to another
// domain. Pool or capacity exhaustion fails closed.
func (p *fakePool) allocate(domain string) (uint32, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	now := p.now()

	if slot, ok := p.domains[domain]; ok {
		if en := p.entries[slot]; en != nil && now.Before(en.expires) && en.domain == domain {
			en.expires = now.Add(p.ttl)
			return slot, true
		}
		delete(p.domains, domain)
		delete(p.entries, slot)
	}

	// A single pass through the ring from a randomized starting point.
	// No bitmap or expired-domain history is needed.
	if p.issued >= fakePoolSize {
		return 0, false
	}
	if len(p.entries) >= p.maxEntries {
		for slot, en := range p.entries {
			if !now.Before(en.expires) {
				delete(p.domains, en.domain)
				delete(p.entries, slot)
			}
		}
		if len(p.entries) >= p.maxEntries {
			return 0, false
		}
	}
	slot := p.cursor
	p.cursor = (slot + 1) % fakePoolSize
	p.issued++
	p.entries[slot] = &fakeEntry{domain: domain, slot: slot, expires: now.Add(p.ttl)}
	p.domains[domain] = slot
	return slot, true
}

// lookupSlot resolves an active, unexpired synthetic slot to its domain.
func (p *fakePool) lookupSlot(slot uint32) (string, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	en := p.entries[slot]
	if en == nil {
		return "", false
	}
	if !p.now().Before(en.expires) {
		delete(p.entries, slot)
		if ds, ok := p.domains[en.domain]; ok && ds == slot {
			delete(p.domains, en.domain)
		}
		return "", false
	}
	return en.domain, true
}

func fakeV4Addr(slot uint32) netip.Addr {
	v := fakeV4Base + slot
	return netip.AddrFrom4([4]byte{
		byte(v >> 24), byte(v >> 16), byte(v >> 8), byte(v),
	})
}

func fakeV6Addr(slot uint32) netip.Addr {
	var b [16]byte
	b[0], b[1], b[2], b[3] = 0xfd, 0x00, 0x01, 0x98
	b[4], b[5], b[6], b[7] = 0x00, 0x18, 0x00, 0x00
	b[8], b[9], b[10], b[11] = 0x00, 0x00, 0x00, 0x00
	b[12], b[13], b[14], b[15] = byte(slot>>24), byte(slot>>16), byte(slot>>8), byte(slot)
	return netip.AddrFrom16(b)
}

// fakeSlotFromAddr reports whether addr lies in either FakeIP pool and, if so,
// returns the slot encoded by the address. Addresses in the pool that were
// never allocated are still in the synthetic range and must be rejected.
func fakeSlotFromAddr(addr netip.Addr) (uint32, bool) {
	if !addr.IsValid() || addr.Zone() != "" {
		return 0, false
	}
	if addr.Is4In6() {
		addr = addr.Unmap()
	}
	if addr.Is4() {
		if !fakeV4Prefix.Contains(addr) {
			return 0, false
		}
		a4 := addr.As4()
		v := binary.BigEndian.Uint32(a4[:])
		return v - fakeV4Base, true
	}
	if !fakeV6Prefix.Contains(addr) {
		return 0, false
	}
	a16 := addr.As16()
	slot := binary.BigEndian.Uint32(a16[12:16])
	return slot, true
}

func isFakeAddr(addr netip.Addr) bool {
	_, ok := fakeSlotFromAddr(addr)
	return ok
}

// FakeIPHandOver retains only the in-memory synthetic address map across a
// controlled network change; the old engine, connections and resolver are closed.
// Ordinary stop/start never supplies this object.
type FakeIPHandOver struct {
	pool *fakePool
	// The DNS resolver is rebuilt, but valid per-address routing hints must
	// survive the same session's handover while a client caches real answers.
	directHints *realIPAssociations
}

func (e *Engine) CaptureFakeIPHandover() FakeIPHandOver {
	if !e.fakeIPEnabled {
		return FakeIPHandOver{}
	}
	return FakeIPHandOver{pool: e.fake, directHints: e.realAssociations}
}

// AdoptFakeIPHandover must run before the new engine starts serving. Reuse only
// matching FakeIP mode and TTL. Existing domains are routed by the NEW engine.
func (e *Engine) AdoptFakeIPHandover(state FakeIPHandOver) {
	if e.fakeIPEnabled && state.pool != nil && e.ttl == state.pool.ttl {
		e.fake = state.pool
		if state.directHints != nil {
			e.realAssociations = state.directHints
		}
	}
}
