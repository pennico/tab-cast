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
int cc_fs_port(cc_fs *fs);
// Registers a file; writes its path ("/<random>/<name>") into url_path.
int cc_fs_add_file(cc_fs *fs, const char *path, const char *content_type, char *url_path, size_t cap);
// Registers a copy of a buffer.
int cc_fs_add_data(cc_fs *fs, const char *name, const void *data, size_t len, const char *content_type,
                   char *url_path, size_t cap);
void cc_fs_stats(cc_fs *fs, long *requests, long long *bytes, int *open_connections);
void cc_fs_stop(cc_fs *fs);

// Parses a Range header against a size: 1 = one satisfiable range [start, end], 0 = no usable Range (send it
// all), -1 = not satisfiable (416). Only single byte ranges are honoured.
int cc_parse_range(const char *h, long long size, long long *start, long long *end);

// Optional: called for every request (method, path, range header or "", status).
extern void (*cc_fs_log)(const char *method, const char *path, const char *range, int status);

#endif
