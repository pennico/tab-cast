# SPDX-License-Identifier: GPL-3.0-or-later
# Tab Cast for Mac: a menu-bar app for Tab Cast TV and Chromecasts without Google TV. Universal (Apple silicon and Intel), macOS 13+.
#   make            build "build/Tab Cast.app"
#   make test       the C tests (send queue), with sanitizers
#   make install    copy to ~/Applications as the only registered copy (tools/mac-install.sh)

CC      = clang
ARCH    = -arch arm64 -arch x86_64 -mmacosx-version-min=13.0
CFLAGS  = -O2 -Wall -Wextra -fobjc-arc $(ARCH) -Isrc -Icastcore
LIBS    = -framework Foundation -framework AppKit -framework ScreenCaptureKit -framework VideoToolbox -framework MediaPlayer \
          -framework CoreMedia -framework CoreVideo -framework CoreGraphics -framework CoreAudio \
          -framework ApplicationServices -framework IOKit -framework Security -framework AudioToolbox -framework Network
SRCS    = src/app.m src/engine.m src/macos.m src/check.m src/chromecast.m src/filecast.m src/convert.m src/relay.m src/weblink.m src/update.m src/link.c src/sendq.c
HDRS    = src/check.h src/engine.h src/macos.h src/link.h src/sendq.h src/chromecast.h src/filecast.h src/convert.h src/relay.h src/weblink.h src/update.h castcore/*.h
# castcore: the Chromecast sender in plain C (castcore/README.md), built on its own (no ARC, its own warnings).
CORE    = castcore/cc_json.c castcore/cc_proto.c castcore/cc_chan.c castcore/cc_discover.c castcore/cc_dev.c \
          castcore/cc_rtp.c castcore/cc_stream.c castcore/cc_fileserve.c castcore/cc_subs.c castcore/cc_avenc.c
COREOBJ = $(patsubst castcore/%.c,build/core/%.o,$(CORE))
APP     = build/Tab Cast.app

# Signed with the local code-signing identity when the login keychain has one: macOS then ties the screen, sound,
# network and accessibility permissions to the certificate, so they survive rebuilds. Ad hoc otherwise.
SIGN_NAME := Local Mac Apps Signing
ifeq ($(origin SIGN_ID),undefined)
SIGN_ID := $(shell security find-identity -p codesigning 2>/dev/null | grep -q '"$(SIGN_NAME)"' && echo '$(SIGN_NAME)' || echo -)
endif

all: build/app.stamp

build/core/%.o: castcore/%.c castcore/*.h
	@mkdir -p build/core
	$(CC) -O2 -Wall -Wextra -Wno-unused-parameter $(ARCH) -c -o $@ $<

build/tabcast: $(SRCS) $(HDRS) $(COREOBJ)
	@mkdir -p build
	$(CC) $(CFLAGS) -o $@ $(SRCS) $(COREOBJ) $(LIBS)

# A stamp file: make can't name a target with a space ("Tab Cast.app").
build/app.stamp: build/tabcast Info.plist Resources/AppIcon.icns
	@mkdir -p "$(APP)/Contents/MacOS" "$(APP)/Contents/Resources"
	cp Info.plist "$(APP)/Contents/Info.plist"
	cp Resources/AppIcon.icns "$(APP)/Contents/Resources/AppIcon.icns"
	cp build/tabcast "$(APP)/Contents/MacOS/tabcast"
	codesign --force --sign "$(SIGN_ID)" "$(APP)" 2>/dev/null || codesign --force --sign - "$(APP)"
	@touch $@

test:
	@mkdir -p build
	$(CC) -O1 -g -Wall -Wextra -fsanitize=address,undefined -o build/test_sendq tests/test_sendq.c src/sendq.c
	./build/test_sendq
	$(CC) -O1 -g -Wall -Wextra -fobjc-arc -fsanitize=address,undefined -o build/test_relay tests/test_relay.m src/relay.m build/core/cc_fileserve.o -Icastcore -framework Foundation
	./build/test_relay
	$(CC) -O1 -g -Wall -Wextra -fobjc-arc -fsanitize=address,undefined -o build/test_update tests/test_update.m src/update.m -framework Foundation -framework Security
	./build/test_update
	$(MAKE) -C castcore test

install: build/app.stamp
	tools/mac-install.sh "$(APP)"

# For another Mac (also an Intel one: the app is universal) and for a GitHub release: the app zipped with its
# signature, the steps to open it the first time (it isn't notarized, so macOS asks once) and SHA256SUMS, named as the
# release carries them (the updater, src/update.m, looks for tab-cast-mac-<version>.zip and its SHA256SUMS line).
# Refuses an app signed ad hoc: the released versions only install an update signed with their certificate.
VERSION := $(shell /usr/libexec/PlistBuddy -c 'Print CFBundleShortVersionString' Info.plist)
dist: build/app.stamp
	@rm -rf build/dist && mkdir -p build/dist
	codesign --verify --strict "$(APP)"
	@codesign -d -r- "$(APP)" 2>&1 | grep -q 'certificate leaf' || { echo "dist: the app is signed ad hoc (no '$(SIGN_NAME)' certificate): not for a release" >&2; exit 1; }
	ditto -c -k --sequesterRsrc --keepParent "$(APP)" "build/dist/tab-cast-mac-$(VERSION).zip"
	cp packaging/INSTALL.txt build/dist/INSTALL-mac.txt
	cd build/dist && shasum -a 256 "tab-cast-mac-$(VERSION).zip" > SHA256SUMS
	@echo "build/dist: $$(ls build/dist | tr '\n' ' ')"

clean:
	rm -rf build

.PHONY: all test install dist clean
