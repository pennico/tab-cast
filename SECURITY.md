# Security policy

## Reporting a vulnerability

Please report security issues **privately** through GitHub's private vulnerability reporting:
[Security tab → "Report a vulnerability"](https://github.com/pennico/tab-cast/security/advisories/new). Only the
maintainer can see the report.

Please don't open a public issue with security details. If the form is unavailable, open an issue that only asks for
a private channel, without details. You can expect an acknowledgement within a week. Fixes go to `main` and into a
new release of both apps on the update site; there are no maintained release branches, so only the latest release
is supported.

## Security model

Tab Cast runs on your own devices on a Wi-Fi you trust. README.md, "Network and privacy", lists what crosses the
Wi-Fi unencrypted and every host the apps contact on their own; in short:

- **Local network, no encryption.** The tablet ↔ TV link, the web remote, the relay, the film server and FCast are
  plain TCP/HTTP on the local Wi-Fi. Pairing stops other devices from *controlling* the TV; it does not stop someone
  on the same Wi-Fi from reading the traffic.
- **Pairing.** An unpaired device may only pair, ping and say goodbye; the TV gives it no name, screen or app details.
- **The relay** fetches only from the hosts of the cast it serves and refuses others.
- **Updates.** Both apps update from the signed F-Droid index on the update site; the APKs are release-signed and an
  update with another signer does not install. yt-dlp updates are checked against the release's published SHA-256
  sums.
- **Bundled native code.** The tablet app ships youtubedl-android's Python build (OpenSSL, SQLite, Expat and others,
  THIRD_PARTY.md); their versions are recorded with each release (AGENTS.md, release checklist) and move when that
  library is updated.
- **No telemetry**, no analytics, no crash reporting; logs stay on the device until you share them, with query
  strings removed unless the Detailed log is on.

## In scope

- controlling the TV or the tablet from a device that is not paired;
- the relay or the film server fetching or serving something outside the current cast;
- the apps installing an update that is not signed with the release key, or a yt-dlp that does not match its sums;
- cookies or tokens going to a host other than the cast's own;
- a crash or hang caused by a message on the link or the web remote.

## Out of scope

- reading the unencrypted local traffic from the same Wi-Fi (documented; use a network you trust);
- what a website or stream does in the in-app browser beyond Android's WebView sandbox;
- sites that refuse to play on the TV.
