package main

/*
#include <stddef.h>
*/
import "C"

import (
	"unsafe"

	"v2raynew/engine/bridge"
	"v2raynew/engine/route"
)

func newRouteEngine(config string) (bridge.RouteEngine, error) {
	return route.New(config)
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

func main() {}
