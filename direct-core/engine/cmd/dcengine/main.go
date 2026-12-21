package main

/*
#include <stddef.h>
*/
import "C"

import (
	"sync"
	"unsafe"

	"v2raynew/engine/bridge"
	"v2raynew/engine/route"
)

var handoverMu sync.Mutex
var pendingHandover route.FakeIPHandOver

func newRouteEngine(config string) (bridge.RouteEngine, error) {
	handoverMu.Lock()
	state := pendingHandover
	pendingHandover = route.FakeIPHandOver{}
	handoverMu.Unlock()
	e, err := route.New(config)
	if err == nil {
		e.AdoptFakeIPHandover(state)
	}
	return e, err
}

// DCEPrepareReload captures the current session's FakeIP map just before a
// controlled stop/start. Disable always discards unconsumed state.
//
//export DCEPrepareReload
func DCEPrepareReload(enabled C.int) C.int {
	var state route.FakeIPHandOver
	if enabled != 0 {
		e, ok := active.ActiveEngine().(*route.Engine)
		if !ok {
			return 1
		}
		state = e.CaptureFakeIPHandover()
	}
	handoverMu.Lock()
	pendingHandover = state
	handoverMu.Unlock()
	return 0
}

var active = bridge.New(newRouteEngine, bridge.Options{})

// DCEStart starts the direct-core Go engine. fd is the Go end of the C-created
// AF_UNIX SOCK_DGRAM control socketpair. Go always closes the original fd, on
// success and failure. plan receives a NUL-terminated direct-v1 NativePlan
// within capacity bytes. It returns 0 on success and nonzero on failure.
//
//export DCEStart
func DCEStart(fd C.int, config *C.char, plan *C.char, capacity C.int) C.int {
	if config == nil || plan == nil || capacity <= 0 {
		bridge.CloseFD(int(fd))
		return 1
	}
	planText, err := active.Start(int(fd), C.GoString(config), int(capacity))
	if err != nil {
		return 1
	}
	dst := unsafe.Slice((*byte)(unsafe.Pointer(plan)), int(capacity))
	copy(dst, planText)
	dst[len(planText)] = 0
	return 0
}

// DCEStop cancels and closes the running engine and waits for cleanup.
//
//export DCEStop
func DCEStop() {
	active.Stop()
}

// DCESetDiagnosticsEnabled toggles aggregate diagnostics. Defaults to false.
//
//export DCESetDiagnosticsEnabled
func DCESetDiagnosticsEnabled(enabled C.int) {
	on := enabled != 0
	active.SetDiagnosticsEnabled(on)
	route.SetDiagnosticsEnabled(on)
}

// DCEGetDiagnostics writes a NUL-terminated privacy-safe key=value snapshot
// into buf. It returns 0 on success and nonzero on invalid buffer/capacity.
//
//export DCEGetDiagnostics
func DCEGetDiagnostics(buf *C.char, capacity C.int) C.int {
	if buf == nil || capacity <= 0 {
		return 1
	}
	text := active.Diagnostics()
	if len(text)+1 > int(capacity) {
		return 2
	}
	dst := unsafe.Slice((*byte)(unsafe.Pointer(buf)), int(capacity))
	copy(dst, text)
	dst[len(text)] = 0
	return 0
}

func writeCResult(out *C.char, capacity C.int, text string) C.int {
	if out == nil || capacity <= 0 {
		return 1
	}
	if len(text)+1 > int(capacity) {
		return 2
	}
	dst := unsafe.Slice((*byte)(unsafe.Pointer(out)), int(capacity))
	copy(dst, text)
	dst[len(text)] = 0
	return 0
}

// DCEPreflight validates rules and policy symbols without a TUN, network
// resolution, dialing or touching the active engine. It writes a JSON result
// (including structured errors) into out.
//
//export DCEPreflight
func DCEPreflight(config *C.char, out *C.char, capacity C.int) C.int {
	if config == nil || out == nil || capacity <= 0 {
		return 1
	}
	return writeCResult(out, capacity, route.PreflightJSON(C.GoString(config)))
}

// DCEExplain predicts the routing decision using the same compiled winner as
// live connections. It has no TUN, dial or active-engine side effects and
// writes a JSON result into out.
//
//export DCEExplain
func DCEExplain(config *C.char, host *C.char, network *C.char, port C.int, out *C.char, capacity C.int) C.int {
	if config == nil || host == nil || network == nil || out == nil || capacity <= 0 {
		return 1
	}
	return writeCResult(out, capacity,
		route.ExplainJSON(C.GoString(config), C.GoString(host), C.GoString(network), int(port)))
}

func main() {}
