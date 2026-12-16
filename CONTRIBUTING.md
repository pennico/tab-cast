# Contributing

Thanks for your interest in Tab Cast. Issues and pull requests are welcome; read README.md (what it does, limits,
build and test) and AGENTS.md (rules, release steps, where to look when something fails) first.

## Ground rules

- **Keep it general.** No site rules, header or token tricks or relay tweaks aimed at particular unofficial sites.
  Test on legitimate sources (archive.org, PeerTube, the hls.js and Mux samples, TED, news sites).
- **Kotlin for the apps, C for pure per-pixel work** in `native/` (host-tested with `make -C native test`).
- **No secrets, personal data, host names, local addresses or device names** in the tree or in commit messages.
  Keystores never go into git. `scripts/scan-private.sh` must pass; author and committer should be GitHub noreply
  addresses.
- **The link stays compatible one version back** (the TV may update before the tablet): new message types are
  ignored by the old side, new keys are optional (AGENTS.md, "Modules").

## Development

```sh
. tools/env.sh            # JDK 17 + Android SDK (README, "Build and test")
tools/build.sh --pair     # host C tests, lint (0 issues), JVM/Robolectric tests, both debug APKs
scripts/scan-private.sh
```

Debug APKs are signed with a debug key and do not install over the release-signed apps; uninstalling them loses
pairing and settings.

## Dependencies

- Gradle checks every download against `gradle/verification-metadata.xml` (SHA-256). After changing a dependency,
  regenerate it as README, "Dependency verification", describes and check that only the new versions appear.
- A library version change also updates `THIRD_PARTY.md` (version, licence, exact source) and the apps' licences
  page (`python3 tools/make-licences.py`; `--check` must pass). `tools/release.sh` refuses an APK whose native parts
  `THIRD_PARTY.md` does not name.

## Pull requests

1. Fork, create a branch, and make your change with a minimal diff.
2. Add or update tests for the behaviour you changed.
3. Open a pull request against `main` describing what changed and how you tested it (on which devices).

Security issues go through private reporting, not issues or pull requests: see [SECURITY.md](SECURITY.md).

By contributing you agree that your contribution is licensed under the GPL-3.0-or-later ([LICENSE](LICENSE)).
