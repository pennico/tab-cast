// SPDX-License-Identifier: GPL-3.0-or-later
//
// A small HTTP/1.1 server for the Chromecast to fetch from: files from disk and buffers in memory (subtitles), each
// under a random path, with Range requests (seeking), HEAD, and CORS headers (the receiver fetches text tracks and
// HLS with XMLHttpRequest). Anything not registered is 404. One thread per connection, at most 16 at once.

#ifndef CC_FILESERVE_H
#define CC_FILESERVE_H

#include <stddef.h>

typedef struct cc_fs cc_fs;

// Listens on all IPv4 addresses, port 0 = any free port.
cc_fs *cc_fs_start(int port, char *err, size_t errlen);
// Listens on 127.0.0.1 only: for what must stay on this Mac (the link relay, which holds a site's cookies).
cc_fs *cc_fs_start_local(int port, char *err, size_t errlen);
int cc_fs_port(cc_fs *fs);
// Registers a file; writes its path ("/<random>/<name>") into url_path.
int cc_fs_add_file(cc_fs *fs, const char *path, const char *content_type, char *url_path, size_t cap);
// Registers a copy of a buffer.
int cc_fs_add_data(cc_fs *fs, const char *name, const void *data, size_t len, const char *content_type,
                   char *url_path, size_t cap);
// A folder whose files are made while they are served (HLS segments from a live conversion): "<url_path>/<file>"
// is dir/<file> when <file> is a plain name (cc_fs_plain_name). ready(ctx, file) runs first, outside every lock, and
// may block until the file is complete: 0 serves it, -1 answers 404. Content types by extension (.m3u8, .ts, .m4s,
// .mp4, .vtt, .aac).
typedef int (*cc_fs_ready)(void *ctx, const char *file);
int cc_fs_add_dir(cc_fs *fs, const char *name, const char *dir, cc_fs_ready ready, void *ctx, char *url_path,
                  size_t cap);
// Answers "<url_path>/<file>" (file a plain name) itself: handler(ctx, method, file, range header or "", socket)
// writes the whole response and returns 1 to keep the connection, 0 to close it. Runs outside every lock.
typedef int (*cc_fs_handler)(void *ctx, const char *method, const char *file, const char *range, int sock);
int cc_fs_add_handler(cc_fs *fs, const char *name, cc_fs_handler handler, void *ctx, char *url_path, size_t cap);
// Sends all of a buffer (no SIGPIPE); 0 or -1. For handlers.
int cc_fs_send(int sock, const void *buf, size_t len);

// 1 when s is a plain file name: 1-128 of [A-Za-z0-9._-], not starting with '.'.
int cc_fs_plain_name(const char *s);

void cc_fs_stats(cc_fs *fs, long *requests, long long *bytes, int *open_connections);
void cc_fs_stop(cc_fs *fs);

// Parses a Range header against a size: 1 = one satisfiable range [start, end], 0 = no usable Range (send it
// all), -1 = not satisfiable (416). Only single byte ranges are honoured.
int cc_parse_range(const char *h, long long size, long long *start, long long *end);

// Optional: called for every request (method, path, range header or "", status).
extern void (*cc_fs_log)(const char *method, const char *path, const char *range, int status);

#endif
