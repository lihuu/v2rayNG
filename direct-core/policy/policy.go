// Package policy compiles the strict JSON description of the direct-core
// policy into the canonical line-oriented ASCII format consumed by the native
// C module.
//
// The exported Compile function has a gomobile-compatible signature. This
// package uses only the Go standard library.
package policy

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"strconv"
	"strings"
	"unicode/utf8"
)

const (
	// MaxRules is the maximum number of rules accepted by the compiler.
	MaxRules = 256

	// MinMTU and MaxMTU bound the accepted MTU value.
	MinMTU = 1280
	MaxMTU = 9000
)

// Compile validates a strict JSON policy document and returns its canonical
// line-oriented ASCII representation. Output always ends with a single LF per
// line, including the final line, and contains no blank lines.
func Compile(input string) (string, error) {
	if !utf8.ValidString(input) {
		return "", errors.New("policy: input is not valid UTF-8")
	}

	dec := json.NewDecoder(strings.NewReader(input))
	dec.UseNumber()

	tok, err := dec.Token()
	if err != nil {
		return "", fmt.Errorf("policy: invalid JSON: %w", err)
	}
	delim, ok := tok.(json.Delim)
	if !ok || delim != '{' {
		return "", errors.New("policy: root must be a JSON object")
	}

	var (
		seenVersion bool
		seenMTU     bool
		seenRules   bool
		seenDefault bool
		mtu         int
		defaultAct  string
		rules       []rule
	)

	for dec.More() {
		key, err := readKey(dec)
		if err != nil {
			return "", err
		}
		switch key {
		case "version":
			if seenVersion {
				return "", errors.New("policy: duplicate key \"version\"")
			}
			seenVersion = true
			v, err := readInteger(dec)
			if err != nil {
				return "", fmt.Errorf("policy: version: %w", err)
			}
			if v != 1 {
				return "", errors.New("policy: version must be 1")
			}
		case "mtu":
			if seenMTU {
				return "", errors.New("policy: duplicate key \"mtu\"")
			}
			seenMTU = true
			v, err := readInteger(dec)
			if err != nil {
				return "", fmt.Errorf("policy: mtu: %w", err)
			}
			if v < MinMTU || v > MaxMTU {
				return "", fmt.Errorf("policy: mtu must be between %d and %d", MinMTU, MaxMTU)
			}
			mtu = v
		case "rules":
			if seenRules {
				return "", errors.New("policy: duplicate key \"rules\"")
			}
			seenRules = true
			r, err := readRules(dec)
			if err != nil {
				return "", err
			}
			rules = r
		case "default":
			if seenDefault {
				return "", errors.New("policy: duplicate key \"default\"")
			}
			seenDefault = true
			s, err := readString(dec)
			if err != nil {
				return "", fmt.Errorf("policy: default: %w", err)
			}
			if s != "direct" && s != "reject" {
				return "", errors.New("policy: default must be direct or reject")
			}
			defaultAct = s
		default:
			return "", errors.New("policy: unknown field")
		}
	}

	end, err := dec.Token()
	if err != nil {
		return "", fmt.Errorf("policy: invalid JSON: %w", err)
	}
	if d, ok := end.(json.Delim); !ok || d != '}' {
		return "", errors.New("policy: malformed root object")
	}

	// Only trailing JSON whitespace may follow the root value.
	if _, err := dec.Token(); err == nil {
		return "", errors.New("policy: unexpected extra input")
	} else if !errors.Is(err, io.EOF) {
		return "", fmt.Errorf("policy: invalid trailing JSON: %w", err)
	}

	if !seenVersion {
		return "", errors.New("policy: missing required field \"version\"")
	}
	if !seenMTU {
		return "", errors.New("policy: missing required field \"mtu\"")
	}
	if !seenRules {
		return "", errors.New("policy: missing required field \"rules\"")
	}
	if !seenDefault {
		return "", errors.New("policy: missing required field \"default\"")
	}

	return format(mtu, defaultAct, rules), nil
}

type rule struct {
	cidr    string
	network string
	action  string
}

func readKey(dec *json.Decoder) (string, error) {
	tok, err := dec.Token()
	if err != nil {
		return "", fmt.Errorf("policy: invalid JSON: %w", err)
	}
	key, ok := tok.(string)
	if !ok {
		return "", errors.New("policy: object key must be a string")
	}
	return key, nil
}

func readString(dec *json.Decoder) (string, error) {
	tok, err := dec.Token()
	if err != nil {
		return "", fmt.Errorf("invalid JSON: %w", err)
	}
	s, ok := tok.(string)
	if !ok {
		return "", errors.New("expected string")
	}
	return s, nil
}

func readInteger(dec *json.Decoder) (int, error) {
	tok, err := dec.Token()
	if err != nil {
		return 0, fmt.Errorf("invalid JSON: %w", err)
	}
	num, ok := tok.(json.Number)
	if !ok {
		return 0, errors.New("expected integer")
	}
	raw := num.String()
	if !isCanonicalInteger(raw) {
		return 0, errors.New("expected integer")
	}
	v, err := strconv.Atoi(raw)
	if err != nil {
		return 0, errors.New("integer out of range")
	}
	return v, nil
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

func readRules(dec *json.Decoder) ([]rule, error) {
	tok, err := dec.Token()
	if err != nil {
		return nil, fmt.Errorf("policy: rules: invalid JSON: %w", err)
	}
	delim, ok := tok.(json.Delim)
	if !ok || delim != '[' {
		return nil, errors.New("policy: rules must be an array")
	}

	rules := make([]rule, 0)
	for dec.More() {
		if len(rules) >= MaxRules {
			return nil, fmt.Errorf("policy: too many rules (maximum %d)", MaxRules)
		}
		r, err := readRule(dec, len(rules))
		if err != nil {
			return nil, err
		}
		rules = append(rules, r)
	}

	end, err := dec.Token()
	if err != nil {
		return nil, fmt.Errorf("policy: rules: invalid JSON: %w", err)
	}
	if d, ok := end.(json.Delim); !ok || d != ']' {
		return nil, errors.New("policy: malformed rules array")
	}
	return rules, nil
}

func readRule(dec *json.Decoder, index int) (rule, error) {
	tok, err := dec.Token()
	if err != nil {
		return rule{}, fmt.Errorf("policy: rule[%d]: invalid JSON: %w", index, err)
	}
	delim, ok := tok.(json.Delim)
	if !ok || delim != '{' {
		return rule{}, fmt.Errorf("policy: rule[%d] must be an object", index)
	}

	var (
		seenCIDR    bool
		seenNetwork bool
		seenAction  bool
		r           rule
	)

	for dec.More() {
		key, err := readKey(dec)
		if err != nil {
			return rule{}, fmt.Errorf("policy: rule[%d]: %w", index, err)
		}
		switch key {
		case "cidr":
			if seenCIDR {
				return rule{}, fmt.Errorf("policy: rule[%d]: duplicate key \"cidr\"", index)
			}
			seenCIDR = true
			s, err := readString(dec)
			if err != nil {
				return rule{}, fmt.Errorf("policy: rule[%d]: cidr: %w", index, err)
			}
			canonical, err := parseCanonicalCIDR(s)
			if err != nil {
				return rule{}, fmt.Errorf("policy: rule[%d]: invalid cidr", index)
			}
			r.cidr = canonical
		case "network":
			if seenNetwork {
				return rule{}, fmt.Errorf("policy: rule[%d]: duplicate key \"network\"", index)
			}
			seenNetwork = true
			s, err := readString(dec)
			if err != nil {
				return rule{}, fmt.Errorf("policy: rule[%d]: network: %w", index, err)
			}
			if s != "tcp" && s != "udp" && s != "any" {
				return rule{}, fmt.Errorf("policy: rule[%d]: network must be tcp, udp, or any", index)
			}
			r.network = s
		case "action":
			if seenAction {
				return rule{}, fmt.Errorf("policy: rule[%d]: duplicate key \"action\"", index)
			}
			seenAction = true
			s, err := readString(dec)
			if err != nil {
				return rule{}, fmt.Errorf("policy: rule[%d]: action: %w", index, err)
			}
			if s != "direct" && s != "reject" {
				return rule{}, fmt.Errorf("policy: rule[%d]: action must be direct or reject", index)
			}
			r.action = s
		default:
			return rule{}, fmt.Errorf("policy: rule[%d]: unknown field", index)
		}
	}

	end, err := dec.Token()
	if err != nil {
		return rule{}, fmt.Errorf("policy: rule[%d]: invalid JSON: %w", index, err)
	}
	if d, ok := end.(json.Delim); !ok || d != '}' {
		return rule{}, fmt.Errorf("policy: rule[%d]: malformed object", index)
	}

	if !seenCIDR {
		return rule{}, fmt.Errorf("policy: rule[%d]: missing required field \"cidr\"", index)
	}
	if !seenNetwork {
		return rule{}, fmt.Errorf("policy: rule[%d]: missing required field \"network\"", index)
	}
	if !seenAction {
		return rule{}, fmt.Errorf("policy: rule[%d]: missing required field \"action\"", index)
	}
	return r, nil
}

func parseCanonicalCIDR(s string) (string, error) {
	if s == "" {
		return "", errors.New("empty cidr")
	}
	prefix, err := netip.ParsePrefix(s)
	if err != nil {
		return "", err
	}
	if prefix.Addr().Zone() != "" {
		return "", errors.New("zone not allowed")
	}
	if prefix.Addr().Is4In6() {
		return "", errors.New("IPv4-mapped IPv6 not allowed")
	}
	if prefix != prefix.Masked() {
		return "", errors.New("host bits set")
	}
	if prefix.String() != s {
		return "", errors.New("non-canonical CIDR")
	}
	return prefix.String(), nil
}

func format(mtu int, defaultAction string, rules []rule) string {
	var b strings.Builder
	// Header plus one line per rule. Every line, including the last, ends in LF.
	b.Grow(32 + len(rules)*48)
	fmt.Fprintf(&b, "direct-v1 %d %s\n", mtu, defaultAction)
	for _, r := range rules {
		b.WriteString(r.network)
		b.WriteByte(' ')
		b.WriteString(r.cidr)
		b.WriteByte(' ')
		b.WriteString(r.action)
		b.WriteByte('\n')
	}
	return b.String()
}
