# probe-cast

A command-line probe on `../castcore`: does a Chromecast without Google TV do what Tab Cast for Mac needs with its
built-in receivers alone?

```
make                                   # build/probe-cast and build/probe-cast.app (the same program)
build/probe-cast list                  # gate 0: discovery, CASTV2 over TLS, status, firmware
build/probe-cast play FILM.mp4 --sub FILM.srt --hold 60
                                       # gate 1: Default Media Receiver plays a file served from this Mac
build/probe-cast mirror --secs 3600 --busy
                                       # gate 2: Cast Streaming (mirroring receiver), H.264 + Opus
open -W build/probe-cast.app --args mirror --source screen --secs 60 --log run.txt
                                       # the real screen and sound (needs the app's screen-recording permission)
```

Common options: `--device NAME` or `--ip ADDR`, `--log FILE`, `--json FILE` (a summary), `--trace` (every CASTV2
message). `mirror`: `--size 720|1080`, `--fps`, `--mbps`, `--delay MS` (the receiver's target playout delay),
`--audio opus|aac|none`, `--busy` (random blocks so the encoder spends its whole bit rate), `--no-hack` (payload types
by codec instead of 127/96 as Chrome sends).

The mirror report every 10 s comes partly from the receiver itself: its frame log (asked for in the OFFER) says how
many frames it played and how late, and its Cast feedback says what arrived. The test pattern has a frame counter, a
row of boxes (one lit per frame), a bar crossing every 2 s and a white flash with a 1 kHz beep at each whole second:
flash and beep together on the TV means sound and picture are in sync.

The app wrapper exists for macOS permissions: Local Network (to reach the Chromecast), incoming connections (the
firewall asks once; the Chromecast fetches files from the probe) and Screen Recording (for `--source screen`).
