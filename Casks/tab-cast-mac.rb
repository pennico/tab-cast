# SPDX-License-Identifier: GPL-3.0-or-later
# Homebrew cask for Tab Cast for Mac. This repository is its own tap:
#   brew tap pennico/tab-cast https://github.com/pennico/tab-cast
#   brew install --cask tab-cast-mac
# version and sha256 are rewritten by tools/mac-cask.sh after each Mac release.
cask "tab-cast-mac" do
  version "0.7.1"
  sha256 "5920331f141723077a73b1a29d14b74dbdd7ddb997337dc839e7fbdcc0774388"

  url "https://github.com/pennico/tab-cast/releases/download/mac-v#{version}/tab-cast-mac-#{version}.zip"
  name "Tab Cast"
  desc "Menu bar app that sends a window, the screen or files to a TV or Chromecast"
  homepage "https://github.com/pennico/tab-cast"

  # Mac releases are tagged mac-v<version>; the Android releases (v<version>) are not this app.
  livecheck do
    url :url
    regex(/^mac[._-]v?(\d+(?:\.\d+)+)$/i)
    strategy :github_releases
  end

  auto_updates true
  depends_on macos: ">= :ventura"

  app "Tab Cast.app"

  zap trash: [
    "~/Library/Caches/dk.pennico.tabcast.mac",
    "~/Library/HTTPStorages/dk.pennico.tabcast.mac",
    "~/Library/Preferences/dk.pennico.tabcast.mac.plist",
    "~/Library/Saved Application State/dk.pennico.tabcast.mac.savedState",
  ]

  caveats <<~EOS
    Tab Cast is not notarized by Apple, so macOS blocks its first launch.
    Open it once, click Done (or Cancel), then go to System Settings > Privacy & Security,
    click Open Anyway next to "Tab Cast was blocked", and confirm with Open.
    macOS asks only once. After that the app updates itself.
  EOS
end
