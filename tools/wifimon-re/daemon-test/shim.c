#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/stat.h>
int property_get(const char *k, char *v, const char *def) {
    char cmd[256]; snprintf(cmd, sizeof cmd, "/system/bin/getprop %s", k);
    FILE *f = popen(cmd, "r"); v[0] = 0;
    if (f) { if (!fgets(v, 92, f)) v[0] = 0; pclose(f); }
    v[strcspn(v, "\n")] = 0;
    if (!v[0] && def) { strncpy(v, def, 91); v[91] = 0; }
    return (int)strlen(v);
}
int property_set(const char *k, const char *v) {
    char cmd[256]; snprintf(cmd, sizeof cmd, "/system/bin/setprop %s '%s'", k, v[0] ? v : "");
    return system(cmd) == 0 ? 0 : -1;
}
int android_get_control_socket(const char *name) {
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    snprintf(a.sun_path, sizeof a.sun_path, "/dev/socket/%s", name);
    unlink(a.sun_path);
    if (bind(s, (struct sockaddr *)&a, sizeof a) < 0) { perror("bind"); return -1; }
    chmod(a.sun_path, 0666);
    return s;
}
size_t strlcpy(char *d, const char *s, size_t n) { size_t l = strlen(s); if (n) { size_t c = l >= n ? n - 1 : l; memcpy(d, s, c); d[c] = 0; } return l; }
size_t strlcat(char *d, const char *s, size_t n) { size_t dl = strnlen(d, n); if (dl == n) return n + strlen(s); return dl + strlcpy(d + dl, s, n - dl); }
