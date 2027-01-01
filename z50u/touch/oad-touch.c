// oad-touch — Z50U external touchscreen remap helper (GPL-3.0-or-later).
//
// Android 13's LogicalDisplay only applies a logical display rotation to a
// display device that has FLAG_ROTATES_WITH_CONTENT (internal panels). For an
// HDMI/DP touch monitor OAD rotates the scan-out itself with
// SurfaceFlinger.setDisplayProjection, but DisplayManager's DisplayViewport
// stays orientation 0 with a letterboxed physicalFrame (e.g. [600..1560] on a
// 2160x1440 panel). InputReader's TouchInputMapper runs in "orientation-aware"
// mode for touchscreens: it does no rotation and drops every raw touch whose
// scaled position lies outside the viewport physicalFrame, so after rotation
// most of the screen is dead and the rest is offset.
//
// wmd (uid 2000) cannot open /dev/input or EVIOCGRAB. This root-only helper
// grabs every direct external touchscreen (all direct MT touchscreens except
// the phone's internal goodix_ts), decodes the Linux type-B multitouch slots,
// and streams normalized snapshots to wmd over 127.0.0.1:7191:
//
//   XTS <n> <slotkey>:<nx>:<ny> ...     nx/ny in 0..10000 across the panel
//
// slotkey = deviceIndex * 10 + evdev slot. wmd's TouchRouter maps the physical
// panel coordinates through the active rotation into logical display pixels
// and injects them into the external display with INJECT_EVENTS. When wmd stops
// or closes the socket the helper releases the grabs so the ROM's native touch
// stack works again.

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

#define MAX_DEVS 4
#define MAX_SLOTS 10
#define MAX_EVENT 32

struct slot {
    int tracking;
    int x;
    int y;
};

struct tdev {
    int fd;
    dev_t rdev;
    char path[48];
    char name[80];
    int max_x;
    int max_y;
    int cur_slot;
    struct slot slots[MAX_SLOTS];
};

static struct tdev devs[MAX_DEVS];
static int ndev;
static volatile sig_atomic_t stop_flag;
static volatile sig_atomic_t dirty;

static void on_signal(int sig) { (void)sig; stop_flag = 1; }

static int bit_set(const unsigned char *bits, int bit) {
    return (bits[bit >> 3] >> (bit & 7)) & 1;
}

static int already_open(dev_t rdev) {
    for (int i = 0; i < ndev; i++) {
        if (devs[i].fd >= 0 && devs[i].rdev == rdev) return 1;
    }
    return 0;
}

static void clear_slots(struct tdev *d) {
    d->cur_slot = 0;
    for (int i = 0; i < MAX_SLOTS; i++) {
        d->slots[i].tracking = -1;
        d->slots[i].x = 0;
        d->slots[i].y = 0;
    }
}

static int is_external_touch(int fd, int *max_x, int *max_y) {
    unsigned char prop[(INPUT_PROP_MAX + 8) / 8];
    unsigned char ev[(EV_MAX + 8) / 8];
    unsigned char abs[(ABS_MAX + 8) / 8];
    memset(prop, 0, sizeof(prop));
    memset(ev, 0, sizeof(ev));
    memset(abs, 0, sizeof(abs));
    if (ioctl(fd, EVIOCGPROP(sizeof(prop)), prop) < 0) return 0;
    if (!bit_set(prop, INPUT_PROP_DIRECT)) return 0;
    if (ioctl(fd, EVIOCGBIT(0, sizeof(ev)), ev) < 0) return 0;
    if (!bit_set(ev, EV_ABS) || !bit_set(ev, EV_SYN)) return 0;
    if (ioctl(fd, EVIOCGBIT(EV_ABS, sizeof(abs)), abs) < 0) return 0;
    if (!bit_set(abs, ABS_MT_POSITION_X) || !bit_set(abs, ABS_MT_POSITION_Y)) return 0;
    if (!bit_set(abs, ABS_MT_TRACKING_ID)) return 0;
    struct input_absinfo ix, iy;
    memset(&ix, 0, sizeof(ix));
    memset(&iy, 0, sizeof(iy));
    if (ioctl(fd, EVIOCGABS(ABS_MT_POSITION_X), &ix) < 0) return 0;
    if (ioctl(fd, EVIOCGABS(ABS_MT_POSITION_Y), &iy) < 0) return 0;
    if (ix.maximum <= ix.minimum || iy.maximum <= iy.minimum) return 0;
    *max_x = ix.maximum - ix.minimum;
    *max_y = iy.maximum - iy.minimum;
    return 1;
}

static void close_dev(int i, const char *why) {
    if (i < 0 || i >= ndev || devs[i].fd < 0) return;
    int fd = devs[i].fd;
    ioctl(fd, EVIOCGRAB, 0);
    close(fd);
    printf("released %s (%s)\n", devs[i].path, why);
    fflush(stdout);
    devs[i].fd = -1;
    devs[i].rdev = 0;
    devs[i].path[0] = 0;
    devs[i].name[0] = 0;
    dirty = 1;
}

static void scan_devices(void) {
    for (int n = 0; n < MAX_EVENT; n++) {
        if (ndev >= MAX_DEVS) break;
        char path[48];
        snprintf(path, sizeof(path), "/dev/input/event%d", n);
        int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) continue;
        struct stat st;
        if (fstat(fd, &st) != 0) { close(fd); continue; }
        if (already_open(st.st_rdev)) { close(fd); continue; }
        int max_x = 0, max_y = 0;
        if (!is_external_touch(fd, &max_x, &max_y)) { close(fd); continue; }
        char name[80];
        memset(name, 0, sizeof(name));
        if (ioctl(fd, EVIOCGNAME(sizeof(name) - 1), name) >= 0) {
            // The phone's own panel is not this helper's business.
            if (strstr(name, "goodix") || strstr(name, "Goodix")) { close(fd); continue; }
        }
        if (ioctl(fd, EVIOCGRAB, 1) != 0) {
            printf("grab %s (%s) failed: %s\n", path, name, strerror(errno));
            fflush(stdout);
            close(fd);
            continue;
        }
        int slot = -1;
        for (int i = 0; i < ndev; i++) {
            if (devs[i].fd < 0) { slot = i; break; }
        }
        if (slot < 0) slot = ndev++;
        struct tdev *d = &devs[slot];
        memset(d, 0, sizeof(*d));
        d->fd = fd;
        d->rdev = st.st_rdev;
        snprintf(d->path, sizeof(d->path), "%s", path);
        snprintf(d->name, sizeof(d->name), "%s", name);
        d->max_x = max_x;
        d->max_y = max_y;
        clear_slots(d);
        printf("grabbed %s name=%s max=%dx%d\n", path, name, max_x, max_y);
        fflush(stdout);
        dirty = 1;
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

static int clamp10k(int v) {
    if (v < 0) return 0;
    if (v > 10000) return 10000;
    return v;
}

static int send_snapshot(int sock) {
    char line[1024];
    int pos = 0;
    int count = 0;
    // Count active slots first so the line starts with the exact count.
    for (int i = 0; i < ndev; i++) {
        struct tdev *d = &devs[i];
        if (d->fd < 0) continue;
        for (int s = 0; s < MAX_SLOTS; s++) {
            if (d->slots[s].tracking >= 0) count++;
        }
    }
    pos += snprintf(line + pos, sizeof(line) - pos, "XTS %d", count);
    for (int i = 0; i < ndev && pos < (int)sizeof(line) - 32; i++) {
        struct tdev *d = &devs[i];
        if (d->fd < 0) continue;
        for (int s = 0; s < MAX_SLOTS && pos < (int)sizeof(line) - 32; s++) {
            if (d->slots[s].tracking < 0) continue;
            int nx = clamp10k(d->slots[s].x * 10000 / (d->max_x > 0 ? d->max_x : 1));
            int ny = clamp10k(d->slots[s].y * 10000 / (d->max_y > 0 ? d->max_y : 1));
            pos += snprintf(line + pos, sizeof(line) - pos, " %d:%d:%d",
                            i * 10 + s, nx, ny);
        }
    }
    pos += snprintf(line + pos, sizeof(line) - pos, "\n");
    ssize_t w = send(sock, line, (size_t)pos, MSG_NOSIGNAL);
    return w == pos;
}

static void drain_socket(int s) {
    char buf[256];
    while (recv(s, buf, sizeof(buf), MSG_DONTWAIT) > 0) {
    }
}

static void handle_event(struct tdev *d, const struct input_event *ev) {
    if (ev->type == EV_ABS) {
        if (ev->code == ABS_MT_SLOT) {
            if (ev->value >= 0 && ev->value < MAX_SLOTS) d->cur_slot = ev->value;
        } else if (ev->code == ABS_MT_TRACKING_ID) {
            struct slot *s = &d->slots[d->cur_slot];
            int nt = ev->value >= 0 ? ev->value : -1;
            if (s->tracking != nt) {
                s->tracking = nt;
                dirty = 1;
            }
        } else if (ev->code == ABS_MT_POSITION_X) {
            struct slot *s = &d->slots[d->cur_slot];
            if (s->x != ev->value) {
                s->x = ev->value;
                if (s->tracking >= 0) dirty = 1;
            }
        } else if (ev->code == ABS_MT_POSITION_Y) {
            struct slot *s = &d->slots[d->cur_slot];
            if (s->y != ev->value) {
                s->y = ev->value;
                if (s->tracking >= 0) dirty = 1;
            }
        }
    } else if (ev->type == EV_KEY && ev->code == BTN_TOUCH && ev->value == 0) {
        // Some devices release BTN_TOUCH without a tracking id -1.
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (d->slots[i].tracking >= 0) {
                d->slots[i].tracking = -1;
                dirty = 1;
            }
        }
    } else if (ev->type == EV_SYN && ev->code == SYN_DROPPED) {
        for (int i = 0; i < MAX_SLOTS; i++) d->slots[i].tracking = -1;
        dirty = 1;
    }
}

int main(int argc, char **argv) {
    int port = argc > 1 ? atoi(argv[1]) : 7191;
    if (port <= 0 || port > 65535) port = 7191;
    memset(devs, 0, sizeof(devs));
    for (int i = 0; i < MAX_DEVS; i++) devs[i].fd = -1;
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

    scan_devices();
    int last_sent_len = -1;
    char last_sent[1024];
    last_sent[0] = 0;
    long last_scan_ms = 0;
    struct pollfd pfds[MAX_DEVS + 1];
    while (!stop_flag) {
        int nfds = 0;
        int slot_of[MAX_DEVS + 1];
        pfds[nfds].fd = sock;
        pfds[nfds].events = POLLIN;
        pfds[nfds].revents = 0;
        slot_of[nfds] = -1;
        nfds++;
        for (int i = 0; i < ndev; i++) {
            if (devs[i].fd < 0) continue;
            pfds[nfds].fd = devs[i].fd;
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
                    if (pfds[k].revents & POLLIN) {
                        char buf[256];
                        ssize_t got = recv(sock, buf, sizeof(buf), 0);
                        if (got == 0) goto done;
                        drain_socket(sock);
                    }
                    if (pfds[k].revents & (POLLHUP | POLLERR | POLLNVAL)) goto done;
                    continue;
                }
                struct tdev *d = &devs[slim];
                struct input_event ev;
                for (;;) {
                    ssize_t got = read(d->fd, &ev, sizeof(ev));
                    if (got < 0) {
                        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                        if (errno == EINTR) continue;
                    }
                    if (got <= 0) {
                        close_dev(slim, "unplugged");
                        break;
                    }
                    if (got != (ssize_t)sizeof(ev)) continue;
                    handle_event(d, &ev);
                    if (ev.type == EV_SYN && ev.code == SYN_REPORT && dirty) {
                        dirty = 0;
                        if (!send_snapshot(sock)) goto done;
                        drain_socket(sock);
                    }
                }
            }
        }
        if (dirty) {
            dirty = 0;
            if (!send_snapshot(sock)) goto done;
            drain_socket(sock);
        }
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        long now_ms = ts.tv_sec * 1000L + ts.tv_nsec / 1000000L;
        if (now_ms - last_scan_ms >= 1000L) {
            last_scan_ms = now_ms;
            scan_devices();
        }
        (void)last_sent_len;
        (void)last_sent;
    }

done:
    for (int i = 0; i < ndev; i++) close_dev(i, "stop");
    if (sock >= 0) close(sock);
    printf("stopped\n");
    fflush(stdout);
    return 0;
}
