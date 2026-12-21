package route

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const (
	dnsUpstreamTimeout = 5 * time.Second
	maxDirectCache     = 1024
	maxDirectCacheTTL  = 3600 * time.Second
)

type resolverKey struct {
	name  string
	qtype dnsmessage.Type
}

type directCacheEntry struct {
	addrs   []netip.Addr
	expires time.Time
}

type directResolver struct {
	upstream string
	timeout  time.Duration
	maxTTL   time.Duration
	now      func() time.Time
	mu       sync.Mutex
	cache    map[resolverKey]directCacheEntry
	engine   *Engine
}

func newDirectResolver(upstream string, maxTTL time.Duration, now func() time.Time) *directResolver {
	if now == nil {
		now = time.Now
	}
	return &directResolver{
		upstream: upstream,
		timeout:  dnsUpstreamTimeout,
		maxTTL:   maxTTL,
		now:      now,
		cache:    make(map[resolverKey]directCacheEntry),
	}
}

// lookup resolves name using only the configured literal upstream. Cached
// results expire according to the upstream TTL (bounded).
func (r *directResolver) lookup(ctx context.Context, name string, qtype dnsmessage.Type) ([]netip.Addr, error) {
	key := resolverKey{name: name, qtype: qtype}
	now := r.now()
	r.mu.Lock()
	if en, ok := r.cache[key]; ok {
		if now.Before(en.expires) {
			addrs := append([]netip.Addr(nil), en.addrs...)
			r.mu.Unlock()
			if diagnosticsEnabled.Load() {
				r.engine.diag.dnsUpstreamCacheHit.Add(1)
			}
			return addrs, nil
		}
		delete(r.cache, key)
	}
	r.mu.Unlock()

	if diagnosticsEnabled.Load() && r.engine != nil {
		r.engine.diag.dnsUpstreamQueries.Add(1)
	}
	addrs, ttl, err := r.query(ctx, name, qtype)
	if err != nil {
		if diagnosticsEnabled.Load() && r.engine != nil {
			r.engine.diag.dnsUpstreamErrors.Add(1)
		}
		return nil, err
	}
	if len(addrs) == 0 {
		return nil, errors.New("route: upstream DNS returned no address")
	}
	if ttl > 0 {
		r.mu.Lock()
		if len(r.cache) >= maxDirectCache {
			n := r.now()
			for k, en := range r.cache {
				if !n.Before(en.expires) {
					delete(r.cache, k)
				}
			}
		}
		if len(r.cache) >= maxDirectCache {
			for k := range r.cache {
				delete(r.cache, k)
				break
			}
		}
		r.cache[key] = directCacheEntry{
			addrs:   append([]netip.Addr(nil), addrs...),
			expires: r.now().Add(ttl),
		}
		r.mu.Unlock()
	}
	return addrs, nil
}

func (r *directResolver) query(ctx context.Context, name string, qtype dnsmessage.Type) ([]netip.Addr, time.Duration, error) {
	fqdn := name + "."
	dnsName, err := dnsmessage.NewName(fqdn)
	if err != nil {
		return nil, 0, errors.New("route: invalid DNS name")
	}
	var idBuf [2]byte
	if _, err := rand.Read(idBuf[:]); err != nil {
		return nil, 0, errors.New("route: cannot create DNS query id")
	}
	id := binary.BigEndian.Uint16(idBuf[:])
	query := dnsmessage.Message{
		Header: dnsmessage.Header{
			ID:               id,
			RecursionDesired: true,
		},
		Questions: []dnsmessage.Question{{
			Name:  dnsName,
			Type:  qtype,
			Class: dnsmessage.ClassINET,
		}},
	}
	packed, err := query.Pack()
	if err != nil {
		return nil, 0, errors.New("route: cannot encode DNS query")
	}

	raw, err := r.exchange(ctx, packed)
	if err != nil {
		return nil, 0, err
	}
	var resp dnsmessage.Message
	if err := resp.Unpack(raw); err != nil {
		return nil, 0, errors.New("route: malformed upstream DNS response")
	}
	if resp.ID != id || !resp.Response || resp.Truncated || resp.OpCode != 0 || resp.RCode != dnsmessage.RCodeSuccess {
		return nil, 0, errors.New("route: invalid upstream DNS response")
	}
	if len(resp.Questions) != 1 {
		return nil, 0, errors.New("route: invalid upstream DNS question count")
	}
	q := resp.Questions[0]
	respName, err := normalizeDomain(q.Name.String())
	if err != nil || respName != name || q.Type != qtype || q.Class != dnsmessage.ClassINET {
		return nil, 0, errors.New("route: upstream DNS question mismatch")
	}

	// Follow CNAME chains only within the answer section, and only for the
	// queried name. Unrelated answer records are ignored.
	allowed := map[string]bool{name: true}
	for progress := true; progress; {
		progress = false
		for _, ans := range resp.Answers {
			if ans.Header.Class != dnsmessage.ClassINET || ans.Header.Type != dnsmessage.TypeCNAME {
				continue
			}
			cname, ok := ans.Body.(*dnsmessage.CNAMEResource)
			if !ok {
				continue
			}
			owner, err := normalizeDomain(ans.Header.Name.String())
			if err != nil || !allowed[owner] {
				continue
			}
			target, err := normalizeDomain(cname.CNAME.String())
			if err != nil {
				continue
			}
			if !allowed[target] {
				allowed[target] = true
				progress = true
			}
		}
	}

	var addrs []netip.Addr
	seen := make(map[netip.Addr]bool)
	var minTTL uint32
	haveTTL := false
	for _, ans := range resp.Answers {
		if ans.Header.Class != dnsmessage.ClassINET {
			continue
		}
		owner, err := normalizeDomain(ans.Header.Name.String())
		if err != nil || !allowed[owner] {
			continue
		}
		// Cached addresses are only valid for the lifetime of the alias chain.
		if ans.Header.Type == dnsmessage.TypeCNAME {
			if !haveTTL || ans.Header.TTL < minTTL {
				minTTL, haveTTL = ans.Header.TTL, true
			}
			continue
		}
		var addr netip.Addr
		switch qtype {
		case dnsmessage.TypeA:
			if ans.Header.Type != dnsmessage.TypeA {
				continue
			}
			a, ok := ans.Body.(*dnsmessage.AResource)
			if !ok {
				continue
			}
			addr = netip.AddrFrom4(a.A)
		case dnsmessage.TypeAAAA:
			if ans.Header.Type != dnsmessage.TypeAAAA {
				continue
			}
			aaaa, ok := ans.Body.(*dnsmessage.AAAAResource)
			if !ok {
				continue
			}
			addr = netip.AddrFrom16(aaaa.AAAA)
		default:
			continue
		}
		if isFakeAddr(addr) || addr.Unmap().IsUnspecified() {
			continue
		}
		if !seen[addr] {
			seen[addr] = true
			addrs = append(addrs, addr)
		}
		ttl := ans.Header.TTL
		if !haveTTL || ttl < minTTL {
			minTTL = ttl
			haveTTL = true
		}
	}
	if len(addrs) == 0 {
		return nil, 0, errors.New("route: upstream DNS response had no matching address")
	}
	ttl := time.Duration(minTTL) * time.Second
	if ttl > maxDirectCacheTTL {
		ttl = maxDirectCacheTTL
	}
	if r.maxTTL > 0 && ttl > r.maxTTL {
		ttl = r.maxTTL
	}
	return addrs, ttl, nil
}

func (r *directResolver) exchange(ctx context.Context, query []byte) ([]byte, error) {
	timeout := r.timeout
	if timeout <= 0 {
		timeout = dnsUpstreamTimeout
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	deadline, _ := ctx.Deadline()

	d := net.Dialer{}
	conn, err := d.DialContext(ctx, "udp", r.upstream)
	if err != nil {
		return nil, errors.New("route: upstream DNS dial failed")
	}
	defer conn.Close()
	if !deadline.IsZero() {
		_ = conn.SetDeadline(deadline)
	}
	if _, err := conn.Write(query); err != nil {
		return nil, errors.New("route: upstream DNS write failed")
	}
	buf := make([]byte, 65535)
	n, err := conn.Read(buf)
	if err != nil || n < 12 {
		return nil, errors.New("route: upstream DNS read failed")
	}
	if binary.BigEndian.Uint16(buf[2:4])&(1<<9) != 0 {
		return r.exchangeTCP(ctx, query)
	}
	out := make([]byte, n)
	copy(out, buf[:n])
	return out, nil
}

func (r *directResolver) exchangeTCP(ctx context.Context, query []byte) ([]byte, error) {
	d := net.Dialer{}
	conn, err := d.DialContext(ctx, "tcp", r.upstream)
	if err != nil {
		return nil, errors.New("route: upstream DNS TCP dial failed")
	}
	defer conn.Close()
	if deadline, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(deadline)
	}
	var prefix [2]byte
	if len(query) > 65535 {
		return nil, errors.New("route: upstream DNS query too large")
	}
	binary.BigEndian.PutUint16(prefix[:], uint16(len(query)))
	if _, err := conn.Write(append(prefix[:], query...)); err != nil {
		return nil, errors.New("route: upstream DNS TCP write failed")
	}
	if _, err := io.ReadFull(conn, prefix[:]); err != nil {
		return nil, errors.New("route: upstream DNS TCP read failed")
	}
	length := int(binary.BigEndian.Uint16(prefix[:]))
	if length < 12 {
		return nil, errors.New("route: upstream DNS TCP response too short")
	}
	resp := make([]byte, length)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return nil, errors.New("route: upstream DNS TCP response truncated")
	}
	return resp, nil
}

func dnsErrorResponse(id uint16, rcode dnsmessage.RCode) ([]byte, error) {
	msg := dnsmessage.Message{
		Header: dnsmessage.Header{
			ID:                 id,
			Response:           true,
			RCode:              rcode,
			RecursionAvailable: true,
		},
	}
	return msg.Pack()
}

// dnsDomainDest conservatively classifies a domain for A/AAAA interception.
// DNS queries have no port/network context: a domain is rejected early only
// when an unconditional reject matches and no earlier conditional rule could
// allow the domain for some connection context. Mixed conditions retain
// the domain identity via FakeIP; unambiguously direct names use real DNS.
func (e *Engine) dnsDomainDest(name string) destination {
	dec := e.matchDomainDecision(name, "", 0, false)
	if dec.dest.kind != actionReject {
		return dec.dest
	}
	if earlier, ok := e.matchDomainPotential(name, dec.order); ok && earlier.dest.kind != actionReject {
		return earlier.dest
	}
	return dec.dest
}

// handleDNSQuery validates and answers one intercepted DNS query without
// forwarding it to upstream.
func (e *Engine) handleDNSQuery(raw []byte) ([]byte, error) {
	return e.handleDNSQueryContext(e.baseCtx, raw)
}

func (e *Engine) handleDNSQueryContext(ctx context.Context, raw []byte) ([]byte, error) {
	if len(raw) < 12 || len(raw) > 65535 {
		if diagnosticsEnabled.Load() {
			e.diag.dnsFormatErr.Add(1)
		}
		return nil, errors.New("route: invalid DNS message length")
	}
	id := binary.BigEndian.Uint16(raw[0:2])
	var msg dnsmessage.Message
	if err := msg.Unpack(raw); err != nil {
		if diagnosticsEnabled.Load() {
			e.diag.dnsFormatErr.Add(1)
		}
		return dnsErrorResponse(id, dnsmessage.RCodeFormatError)
	}
	if msg.Response || msg.OpCode != 0 || len(msg.Questions) != 1 {
		if diagnosticsEnabled.Load() {
			e.diag.dnsFormatErr.Add(1)
		}
		return dnsErrorResponse(msg.ID, dnsmessage.RCodeFormatError)
	}
	q := msg.Questions[0]
	name, err := normalizeDomain(q.Name.String())
	if err != nil {
		if diagnosticsEnabled.Load() {
			e.diag.dnsFormatErr.Add(1)
		}
		return dnsErrorResponse(msg.ID, dnsmessage.RCodeFormatError)
	}
	dest := e.dnsDomainDest(name)
	if dest.kind == actionReject {
		if diagnosticsEnabled.Load() {
			e.diag.dnsRefused.Add(1)
		}
		resp := dnsmessage.Message{
			Header: dnsmessage.Header{
				ID:                 msg.ID,
				Response:           true,
				Authoritative:      true,
				RecursionDesired:   msg.RecursionDesired,
				RecursionAvailable: true,
				RCode:              dnsmessage.RCodeRefused,
			},
			Questions: []dnsmessage.Question{q},
		}
		return resp.Pack()
	}
	if q.Class != dnsmessage.ClassINET {
		if diagnosticsEnabled.Load() {
			e.diag.dnsRefused.Add(1)
		}
		resp := dnsmessage.Message{
			Header: dnsmessage.Header{
				ID:                 msg.ID,
				Response:           true,
				Authoritative:      true,
				RecursionDesired:   msg.RecursionDesired,
				RecursionAvailable: true,
				RCode:              dnsmessage.RCodeRefused,
			},
			Questions: []dnsmessage.Question{q},
		}
		return resp.Pack()
	}

	resp := dnsmessage.Message{
		Header: dnsmessage.Header{
			ID:                 msg.ID,
			Response:           true,
			Authoritative:      true,
			RecursionDesired:   msg.RecursionDesired,
			RecursionAvailable: true,
			RCode:              dnsmessage.RCodeSuccess,
		},
		Questions: []dnsmessage.Question{q},
	}
	switch q.Type {
	case dnsmessage.TypeA, dnsmessage.TypeAAAA:
		if !e.fakeIPEnabled || (dest.kind == actionDirect && e.dnsUnconditionalDirect(name)) {
			data, err := e.realDNSAnswer(ctx, msg, name, dest, e.remoteDNS, e.realAssociations)
			if err == nil {
				return data, nil
			}
			if diagnosticsEnabled.Load() {
				e.diag.dnsServfail.Add(1)
			}
			resp.RCode = dnsmessage.RCodeServerFailure
			return resp.Pack()
		}
		slot, ok := e.fake.allocate(name)
		if !ok {
			if diagnosticsEnabled.Load() {
				e.diag.dnsServfail.Add(1)
			}
			resp.RCode = dnsmessage.RCodeServerFailure
			return resp.Pack()
		}
		if diagnosticsEnabled.Load() {
			e.diag.dnsFakeAnswer.Add(1)
		}
		if q.Type == dnsmessage.TypeA {
			addr := fakeV4Addr(slot)
			a4 := addr.As4()
			resp.Answers = []dnsmessage.Resource{{
				Header: dnsmessage.ResourceHeader{
					Name:  q.Name,
					Type:  dnsmessage.TypeA,
					Class: dnsmessage.ClassINET,
					TTL:   e.ttlSeconds,
				},
				Body: &dnsmessage.AResource{A: a4},
			}}
		} else {
			addr := fakeV6Addr(slot)
			a16 := addr.As16()
			resp.Answers = []dnsmessage.Resource{{
				Header: dnsmessage.ResourceHeader{
					Name:  q.Name,
					Type:  dnsmessage.TypeAAAA,
					Class: dnsmessage.ClassINET,
					TTL:   e.ttlSeconds,
				},
				Body: &dnsmessage.AAAAResource{AAAA: a16},
			}}
		}
	default:
		// HTTPS/SVCB and every other type must not leak a proxy domain,
		// real address, or anything derived from upstream. Return an empty
		// authoritative answer.
		if diagnosticsEnabled.Load() {
			e.diag.dnsEmpty.Add(1)
		}
	}
	return resp.Pack()
}
