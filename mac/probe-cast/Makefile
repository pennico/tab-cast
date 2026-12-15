# SPDX-License-Identifier: GPL-3.0-or-later
# probe-cast: the Chromecast probe (see probe-cast.m) on castcore. Apple silicon and Intel, macOS 13+.
#   make            build/probe-cast and build/probe-cast.app (same program; the app holds the permissions)

CC      = clang
ARCH    = -arch arm64 -arch x86_64 -mmacosx-version-min=13.0
CFLAGS  = -O2 -g -Wall -Wextra -Wno-unused-parameter $(ARCH) -I../castcore
CORE    = ../castcore/cc_json.c ../castcore/cc_proto.c ../castcore/cc_chan.c ../castcore/cc_discover.c \
          ../castcore/cc_dev.c ../castcore/cc_rtp.c ../castcore/cc_stream.c ../castcore/cc_fileserve.c \
          ../castcore/cc_subs.c ../castcore/cc_avenc.c
OBJS    = $(patsubst ../castcore/%.c,build/obj/%.o,$(CORE))
LIBS    = -framework Foundation -framework ScreenCaptureKit -framework VideoToolbox -framework CoreMedia \
          -framework CoreVideo -framework CoreGraphics -framework CoreText -framework AudioToolbox \
          -framework Network -framework Security
APP     = build/probe-cast.app

SIGN_NAME := Local Mac Apps Signing
ifeq ($(origin SIGN_ID),undefined)
SIGN_ID := $(shell security find-identity -p codesigning 2>/dev/null | grep -q '"$(SIGN_NAME)"' && echo '$(SIGN_NAME)' || echo -)
endif

all: $(APP)/Contents/MacOS/probe-cast

build/obj/%.o: ../castcore/%.c ../castcore/*.h
	@mkdir -p build/obj
	$(CC) $(CFLAGS) -c -o $@ $<

build/probe-cast: probe-cast.m $(OBJS) ../castcore/*.h
	$(CC) $(CFLAGS) -fobjc-arc -o $@ probe-cast.m $(OBJS) $(LIBS)

$(APP)/Contents/MacOS/probe-cast: build/probe-cast Info.plist
	@mkdir -p "$(APP)/Contents/MacOS"
	cp Info.plist "$(APP)/Contents/Info.plist"
	cp build/probe-cast "$(APP)/Contents/MacOS/probe-cast"
	codesign --force --sign "$(SIGN_ID)" "$(APP)" 2>/dev/null || codesign --force --sign - "$(APP)"
	codesign --force --sign "$(SIGN_ID)" build/probe-cast 2>/dev/null || true

clean:
	rm -rf build

.PHONY: all clean
