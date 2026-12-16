# Tab Cast — update site

Update site for Tab Cast (tablet) and Tab Cast TV. It holds no source code: that is at
https://github.com/pennico/tab-cast (GPL-3.0-or-later).

- `repo/`: an F-Droid repository with the signed **Tab Cast** and **Tab Cast TV** APKs and the signed index. Both
  apps update themselves from it (and any F-Droid client can read it):

      https://pennico.github.io/tab-cast-fdroid/repo

  Check the repository fingerprint against the one you were given.

## Licence

Tab Cast and Tab Cast TV are free software under the GNU General Public License, version 3 or (at your option) any
later version: the full text is in `LICENSE`. The source code of each APK is the tag `v<versionName>` of
https://github.com/pennico/tab-cast (the APK files are named `<applicationId>_<versionCode>.apk`; the index and any
F-Droid client show the versionName of each). The third-party components inside the APKs,
their licences and their sources are listed in that tag's `THIRD_PARTY.md`, and both apps
show the same on their "Licences and source code" page.
