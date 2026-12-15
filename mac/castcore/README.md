# castcore

A Google Cast sender in plain C for Chromecasts that run no apps of our own (the ones without Google TV). It uses
only the receivers that are built into every Chromecast, so it needs no Google account and no registered receiver
app. It is shared by Tab Cast for Mac and, later, the iPhone app. Apple frameworks only (Network, dns_sd, CommonCrypto,
VideoToolbox, AudioToolbox); no third-party code.

| File | What it does |
|---|---|
| `cc_discover.c` | mDNS/DNS-SD browse for `_googlecast._tcp`, resolve to address, port and TXT (name, model) |
| `cc_chan.c` | CASTV2: TLS to port 8009 (Network.framework; the device certificate is self-signed and accepted), 4-byte length + `CastMessage`, inbox, heartbeat |
| `cc_proto.c` | the `CastMessage` protobuf envelope, encoded and decoded by hand, bounds-checked |
| `cc_json.c` | a small JSON tokenizer (caller's token array, depth limit, every bound checked) and writer |
| `cc_dev.c` | platform receiver (status, launch, stop, volume) and the Default Media Receiver (`CC1AD845`: LOAD with a WebVTT text track, PLAY, PAUSE, SEEK, STOP) |
| `cc_rtp.c` | Cast RTP packets, the Sender Report, the receiver's RTCP (reports, Cast feedback with NACKs and ACKs, picture loss, extended reports, frame logs), and frame encryption |
| `cc_stream.c` | Cast Streaming sender: launches the mirroring receiver (`0F5096E8`), OFFER/ANSWER, paced UDP, retransmits on NACK, kickstart, Sender Reports for lip sync, key frames on picture loss |
| `cc_fileserve.c` | HTTP/1.1 server for the Chromecast to fetch from: Range, HEAD, CORS, random paths |
| `cc_subs.c` | SubRip to WebVTT (the receiver reads WebVTT only) |
| `cc_avenc.c` | VideoToolbox H.264 (Annex-B) and AudioToolbox Opus/AAC encoders |

Notes from building it:
- Frame encryption is AES-128-CTR with a 128-bit counter. CommonCrypto's CTR mode carries only within the low 64 bits,
  so the keystream is made from AES-ECB (`cs_frame_crypt`, tested against hand-computed blocks).
- Chromium's Open Screen library (BSD-3) was the reference for the wire formats; it is read, not built or linked.
- Everything the Chromecast sends goes through bounds-checked parsers with host tests and a fuzz target.

```
make test        # host tests under AddressSanitizer + UndefinedBehaviorSanitizer
make fuzz        # mutation run over the parsers (FUZZ_SECS=60); tests/fuzz_castcore.c is also a libFuzzer target
```

The probe that measured it on a real dongle is `../probe-cast/`.
