/*
 * chaos_wifimon_test: adb-side client for chaos_wifimon (SELinux lets the shell domain connect).
 *
 *   chaos_wifimon_test [-t secs] "<command>" ["<secs>:<command>" ...]
 *
 * Sends HELLO 1, then <command>. Text replies go to stderr. After "START ... -> OK" the pcap
 * stream goes to stdout for -t seconds (default 20); "<secs>:<command>" lines (HOP/LOCK) are
 * sent that many seconds after START. Closing the socket ends the capture (daemon restores Wi-Fi).
 *
 *   adb exec-out chaos_wifimon_test -t 30 "START channels=2412,2437,2462 dwell_ms=500" > cap.pcap
 *   adb shell chaos_wifimon_test "ACTION freq=2437 dst=aa:bb:cc:dd:ee:ff body=04090a"
 */
#include <errno.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int read_line(int fd, char *buf, size_t sz, int ms) {
    size_t n = 0;
    long long until = now_ms() + ms;
    while (n + 1 < sz) {
        struct pollfd p = {fd, POLLIN, 0};
        int left = (int)(until - now_ms());
        if (left <= 0 || poll(&p, 1, left) <= 0) return -1;
        if (read(fd, buf + n, 1) != 1) return -1;
        if (buf[n] == '\n') { buf[n] = 0; return (int)n; }
        n++;
    }
    buf[n] = 0;
    return (int)n;
}

static void send_line(int fd, const char *s) {
    char b[1024];
    int n = snprintf(b, sizeof(b), "%s\n", s);
    if (n > 0) write(fd, b, (size_t)n);
}

int main(int argc, char **argv) {
    int secs = 20, i = 1;
    if (i + 1 < argc && !strcmp(argv[i], "-t")) { secs = atoi(argv[i + 1]); i += 2; }
    if (i >= argc) { fprintf(stderr, "usage: %s [-t secs] \"<command>\" [\"<secs>:<command>\" ...]\n", argv[0]); return 2; }
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un sa = {.sun_family = AF_UNIX};
    strncpy(sa.sun_path, "/dev/socket/chaos_wifi_monitor", sizeof(sa.sun_path) - 1);
    if (connect(fd, (struct sockaddr *)&sa, sizeof(sa)) < 0) { fprintf(stderr, "connect: %s\n", strerror(errno)); return 1; }
    char line[512];
    send_line(fd, "HELLO 1");
    if (read_line(fd, line, sizeof(line), 5000) < 0) { fprintf(stderr, "no HELLO reply\n"); return 1; }
    fprintf(stderr, "< %s\n", line);
    if (strncmp(line, "OK", 2)) return 1;
    send_line(fd, argv[i]);
    if (read_line(fd, line, sizeof(line), 30000) < 0) { fprintf(stderr, "no reply\n"); return 1; }
    fprintf(stderr, "< %s\n", line);
    if (strncmp(argv[i], "START", 5) || strcmp(line, "OK")) return strncmp(line, "OK", 2) ? 1 : 0;
    long long t0 = now_ms(), end = t0 + secs * 1000LL, total = 0;
    int next = i + 1;
    char buf[65536];
    while (now_ms() < end) {
        while (next < argc) {
            int at = atoi(argv[next]);
            const char *c = strchr(argv[next], ':');
            if (!c || now_ms() < t0 + at * 1000LL) break;
            fprintf(stderr, "> %s\n", c + 1);
            send_line(fd, c + 1);
            next++;
        }
        struct pollfd p = {fd, POLLIN, 0};
        if (poll(&p, 1, 200) <= 0) continue;
        ssize_t n = read(fd, buf, sizeof(buf));
        if (n <= 0) { fprintf(stderr, "stream closed\n"); break; }
        total += n;
        if (write(1, buf, (size_t)n) != n) break;
    }
    fprintf(stderr, "%lld bytes in %.1f s\n", total, (now_ms() - t0) / 1000.0);
    close(fd);
    return 0;
}
