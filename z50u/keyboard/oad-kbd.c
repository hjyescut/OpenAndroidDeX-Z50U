// oad-kbd — Z50U physical keyboard ESC watcher for OpenAndroidDeX (GPL-3.0-or-later).
//
// MyOS 13's multi-display InputDispatcher never delivers hardware key events to
// the default-display AccessibilityInputFilter KeyboardInterceptor, so an
// AccessibilityService cannot see ESC while the HDMI display owns focus.
//
// This root-only helper mirrors oad-mouse: it opens every evdev keyboard
// (read-only, no EVIOCGRAB so normal typing is untouched), watches for
// KEY_ESC presses and streams "KEY 1" to wmd over 127.0.0.1:7191.  wmd exits
// an active OAD fullscreen window; when no window is fullscreen the message is
// ignored and ESC reaches the app as usual.

#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define MAX_KBD 8
#define MAX_EVENT 32

struct udev {
    int fd;
    dev_t rdev;
    char path[48];
};

static struct udev kbds[MAX_KBD];
static int nkbd;
static volatile sig_atomic_t stop_flag;

static void on_signal(int sig) { (void)sig; stop_flag = 1; }

static int bit_set(const unsigned char *bits, int bit) {
    return (bits[bit >> 3] >> (bit & 7)) & 1;
}

static int is_keyboard_fd(int fd) {
    unsigned char ev[(EV_MAX + 8) / 8];
    unsigned char key[(KEY_MAX + 8) / 8];
    memset(ev, 0, sizeof(ev));
    memset(key, 0, sizeof(key));
    if (ioctl(fd, EVIOCGBIT(0, sizeof(ev)), ev) < 0) return 0;
    if (!bit_set(ev, EV_KEY)) return 0;
    if (ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(key)), key) < 0) return 0;
    // Only real keyboards expose ESC. Power/volume/headset buttons do not.
    return bit_set(key, KEY_ESC);
}

static int already_open(dev_t rdev) {
    for (int i = 0; i < nkbd; i++) {
        if (kbds[i].fd >= 0 && kbds[i].rdev == rdev) return 1;
    }
    return 0;
}

static void close_kbd(int i) {
    if (i < 0 || i >= nkbd || kbds[i].fd < 0) return;
    close(kbds[i].fd);
    printf("released %s\n", kbds[i].path);
    fflush(stdout);
    kbds[i].fd = -1;
    kbds[i].rdev = 0;
    kbds[i].path[0] = 0;
}

static void scan_keyboards(void) {
    for (int n = 0; n < MAX_EVENT; n++) {
        if (nkbd >= MAX_KBD) break;
        char path[48];
        snprintf(path, sizeof(path), "/dev/input/event%d", n);
        int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) continue;
        struct stat st;
        if (fstat(fd, &st) != 0) { close(fd); continue; }
        if (already_open(st.st_rdev) || !is_keyboard_fd(fd)) {
            close(fd);
            continue;
        }
        int slot = -1;
        for (int i = 0; i < nkbd; i++) {
            if (kbds[i].fd < 0) { slot = i; break; }
        }
        if (slot < 0) slot = nkbd++;
        kbds[slot].fd = fd;
        kbds[slot].rdev = st.st_rdev;
        snprintf(kbds[slot].path, sizeof(kbds[slot].path), "%s", path);
        printf("watching %s\n", path);
        fflush(stdout);
    }
}

static int connect_wmd(int port) {
    int s = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return -1;
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_port = htons((uint16_t)port);
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(s, (struct sockaddr *)&a, sizeof(a)) != 0) {
        close(s);
        return -1;
    }
    return s;
}

int main(int argc, char **argv) {
    int port = argc > 1 ? atoi(argv[1]) : 7191;
    if (port <= 0 || port > 65535) port = 7191;
    memset(kbds, 0, sizeof(kbds));
    for (int i = 0; i < MAX_KBD; i++) kbds[i].fd = -1;
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGHUP, on_signal);
    signal(SIGPIPE, SIG_IGN);
    setvbuf(stdout, NULL, _IOLBF, 0);

    int sock = -1;
    for (int i = 0; i < 30 && !stop_flag; i++) {
        sock = connect_wmd(port);
        if (sock >= 0) break;
        usleep(100 * 1000);
    }
    printf("started pid=%d port=%d socket=%d\n", getpid(), port, sock);
    fflush(stdout);
    if (sock < 0) return 1;
    scan_keyboards();

    long last_scan_ms = 0;
    struct pollfd pfds[MAX_KBD + 1];
    while (!stop_flag) {
        int nfds = 0;
        int slot_of[MAX_KBD + 1];
        pfds[nfds].fd = sock;
        pfds[nfds].events = POLLIN;
        pfds[nfds].revents = 0;
        slot_of[nfds] = -1;
        nfds++;
        for (int i = 0; i < nkbd; i++) {
            if (kbds[i].fd < 0) continue;
            pfds[nfds].fd = kbds[i].fd;
            pfds[nfds].events = POLLIN;
            pfds[nfds].revents = 0;
            slot_of[nfds] = i;
            nfds++;
        }
        int r = poll(pfds, nfds, 100);
        if (r < 0 && errno != EINTR) break;
        if (r > 0) {
            for (int k = 0; k < nfds; k++) {
                if (!(pfds[k].revents & (POLLIN | POLLERR | POLLHUP | POLLNVAL))) continue;
                int slim = slot_of[k];
                if (slim < 0) {
                    // wmd closed the control socket: exit quietly, wmd will respawn us.
                    // recv() returning 0 IS that close: without treating it as the end,
                    // poll() keeps reporting POLLIN for the EOF and this loop spins a
                    // core at ~70% for ever (measured: helpers left by earlier wmd
                    // restarts pegged the SoC at 99%).
                    if (pfds[k].revents & POLLIN) {
                        char buf[64];
                        ssize_t n;
                        while ((n = recv(sock, buf, sizeof(buf), MSG_DONTWAIT)) > 0) {
                        }
                        if (n == 0 || (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK
                                && errno != EINTR)) goto done;
                    }
                    if (pfds[k].revents & (POLLHUP | POLLERR | POLLNVAL)) goto done;
                    continue;
                }
                struct input_event ev;
                for (;;) {
                    ssize_t got = read(kbds[slim].fd, &ev, sizeof(ev));
                    if (got < 0) {
                        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                        if (errno == EINTR) continue;
                    }
                    if (got <= 0) {
                        close_kbd(slim);
                        break;
                    }
                    if (got != (ssize_t)sizeof(ev)) continue;
                    if (ev.type == EV_KEY && ev.code == KEY_ESC && ev.value == 1) {
                        const char *line = "ESCKEY 1\n";
                        ssize_t w = send(sock, line, strlen(line), MSG_NOSIGNAL);
                        if (w <= 0) goto done;
                        printf("esc\n");
                        fflush(stdout);
                    }
                }
            }
        }
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        long now_ms = ts.tv_sec * 1000L + ts.tv_nsec / 1000000L;
        if (now_ms - last_scan_ms >= 1000L) {
            last_scan_ms = now_ms;
            scan_keyboards();
        }
    }

done:
    for (int i = 0; i < nkbd; i++) close_kbd(i);
    if (sock >= 0) close(sock);
    printf("stopped\n");
    fflush(stdout);
    return 0;
}
