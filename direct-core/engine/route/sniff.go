package route

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"net"
	"net/http"
	"strings"
	"time"
)

// sniffTCP observes only the initial bounded client bytes. It never writes to
// the peer or alters the dial destination. The caller MUST use replay, even
// when domain is empty. Call before starting any relay or setting other read
// deadlines; the temporary sniff deadline is removed on return.
func sniffTCP(ctx context.Context, conn net.Conn, timeout time.Duration, maxBytes int) (domain string, replay net.Conn) {
	if timeout <= 0 || maxBytes <= 0 || ctx.Err() != nil {
		return "", conn
	}
	if maxBytes > 64*1024 {
		maxBytes = 64 * 1024
	}
	deadline := time.Now().Add(timeout)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	if err := conn.SetReadDeadline(deadline); err != nil {
		return "", conn
	}
	cancelled := make(chan struct{})
	stop := context.AfterFunc(ctx, func() {
		_ = conn.SetReadDeadline(time.Now())
		close(cancelled)
	})
	defer func() {
		if !stop() {
			<-cancelled
		}
		_ = conn.SetReadDeadline(time.Time{})
	}()

	data := make([]byte, 0, maxBytes)
	chunk := make([]byte, min(maxBytes, 4096))
	defer func() {
		if len(data) != 0 {
			c := &sniffReplayConn{Conn: conn, reader: io.MultiReader(bytes.NewReader(data), conn)}
			replay = c
			if cw, ok := conn.(interface{ CloseWrite() error }); ok {
				replay = &sniffReplayCloseWriter{sniffReplayConn: c, closeWriter: cw}
			}
		} else {
			replay = conn
		}
	}()

	for len(data) < maxBytes {
		n, err := conn.Read(chunk[:min(len(chunk), maxBytes-len(data))])
		data = append(data, chunk[:n]...)
		if len(data) != 0 {
			name, complete := sniffPrefix(data, maxBytes)
			if complete {
				return name, conn
			}
		}
		if err != nil || n == 0 || ctx.Err() != nil {
			break
		}
	}
	return "", conn
}

type sniffReplayConn struct {
	net.Conn
	reader io.Reader
}

func (c *sniffReplayConn) Read(p []byte) (int, error) { return c.reader.Read(p) }

// Preserve the exact optional half-close capability of the original socket.
type sniffReplayCloseWriter struct {
	*sniffReplayConn
	closeWriter
}

func sniffPrefix(data []byte, maxBytes int) (domain string, complete bool) {
	if data[0] == 22 {
		return sniffTLSRecords(data, maxBytes)
	}
	// Only HTTP/1.x requests beginning with known methods are candidates.
	methods := []string{"GET ", "HEAD ", "POST ", "PUT ", "DELETE ", "OPTIONS ", "PATCH ", "CONNECT ", "TRACE "}
	candidate := false
	for _, method := range methods {
		if bytes.HasPrefix(data, []byte(method)) || bytes.HasPrefix([]byte(method), data) {
			candidate = true
			break
		}
	}
	if !candidate {
		return "", true
	}
	end := bytes.Index(data, []byte("\r\n\r\n"))
	if end < 0 {
		return "", false
	}
	req, err := http.ReadRequest(bufio.NewReader(bytes.NewReader(data[:end+4])))
	if err != nil || req.ProtoMajor != 1 {
		return "", true
	}
	// ReadRequest checks duplicate Host headers and uses the request authority
	// for absolute-form and CONNECT requests. No body is read.
	host := req.Host
	if h, _, err := net.SplitHostPort(host); err == nil {
		host = h
	}
	domain, _ = normalizeDomain(strings.TrimSpace(host))
	return domain, true
}

// sniffTLSRecords reassembles the first TLS handshake across complete records.
// TCP segmentation and TLS-level handshake fragmentation are independent.
func sniffTLSRecords(data []byte, maxBytes int) (domain string, complete bool) {
	msg := make([]byte, 0, len(data))
	for len(data) >= 5 {
		if data[0] != 22 || data[1] != 3 || data[2] > 4 {
			return "", true
		}
		n := int(binary.BigEndian.Uint16(data[3:5]))
		if n == 0 || n > 16384 || n+5 > maxBytes {
			return "", true
		}
		if len(data) < 5+n {
			return "", false
		}
		msg = append(msg, data[5:5+n]...)
		data = data[5+n:]
		if len(msg) < 4 {
			continue
		}
		if msg[0] != 1 {
			return "", true
		}
		length := int(msg[1])<<16 | int(msg[2])<<8 | int(msg[3])
		if length+4 > maxBytes || length < 34 {
			return "", true
		}
		if len(msg) >= length+4 {
			return sniffClientHello(msg[4 : 4+length]), true
		}
	}
	return "", false
}

// sniffTakeVector bounds-checks TLS length-prefixed fields.
func sniffTakeVector(data *[]byte, nbytes int) ([]byte, bool) {
	if len(*data) < nbytes {
		return nil, false
	}
	n := int((*data)[0])
	if nbytes == 2 {
		n = int(binary.BigEndian.Uint16(*data))
	}
	*data = (*data)[nbytes:]
	if n > len(*data) {
		return nil, false
	}
	part := (*data)[:n]
	*data = (*data)[n:]
	return part, true
}

func sniffClientHello(msg []byte) string {
	if len(msg) < 34 || msg[0] != 3 {
		return ""
	}
	msg = msg[34:] // legacy_version + random
	session, ok := sniffTakeVector(&msg, 1)
	if !ok || len(session) > 32 {
		return ""
	}
	ciphers, ok := sniffTakeVector(&msg, 2)
	if !ok || len(ciphers) == 0 || len(ciphers)%2 != 0 {
		return ""
	}
	compression, ok := sniffTakeVector(&msg, 1)
	if !ok || len(compression) == 0 {
		return ""
	}
	exts, ok := sniffTakeVector(&msg, 2)
	if !ok || len(msg) != 0 {
		return ""
	}
	var name string
	seenSNI := false
	for len(exts) != 0 {
		if len(exts) < 4 {
			return ""
		}
		typ := binary.BigEndian.Uint16(exts)
		exts = exts[2:]
		ext, ok := sniffTakeVector(&exts, 2)
		if !ok {
			return ""
		}
		if typ != 0 {
			continue
		}
		if seenSNI {
			return ""
		}
		seenSNI = true
		list, ok := sniffTakeVector(&ext, 2)
		if !ok || len(ext) != 0 || len(list) == 0 {
			return ""
		}
		seenHost := false
		for len(list) != 0 {
			kind := list[0]
			list = list[1:]
			host, ok := sniffTakeVector(&list, 2)
			if !ok || len(host) == 0 {
				return ""
			}
			if kind == 0 {
				if seenHost {
					return ""
				}
				seenHost = true
				name, _ = normalizeDomain(string(host))
			}
		}
	}
	return name
}
