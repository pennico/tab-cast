// SPDX-License-Identifier: GPL-3.0-or-later
#include "cc_fileserve.h"

#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

void (*cc_fs_log)(const char *method, const char *path, const char *range, int status);

#define MAX_ENTRIES 32
#define MAX_CONN 16

typedef struct {
    char path[160];
    char file[1024];      // a file, or the folder of a dir entry
    char *data;
    size_t len;
    char ctype[64];
    cc_fs_ready ready;    // a dir entry
    cc_fs_handler handler;
    void *ctx;
} entry;

struct cc_fs {
    int sock, port, local;
    pthread_t thread;
    pthread_mutex_t mu;
    entry e[MAX_ENTRIES];
    int n;
    atomic_long requests;
    atomic_llong bytes;
    atomic_int conns;
    atomic_int stop;
};

int cc_parse_range(const char *h, long long size, long long *start, long long *end) {
    if (!h) return 0;
    while (*h == ' ') h++;
    if (strncasecmp(h, "bytes=", 6) != 0) return 0;
    h += 6;
    if (strchr(h, ',')) return 0;  // several ranges: send it all
    long long a = -1, b = -1;
    char *e;
    if (*h == '-') {  // the last N bytes
        if (!isdigit((unsigned char)h[1])) return 0;
        long long nlast = strtoll(h + 1, &e, 10);
        if (*e && *e != ' ') return 0;
        if (nlast <= 0 || size == 0) return -1;
        if (nlast > size) nlast = size;
        *start = size - nlast;
        *end = size - 1;
        return 1;
    }
    if (!isdigit((unsigned char)*h)) return 0;
    a = strtoll(h, &e, 10);
    if (*e != '-') return 0;
    h = e + 1;
    if (isdigit((unsigned char)*h)) {
        b = strtoll(h, &e, 10);
        if (*e && *e != ' ') return 0;
        if (b < a) return 0;
    } else if (*h && *h != ' ') {
        return 0;
    }
    if (a >= size) return -1;
    if (b < 0 || b >= size) b = size - 1;
    *start = a;
    *end = b;
    return 1;
}

static void token(char *out, int n) {
    static const char *abc = "abcdefghijklmnopqrstuvwxyz0123456789";
    for (int i = 0; i < n; i++) out[i] = abc[arc4random_uniform(36)];
    out[n] = 0;
}

static void safe_name(const char *in, char *out, size_t cap) {
    const char *base = strrchr(in, '/');
    base = base ? base + 1 : in;
    size_t o = 0;
    for (const char *p = base; *p && o + 1 < cap; p++) {
        unsigned char c = (unsigned char)*p;
        out[o++] = (isalnum(c) || c == '.' || c == '-' || c == '_') ? (char)c : '_';
    }
    out[o] = 0;
    if (!o) snprintf(out, cap, "file");
}

static int add(cc_fs *fs, const char *name, const char *file, const void *data, size_t len, const char *ctype,
               char *url_path, size_t cap) {
    pthread_mutex_lock(&fs->mu);
    if (fs->n >= MAX_ENTRIES) { pthread_mutex_unlock(&fs->mu); return -1; }
    entry *e = &fs->e[fs->n];
    memset(e, 0, sizeof *e);
    char t[25], nm[96];
    token(t, 24);
    safe_name(name, nm, sizeof nm);
    snprintf(e->path, sizeof e->path, "/%s/%s", t, nm);
    if (file) snprintf(e->file, sizeof e->file, "%s", file);
    if (data) {
        e->data = malloc(len ? len : 1);
        if (!e->data) { pthread_mutex_unlock(&fs->mu); return -1; }
        memcpy(e->data, data, len);
        e->len = len;
    }
    snprintf(e->ctype, sizeof e->ctype, "%s", ctype ? ctype : "application/octet-stream");
    snprintf(url_path, cap, "%s", e->path);
    fs->n++;
    pthread_mutex_unlock(&fs->mu);
    return 0;
}

int cc_fs_add_file(cc_fs *fs, const char *path, const char *content_type, char *url_path, size_t cap) {
    struct stat st;
    if (stat(path, &st) < 0 || !S_ISREG(st.st_mode)) return -1;
    return add(fs, path, path, NULL, 0, content_type, url_path, cap);
}

int cc_fs_plain_name(const char *s) {
    size_t n = 0;
    if (!s || !*s || *s == '.') return 0;
    for (; s[n]; n++) {
        unsigned char c = (unsigned char)s[n];
        if (n >= 128 || !(isalnum(c) || c == '.' || c == '-' || c == '_')) return 0;
    }
    return 1;
}

static const char *type_by_ext(const char *f) {
    const char *dot = strrchr(f, '.');
    if (!dot) return "application/octet-stream";
    if (!strcasecmp(dot, ".m3u8")) return "application/vnd.apple.mpegurl";
    if (!strcasecmp(dot, ".ts")) return "video/mp2t";
    if (!strcasecmp(dot, ".m4s") || !strcasecmp(dot, ".mp4")) return "video/mp4";
    if (!strcasecmp(dot, ".vtt")) return "text/vtt; charset=utf-8";
    if (!strcasecmp(dot, ".aac")) return "audio/aac";
    return "application/octet-stream";
}

int cc_fs_add_dir(cc_fs *fs, const char *name, const char *dir, cc_fs_ready ready, void *ctx, char *url_path,
                  size_t cap) {
    struct stat st;
    if (!ready || stat(dir, &st) < 0 || !S_ISDIR(st.st_mode)) return -1;
    if (add(fs, name, dir, NULL, 0, NULL, url_path, cap) < 0) return -1;
    pthread_mutex_lock(&fs->mu);
    fs->e[fs->n - 1].ready = ready;
    fs->e[fs->n - 1].ctx = ctx;
    pthread_mutex_unlock(&fs->mu);
    return 0;
}

int cc_fs_add_handler(cc_fs *fs, const char *name, cc_fs_handler handler, void *ctx, char *url_path, size_t cap) {
    if (!handler || add(fs, name, NULL, NULL, 0, NULL, url_path, cap) < 0) return -1;
    pthread_mutex_lock(&fs->mu);
    fs->e[fs->n - 1].handler = handler;
    fs->e[fs->n - 1].ctx = ctx;
    pthread_mutex_unlock(&fs->mu);
    return 0;
}

int cc_fs_add_data(cc_fs *fs, const char *name, const void *data, size_t len, const char *content_type,
                   char *url_path, size_t cap) {
    return add(fs, name, NULL, data, len, content_type, url_path, cap);
}

static int send_all(int s, const void *b, size_t n) {
    const char *p = b;
    while (n) {
        ssize_t w = send(s, p, n, 0);
        if (w < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        p += w;
        n -= (size_t)w;
    }
    return 0;
}

int cc_fs_send(int sock, const void *buf, size_t len) { return send_all(sock, buf, len); }

static void reply_simple(int s, int code, const char *text, int keep) {
    char h[512];
    int n = snprintf(h, sizeof h,
                     "HTTP/1.1 %d %s\r\nContent-Length: 0\r\nAccess-Control-Allow-Origin: *\r\n"
                     "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\nAccess-Control-Allow-Headers: *\r\n"
                     "Connection: %s\r\n\r\n",
                     code, text, keep ? "keep-alive" : "close");
    send_all(s, h, (size_t)n);
}

typedef struct {
    cc_fs *fs;
    int s;
} conn_arg;

// Reads one request head (up to the blank line) into buf. Returns its length, 0 on a clean close, -1 on error.
static int read_head(int s, char *buf, size_t cap, size_t *have) {
    for (;;) {
        buf[*have] = 0;
        char *end = strstr(buf, "\r\n\r\n");
        if (end) return (int)(end - buf + 4);
        if (*have + 1 >= cap) return -1;
        ssize_t r = recv(s, buf + *have, cap - 1 - *have, 0);
        if (r == 0) return 0;
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        *have += (size_t)r;
    }
}

static const char *header(char *head, const char *name, char *out, size_t cap) {
    size_t nl = strlen(name);
    out[0] = 0;
    for (char *line = strstr(head, "\r\n"); line; line = strstr(line + 2, "\r\n")) {
        char *l = line + 2;
        if (strncasecmp(l, name, nl) == 0 && l[nl] == ':') {
            l += nl + 1;
            while (*l == ' ') l++;
            size_t i = 0;
            while (l[i] && l[i] != '\r' && i + 1 < cap) { out[i] = l[i]; i++; }
            out[i] = 0;
            return out;
        }
    }
    return NULL;
}

static void *conn_thread(void *arg) {
    conn_arg *ca = arg;
    cc_fs *fs = ca->fs;
    int s = ca->s;
    free(ca);
    struct timeval tv = { 30, 0 };
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    int one = 1;
    setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof one);
    char buf[8192];
    size_t have = 0;
    char *chunk = malloc(256 * 1024);
    while (chunk && !atomic_load(&fs->stop)) {
        int hl = read_head(s, buf, sizeof buf, &have);
        if (hl <= 0) break;
        char method[16] = "", path[512] = "", ver[16] = "";
        if (sscanf(buf, "%15s %511s %15s", method, path, ver) != 3) { reply_simple(s, 400, "Bad Request", 0); break; }
        char range[128] = "", conn[64] = "";
        header(buf, "Range", range, sizeof range);
        header(buf, "Connection", conn, sizeof conn);
        int keep = strcasecmp(conn, "close") != 0 && strcmp(ver, "HTTP/1.0") != 0;
        memmove(buf, buf + hl, have - (size_t)hl);  // a pipelined next request stays in the buffer
        have -= (size_t)hl;
        atomic_fetch_add(&fs->requests, 1);
        char *q = strchr(path, '?');
        if (q) *q = 0;

        if (strcmp(method, "OPTIONS") == 0) {
            reply_simple(s, 204, "No Content", keep);
            if (cc_fs_log && !fs->local) cc_fs_log(method, path, range, 204);
            if (!keep) break;
            continue;
        }
        int head_only = strcmp(method, "HEAD") == 0;
        if (!head_only && strcmp(method, "GET") != 0) {
            reply_simple(s, 405, "Method Not Allowed", 0);
            if (cc_fs_log && !fs->local) cc_fs_log(method, path, range, 405);
            break;
        }
        entry e;
        int found = 0;
        char inner[1200];
        pthread_mutex_lock(&fs->mu);
        for (int i = 0; i < fs->n && !found; i++) {
            size_t pl = strlen(fs->e[i].path);
            int sub = fs->e[i].ready || fs->e[i].handler;
            if (!sub && strcmp(fs->e[i].path, path) == 0) { e = fs->e[i]; found = 1; }
            else if (sub && strncmp(fs->e[i].path, path, pl) == 0 && path[pl] == '/' &&
                     cc_fs_plain_name(path + pl + 1)) {
                e = fs->e[i];
                found = 2;
            }
        }
        pthread_mutex_unlock(&fs->mu);
        if (found == 2 && e.handler) {
            const char *f = path + strlen(e.path) + 1;
            int k = e.handler(e.ctx, method, f, range, s);
            if (cc_fs_log && !fs->local) cc_fs_log(method, path, range, 0);
            if (!k || !keep) break;
            continue;
        }
        if (found == 2) {
            // A file of a folder: wait until it is ready, then serve it like any file.
            const char *f = path + strlen(e.path) + 1;
            if (e.ready(e.ctx, f) != 0 || snprintf(inner, sizeof inner, "%s/%s", e.file, f) >= (int)sizeof inner) found = 0;
            else {
                snprintf(e.file, sizeof e.file, "%s", inner);
                snprintf(e.ctype, sizeof e.ctype, "%s", type_by_ext(f));
            }
        }
        if (!found) {
            reply_simple(s, 404, "Not Found", keep);
            if (cc_fs_log && !fs->local) cc_fs_log(method, path, range, 404);
            if (!keep) break;
            continue;
        }
        int fd = -1;
        long long size = (long long)e.len;
        if (e.file[0]) {
            struct stat st;
            fd = open(e.file, O_RDONLY);
            if (fd < 0 || fstat(fd, &st) < 0) {
                if (fd >= 0) close(fd);
                reply_simple(s, 404, "Not Found", keep);
                if (!keep) break;
                continue;
            }
            size = st.st_size;
        }
        long long a = 0, b = size - 1;
        int r = cc_parse_range(range, size, &a, &b);
        int code = r == 1 ? 206 : 200;
        if (r < 0) {
            char h[256];
            int n = snprintf(h, sizeof h, "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */%lld\r\n"
                             "Content-Length: 0\r\nAccess-Control-Allow-Origin: *\r\n\r\n", size);
            send_all(s, h, (size_t)n);
            if (fd >= 0) close(fd);
            if (cc_fs_log && !fs->local) cc_fs_log(method, path, range, 416);
            if (!keep) break;
            continue;
        }
        long long count = size > 0 ? b - a + 1 : 0;
        char h[1024];
        int n = snprintf(h, sizeof h,
                         "HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %lld\r\nAccept-Ranges: bytes\r\n"
                         "Access-Control-Allow-Origin: *\r\nAccess-Control-Expose-Headers: Content-Length, "
                         "Content-Range, Accept-Ranges\r\nCache-Control: no-store\r\nConnection: %s\r\n",
                         code, code == 206 ? "Partial Content" : "OK", e.ctype, count, keep ? "keep-alive" : "close");
        if (code == 206) n += snprintf(h + n, sizeof h - (size_t)n, "Content-Range: bytes %lld-%lld/%lld\r\n", a, b, size);
        n += snprintf(h + n, sizeof h - (size_t)n, "\r\n");
        if (cc_fs_log && !fs->local) cc_fs_log(method, path, range, code);
        int ok = send_all(s, h, (size_t)n) == 0;
        if (ok && !head_only) {
            long long off = a, left = count;
            while (left > 0 && ok && !atomic_load(&fs->stop)) {
                size_t want = left > 256 * 1024 ? 256 * 1024 : (size_t)left;
                ssize_t got;
                if (fd >= 0) {
                    got = pread(fd, chunk, want, off);
                } else {
                    memcpy(chunk, e.data + off, want);
                    got = (ssize_t)want;
                }
                if (got <= 0) { ok = 0; break; }
                if (send_all(s, chunk, (size_t)got) < 0) { ok = 0; break; }
                atomic_fetch_add(&fs->bytes, got);
                off += got;
                left -= got;
            }
        }
        if (fd >= 0) close(fd);
        if (!ok || !keep) break;
    }
    free(chunk);
    close(s);
    atomic_fetch_sub(&fs->conns, 1);
    return NULL;
}

static void *accept_thread(void *arg) {
    cc_fs *fs = arg;
    while (!atomic_load(&fs->stop)) {
        int c = accept(fs->sock, NULL, NULL);
        if (c < 0) {
            if (errno == EINTR) continue;
            if (atomic_load(&fs->stop)) break;
            continue;
        }
        if (atomic_load(&fs->conns) >= MAX_CONN) {
            close(c);
            continue;
        }
        conn_arg *ca = malloc(sizeof *ca);
        if (!ca) { close(c); continue; }
        ca->fs = fs;
        ca->s = c;
        atomic_fetch_add(&fs->conns, 1);
        pthread_t t;
        if (pthread_create(&t, NULL, conn_thread, ca) != 0) {
            atomic_fetch_sub(&fs->conns, 1);
            close(c);
            free(ca);
            continue;
        }
        pthread_detach(t);
    }
    return NULL;
}

static cc_fs *start(int port, int local, char *err, size_t errlen);
cc_fs *cc_fs_start(int port, char *err, size_t errlen) { return start(port, 0, err, errlen); }
cc_fs *cc_fs_start_local(int port, char *err, size_t errlen) { return start(port, 1, err, errlen); }

static cc_fs *start(int port, int local, char *err, size_t errlen) {
    cc_fs *fs = calloc(1, sizeof *fs);
    if (!fs) return NULL;
    pthread_mutex_init(&fs->mu, NULL);
    fs->sock = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1;
    setsockopt(fs->sock, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a = { .sin_len = sizeof a, .sin_family = AF_INET, .sin_port = htons((uint16_t)port),
                             .sin_addr.s_addr = htonl(local ? INADDR_LOOPBACK : INADDR_ANY) };
    socklen_t al = sizeof a;
    if (fs->sock < 0 || bind(fs->sock, (struct sockaddr *)&a, sizeof a) < 0 || listen(fs->sock, 16) < 0 ||
        getsockname(fs->sock, (struct sockaddr *)&a, &al) < 0) {
        snprintf(err, errlen, "HTTP server: %s", strerror(errno));
        if (fs->sock >= 0) close(fs->sock);
        free(fs);
        return NULL;
    }
    fs->port = ntohs(a.sin_port);
    fs->local = local;  // the relay: its requests aren't the Chromecast's, so they aren't logged
    if (pthread_create(&fs->thread, NULL, accept_thread, fs) != 0) {
        close(fs->sock);
        free(fs);
        return NULL;
    }
    return fs;
}

int cc_fs_port(cc_fs *fs) { return fs ? fs->port : 0; }

void cc_fs_stats(cc_fs *fs, long *requests, long long *bytes, int *open_connections) {
    if (requests) *requests = atomic_load(&fs->requests);
    if (bytes) *bytes = atomic_load(&fs->bytes);
    if (open_connections) *open_connections = atomic_load(&fs->conns);
}

void cc_fs_stop(cc_fs *fs) {
    if (!fs) return;
    atomic_store(&fs->stop, 1);
    shutdown(fs->sock, SHUT_RDWR);
    close(fs->sock);
    pthread_join(fs->thread, NULL);
    // Connection threads end at their next read or write; give them a moment before the entries go.
    for (int i = 0; i < 50 && atomic_load(&fs->conns) > 0; i++) usleep(20000);
    if (atomic_load(&fs->conns) > 0) return;  // still busy: leave it allocated rather than free under them
    for (int i = 0; i < fs->n; i++) free(fs->e[i].data);
    pthread_mutex_destroy(&fs->mu);
    free(fs);
}
