# SPDX-License-Identifier: GPL-3.0-or-later
# castcore: Google Cast sender core in C (CASTV2 control, Default Media Receiver, Cast Streaming), for Tab Cast for Mac
# and later the iPhone app.
#   make test     host tests with address + undefined-behaviour sanitizers
#   make fuzz     a mutation run over the parsers (ASan/UBSan; FUZZ_SECS=60)

CC     = clang
WARN   = -Wall -Wextra -Wshadow -Wno-unused-parameter
SAN    = -fsanitize=address,undefined -fno-omit-frame-pointer -g -O1
PURE   = cc_json.c cc_proto.c cc_rtp.c cc_subs.c cc_fileserve.c
FUZZ_SECS ?= 60

test: build/test_castcore
	./build/test_castcore

build/test_castcore: tests/test_castcore.c $(PURE) *.h
	@mkdir -p build
	$(CC) $(WARN) $(SAN) -o $@ tests/test_castcore.c $(PURE)

build/fuzz_castcore: tests/fuzz_castcore.c $(PURE) *.h
	@mkdir -p build
	$(CC) $(WARN) $(SAN) -DFUZZ_STANDALONE -o $@ tests/fuzz_castcore.c $(PURE)

fuzz: build/fuzz_castcore
	./build/fuzz_castcore $(FUZZ_SECS)

clean:
	rm -rf build

.PHONY: test fuzz clean
