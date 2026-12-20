#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "direct_core.h"
#include "direct_runtime.h"

int main (int argc, char **argv)
{
    char err[256] = { 0 };
    char config[65536];
    if (argc != 2 || !fgets (config, sizeof (config), stdin))
        return 1;
    int fd = atoi (argv[1]);
    signal (SIGPIPE, SIG_IGN);
    direct_core_set_diagnostics_enabled (1);
    if (!direct_core_start_engine (config, fd, err, sizeof (err)))
        return 2;
    if (direct_guard_mark_excluded (fd) ||
        !direct_core_start_engine ("{}", fd, err, sizeof (err)))
        return 3;
    for (int i = 0; i < 2; ++i) {
        if (direct_core_start_engine (config, fd, err, sizeof (err))) {
            fprintf (stderr, "v2 start failed: %s\n", err);
            return 4;
        }
        if (!direct_core_start_engine (config, fd, err, sizeof (err)))
            return 5;
        puts ("ready");
        fflush (stdout);
        getchar ();
        {
            char diag[4096];
            if (direct_core_get_diagnostics (diag, sizeof (diag)) != 0)
                return 7;
            if (diag[0]) {
                printf ("diag %s\n", diag);
                fflush (stdout);
            }
        }
        if (direct_core_stop () || direct_core_is_running () || fcntl (fd, F_GETFD) < 0)
            return 6;
    }
    direct_guard_clear_excluded (fd);
    return 0;
}
