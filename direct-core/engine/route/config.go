// Package route implements the v2 configuration, domain and CIDR policy,
// FakeIP DNS interception, direct-domain resolution and per-connection relay
// used by the standalone direct-core engine.
package route

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"v2raynew/engine/outbound"
)

const (
	// Version is the only accepted configuration version.
	Version = 2

	// MinMTU and MaxMTU bound the accepted TUN MTU.
	MinMTU = 1280
	MaxMTU = 9000

	// MaxRules bounds the number of configured rules. NativePlan separately
	// limits the number of IP rules so its output never exceeds 256 lines.
	MaxRules = 4096

	// MaxNativePlanLines is the maximum number of lines in NativePlan.
	MaxNativePlanLines = 256

	// MinTTLSeconds and MaxTTLSeconds bound the FakeIP TTL.
	MinTTLSeconds = 1
	MaxTTLSeconds = 86400

	maxOutbounds = 1024
)

const (
	fakeV4CIDR = "198.18.0.0/15"
	fakeV6CIDR = "fd00:198:18::/96"

	fakeV4Base   = uint32(198)<<24 | uint32(18)<<16
	fakePoolSize = 1 << 17 // addresses in 198.18.0.0/15
)

type actionKind uint8

const (
	actionDirect actionKind = iota + 1
	actionReject
	actionProxy
)

type destination struct {
	kind  actionKind
	proxy outbound.Config
}

type domainRule struct {
	suffix  bool
	keyword bool
	value   string
	re      *regexp.Regexp
	dest    destination
	order   int
	limit   matchLimit
	never   bool
}

type ipRule struct {
	prefix netip.Prefix
	dest   destination
	order  int
	limit  matchLimit
	never  bool
}

type genericRule struct {
	dest  destination
	order int
	limit matchLimit
}

type orderedRule struct {
	order int
	dest  destination
	limit matchLimit
}

// DialFunc is the signature of outbound.Dial. Tests and embedders may inject
// an alternate implementation with SetDialer or NewWithDialer.
type DialFunc func(ctx context.Context, cfg outbound.Config, network, target string) (net.Conn, error)

// Engine is a compiled v2 route configuration. All methods are safe for
// concurrent use.
type Engine struct {
	mtu          int
	ttl          time.Duration
	ttlSeconds   uint32
	upstream     string
	defaultDest  destination
	domainRules  []domainRule
	ipRules      []ipRule
	genericRules []genericRule
	plan         string

	domainExact  map[string][]orderedRule
	domainSuffix map[string][]orderedRule
	domainOther  []domainRule
	ipV4         map[netip.Prefix][]orderedRule
	ipV6         map[netip.Prefix][]orderedRule

	fake     *fakePool
	resolver *directResolver
	diag     *diagnostics

	dialMu sync.RWMutex
	dialer DialFunc

	activeMu sync.Mutex
	active   map[net.Conn]struct{}
	closed   bool

	baseCtx    context.Context
	baseCancel context.CancelFunc
}

type pendingRule struct {
	domain  string
	suffix  string
	cidr    string
	port    string
	network string
	outName string
	hasPort bool
	hasNet  bool
}

// New parses and validates a strict v2 JSON configuration.
func New(input string) (*Engine, error) {
	e, err := parseConfig(input)
	if err != nil {
		return nil, err
	}
	return e, nil
}

// NewWithDialer is New with an injected proxy dialer.
func NewWithDialer(input string, d DialFunc) (*Engine, error) {
	e, err := New(input)
	if err != nil {
		return nil, err
	}
	if d != nil {
		e.SetDialer(d)
	}
	return e, nil
}

// SetDialer replaces the proxy dialer. A nil dialer restores outbound.Dial.
func (e *Engine) SetDialer(d DialFunc) {
	if d == nil {
		d = outbound.Dial
	}
	e.dialMu.Lock()
	e.dialer = d
	e.dialMu.Unlock()
}

func (e *Engine) currentDialer() DialFunc {
	e.dialMu.RLock()
	d := e.dialer
	e.dialMu.RUnlock()
	return d
}

// NativePlan returns the direct-v1 compatible policy handed to the native
// fast path. In v2, reject on an IP rule or on the synthetic pools means the
// connection must be handed back to Go for the full decision.
func (e *Engine) NativePlan() string {
	return e.plan
}

// Close stops the engine, cancels in-flight connections and closes active
// local and upstream file descriptors. It is safe to call more than once.
func (e *Engine) Close() {
	e.activeMu.Lock()
	if e.closed {
		e.activeMu.Unlock()
		return
	}
	e.closed = true
	conns := make([]net.Conn, 0, len(e.active))
	for c := range e.active {
		conns = append(conns, c)
	}
	e.active = make(map[net.Conn]struct{})
	e.activeMu.Unlock()

	if e.baseCancel != nil {
		e.baseCancel()
	}
	for _, c := range conns {
		_ = c.Close()
	}
}

func (e *Engine) addConn(c net.Conn) bool {
	e.activeMu.Lock()
	defer e.activeMu.Unlock()
	if e.closed {
		return false
	}
	e.active[c] = struct{}{}
	return true
}

func (e *Engine) removeConn(c net.Conn) {
	e.activeMu.Lock()
	delete(e.active, c)
	e.activeMu.Unlock()
}

func (e *Engine) isClosed() bool {
	e.activeMu.Lock()
	defer e.activeMu.Unlock()
	return e.closed
}

// strict JSON value tree

type jKind uint8

const (
	jNull jKind = iota
	jBool
	jNumber
	jString
	jArray
	jObject
)

type jValue struct {
	kind    jKind
	str     string
	arr     []jValue
	obj     map[string]jValue
	objKeys []string
}

func parseStrictJSON(input string) (jValue, error) {
	if !utf8.ValidString(input) {
		return jValue{}, errors.New("route: invalid JSON")
	}
	dec := json.NewDecoder(strings.NewReader(input))
	dec.UseNumber()

	tok, err := dec.Token()
	if err != nil {
		return jValue{}, errors.New("route: invalid JSON")
	}
	v, err := parseJSONValue(dec, tok, 0)
	if err != nil {
		return jValue{}, err
	}
	if _, err := dec.Token(); err == nil {
		return jValue{}, errors.New("route: unexpected trailing JSON")
	} else if !errors.Is(err, io.EOF) {
		return jValue{}, errors.New("route: invalid JSON")
	}
	return v, nil
}

func parseJSONValue(dec *json.Decoder, tok json.Token, depth int) (jValue, error) {
	if depth > 32 {
		return jValue{}, errors.New("route: JSON nesting too deep")
	}
	if d, ok := tok.(json.Delim); ok {
		switch d {
		case '{':
			v := jValue{kind: jObject, obj: make(map[string]jValue)}
			for dec.More() {
				kt, err := dec.Token()
				if err != nil {
					return jValue{}, errors.New("route: invalid JSON")
				}
				key, ok := kt.(string)
				if !ok {
					return jValue{}, errors.New("route: invalid JSON object key")
				}
				if _, exists := v.obj[key]; exists {
					return jValue{}, errors.New("route: duplicate JSON object key")
				}
				vt, err := dec.Token()
				if err != nil {
					return jValue{}, errors.New("route: invalid JSON")
				}
				child, err := parseJSONValue(dec, vt, depth+1)
				if err != nil {
					return jValue{}, err
				}
				v.obj[key] = child
				v.objKeys = append(v.objKeys, key)
			}
			end, err := dec.Token()
			if err != nil {
				return jValue{}, errors.New("route: invalid JSON")
			}
			if d, ok := end.(json.Delim); !ok || d != '}' {
				return jValue{}, errors.New("route: malformed JSON object")
			}
			return v, nil
		case '[':
			v := jValue{kind: jArray}
			for dec.More() {
				vt, err := dec.Token()
				if err != nil {
					return jValue{}, errors.New("route: invalid JSON")
				}
				child, err := parseJSONValue(dec, vt, depth+1)
				if err != nil {
					return jValue{}, err
				}
				v.arr = append(v.arr, child)
			}
			end, err := dec.Token()
			if err != nil {
				return jValue{}, errors.New("route: invalid JSON")
			}
			if d, ok := end.(json.Delim); !ok || d != ']' {
				return jValue{}, errors.New("route: malformed JSON array")
			}
			return v, nil
		default:
			return jValue{}, errors.New("route: invalid JSON")
		}
	}
	switch t := tok.(type) {
	case nil:
		return jValue{kind: jNull}, nil
	case bool:
		return jValue{kind: jBool}, nil
	case string:
		return jValue{kind: jString, str: t}, nil
	case json.Number:
		return jValue{kind: jNumber, str: t.String()}, nil
	default:
		return jValue{}, errors.New("route: invalid JSON value")
	}
}

func expectObject(v jValue, field string) (map[string]jValue, error) {
	if v.kind != jObject {
		return nil, fmt.Errorf("route: %s must be an object", field)
	}
	return v.obj, nil
}

func expectArray(v jValue, field string) ([]jValue, error) {
	if v.kind != jArray {
		return nil, fmt.Errorf("route: %s must be an array", field)
	}
	return v.arr, nil
}

func expectString(v jValue, field string) (string, error) {
	if v.kind != jString {
		return "", fmt.Errorf("route: %s must be a string", field)
	}
	return v.str, nil
}

func expectInt(v jValue, field string) (int, error) {
	if v.kind != jNumber {
		return 0, fmt.Errorf("route: %s must be an integer", field)
	}
	s := v.str
	if !isCanonicalInteger(s) {
		return 0, fmt.Errorf("route: %s must be an integer", field)
	}
	n, err := strconv.ParseInt(s, 10, 64)
	if err != nil || int64(int(n)) != n {
		return 0, fmt.Errorf("route: %s is out of range", field)
	}
	return int(n), nil
}

func isCanonicalInteger(s string) bool {
	if s == "" {
		return false
	}
	if s[0] == '-' {
		s = s[1:]
		if s == "" {
			return false
		}
	}
	if len(s) > 1 && s[0] == '0' {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

func checkFields(obj map[string]jValue, allowed ...string) error {
	set := make(map[string]bool, len(allowed))
	for _, k := range allowed {
		set[k] = true
	}
	keys := make([]string, 0, len(obj))
	for k := range obj {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		if !set[k] {
			return errors.New("route: unknown field")
		}
	}
	return nil
}

func requiredField(obj map[string]jValue, name string) (jValue, error) {
	v, ok := obj[name]
	if !ok {
		return jValue{}, fmt.Errorf("route: missing field %s", name)
	}
	return v, nil
}

func parseConfig(input string) (*Engine, error) {
	root, err := parseStrictJSON(input)
	if err != nil {
		return nil, err
	}
	obj, err := expectObject(root, "root")
	if err != nil {
		return nil, err
	}
	if err := checkFields(obj, "version", "mtu", "dns", "outbounds", "rules", "default", "ruleText", "ruleSets", "groups"); err != nil {
		return nil, err
	}

	verVal, err := requiredField(obj, "version")
	if err != nil {
		return nil, err
	}
	version, err := expectInt(verVal, "version")
	if err != nil {
		return nil, err
	}
	if version != Version {
		return nil, errors.New("route: unsupported version")
	}

	mtuVal, err := requiredField(obj, "mtu")
	if err != nil {
		return nil, err
	}
	mtu, err := expectInt(mtuVal, "mtu")
	if err != nil {
		return nil, err
	}
	if mtu < MinMTU || mtu > MaxMTU {
		return nil, errors.New("route: mtu out of range")
	}

	dnsVal, err := requiredField(obj, "dns")
	if err != nil {
		return nil, err
	}
	dnsObj, err := expectObject(dnsVal, "dns")
	if err != nil {
		return nil, err
	}
	if err := checkFields(dnsObj, "upstream", "ttl"); err != nil {
		return nil, err
	}
	upVal, err := requiredField(dnsObj, "upstream")
	if err != nil {
		return nil, err
	}
	upRaw, err := expectString(upVal, "dns.upstream")
	if err != nil {
		return nil, err
	}
	upstream, err := validateUpstream(upRaw)
	if err != nil {
		return nil, err
	}
	ttlVal, err := requiredField(dnsObj, "ttl")
	if err != nil {
		return nil, err
	}
	ttl, err := expectInt(ttlVal, "dns.ttl")
	if err != nil {
		return nil, err
	}
	if ttl < MinTTLSeconds || ttl > MaxTTLSeconds {
		return nil, errors.New("route: dns ttl out of range")
	}

	outVal, err := requiredField(obj, "outbounds")
	if err != nil {
		return nil, err
	}
	outArr, err := expectArray(outVal, "outbounds")
	if err != nil {
		return nil, err
	}
	if len(outArr) == 0 || len(outArr) > maxOutbounds {
		return nil, errors.New("route: outbounds count out of range")
	}
	outbounds := make(map[string]outbound.Config, len(outArr))
	for i, ov := range outArr {
		oo, err := expectObject(ov, fmt.Sprintf("outbounds[%d]", i))
		if err != nil {
			return nil, err
		}
		if err := checkFields(oo, "name", "server", "port", "uuid", "serverName", "publicKey", "shortId", "fingerprint", "flow"); err != nil {
			return nil, err
		}
		cfg, err := parseOutbound(oo, i)
		if err != nil {
			return nil, err
		}
		if cfg.Name == "" {
			return nil, fmt.Errorf("route: outbounds[%d] has empty name", i)
		}
		if strings.EqualFold(cfg.Name, "direct") || strings.EqualFold(cfg.Name, "reject") {
			return nil, fmt.Errorf("route: outbounds[%d] uses reserved name", i)
		}
		if _, dup := outbounds[cfg.Name]; dup {
			return nil, fmt.Errorf("route: duplicate outbound name at index %d", i)
		}
		if err := cfg.Validate(); err != nil {
			return nil, fmt.Errorf("route: invalid outbound at index %d", i)
		}
		outbounds[cfg.Name] = cfg
	}

	_, hasRuleText := obj["ruleText"]
	_, hasRules := obj["rules"]
	_, hasDefault := obj["default"]
	_, hasRuleSets := obj["ruleSets"]
	_, hasGroups := obj["groups"]

	var (
		defaultDest destination
		sink        ruleSink
		textMode    bool
	)
	if hasRuleText {
		if hasRules || hasDefault {
			return nil, errors.New("route: ruleText cannot be combined with rules or default")
		}
		rawText, err := expectString(obj["ruleText"], "ruleText")
		if err != nil {
			return nil, err
		}
		ruleSets := make(map[string]string)
		if hasRuleSets {
			ruleSets, err = parseRuleSetsValue(obj["ruleSets"])
			if err != nil {
				return nil, err
			}
		}
		groups := make(map[string]string)
		if hasGroups {
			rawGroups, err := parseGroupsValue(obj["groups"])
			if err != nil {
				return nil, err
			}
			groups, err = validateGroups(rawGroups, outbounds)
			if err != nil {
				return nil, err
			}
		}
		compiled, err := compileRuleText(rawText, outbounds, groups, ruleSets)
		if err != nil {
			return nil, err
		}
		textMode = true
		defaultDest = compiled.defaultDest
		sink = compiled.ruleSink
	} else {
		if hasRuleSets || hasGroups {
			return nil, errors.New("route: ruleSets and groups require ruleText")
		}
		defaultVal, err := requiredField(obj, "default")
		if err != nil {
			return nil, err
		}
		defaultName, err := expectString(defaultVal, "default")
		if err != nil {
			return nil, err
		}
		if defaultName == "" || strings.EqualFold(defaultName, "direct") || strings.EqualFold(defaultName, "reject") {
			return nil, errors.New("route: default must name a proxy outbound")
		}
		defaultCfg, ok := outbounds[defaultName]
		if !ok {
			return nil, errors.New("route: default names unknown outbound")
		}
		defaultDest = destination{kind: actionProxy, proxy: defaultCfg}

		rulesVal, err := requiredField(obj, "rules")
		if err != nil {
			return nil, err
		}
		rulesArr, err := expectArray(rulesVal, "rules")
		if err != nil {
			return nil, err
		}
		if len(rulesArr) > MaxRules {
			return nil, errors.New("route: too many rules")
		}
		pending := make([]pendingRule, 0, len(rulesArr))
		for i, rv := range rulesArr {
			ro, err := expectObject(rv, fmt.Sprintf("rules[%d]", i))
			if err != nil {
				return nil, err
			}
			if err := checkFields(ro, "domain", "suffix", "cidr", "port", "network", "outbound"); err != nil {
				return nil, err
			}
			var pr pendingRule
			condCount := 0
			selectorCount := 0
			readCond := func(field string, dst *string, counter *int) error {
				v, exists := ro[field]
				if !exists {
					return nil
				}
				s, err := expectString(v, fmt.Sprintf("rules[%d].%s", i, field))
				if err != nil {
					return err
				}
				if s == "" {
					return fmt.Errorf("route: rules[%d] has empty condition", i)
				}
				*dst = s
				*counter++
				condCount++
				return nil
			}
			if err := readCond("domain", &pr.domain, &selectorCount); err != nil {
				return nil, err
			}
			if err := readCond("suffix", &pr.suffix, &selectorCount); err != nil {
				return nil, err
			}
			if err := readCond("cidr", &pr.cidr, &selectorCount); err != nil {
				return nil, err
			}
			if pr.domain != "" && pr.suffix != "" {
				return nil, fmt.Errorf("route: rules[%d] must not combine domain and suffix", i)
			}
			if v, exists := ro["port"]; exists {
				s, err := expectString(v, fmt.Sprintf("rules[%d].port", i))
				if err != nil {
					return nil, err
				}
				if s == "" {
					return nil, fmt.Errorf("route: rules[%d] has empty condition", i)
				}
				pr.port = s
				pr.hasPort = true
				condCount++
			}
			if v, exists := ro["network"]; exists {
				s, err := expectString(v, fmt.Sprintf("rules[%d].network", i))
				if err != nil {
					return nil, err
				}
				if s == "" {
					return nil, fmt.Errorf("route: rules[%d] has empty condition", i)
				}
				pr.network = s
				pr.hasNet = true
				condCount++
			}
			if condCount == 0 {
				return nil, fmt.Errorf("route: rules[%d] must have at least one condition", i)
			}
			outVal, err := requiredField(ro, "outbound")
			if err != nil {
				return nil, err
			}
			outName, err := expectString(outVal, fmt.Sprintf("rules[%d].outbound", i))
			if err != nil {
				return nil, err
			}
			if outName == "" {
				return nil, fmt.Errorf("route: rules[%d] has empty outbound", i)
			}
			if strings.EqualFold(outName, "direct") {
				outName = "direct"
			}
			if strings.EqualFold(outName, "reject") {
				outName = "reject"
			}
			pr.outName = outName
			pending = append(pending, pr)
		}

		ipCount := 0
		for i, pr := range pending {
			var dest destination
			switch pr.outName {
			case "direct":
				dest = destination{kind: actionDirect}
			case "reject":
				dest = destination{kind: actionReject}
			default:
				cfg, ok := outbounds[pr.outName]
				if !ok {
					return nil, fmt.Errorf("route: rules[%d] names unknown outbound", i)
				}
				dest = destination{kind: actionProxy, proxy: cfg}
			}
			var limit matchLimit
			if pr.hasPort {
				ports, err := parsePortList(pr.port)
				if err != nil {
					return nil, fmt.Errorf("route: rules[%d] has invalid port condition", i)
				}
				limit.ports = ports
			}
			if pr.hasNet {
				mask, err := parseNetworkMask(pr.network)
				if err != nil {
					return nil, fmt.Errorf("route: rules[%d] has invalid network condition", i)
				}
				limit.network = mask
			}
			lr := logicalRule{order: i, dest: dest, limit: limit}
			if pr.domain != "" {
				name, err := normalizeDomain(pr.domain)
				if err != nil {
					return nil, fmt.Errorf("route: rules[%d] has invalid domain", i)
				}
				lr.domains = append(lr.domains, domainMatcher{value: name})
			}
			if pr.suffix != "" {
				name, err := normalizeDomain(pr.suffix)
				if err != nil {
					return nil, fmt.Errorf("route: rules[%d] has invalid suffix", i)
				}
				lr.domains = append(lr.domains, domainMatcher{suffix: true, value: name})
			}
			if pr.cidr != "" {
				prefix, err := parseCanonicalPrefix(pr.cidr)
				if err != nil {
					return nil, fmt.Errorf("route: rules[%d] has invalid cidr", i)
				}
				lr.cidrs = append(lr.cidrs, prefix)
				ipCount++
			}
			sink.appendLogical(lr)
		}
		if 3+ipCount > MaxNativePlanLines {
			return nil, errors.New("route: too many IP rules for native plan")
		}
	}

	now := time.Now
	e := &Engine{
		mtu:          mtu,
		ttl:          time.Duration(ttl) * time.Second,
		ttlSeconds:   uint32(ttl),
		upstream:     upstream,
		defaultDest:  defaultDest,
		domainRules:  sink.domainRules,
		ipRules:      sink.ipRules,
		genericRules: sink.genericRules,
		dialer:       outbound.Dial,
		active:       make(map[net.Conn]struct{}),
		diag:         &diagnostics{},
	}
	minGenericOrder := -1
	for _, r := range e.genericRules {
		if minGenericOrder < 0 || r.order < minGenericOrder {
			minGenericOrder = r.order
		}
	}
	if textMode {
		planRules := e.ipRules
		if len(planRules) > MaxNativePlanLines-3 {
			planRules = planRules[:MaxNativePlanLines-3]
		}
		e.plan = buildNativePlan(mtu, planRules, minGenericOrder)
	} else {
		e.plan = buildNativePlan(mtu, e.ipRules, minGenericOrder)
	}
	e.buildIndexes()

	fake, err := newFakePool(e.ttl, now)
	if err != nil {
		return nil, err
	}
	e.fake = fake
	e.resolver = newDirectResolver(upstream, e.ttl, now)
	e.resolver.engine = e
	e.baseCtx, e.baseCancel = context.WithCancel(context.Background())
	return e, nil
}

func parseOutbound(obj map[string]jValue, index int) (outbound.Config, error) {
	var cfg outbound.Config
	readStr := func(key string) (string, error) {
		v, ok := obj[key]
		if !ok {
			return "", nil
		}
		return expectString(v, fmt.Sprintf("outbounds[%d].%s", index, key))
	}
	var err error
	if cfg.Name, err = readStr("name"); err != nil {
		return cfg, err
	}
	if cfg.Server, err = readStr("server"); err != nil {
		return cfg, err
	}
	if portV, ok := obj["port"]; ok {
		cfg.Port, err = expectInt(portV, fmt.Sprintf("outbounds[%d].port", index))
		if err != nil {
			return cfg, err
		}
	}
	if cfg.UUID, err = readStr("uuid"); err != nil {
		return cfg, err
	}
	if cfg.ServerName, err = readStr("serverName"); err != nil {
		return cfg, err
	}
	if cfg.PublicKey, err = readStr("publicKey"); err != nil {
		return cfg, err
	}
	if cfg.ShortID, err = readStr("shortId"); err != nil {
		return cfg, err
	}
	if cfg.Fingerprint, err = readStr("fingerprint"); err != nil {
		return cfg, err
	}
	if cfg.Flow, err = readStr("flow"); err != nil {
		return cfg, err
	}
	return cfg, nil
}

func validateUpstream(s string) (string, error) {
	host, portStr, err := net.SplitHostPort(s)
	if err != nil {
		return "", errors.New("route: dns.upstream must be a literal IP and port")
	}
	addr, err := netip.ParseAddr(host)
	if err != nil || addr.Zone() != "" {
		return "", errors.New("route: dns.upstream must be a literal IP and port")
	}
	if portStr == "" {
		return "", errors.New("route: dns.upstream must include a port")
	}
	for i := 0; i < len(portStr); i++ {
		if portStr[i] < '0' || portStr[i] > '9' {
			return "", errors.New("route: dns.upstream port is invalid")
		}
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port < 1 || port > 65535 {
		return "", errors.New("route: dns.upstream port is invalid")
	}
	return net.JoinHostPort(addr.String(), strconv.Itoa(port)), nil
}

func parseCanonicalPrefix(s string) (netip.Prefix, error) {
	p, err := netip.ParsePrefix(s)
	if err != nil {
		return netip.Prefix{}, err
	}
	if p.Addr().Zone() != "" || p.Masked() != p {
		return netip.Prefix{}, errors.New("route: non-canonical cidr")
	}
	return p, nil
}

func normalizeDomain(s string) (string, error) {
	if s == "" {
		return "", errors.New("route: empty domain")
	}
	s = strings.ToLower(s)
	s = strings.TrimSuffix(s, ".")
	if s == "" || len(s) > 253 {
		return "", errors.New("route: invalid domain")
	}
	if _, err := netip.ParseAddr(s); err == nil {
		return "", errors.New("route: domain must not be an IP literal")
	}
	labels := strings.Split(s, ".")
	for _, label := range labels {
		if len(label) == 0 || len(label) > 63 {
			return "", errors.New("route: invalid domain label")
		}
		for i := 0; i < len(label); i++ {
			c := label[i]
			if (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_' {
				continue
			}
			return "", errors.New("route: invalid domain character")
		}
	}
	return s, nil
}

func buildNativePlan(mtu int, rules []ipRule, minGenericOrder int) string {
	var b strings.Builder
	fmt.Fprintf(&b, "direct-v1 %d reject\n", mtu)
	fmt.Fprintf(&b, "any %s reject\n", fakeV4CIDR)
	fmt.Fprintf(&b, "any %s reject\n", fakeV6CIDR)
	for _, r := range rules {
		action := "reject"
		hiddenBefore := minGenericOrder >= 0 && minGenericOrder < r.order
		if r.dest.kind == actionDirect && !r.never && r.limit.unconditional() && !hiddenBefore {
			action = "direct"
		}
		// Conditional IP rules and generic port/network rules are handed back
		// to Go: "reject" in a v2 native plan means full-engine evaluation,
		// never an implicit direct.
		fmt.Fprintf(&b, "any %s %s\n", r.prefix.String(), action)
	}
	return b.String()
}

func randomPoolStart() uint32 {
	var buf [4]byte
	if _, err := rand.Read(buf[:]); err == nil {
		return binary.BigEndian.Uint32(buf[:]) % fakePoolSize
	}
	return uint32(time.Now().UnixNano()) % fakePoolSize
}
