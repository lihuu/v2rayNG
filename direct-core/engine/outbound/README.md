# outbound

VLESS + REALITY production client for one fixed target per connection.

## Contract

- `Config` fields and JSON names: `Name`/`name`, `Server`/`server`, `Port`/`port`,
  `UUID`/`uuid`, `ServerName`/`serverName`, `PublicKey`/`publicKey`,
  `ShortID`/`shortId`, `Fingerprint`/`fingerprint`, `Flow`/`flow`.
- `Config.Validate` requires a literal IP server, a domain `serverName`, a canonical
  UUID, an unpadded base64url X25519 public key, hex `shortId` of 0-8 bytes,
  `flow` empty or `xtls-rprx-vision`, and a supported uTLS fingerprint (`""`
  defaults to `chrome`). `direct` and `reject` are reserved names. Errors do not
  include key material or input values.
- `Dial(ctx, cfg, network, target)` accepts `tcp` or `udp`. `target` is
  `host:port` (use `net.JoinHostPort`). Domains are encoded into the VLESS target
  unchanged and are not resolved locally.
- TCP opens a VLESS TCP stream. `flow="xtls-rprx-vision"` uses VLESS Vision;
  `flow=""` uses bare VLESS + REALITY. UDP uses VLESS XUDP (command mux) with a
  fixed destination and one datagram per `Read`/`Write`. Vision + UDP/443 is
  rejected explicitly, matching Xray compatibility limits.
- TCP connect, REALITY/uTLS handshake and initial VLESS request share a bounded
  handshake timeout (`HandshakeTimeout`, also bounded by `ctx`). Failures close
  the socket. Returned connections serialize concurrent reads and writes.
- `ClassifyError(err)` maps failures to fixed categories (`config`, `target`,
  `vision_udp443`, `unsupported_build`, `network`, `tls`, `vless`, `timeout`,
  `cancelled`, `other`) for privacy-safe aggregate diagnostics and never returns
  endpoint or credential text.

## Dependencies and build tags

- `github.com/sagernet/sing-box/common/tls` + `option` for REALITY client and
  server verification (uses `github.com/metacubex/utls` through sing-box).
- `github.com/sagernet/sing-vmess/vless` for VLESS encoding, Vision and XUDP.
- Build with `-tags with_utls`. This is required by both sing-box REALITY and
  sing-vmess `vision_utls.go`; the latter is how Vision recognizes the uTLS
  connection. Without the tag the package compiles, `Validate` works, and `Dial`
  returns `ErrUnsupportedBuild`. `direct-core/engine/android.sh` already passes
  `-tags with_utls`.
- No full Xray or sing-box core is started. Go module is `v2raynew/engine` with
  locked sums in `go.mod`/`go.sum`.

## Local verification

Tests start a real loopback VLESS + REALITY server built from the same protocol
libraries with freshly generated X25519 keys, a local fallback TLS endpoint, and
in-process handlers. They verify domain targets, Vision and bare REALITY TCP,
both directions including server-first data, XUDP for both flows, concurrent
calls, invalid parameters, wrong UUID/public key/shortId, and handshake timeout.
No external network, adb, emulator or real proxy is used.

```sh
cd direct-core/engine
CGO_ENABLED=0 go test -mod=readonly -tags with_utls -race ./outbound
go vet -mod=readonly -tags with_utls ./outbound
CGO_ENABLED=0 go test -mod=readonly ./outbound
go build -mod=readonly -tags with_utls ./...
```

Limitations: only VLESS + REALITY with optional Vision and XUDP, single target per
connection; no plaintext fallback, no insecure verification mode, no other
transports or flows, and no logging of secrets. Android device behavior is not
claimed; validation is host loopback plus Go build checks.
