/* Private descriptor handoff. Only the control thread enters Go. HEV's small
 * coroutine stacks must never become cgo callback stacks. */
#include "direct_relay.h"

#include <dlfcn.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdatomic.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

typedef int (*EngineStart) (int, const char *, char *, int);
typedef void (*EngineStop) (void);
typedef int (*EnginePrepareReload) (int);
typedef void (*EngineSetDiagnostics) (int);
typedef int (*EngineGetDiagnostics) (char *, int);
typedef int (*EnginePreflight) (const char *, char *, int);
typedef int (*EngineExplain) (const char *, const char *, const char *, int,
                              char *, int);

/* Written under g_op_lock before worker creation and after pthread_join only.
 * A Go shared runtime must not be unloaded between tunnel sessions. */
static int control = -1;
static EngineStart engine_start;
static EngineStop engine_stop;
static EnginePrepareReload engine_prepare_reload;
static EngineSetDiagnostics engine_set_diagnostics;
static EngineGetDiagnostics engine_get_diagnostics;
static EnginePreflight engine_preflight;
static EngineExplain engine_explain;
static atomic_int diagnostics_enabled;
static pthread_mutex_t g_load_lock = PTHREAD_MUTEX_INITIALIZER;
static void *library_handle;

static int
load_engine (void)
{
    pthread_mutex_lock (&g_load_lock);
    if (!library_handle) {
#ifdef __APPLE__
        library_handle =
            dlopen ("@loader_path/libdcengine.dylib", RTLD_NOW | RTLD_LOCAL);
#else
        library_handle =
            dlopen ("libdcengine.so", RTLD_NOW | RTLD_LOCAL);
#endif
    }
    if (!library_handle) {
        pthread_mutex_unlock (&g_load_lock);
        return -1;
    }
    if (!engine_start)
        engine_start = (EngineStart)dlsym (library_handle, "DCEStart");
    if (!engine_stop)
        engine_stop = (EngineStop)dlsym (library_handle, "DCEStop");
    if (!engine_prepare_reload)
        engine_prepare_reload = (EnginePrepareReload)dlsym (library_handle, "DCEPrepareReload");
    if (!engine_set_diagnostics)
        engine_set_diagnostics = (EngineSetDiagnostics)dlsym (
            library_handle, "DCESetDiagnosticsEnabled");
    if (!engine_get_diagnostics)
        engine_get_diagnostics =
            (EngineGetDiagnostics)dlsym (library_handle, "DCEGetDiagnostics");
    if (!engine_preflight)
        engine_preflight =
            (EnginePreflight)dlsym (library_handle, "DCEPreflight");
    if (!engine_explain)
        engine_explain = (EngineExplain)dlsym (library_handle, "DCEExplain");
    if (engine_set_diagnostics)
        engine_set_diagnostics (
            atomic_load_explicit (&diagnostics_enabled, memory_order_acquire));
    int ok = engine_start && engine_stop;
    pthread_mutex_unlock (&g_load_lock);
    return ok ? 0 : -1;
}

static int
make_pair (int type, int fds[2])
{
#ifdef SOCK_CLOEXEC
    return socketpair (AF_UNIX, type | SOCK_CLOEXEC, 0, fds);
#else
    if (socketpair (AF_UNIX, type, 0, fds))
        return -1;
    if (fcntl (fds[0], F_SETFD, FD_CLOEXEC) ||
        fcntl (fds[1], F_SETFD, FD_CLOEXEC)) {
        close (fds[0]);
        close (fds[1]);
        return -1;
    }
    return 0;
#endif
}

int
direct_relay_begin (const char *json, char *plan, int capacity)
{
    int fds[2];

    if (control >= 0 || load_engine () || make_pair (SOCK_DGRAM, fds))
        return -1;
    /* DCEStart consumes fds[1] on success and failure. */
    if (engine_start (fds[1], json, plan, capacity)) {
        close (fds[0]);
        return -2;
    }
    control = fds[0];
    return 0;
}

void
direct_relay_end (void)
{
    if (control < 0)
        return;
    close (control);
    control = -1;
    engine_stop ();
}

int
direct_relay_prepare_reload (int enabled)
{
    if (load_engine () || !engine_prepare_reload)
        return -1;
    return engine_prepare_reload (enabled);
}

int
direct_relay_active (void)
{
    return control >= 0;
}

void
direct_relay_diagnostics_set (int enabled)
{
    atomic_store_explicit (&diagnostics_enabled, enabled ? 1 : 0,
                           memory_order_release);
    if (engine_set_diagnostics)
        engine_set_diagnostics (enabled ? 1 : 0);
}

int
direct_relay_diagnostics_get (char *buf, int capacity)
{
    if (!atomic_load_explicit (&diagnostics_enabled, memory_order_acquire) ||
        !engine_get_diagnostics || !buf || capacity <= 0)
        return -1;
    return engine_get_diagnostics (buf, capacity);
}

int
direct_relay_preflight (const char *json, char *out, int capacity)
{
    if (!json || !out || capacity <= 0 || load_engine ())
        return -1;
    if (!engine_preflight)
        return -1;
    return engine_preflight (json, out, capacity);
}

int
direct_relay_explain (const char *json, const char *host, const char *network,
                      int port, char *out, int capacity)
{
    if (!json || !host || !network || !out || capacity <= 0 ||
        load_engine ())
        return -1;
    if (!engine_explain)
        return -1;
    return engine_explain (json, host, network, port, out, capacity);
}

int
direct_relay_open (int udp, int family, const void *ip, uint16_t port)
{
    int fds[2];
    unsigned char header[20] = { udp ? 17 : 6, family, port >> 8, port & 255 };
    struct iovec iov = { header, sizeof (header) };
    union {
        struct cmsghdr align;
        unsigned char bytes[CMSG_SPACE (sizeof (int))];
    } ancillary;
    struct msghdr msg;
    struct cmsghdr *cm;
    int flags = MSG_DONTWAIT;

    if (control < 0 || !port || (family != 4 && family != 6) ||
        make_pair (udp ? SOCK_DGRAM : SOCK_STREAM, fds))
        return -1;
    if (fcntl (fds[0], F_SETFL, O_NONBLOCK) < 0)
        goto fail;
#ifdef SO_NOSIGPIPE
    int yes = 1;
    if (setsockopt (fds[0], SOL_SOCKET, SO_NOSIGPIPE, &yes, sizeof (yes)))
        goto fail;
#endif
#ifdef MSG_NOSIGNAL
    flags |= MSG_NOSIGNAL;
#endif
    memcpy (header + 4, ip, family == 4 ? 4 : 16);
    memset (&msg, 0, sizeof (msg));
    memset (&ancillary, 0, sizeof (ancillary));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = ancillary.bytes;
    msg.msg_controllen = sizeof (ancillary.bytes);
    cm = CMSG_FIRSTHDR (&msg);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN (sizeof (int));
    memcpy (CMSG_DATA (cm), &fds[1], sizeof (int));
    if (sendmsg (control, &msg, flags) != sizeof (header))
        goto fail;
    close (fds[1]);
    return fds[0];
fail:
    close (fds[0]);
    close (fds[1]);
    return -1;
}
