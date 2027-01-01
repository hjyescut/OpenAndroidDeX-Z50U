// oad-mouse — Z50U physical mouse capture helper (GPL-3.0-or-later).
//
// MyOS 13 binds every physical pointer (USB/BT mouse dongles) to the wired
// external display. When the user asks the phone-side cast panel to hand the
// pointer to the phone screen, wmd (uid 2000) cannot open /dev/input or call
// EVIOCGRAB. This root-only helper grabs every evdev mouse, suppresses the
// ROM's external-display cursor, and streams normalised relative motion to
// wmd over 127.0.0.1:7191 as "HID dx dy buttons wheel hwheel". wmd clamps the
// virtual cursor to the phone display, draws it with PadPointer and injects
// hover/click/scroll through AppInput(display 0).
//
// Released when wmd switches the pointer back to the external display (SIGTERM
// closes the socket), or if wmd dies; closing the grabbed fds releases the
// ROM's own cursor on the external panel again.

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
#include <unistd.h>

#define MAX_MICE 8
#define MAX_EVENT 32

struct udev {
    int fd;
    dev_t rdev;
    char path[48];
};

static struct udev mice[MAX_MICE];
static int nmice;
static int reported_mice = -1;
static volatile sig_atomic_t stop_flag;

static void on_signal(int sig) { (void)sig; stop_flag = 1; }

static int bit_set(const unsigned char *bits, int bit) {
    return (bits[bit >> 3] >> (bit & 7)) & 1;
}

static int is_mouse_fd(int fd) {
    unsigned char ev[(EV_MAX + 8) / 8];
    unsigned char rel[(REL_MAX + 8) / 8];
    unsigned char key[(KEY_MAX + 8) / 8];
    memset(ev, 0, sizeof(ev));
    memset(rel, 0, sizeof(rel));
    memset(key, 0, sizeof(key));
    if (ioctl(fd, EVIOCGBIT(0, sizeof(ev)), ev) < 0) return 0;
    if (!bit_set(ev, EV_REL) || !bit_set(ev, EV_KEY)) return 0;
    if (ioctl(fd, EVIOCGBIT(EV_REL, sizeof(rel)), rel) < 0) return 0;
    if (!bit_set(rel, REL_X) || !bit_set(rel, REL_Y)) return 0;
    if (ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(key)), key) < 0) return 0;
    return bit_set(key, BTN_MOUSE);
}

static int already_open(dev_t rdev) {
    for (int i = 0; i < nmice; i++) {
        if (mice[i].fd >= 0 && mice[i].rdev == rdev) return 1;
    }
    return 0;
}

static void close_mouse(int i) {
    if (i < 0 || i >= nmice || mice[i].fd < 0) return;
    int fd = mice[i].fd;
    ioctl(fd, EVIOCGRAB, 0);
    close(fd);
    printf("released %s\n", mice[i].path);
    fflush(stdout);
    mice[i].fd = -1;
    mice[i].rdev = 0;
    mice[i].path[0] = 0;
}

static int active_mice(void) {
    int n = 0;
    for (int i = 0; i < nmice; i++) {
        if (mice[i].fd >= 0) n++;
    }
    return n;
}

// v20.24: tell wmd how many mice are owned (0 = none/unplugged) so it can hide
// the virtual phone arrow instead of leaving it frozen on screen.
static void report_mice(int sock) {
    if (sock < 0) return;
    int n = active_mice();
    if (n == reported_mice) return;
    reported_mice = n;
    char line[32];
    int len = snprintf(line, sizeof(line), "MICE %d\n", n);
    send(sock, line, (size_t)len, MSG_NOSIGNAL);
}

static void scan_mice(void) {
    for (int n = 0; n < MAX_EVENT; n++) {
        if (nmice >= MAX_MICE) break;
        char path[48];
        snprintf(path, sizeof(path), "/dev/input/event%d", n);
        int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) continue;
        struct stat st;
        if (fstat(fd, &st) != 0) { close(fd); continue; }
        if (already_open(st.st_rdev) || !is_mouse_fd(fd)) {
            close(fd);
            continue;
        }
        if (ioctl(fd, EVIOCGRAB, 1) != 0) {
            printf("grab %s failed: %s\n", path, strerror(errno));
            fflush(stdout);
            close(fd);
            continue;
        }
        int slot = -1;
        for (int i = 0; i < nmice; i++) {
            if (mice[i].fd < 0) { slot = i; break; }
        }
        if (slot < 0) slot = nmice++;
        mice[slot].fd = fd;
        mice[slot].rdev = st.st_rdev;
        snprintf(mice[slot].path, sizeof(mice[slot].path), "%s", path);
        printf("grabbed %s\n", path);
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

static void drain_socket(int s) {
    char buf[256];
    while (recv(s, buf, sizeof(buf), MSG_DONTWAIT) > 0) {
    }
}

int main(int argc, char **argv) {
    int port = argc > 1 ? atoi(argv[1]) : 7191;
    if (port <= 0 || port > 65535) port = 7191;
    memset(mice, 0, sizeof(mice));
    for (int i = 0; i < MAX_MICE; i++) mice[i].fd = -1;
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
    if (sock < 0) {
        // Without wmd there is nobody to forward to: exit so the ROM pointer works.
        return 1;
    }
    scan_mice();
    report_mice(sock);

    int dx = 0, dy = 0, wheel = 0, hwheel = 0, dirty = 0;
    unsigned buttons = 0;
    long last_scan_ms = 0;
    struct pollfd pfds[MAX_MICE + 1];
    while (!stop_flag) {
        int nfds = 0;
        int slot_of[MAX_MICE + 1];
        pfds[nfds].fd = sock;
        pfds[nfds].events = POLLIN;
        pfds[nfds].revents = 0;
        slot_of[nfds] = -1;
        nfds++;
        for (int i = 0; i < nmice; i++) {
            if (mice[i].fd < 0) continue;
            pfds[nfds].fd = mice[i].fd;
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
                    // wmd closed the control socket (restart or stop): never keep
                    // the ROM's pointer grabbed with nobody left to forward it.
                    if (pfds[k].revents & POLLIN) drain_socket(sock);
                    if (pfds[k].revents & (POLLHUP | POLLERR | POLLNVAL)) goto done;
                    continue;
                }
                struct input_event ev;
                for (;;) {
                    ssize_t got = read(mice[slim].fd, &ev, sizeof(ev));
                    if (got < 0) {
                        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                        if (errno == EINTR) continue;
                    }
                    if (got <= 0) {
                        // ENODEV or a short read: the device went away (unplug, dongle sleep).
                        close_mouse(slim);
                        report_mice(sock);
                        break;
                    }
                    if (got != (ssize_t)sizeof(ev)) continue;
                    if (ev.type == EV_REL) {
                        if (ev.code == REL_X) dx += ev.value;
                        else if (ev.code == REL_Y) dy += ev.value;
                        else if (ev.code == REL_WHEEL) wheel += ev.value;
                        else if (ev.code == REL_HWHEEL) hwheel += ev.value;
                    } else if (ev.type == EV_KEY) {
                        unsigned bit = 0;
                        if (ev.code == BTN_LEFT) bit = 1;        // MotionEvent.BUTTON_PRIMARY
                        else if (ev.code == BTN_RIGHT) bit = 2;  // SECONDARY
                        else if (ev.code == BTN_MIDDLE) bit = 4; // TERTIARY
                        else if (ev.code == BTN_SIDE) bit = 8;   // BACK
                        else if (ev.code == BTN_EXTRA) bit = 16; // FORWARD
                        if (bit) {
                            unsigned nb = ev.value ? (buttons | bit) : (buttons & ~bit);
                            if (nb != buttons) {
                                buttons = nb;
                                dirty = 1;
                            }
                        }
                    } else if (ev.type == EV_SYN && ev.code == SYN_REPORT) {
                        if (dx || dy || wheel || hwheel || dirty) {
                            char line[96];
                            int len = snprintf(line, sizeof(line), "HID %d %d %u %d %d\n",
                                               dx, dy, buttons, wheel, hwheel);
                            ssize_t w = send(sock, line, (size_t)len, MSG_NOSIGNAL);
                            if (w != len) {
                                // wmd went away: release the ROM pointer on the way out.
                                goto done;
                            }
                            dx = dy = wheel = hwheel = 0;
                            dirty = 0;
                            drain_socket(sock);
                        }
                    }
                }
            }
        }
        // Re-scan periodically so a receiver/mouse plugged in while routed to
        // the phone is also grabbed (and never moves the external cursor).
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        long now_ms = ts.tv_sec * 1000L + ts.tv_nsec / 1000000L;
        if (now_ms - last_scan_ms >= 1000L) {
            last_scan_ms = now_ms;
            scan_mice();
            report_mice(sock);
        }
    }

done:
    for (int i = 0; i < nmice; i++) close_mouse(i);
    if (sock >= 0) close(sock);
    printf("stopped\n");
    fflush(stdout);
    return 0;
}
