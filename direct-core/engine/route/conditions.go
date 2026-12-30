package route

import (
	"errors"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
)

type portRange struct {
	lo uint16
	hi uint16
}

type portSet struct {
	ranges []portRange
}

func parsePortNumber(s string) (uint16, error) {
	if s == "" || len(s) > 16 {
		return 0, errors.New("invalid port")
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return 0, errors.New("invalid port")
		}
	}
	n, err := strconv.ParseUint(s, 10, 16)
	if err != nil {
		return 0, errors.New("invalid port")
	}
	return uint16(n), nil
}

func parsePortList(raw string) (*portSet, error) {
	if raw == "" {
		return nil, errors.New("invalid port list")
	}
	parts := strings.Split(raw, ",")
	ranges := make([]portRange, 0, len(parts))
	for _, part := range parts {
		item := strings.TrimSpace(part)
		if item == "" {
			return nil, errors.New("invalid port list")
		}
		dashes := strings.Count(item, "-")
		switch dashes {
		case 0:
			port, err := parsePortNumber(item)
			if err != nil {
				return nil, errors.New("invalid port list")
			}
			ranges = append(ranges, portRange{lo: port, hi: port})
		case 1:
			bounds := strings.SplitN(item, "-", 2)
			lo, err := parsePortNumber(strings.TrimSpace(bounds[0]))
			if err != nil {
				return nil, errors.New("invalid port list")
			}
			hi, err := parsePortNumber(strings.TrimSpace(bounds[1]))
			if err != nil || lo > hi {
				return nil, errors.New("invalid port list")
			}
			ranges = append(ranges, portRange{lo: lo, hi: hi})
		default:
			return nil, errors.New("invalid port list")
		}
	}
	return &portSet{ranges: ranges}, nil
}

func (p *portSet) matches(port int) bool {
	if p == nil {
		return true
	}
	if port < 0 || port > 65535 {
		return false
	}
	v := uint16(port)
	for _, r := range p.ranges {
		if v >= r.lo && v <= r.hi {
			return true
		}
	}
	return false
}

type networkMask uint8

const (
	networkTCP networkMask = 1 << iota
	networkUDP
)

func parseNetworkMask(raw string) (networkMask, error) {
	if raw == "" {
		return 0, errors.New("invalid network")
	}
	var mask networkMask
	for _, part := range strings.Split(raw, ",") {
		item := strings.ToLower(strings.TrimSpace(part))
		switch item {
		case "tcp":
			mask |= networkTCP
		case "udp":
			mask |= networkUDP
		default:
			return 0, errors.New("invalid network")
		}
	}
	if mask == 0 {
		return 0, errors.New("invalid network")
	}
	return mask, nil
}

type matchLimit struct {
	ports   *portSet
	network networkMask
}

func (l matchLimit) unconditional() bool {
	return l.ports == nil && l.network == 0
}

func (l matchLimit) matches(network string, port int) bool {
	if network == "" {
		// DNS domain classification and package-level matching have no
		// connection network/port context, so only unconditional rules apply.
		return l.unconditional()
	}
	if l.network != 0 {
		switch network {
		case "tcp":
			if l.network&networkTCP == 0 {
				return false
			}
		case "udp":
			if l.network&networkUDP == 0 {
				return false
			}
		default:
			return false
		}
	}
	if l.ports != nil {
		if port < 1 || port > 65535 || !l.ports.matches(port) {
			return false
		}
	}
	return true
}

type domainMatcher struct {
	suffix  bool
	keyword bool
	value   string
	re      *regexp.Regexp
}

type logicalRule struct {
	order   int
	dest    destination
	domains []domainMatcher
	cidrs   []netip.Prefix
	limit   matchLimit
	source  ruleSource
}

// ruleSink builds immutable lookup indexes directly instead of holding an
// expanded copy of all rules and rebuilding it into another representation.
// Destinations are interned by complete value, including policy alias, so a
// large set shares one immutable outbound/config rather than copying it.
type ruleSink struct {
	destinations  map[destination]*destination
	domainExact   map[string][]orderedRule
	domainSuffix  map[string][]orderedRule
	domainOther   []domainRule
	ipV4          map[netip.Prefix][]orderedRule
	ipV6          map[netip.Prefix][]orderedRule
	nativeIPRules []ipRule
	genericRules  []genericRule
}

func (s *ruleSink) internDestination(d destination) *destination {
	if s.destinations == nil {
		s.destinations = make(map[destination]*destination)
	}
	if shared := s.destinations[d]; shared != nil {
		return shared
	}
	s.destinations[d] = &d
	return &d
}

// appendLogical preserves first-match order, source positions, and the native
// handoff entry for rules requiring both a domain and an IP selector.
func (s *ruleSink) appendLogical(lr logicalRule) {
	dest := s.internDestination(lr.dest)
	indexed := orderedRule{order: lr.order, dest: dest, limit: lr.limit, source: lr.source}
	if len(lr.domains) == 0 && len(lr.cidrs) == 0 {
		s.genericRules = append(s.genericRules, genericRule{order: lr.order, dest: dest, limit: lr.limit, source: lr.source})
		return
	}
	both := len(lr.domains) > 0 && len(lr.cidrs) > 0
	if !both {
		for _, dm := range lr.domains {
			switch {
			case dm.re != nil || dm.keyword:
				s.domainOther = append(s.domainOther, domainRule{suffix: dm.suffix, keyword: dm.keyword, value: dm.value, re: dm.re, dest: dest, order: lr.order, limit: lr.limit, source: lr.source})
			case dm.suffix:
				if s.domainSuffix == nil {
					s.domainSuffix = make(map[string][]orderedRule)
				}
				addStringRule(s.domainSuffix, dm.value, indexed)
			default:
				if s.domainExact == nil {
					s.domainExact = make(map[string][]orderedRule)
				}
				addStringRule(s.domainExact, dm.value, indexed)
			}
		}
	}
	for _, prefix := range lr.cidrs {
		// Native plan is capped independently; every later usable IP rule is
		// still present in the Go lookup index.
		if len(s.nativeIPRules) < MaxNativePlanLines-3 {
			s.nativeIPRules = append(s.nativeIPRules, ipRule{prefix: prefix, dest: dest, order: lr.order, limit: lr.limit, never: both, source: lr.source})
		}
		if both {
			continue
		}
		if prefix.Addr().Is4() {
			if s.ipV4 == nil {
				s.ipV4 = make(map[netip.Prefix][]orderedRule)
			}
			addPrefixRule(s.ipV4, prefix, indexed)
		} else {
			if s.ipV6 == nil {
				s.ipV6 = make(map[netip.Prefix][]orderedRule)
			}
			addPrefixRule(s.ipV6, prefix, indexed)
		}
	}
}
