// Command direct-policy reads a strict JSON policy from standard input and
// writes the compiled canonical ASCII policy to standard output. It never
// reads or writes files and never echoes its input.
package main

import (
	"fmt"
	"io"
	"os"

	"v2rayng/direct-core/policy"
)

func run(stdin io.Reader, stdout, stderr io.Writer) int {
	input, err := io.ReadAll(stdin)
	if err != nil {
		fmt.Fprintln(stderr, "direct-policy: failed to read standard input")
		return 1
	}
	output, err := policy.Compile(string(input))
	if err != nil {
		fmt.Fprintln(stderr, "direct-policy: invalid policy")
		return 1
	}
	if _, err := io.WriteString(stdout, output); err != nil {
		fmt.Fprintln(stderr, "direct-policy: failed to write standard output")
		return 1
	}
	return 0
}

func main() {
	if len(os.Args) != 1 {
		fmt.Fprintln(os.Stderr, "direct-policy: expected JSON on standard input and no arguments")
		os.Exit(2)
	}
	os.Exit(run(os.Stdin, os.Stdout, os.Stderr))
}
