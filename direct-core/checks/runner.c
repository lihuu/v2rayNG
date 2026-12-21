#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "direct_core.h"
#include "direct_runtime.h"

int
main (int argc, char **argv)
{
    char err[256];
    int tun;
    DirectCounters stats;

    if (argc != 4)
        return 2;
    tun = atoi (argv[1]);
    if (direct_guard_mark_excluded (tun) < 0)
        return 3;
    if (direct_core_start (argv[2], strlen (argv[2]), tun, err, sizeof (err))) {
        fprintf (stderr, "%s\n", err);
        return 4;
    }
    puts ("ready");
    fflush (stdout);
    getchar ();
    direct_runtime_counters_get (&stats);
    if (direct_core_stop () || direct_core_is_running () || fcntl (tun, F_GETFD) < 0)
        return 5;
    direct_guard_clear_excluded (tun);
    if (!strcmp (argv[3], "reject"))
        return stats.tcp_reject < 2 || stats.udp_reject < 2 ||
               stats.tcp_direct || stats.udp_direct;
    return stats.tcp_direct < 2 || stats.udp_reply < 8 ||
           stats.tcp_connect_fail || stats.udp_drop;
}
