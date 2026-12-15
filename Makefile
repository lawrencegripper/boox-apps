# Android app (android/), Rust hub + CLI (rust/), /reader skill (skill/).
SHELL := /bin/bash
READER := skill/bin/reader
APK := out/reader.apk
PKG := xyz.gripdev.reader

TUNNEL_SO := android/app/src/main/jniLibs/arm64-v8a/libreader_android.so

.PHONY: help hub-build build-host tunnel build install run run-todo logs screenshot hub hub-stop hub-restart hub-log status trace test-hub test-todo test-iroh open reverse clean

help: ## List targets
	@grep -E '^[a-z-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "  %-12s %s\n", $$1, $$2}'

build-host: ## Set up a remote Linux build host over ssh: make build-host HOST=user@host
	scripts/build-host.sh "$(HOST)"

tunnel: ## Cross-compile the iroh tunnel (rust/reader-android) for arm64 (local or build host)
	scripts/build-tunnel.sh

$(TUNNEL_SO):
	scripts/build-tunnel.sh

build: $(TUNNEL_SO) ## Build the debug APK into out/reader.apk (local or build host)
	scripts/build.sh

install: build ## Build, install over adb and launch
	adb install -r $(APK)
	$(MAKE) run

run: ## Launch the app on the tablet
	adb shell am force-stop $(PKG)
	adb shell am start -n $(PKG)/.LibraryActivity >/dev/null

run-todo: ## Launch the todo app on the tablet
	adb shell am start -n $(PKG)/.TodoActivity >/dev/null

logs: ## Follow the app's logcat
	adb logcat --pid="$$(adb shell pidof $(PKG))"

screenshot: ## Save a tablet screenshot to out/screen.png
	@mkdir -p out && adb exec-out screencap -p > out/screen.png && echo out/screen.png

hub-build: ## Build the Rust hub + CLI into skill/bin/reader
	cd rust && cargo build --release -p reader
	mkdir -p skill/bin && cp rust/target/release/reader $(READER).new && mv $(READER).new $(READER)

$(READER):
	$(MAKE) hub-build

hub: $(READER) ## Start the hub (no-op if running)
	$(READER) serve

hub-stop: $(READER) ## Stop the hub
	$(READER) stop

hub-restart: hub-stop hub ## Restart the hub

hub-log: ## Follow the hub log
	tail -f $${READER_STATE:-$$HOME/.cache/reader}/hub.log

status: $(READER) ## Docs and threads known to the hub
	$(READER) status

trace: $(READER) ## Recent traces across tablet and hub: make trace [T=#N|doc|trace_id]
	$(READER) trace $(T)

test-hub: hub-build ## Hub contract tests on a scratch port
	READER_BIN=$(CURDIR)/$(READER) scripts/hub-test.sh

test-todo: hub-build ## Todo contract tests on a scratch port
	READER_BIN=$(CURDIR)/$(READER) scripts/todo-test.sh

test-iroh: hub-build ## Pairing and auth over iroh on a scratch port
	scripts/iroh-test.sh $(CURDIR)/$(READER)

open: $(READER) ## Open a doc on the tablet: make open DOC=path/to/doc.md
	$(READER) open "$(DOC)"

reverse: ## Re-link the tablet to the hub over USB
	adb reverse tcp:$${READER_PORT:-8787} tcp:$${READER_PORT:-8787}

clean: ## Remove local build output
	rm -rf out
