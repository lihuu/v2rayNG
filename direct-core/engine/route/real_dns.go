package route

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"io"
	"net/netip"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const maxRealIPAssociations = 4096

// An address shared by multiple names cannot be used as a domain-routing hint.
// Keep the address ambiguous until every observed association has expired;
// forgetting just one side of a conflict could incorrectly select a route.
type realIPAssociation struct {
	name      string
	expires   time.Time
	ambiguous bool
	// Only set for real answers proven unconditionally DIRECT in hybrid mode.
	// Multiple direct names use the latest (most conservative) rule order.
	direct *matchDecision
}

type realIPAssociations struct {
	mu      sync.Mutex
	now     func() time.Time
	entries map[netip.Addr]realIPAssociation
}

func newRealIPAssociations(now func() time.Time) *realIPAssociations {
	if now == nil {
		now = time.Now
	}
	return &realIPAssociations{now: now, entries: make(map[netip.Addr]realIPAssociation)}
}

func (c *realIPAssociations) record(addr netip.Addr, name string, ttl time.Duration, direct ...matchDecision) {
	if c == nil || ttl < 0 || !addr.IsValid() || name == "" {
		return
	}
	addr = addr.Unmap()
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.now()
	expires := now.Add(ttl)
	var hint *matchDecision
	if len(direct) == 1 && direct[0].dest.kind == actionDirect {
		v := direct[0]
		hint = &v
	}
	entry, ok := c.entries[addr]
	if ok && now.Before(entry.expires) {
		if entry.name != name {
			entry.ambiguous = true
		}
		if entry.direct == nil || hint == nil {
			entry.direct = nil
		} else if hint.order > entry.direct.order {
			entry.direct = hint
		}
		if expires.After(entry.expires) {
			entry.expires = expires
		}
		c.entries[addr] = entry
		return
	}
	if ttl == 0 {
		return
	}
	if len(c.entries) >= maxRealIPAssociations {
		for k, v := range c.entries {
			if !now.Before(v.expires) {
				delete(c.entries, k)
			}
		}
		if len(c.entries) >= maxRealIPAssociations {
			return
		}
	}
	c.entries[addr] = realIPAssociation{name: name, expires: expires, direct: hint}
}

func (c *realIPAssociations) lookup(addr netip.Addr) (string, bool) {
	if c == nil {
		return "", false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	addr = addr.Unmap()
	entry, ok := c.entries[addr]
	if !ok {
		return "", false
	}
	if !c.now().Before(entry.expires) {
		delete(c.entries, addr)
		return "", false
	}
	if entry.ambiguous {
		return "", false
	}
	return entry.name, true
}

// lookupSharedDirect returns a route hint, never an arbitrary hostname, only
// when every observed alias of this real address is unconditionally DIRECT.
func (c *realIPAssociations) lookupSharedDirect(addr netip.Addr) (matchDecision, bool) {
	if c == nil {
		return matchDecision{}, false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	entry, ok := c.entries[addr.Unmap()]
	if !ok || !entry.ambiguous || entry.direct == nil || !c.now().Before(entry.expires) {
		return matchDecision{}, false
	}
	return *entry.direct, true
}

type realDNSExchange func(context.Context, []byte) ([]byte, error)

// realDNSAnswer resolves supported address questions with the DNS transport
// of the already-selected route. Proxy resolution must never fall back to a
// direct resolver when its selected outbound or upstream is unavailable.
func (e *Engine) realDNSAnswer(ctx context.Context, msg dnsmessage.Message, name string, dest destination, remoteEndpoint string, associations *realIPAssociations) ([]byte, error) {
	var exchange realDNSExchange
	switch dest.kind {
	case actionDirect:
		if e.resolver == nil {
			return nil, errors.New("route: direct DNS unavailable")
		}
		exchange = e.resolver.exchange
	case actionProxy:
		endpoint, err := validateUpstream(remoteEndpoint)
		if err != nil {
			return nil, errors.New("route: invalid proxy DNS upstream")
		}
		exchange = func(ctx context.Context, packet []byte) ([]byte, error) {
			return e.exchangeProxyDNS(ctx, dest, endpoint, packet)
		}
	default:
		return nil, errors.New("route: unsupported DNS destination")
	}
	if e.fakeIPEnabled && dest.kind == actionDirect && e.dnsUnconditionalDirect(name) {
		return resolveRealDNS(ctx, msg, name, e.ttl, associations, exchange, e.matchDomainDecision(name, "", 0, false))
	}
	return resolveRealDNS(ctx, msg, name, e.ttl, associations, exchange)
}

func (e *Engine) exchangeProxyDNS(ctx context.Context, dest destination, endpoint string, packet []byte) ([]byte, error) {
	if len(packet) < 12 || len(packet) > 65535 {
		return nil, errors.New("route: invalid proxy DNS packet length")
	}
	dial := e.currentDialer()
	if dial == nil {
		return nil, errors.New("route: proxy DNS unavailable")
	}
	ctx, cancel := context.WithTimeout(ctx, dnsUpstreamTimeout)
	defer cancel()
	conn, err := dial(ctx, dest.proxy, "tcp", endpoint)
	if err != nil || conn == nil {
		return nil, errors.New("route: proxy DNS dial failed")
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	deadline, _ := ctx.Deadline()
	if err := conn.SetDeadline(deadline); err != nil {
		return nil, errors.New("route: proxy DNS deadline failed")
	}
	frame := make([]byte, 2+len(packet))
	binary.BigEndian.PutUint16(frame[:2], uint16(len(packet)))
	copy(frame[2:], packet)
	for len(frame) > 0 {
		n, err := conn.Write(frame)
		if err != nil || n <= 0 || n > len(frame) {
			return nil, errors.New("route: proxy DNS write failed")
		}
		frame = frame[n:]
	}
	var prefix [2]byte
	if _, err := io.ReadFull(conn, prefix[:]); err != nil {
		return nil, errors.New("route: proxy DNS read failed")
	}
	length := int(binary.BigEndian.Uint16(prefix[:]))
	if length < 12 {
		return nil, errors.New("route: truncated proxy DNS response")
	}
	resp := make([]byte, length)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return nil, errors.New("route: truncated proxy DNS response")
	}
	return resp, nil
}

// Rebuild the response from validated answers instead of forwarding unrelated
// upstream data or transient aliases. The client keeps its original ID and
// question, while the randomized upstream ID is never exposed to the client.
func resolveRealDNS(ctx context.Context, msg dnsmessage.Message, name string, maxTTL time.Duration, associations *realIPAssociations, exchange realDNSExchange, direct ...matchDecision) ([]byte, error) {
	if msg.Response || msg.OpCode != 0 || len(msg.Questions) != 1 {
		return nil, errors.New("route: invalid real DNS query")
	}
	q := msg.Questions[0]
	normalized, err := normalizeDomain(q.Name.String())
	if err != nil || normalized != name || q.Class != dnsmessage.ClassINET || (q.Type != dnsmessage.TypeA && q.Type != dnsmessage.TypeAAAA) {
		return nil, errors.New("route: unsupported real DNS question")
	}
	var id [2]byte
	if _, err := rand.Read(id[:]); err != nil {
		return nil, errors.New("route: cannot create DNS id")
	}
	query := dnsmessage.Message{Header: dnsmessage.Header{ID: binary.BigEndian.Uint16(id[:]), RecursionDesired: true}, Questions: []dnsmessage.Question{q}}
	raw, err := query.Pack()
	if err != nil {
		return nil, errors.New("route: cannot encode DNS query")
	}
	ctx, cancel := context.WithTimeout(ctx, dnsUpstreamTimeout)
	defer cancel()
	raw, err = exchange(ctx, raw)
	if err != nil {
		return nil, err
	}
	var response dnsmessage.Message
	if len(raw) < 12 || len(raw) > 65535 || response.Unpack(raw) != nil || response.ID != query.ID || !response.Response || response.Truncated || response.OpCode != 0 || len(response.Questions) != 1 {
		return nil, errors.New("route: malformed real DNS response")
	}
	rq := response.Questions[0]
	rname, err := normalizeDomain(rq.Name.String())
	if err != nil || rname != name || rq.Type != q.Type || rq.Class != q.Class {
		return nil, errors.New("route: real DNS question mismatch")
	}
	result := dnsmessage.Message{Header: dnsmessage.Header{ID: msg.ID, Response: true, RecursionDesired: msg.RecursionDesired, RecursionAvailable: true, RCode: response.RCode}, Questions: []dnsmessage.Question{q}}
	if response.RCode != dnsmessage.RCodeSuccess {
		return result.Pack()
	}
	// A single linear CNAME chain with bounded depth. Reject conflicting
	// aliases or cycles rather than accepting unrelated IP associations.
	type alias struct {
		target string
		ttl    uint32
	}
	aliases := make(map[string]alias)
	records := make(map[string][]dnsmessage.Resource)
	for _, record := range response.Answers {
		if record.Header.Class != dnsmessage.ClassINET {
			continue
		}
		owner, err := normalizeDomain(record.Header.Name.String())
		if err != nil {
			continue
		}
		switch body := record.Body.(type) {
		case *dnsmessage.CNAMEResource:
			target, err := normalizeDomain(body.CNAME.String())
			if err != nil {
				return nil, errors.New("route: invalid DNS CNAME")
			}
			prev, ok := aliases[owner]
			if ok && prev.target != target {
				return nil, errors.New("route: conflicting DNS CNAME")
			}
			if !ok || record.Header.TTL < prev.ttl {
				aliases[owner] = alias{target, record.Header.TTL}
			}
		case *dnsmessage.AResource, *dnsmessage.AAAAResource:
			if record.Header.Type == q.Type {
				records[owner] = append(records[owner], record)
			}
		}
	}
	terminal := name
	ttl := uint32(maxDirectCacheTTL / time.Second)
	if maxTTL > 0 && maxTTL < maxDirectCacheTTL {
		ttl = uint32(maxTTL / time.Second)
	}
	visited := map[string]bool{}
	for {
		a, ok := aliases[terminal]
		if !ok {
			break
		}
		if visited[terminal] || len(visited) >= 16 || len(records[terminal]) > 0 {
			return nil, errors.New("route: invalid DNS CNAME chain")
		}
		visited[terminal] = true
		if a.ttl < ttl {
			ttl = a.ttl
		}
		terminal = a.target
	}
	addresses := make(map[netip.Addr]bool)
	for _, record := range records[terminal] {
		var addr netip.Addr
		switch body := record.Body.(type) {
		case *dnsmessage.AResource:
			addr = netip.AddrFrom4(body.A)
		case *dnsmessage.AAAAResource:
			addr = netip.AddrFrom16(body.AAAA)
		}
		if !addr.IsValid() || isFakeAddr(addr) || isFakeAddr(addr.Unmap()) || addr.Unmap().IsUnspecified() {
			return nil, errors.New("route: invalid real DNS address")
		}
		if record.Header.TTL < ttl {
			ttl = record.Header.TTL
		}
		if addresses[addr] {
			continue
		}
		addresses[addr] = true
		record.Header.Name = q.Name
		result.Answers = append(result.Answers, record)
	}
	for i := range result.Answers {
		result.Answers[i].Header.TTL = ttl
	}
	resultRaw, err := result.Pack()
	if err != nil {
		return nil, errors.New("route: cannot encode real DNS response")
	}
	for addr := range addresses {
		associations.record(addr, name, time.Duration(ttl)*time.Second, direct...)
	}
	return resultRaw, nil
}
