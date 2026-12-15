#ifdef __APPLE__
#include <arpa/inet.h>
#include <libproc.h>
#include <stdlib.h>
#include <string.h>
#include <sys/proc_info.h>

int pilot_macos_find_tcp_listener(uint16_t port, int32_t *out_pid, char *out_name, size_t out_name_len) {
    if (port == 0 || out_pid == NULL || out_name == NULL || out_name_len == 0) {
        return 0;
    }
    int count = proc_listallpids(NULL, 0);
    if (count <= 0 || count > 1000000) {
        return 0;
    }
    int capacity = count + 64;
    pid_t *pids = (pid_t *)calloc((size_t)capacity, sizeof(pid_t));
    if (pids == NULL) {
        return 0;
    }
    int filled = proc_listallpids(pids, capacity * (int)sizeof(pid_t));
    if (filled <= 0) {
        free(pids);
        return 0;
    }
    int n = filled < capacity ? filled : capacity;
    int found = 0;

    for (int i = 0; i < n && !found; i++) {
        pid_t pid = pids[i];
        if (pid <= 1) {
            continue;
        }
        int fd_bytes = proc_pidinfo(pid, PROC_PIDLISTFDS, 0, NULL, 0);
        if (fd_bytes <= 0 || fd_bytes > 64 * 1024 * 1024) {
            continue;
        }
        struct proc_fdinfo *fds = (struct proc_fdinfo *)malloc((size_t)fd_bytes);
        if (fds == NULL) {
            continue;
        }
        int got = proc_pidinfo(pid, PROC_PIDLISTFDS, 0, fds, fd_bytes);
        if (got > fd_bytes) {
            got = fd_bytes;
        }
        int fd_count = got > 0 ? got / (int)sizeof(struct proc_fdinfo) : 0;
        for (int j = 0; j < fd_count; j++) {
            if (fds[j].proc_fdtype != PROX_FDTYPE_SOCKET) {
                continue;
            }
            struct socket_fdinfo sinfo;
            int sgot = proc_pidfdinfo(pid, fds[j].proc_fd, PROC_PIDFDSOCKETINFO, &sinfo, (int)sizeof(sinfo));
            if (sgot != (int)sizeof(sinfo)) {
                continue;
            }
            if (sinfo.psi.soi_kind != SOCKINFO_TCP) {
                continue;
            }
            if (sinfo.psi.soi_proto.pri_tcp.tcpsi_state != TSI_S_LISTEN) {
                continue;
            }
            int lport = ntohs((uint16_t)sinfo.psi.soi_proto.pri_tcp.tcpsi_ini.insi_lport);
            if (lport == (int)port) {
                *out_pid = (int32_t)pid;
                out_name[0] = '\0';
                proc_name(pid, out_name, (uint32_t)out_name_len);
                out_name[out_name_len - 1] = '\0';
                found = 1;
                break;
            }
        }
        free(fds);
    }

    free(pids);
    return found;
}
#endif
