// SPDX-License-Identifier: GPL-3.0-or-later
//
// A session with one Chromecast over CASTV2: the platform receiver (status, launching and stopping apps, volume) and
// the Default Media Receiver's media channel (LOAD with text tracks, PLAY, PAUSE, SEEK, STOP, status).
// Requests carry a requestId and wait for the answer with the same id; everything else that arrives meanwhile
// (status updates) is folded into the fields below.

#ifndef CC_DEV_H
#define CC_DEV_H

#include <stddef.h>

#include "cc_chan.h"

#define CC_APP_DEFAULT_MEDIA "CC1AD845"
#define CC_APP_MIRRORING "0F5096E8"         // Cast Streaming, audio and video
#define CC_APP_MIRRORING_AUDIO "85CDB22F"   // Cast Streaming, audio only

typedef struct {
    cc_chan *ch;
    char sender[32];      // our id, "sender-<random>"
    int req;
    // RECEIVER_STATUS
    int have_status;
    double volume;
    int muted;
    char app_id[32], app_name[128], session_id[128], transport_id[128];
    int connected_app;    // we sent CONNECT to transport_id
    int app_closed;       // the app closed our virtual connection (or another sender took over)
    // MEDIA_STATUS (Default Media Receiver)
    long long media_session;
    char player_state[32], idle_reason[64];
    double current_time, duration;
    long long media_at_ms;  // when current_time was reported (monotonic ms, the clock of cc_dev_now_ms)
    double rate;          // playbackRate
    int active_tracks;    // how many active track ids
    long media_updates;   // counts MEDIA_STATUS messages (to notice a change)
    char err[256];
} cc_dev;

int cc_dev_open(cc_dev *d, const char *host, int port, char *err, size_t errlen);
void cc_dev_close(cc_dev *d);

// Sends {"requestId":N,<fields>} (fields formatted like printf, without braces) and waits for the answer with that
// requestId. Returns 0 with the answer's "type" in type_out (and the whole answer in *reply if reply is not NULL;
// free() it), or -1 on timeout or a closed connection.
int cc_dev_request(cc_dev *d, const char *ns, const char *dst, int timeout_ms, char *type_out, size_t type_cap,
                   char **reply, const char *fields_fmt, ...) __attribute__((format(printf, 8, 9)));
// Sends without waiting.
int cc_dev_send(cc_dev *d, const char *ns, const char *dst, const char *json);
// Waits for a message on ns whose integer field `key` equals id (e.g. "seqNum" for the webrtc channel).
int cc_dev_wait_id(cc_dev *d, const char *ns, const char *key, long long id, int timeout_ms, char **reply);
// Reads what arrives for ms milliseconds and updates the status fields. -1 when the connection closed.
int cc_dev_poll(cc_dev *d, int ms);

int cc_dev_get_status(cc_dev *d);
// Launches app_id (or joins it if it is already running) and connects to it. 0 on success.
int cc_dev_launch(cc_dev *d, const char *app_id, int timeout_ms);
int cc_dev_stop_app(cc_dev *d);
int cc_dev_set_volume(cc_dev *d, double level);
int cc_dev_set_muted(cc_dev *d, int muted);

typedef struct {
    const char *url;
    const char *content_type;   // "video/mp4", "application/x-mpegURL", ...
    const char *title;
    const char *subtitle_url;   // WebVTT (or TTML), or NULL
    const char *subtitle_type;  // "text/vtt" (NULL) or "application/ttml+xml"
    const char *subtitle_lang;  // "en", ...
    int subtitles_off;          // load the track but don't show it
    const char *hls_segment_format;        // HLS: "ts" or "fmp4" (NULL: the receiver guesses)
    const char *hls_video_segment_format;  // HLS: "mpeg2_ts" or "fmp4"
    double start;               // seconds
    int live;                   // streamType LIVE instead of BUFFERED
} cc_load;

// LOAD into the Default Media Receiver (launch it first). 0 when it answered MEDIA_STATUS.
int cc_media_load(cc_dev *d, const cc_load *l, int timeout_ms);
// "PLAY", "PAUSE", "STOP".
int cc_media_cmd(cc_dev *d, const char *type);
int cc_media_seek(cc_dev *d, double seconds);
int cc_media_status(cc_dev *d);
// Turns the subtitle track (id 1) on or off.
int cc_media_subtitles(cc_dev *d, int on);
// Where the media is now: current_time moved on by the time since it was reported while PLAYING.
double cc_media_position(const cc_dev *d);
long long cc_dev_now_ms(void);

#endif
