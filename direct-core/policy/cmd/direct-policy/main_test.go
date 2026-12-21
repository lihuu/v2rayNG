package main

import (
	"bytes"
	"errors"
	"strings"
	"testing"
)

type failingReader struct{}

func (failingReader) Read([]byte) (int, error) {
	return 0, errors.New("read boom")
}

func TestRunValidStdinToStdout(t *testing.T) {
	input := `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"direct"}],"default":"reject"}`
	var stdout, stderr bytes.Buffer
	code := run(strings.NewReader(input), &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %q", code, stderr.String())
	}
	want := "direct-v1 1500 reject\ntcp 192.0.2.0/24 direct\n"
	if stdout.String() != want {
		t.Fatalf("stdout = %q, want %q", stdout.String(), want)
	}
	if stderr.Len() != 0 {
		t.Fatalf("stderr = %q, want empty", stderr.String())
	}
}

func TestRunInvalidDoesNotWriteStdoutOrEchoInput(t *testing.T) {
	secret := "DO_NOT_ECHO_THIS_TOKEN"
	input := `{"version":1,"mtu":1500,"rules":[],"default":"` + secret + `"}`
	var stdout, stderr bytes.Buffer
	code := run(strings.NewReader(input), &stdout, &stderr)
	if code == 0 {
		t.Fatal("exit code = 0, want non-zero")
	}
	if stdout.Len() != 0 {
		t.Fatalf("stdout = %q, want empty", stdout.String())
	}
	if stderr.Len() == 0 {
		t.Fatal("stderr is empty, want error message")
	}
	if strings.Contains(stderr.String(), secret) {
		t.Fatalf("stderr echoed input secret: %q", stderr.String())
	}
}

func TestRunReadFailure(t *testing.T) {
	var stdout, stderr bytes.Buffer
	code := run(failingReader{}, &stdout, &stderr)
	if code == 0 {
		t.Fatal("exit code = 0, want non-zero")
	}
	if stdout.Len() != 0 || stderr.Len() == 0 {
		t.Fatalf("stdout = %q, stderr = %q", stdout.String(), stderr.String())
	}
}
