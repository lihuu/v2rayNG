# direct-core policy compiler

Standard-library Go implementation of the strict Direct policy compiler from
`docs/direct-core-spec.md`.

- `policy.Compile(string) (string, error)` is the gomobile-compatible entry point.
- `cmd/direct-policy` reads strict JSON from stdin and writes canonical ASCII
  policy output to stdout. It takes no arguments, does not access files, and
  does not echo input on errors.
- `examples/` contains valid sample inputs using only documentation networks.

Build and test from this directory:

```sh
go test ./...
go test -race ./...
go run ./cmd/direct-policy < examples/basic.json
```

The compiler accepts only `version=1`, `mtu` 1280..9000, an ordered `rules`
array of at most 256 entries, and a required `default` of `direct` or `reject`.
Each rule requires canonical `cidr`, `network` (`tcp`, `udp`, `any`), and
`action` (`direct`, `reject`). Unknown, missing, null, duplicate, invalid,
non-canonical CIDR, case-mismatched, and extra inputs are rejected. Output is
ASCII with one trailing LF per line and preserves rule order.
