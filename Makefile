# GNU Make before 3.82 ignores .SHELLFLAGS, so pipefail never runs and a failed
# xcodebuild can exit 0 through xcsift. Refuse that make.
MIN_MAKE_VERSION := 3.82
ifneq ($(MIN_MAKE_VERSION),$(firstword $(sort $(MAKE_VERSION) $(MIN_MAKE_VERSION))))
$(error GNU Make $(MIN_MAKE_VERSION)+ required for pipefail support; found $(MAKE_VERSION). Install a newer make, e.g. Homebrew make)
endif

# `pipefail` makes a `cmd | xcsift` recipe exit with xcodebuild's status, not xcsift's, so a
# failed build/test isn't masked when xcsift's summary exits 0. Requires bash, not /bin/sh.
SHELL := /bin/bash
.SHELLFLAGS := -o pipefail -c

SCHEME  := MC1
PROJECT := MC1.xcodeproj

# The full app suite runs on the project-standard iOS 27 simulator. Override SIM to retarget.
SIM ?= platform=iOS Simulator,name=iPhone 17e,OS=27.2

# Additional test options, including result-bundle paths and repetition settings.
XCODEBUILD_TEST_ARGS ?=

# Use suite-level selectors for Swift Testing; method-level selectors can run zero tests.
TEST_ARGS ?=
# Optional raw xcodebuild output. The caller creates the directory.
TEST_LOG ?=
# Shared build settings, e.g. a CI DerivedData path.
XCODEBUILD_TEST_FLAGS ?=
# Per-test execution timeout guard so wedged UI or StoreKit waiters fail deterministically.
XCODEBUILD_TIMEOUT_FLAGS ?= -test-timeouts-enabled YES -default-test-execution-time-allowance 120 -maximum-test-execution-time-allowance 300

# SKTestSession suites run on iOS 18 because iOS 26 simulators serve no products.
# Override STORE_SIM to pick another iOS 18 simulator.
STORE_SIM ?= platform=iOS Simulator,name=iPhone 16e,OS=18.6

# Every suite that constructs an SKTestSession. Keep in sync with the `.enabled(if:)`
# gates in MC1Tests; a suite missing here is never exercised on a products-serving runtime.
STORE_SUITES := \
	-only-testing:MC1Tests/StoreServiceTests \
	-only-testing:MC1Tests/StoreStatePurchaseTests \
	-only-testing:MC1Tests/AppearanceSelectionTests \
	-only-testing:MC1Tests/RefundLinkSectionTests \
	-only-testing:MC1Tests/ThemeServiceOwnershipTests

# Same-simulator xcodebuild test runs share one connection and hang.
# SIM_LOCK serializes them, reclaims a dead owner's lock, and releases it on exit.
# The calling recipe sets dest first. CI skips the lock. shlock cannot reclaim a dead owner.
SIM_LOCK = if [ -z "$$CI" ]; then \
		lock="/tmp/mc1-xcodebuild-$$(printf '%s' "$$dest" | tr -c 'A-Za-z0-9' '-').lock"; \
		waited=0; \
		while :; do \
			if ( set -C; echo $$$$ > "$$lock" ) 2>/dev/null; then break; fi; \
			owner=$$(cat "$$lock" 2>/dev/null); \
			if [ -z "$$owner" ] || ! ps -p "$$owner" >/dev/null 2>&1; then rm -f "$$lock"; continue; fi; \
			echo "==> waiting for simulator lock ($$dest), held by pid $$owner, $${waited}s elapsed"; sleep 2; \
			waited=$$((waited + 2)); \
		done; \
		trap 'rm -f "$$lock"' EXIT INT TERM HUP; \
	fi
SIM_ACQUIRE ?= $(SIM_LOCK)

# Heartbeat runs in the pipe consumer so its trap cannot replace SIM_LOCK's
# lock-release trap. Kill it after xcsift; macOS bash skips pipeline exit traps.
XCODEBUILD_HEARTBEAT_SEC ?= 30
XCSIFT_WITH_HEARTBEAT = { \
		echo "==> xcodebuild test ($$dest); xcsift summary at EOF" >&2; \
		SECONDS=0; \
		( while sleep $(XCODEBUILD_HEARTBEAT_SEC); do echo "==> still running $${SECONDS}s" >&2; done ) & \
		hb=$$!; \
		trap 'kill $$hb 2>/dev/null || true' EXIT; \
		xcsift -f toon; \
		sift=$$?; \
		kill $$hb 2>/dev/null || true; \
		wait $$hb 2>/dev/null || true; \
		exit $$sift; \
	}

.DEFAULT_GOAL := help
.PHONY: help generate test test-packages test-services test-app test-store mecp-sync complexity complexity-diff rust-check rust-ios rust-android rust-host-kotlin rust-ffi-test-swift rust-ffi-test-kotlin
# Package suites run on the host. The app and StoreKit passes use separate simulator OSes.
# .NOTPARALLEL keeps `make -j` from colliding on shared builds and simulators.
.NOTPARALLEL:

help: ## List available targets
	@grep -h -E '^[a-zA-Z0-9_-]+:.*?## .*$$' $(MAKEFILE_LIST) \
		| awk 'BEGIN {FS = ":.*?## "}; {printf "  %-14s %s\n", $$1, $$2}'

define DEV_YML_STUB
settings:
  base:
    DEVELOPMENT_TEAM: ""
endef
export DEV_YML_STUB

dev.yml:
	@echo "dev.yml not found, creating empty stub (set DEVELOPMENT_TEAM for local signing)"
	@echo "$$DEV_YML_STUB" > dev.yml

generate: dev.yml ## Regenerate MC1.xcodeproj from project.yml (xcodegen)
	xcodegen generate

mecp-sync: ## Vendor MECP language packs and conformance vectors for VER=vX.Y.Z
	@test -n "$(VER)" || { echo "usage: make mecp-sync VER=vX.Y.Z" >&2; exit 2; }
	scripts/mecp-sync.sh $(VER)

complexity: ## Report production cognitive complexity hotspots (moznion/cccc)
	python3 scripts/check-complexity.py

complexity-diff: ## Check touched production functions for cognitive complexity spikes
	python3 scripts/check-complexity.py --diff

test: test-packages test-app test-store ## Run package suites, app tests (iOS 27), and StoreKit tests (iOS 18)

test-packages: test-services ## Run Swift package suites on the macOS host

# A swift earlier on PATH can miss the selected Xcode SDK and fail the build.
# xcrun uses that SDK's swift. Override SWIFT to select another toolchain.
SWIFT ?= xcrun --sdk macosx swift

# SwiftPM's --no-parallel does not serialize Swift Testing suites on this toolchain.
# Width one also isolates suites that use process-wide state, including the persistent logger.
test-services: ## Run MC1Services transport/lifecycle tests on the macOS host
	mkdir -p tmp/swift-cache/modules tmp/swift-cache/spm tmp/swift-cache/tmp
	CLANG_MODULE_CACHE_PATH="$(WS_ROOT)/tmp/swift-cache/modules" \
	SWIFT_MODULE_CACHE_PATH="$(WS_ROOT)/tmp/swift-cache/modules" \
	TMPDIR="$(WS_ROOT)/tmp/swift-cache/tmp" \
	$(SWIFT) test --disable-sandbox --cache-path "$(WS_ROOT)/tmp/swift-cache/spm" --package-path MC1Services --no-parallel --experimental-maximum-parallelization-width 1

# Skip sysdiagnose collection. xcodebuild can spawn simctl diagnose after the
# suite and block the recipe for minutes even when every test passed.
test-app: generate ## Run the full app suite on iOS 27
	@dest='$(SIM)'; pool_xcode_flags=""; $(SIM_ACQUIRE); \
	xcodebuild test -project $(PROJECT) -scheme $(SCHEME) \
		-destination "$$dest" $(TEST_ARGS) \
		-parallel-testing-enabled NO $(XCODEBUILD_TEST_ARGS) \
		$(XCODEBUILD_TEST_FLAGS) $(XCODEBUILD_TIMEOUT_FLAGS) $$pool_xcode_flags \
		-collect-test-diagnostics never \
		2>&1 | { if [ -n "$(TEST_LOG)" ]; then tee "$(TEST_LOG)"; else cat; fi; } \
		| $(XCSIFT_WITH_HEARTBEAT)

test-store: generate ## Run every StoreKit/IAP SKTestSession suite on iOS 18.x
	@dest='$(STORE_SIM)'; store_xcode_flags=""; \
	case " $(XCODEBUILD_TEST_FLAGS) $(XCODEBUILD_TEST_ARGS) " in *" -derivedDataPath "*) ;; *) \
		if [ -d "$(WS_ROOT)/.derivedData" ] || [ "$${MC1_ISOLATE_DERIVED_DATA:-0}" = "1" ]; then \
			store_xcode_flags="-derivedDataPath $(WS_ROOT)/.derivedData"; \
		fi ;; \
	esac; \
	$(SIM_LOCK); \
		xcodebuild test -project $(PROJECT) -scheme $(SCHEME) \
		-destination "$$dest" $(STORE_SUITES) \
		-parallel-testing-enabled NO $(XCODEBUILD_TEST_ARGS) \
		$(XCODEBUILD_TEST_FLAGS) $(XCODEBUILD_TIMEOUT_FLAGS) $$store_xcode_flags \
		-collect-test-diagnostics never \
		2>&1 | { if [ -n "$(TEST_LOG)" ]; then tee "$(TEST_LOG)"; else cat; fi; } \
		| $(XCSIFT_WITH_HEARTBEAT)

# Optional branch-local targets (e.g. Android port parity/bridge helpers on multiplatform).
-include multiplatform/Makefile

CARGO_HOME_DIR := $(shell printf '%s' "$${CARGO_HOME:-$$HOME/.cargo}")
WS_ROOT := $(CURDIR)
ANDROID_NDK_HOME ?= $(HOME)/Library/Android/sdk/ndk/30.0.16248370
HOST_OS := $(shell uname -s)
HOST_ARCH := $(shell uname -m)
ifeq ($(HOST_OS),Darwin)
HOST_DYLIB_EXT := dylib
NDK_HOST_TAG := $(if $(wildcard $(ANDROID_NDK_HOME)/toolchains/llvm/prebuilt/darwin-arm64/bin/llvm-strip),darwin-arm64,darwin-x86_64)
else
HOST_DYLIB_EXT := so
NDK_HOST_TAG := $(if $(filter aarch64 arm64,$(HOST_ARCH)),$(if $(wildcard $(ANDROID_NDK_HOME)/toolchains/llvm/prebuilt/linux-aarch64/bin/llvm-strip),linux-aarch64,linux-x86_64),linux-x86_64)
endif
NDK_LLVM_BIN := $(ANDROID_NDK_HOME)/toolchains/llvm/prebuilt/$(NDK_HOST_TAG)/bin

# Bound Rust test binaries so a deadlocked test fails deterministically instead of hanging agent runners.
RUST_TEST_TIMEOUT ?= 180s
RUST_SIM_TIMEOUT ?= 600s
RUST_TIMEOUT = $(if $(shell command -v timeout 2>/dev/null),timeout $(RUST_TEST_TIMEOUT),)
RUST_SIM_TIMEOUT_CMD = $(if $(shell command -v timeout 2>/dev/null),timeout $(RUST_SIM_TIMEOUT),)

rust-check: ## Format, clippy, cargo-deny, no_std targets, cargo tree boundaries, and unit tests
	cargo fmt --all -- --check
	cargo check -p meshcore --target aarch64-unknown-none
	cargo check -p meshcore --target wasm32-unknown-unknown
	cargo clippy --workspace --all-targets -- -D warnings
	cargo clippy -p mc1-store -p mc1-ffi --features apple-swiftdata-migration --all-targets -- -D warnings
	@if grep -rn --include='*.rs' -E '(^|[^a-zA-Z0-9_])event!\s*\(' crates/ | grep -v '^crates/mc1-store/src/lib.rs:'; then \
		echo "ERROR: direct tracing::event! outside mc1_log macro definition" >&2; exit 1; \
	fi
	cargo deny --offline check
	@if cargo tree -p meshcore -e no-dev,no-build,no-proc-macro | grep -qE '\b(uniffi|getrandom|rusqlite|tokio|serde|thiserror|tracing|mc1-codecs|mc1-store|mc1-app|mc1-ffi|mc1-cli)\b'; then \
		echo "ERROR: forbidden dependency in meshcore" >&2; exit 1; \
	fi
	@if cargo tree -p mc1-codecs -e no-dev,no-build,no-proc-macro | grep -qE '\b(rusqlite|tokio|mc1-store|mc1-app|mc1-ffi|regex|fancy-regex|html5ever|scraper|chrono-tz|unicode-normalization)\b|\bicu_'; then \
		echo "ERROR: forbidden dependency in mc1-codecs" >&2; exit 1; \
	fi
	@if cargo tree -p mc1-app --depth 1 -e no-dev,no-build,no-proc-macro | grep -qE '\brusqlite\b'; then \
		echo "ERROR: mc1-app must not depend on rusqlite directly (use mc1-store)" >&2; exit 1; \
	fi
	@if cargo tree -p mc1-ffi --depth 1 -e no-dev,no-build,no-proc-macro | grep -qE '\brusqlite\b'; then \
		echo "ERROR: mc1-ffi must not depend on rusqlite directly (use mc1-store)" >&2; exit 1; \
	fi
	@if cargo tree -p mc1-ffi -e no-dev,no-build,no-proc-macro | grep -qE '\b(tokio|btleplug|bluer|serial2|mc1-cli|regex|fancy-regex|html5ever|scraper|chrono-tz|unicode-normalization)\b|\bicu_'; then \
		echo "ERROR: forbidden dependency in mc1-ffi" >&2; exit 1; \
	fi
	@if grep -rnE '\{[^}]*:[^}]*\?\}|\bdbg!\s*\(|\.to_debug_string\s*\(' crates/mc1-ffi/src --exclude=logging.rs; then \
		echo "ERROR: Debug-formatted payload/error leaked into mc1-ffi (use typed UniFFI enums/records)" >&2; exit 1; \
	fi
	python3 scripts/check-ffi-wiring.py
	$(RUST_TIMEOUT) cargo test --workspace
	$(RUST_TIMEOUT) cargo test -p mc1-store -p mc1-ffi --features apple-swiftdata-migration

rust-ios: ## Build Apple staticlibs, verify hidden sqlite3_* symbols, generate Swift bindings, and create XCFramework
	IPHONEOS_DEPLOYMENT_TARGET=18.0 \
	CFLAGS_aarch64_apple_ios="-fvisibility=hidden -ffile-prefix-map=$(CARGO_HOME_DIR)=/cargo -ffile-prefix-map=$(WS_ROOT)=/workspace" \
	CARGO_TARGET_AARCH64_APPLE_IOS_RUSTFLAGS="--remap-path-prefix $(WS_ROOT)=/workspace --remap-path-prefix $(CARGO_HOME_DIR)/registry/src=/cargo/registry/src" \
	cargo rustc -p mc1-ffi --features apple-swiftdata-migration --release --lib --target aarch64-apple-ios --crate-type staticlib
	IPHONEOS_DEPLOYMENT_TARGET=18.0 \
	CFLAGS_aarch64_apple_ios_sim="-fvisibility=hidden -ffile-prefix-map=$(CARGO_HOME_DIR)=/cargo -ffile-prefix-map=$(WS_ROOT)=/workspace" \
	CARGO_TARGET_AARCH64_APPLE_IOS_SIM_RUSTFLAGS="--remap-path-prefix $(WS_ROOT)=/workspace --remap-path-prefix $(CARGO_HOME_DIR)/registry/src=/cargo/registry/src" \
	cargo rustc -p mc1-ffi --features apple-swiftdata-migration --release --lib --target aarch64-apple-ios-sim --crate-type staticlib
	MACOSX_DEPLOYMENT_TARGET=15.0 \
	CFLAGS_aarch64_apple_darwin="-fvisibility=hidden -ffile-prefix-map=$(CARGO_HOME_DIR)=/cargo -ffile-prefix-map=$(WS_ROOT)=/workspace" \
	CARGO_TARGET_AARCH64_APPLE_DARWIN_RUSTFLAGS="--remap-path-prefix $(WS_ROOT)=/workspace --remap-path-prefix $(CARGO_HOME_DIR)/registry/src=/cargo/registry/src" \
	cargo rustc -p mc1-ffi --features apple-swiftdata-migration --release --lib --target aarch64-apple-darwin --crate-type staticlib
	@for triple in aarch64-apple-ios aarch64-apple-ios-sim aarch64-apple-darwin; do \
		if nm -gUm "target/$$triple/release/libmc1_ffi.a" | grep -v 'private external' | grep -q ' external _sqlite3_'; then \
			echo "ERROR: public external sqlite3_* symbol leaked in $$triple" >&2; exit 1; \
		fi; \
	done
	rm -rf target/ios/bindings target/ios/headers
	mkdir -p target/ios/bindings target/ios/headers
	cargo run -p mc1-ffi --features bindgen-cli --bin uniffi-bindgen -- generate --library target/aarch64-apple-darwin/release/libmc1_ffi.a --language swift --out-dir target/ios/bindings
	cp crates/mc1-ffi/bindings/swift/FfiCustomTypes.swift target/ios/bindings/FfiCustomTypes.swift
	cp target/ios/bindings/*.h target/ios/headers/
	cat target/ios/bindings/*.modulemap > target/ios/headers/module.modulemap
	rm -rf target/ios/MC1FFI.xcframework
	xcodebuild -create-xcframework \
		-library target/aarch64-apple-ios/release/libmc1_ffi.a -headers target/ios/headers \
		-library target/aarch64-apple-ios-sim/release/libmc1_ffi.a -headers target/ios/headers \
		-library target/aarch64-apple-darwin/release/libmc1_ffi.a -headers target/ios/headers \
		-output target/ios/MC1FFI.xcframework
	mkdir -p MC1Services/Sources/MC1FFIBindings/GeneratedSources
	@for f in target/ios/bindings/*.swift; do \
		base="$$(basename "$$f")"; \
		dst="MC1Services/Sources/MC1FFIBindings/GeneratedSources/$$base"; \
		if [ ! -f "$$dst" ] || ! cmp -s "$$f" "$$dst"; then cp "$$f" "$$dst"; fi; \
	done
	@for f in MC1Services/Sources/MC1FFIBindings/GeneratedSources/*.swift; do \
		[ -e "$$f" ] || continue; \
		base="$$(basename "$$f")"; \
		if [ ! -f "target/ios/bindings/$$base" ]; then rm -f "$$f"; fi; \
	done
	@if [ -d .derivedData/Build/Products/Debug-iphonesimulator ]; then \
		cp target/ios/MC1FFI.xcframework/ios-arm64-simulator/libmc1_ffi.a .derivedData/Build/Products/Debug-iphonesimulator/libmc1_ffi.a; \
		if [ -d .derivedData/Build/Products/Debug-iphonesimulator/PackageFrameworks ]; then \
			cp target/ios/MC1FFI.xcframework/ios-arm64-simulator/libmc1_ffi.a .derivedData/Build/Products/Debug-iphonesimulator/PackageFrameworks/libmc1_ffi.a; \
		fi; \
		if [ -d .derivedData/Build/Products/Debug-iphonesimulator/include ]; then \
			cp target/ios/MC1FFI.xcframework/ios-arm64-simulator/Headers/* .derivedData/Build/Products/Debug-iphonesimulator/include/; \
		fi; \
	fi
	$(if $(POST_RUST_IOS),$(POST_RUST_IOS))

rust-android: ## Build Android cdylibs, verify hidden sqlite3_* & 16KB ELF alignment, strip, and generate Kotlin bindings
	ANDROID_NDK_HOME="$(ANDROID_NDK_HOME)" \
	CFLAGS_aarch64_linux_android="-fvisibility=hidden -ffile-prefix-map=$(CARGO_HOME_DIR)=/cargo -ffile-prefix-map=$(WS_ROOT)=/workspace" \
	CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,--exclude-libs,ALL -C link-arg=-Wl,-z,max-page-size=16384 --remap-path-prefix $(WS_ROOT)=/workspace --remap-path-prefix $(CARGO_HOME_DIR)/registry/src=/cargo/registry/src" \
	cargo ndk -t arm64-v8a -- rustc -p mc1-ffi --release --lib --crate-type cdylib
	ANDROID_NDK_HOME="$(ANDROID_NDK_HOME)" \
	CFLAGS_x86_64_linux_android="-fvisibility=hidden -ffile-prefix-map=$(CARGO_HOME_DIR)=/cargo -ffile-prefix-map=$(WS_ROOT)=/workspace" \
	CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,--exclude-libs,ALL -C link-arg=-Wl,-z,max-page-size=16384 --remap-path-prefix $(WS_ROOT)=/workspace --remap-path-prefix $(CARGO_HOME_DIR)/registry/src=/cargo/registry/src" \
	cargo ndk -t x86_64 -- rustc -p mc1-ffi --release --lib --crate-type cdylib
	mkdir -p target/android/unstripped/arm64-v8a target/android/unstripped/x86_64 target/android/jniLibs/arm64-v8a target/android/jniLibs/x86_64
	cp target/aarch64-linux-android/release/libmc1_ffi.so target/android/unstripped/arm64-v8a/libmc1_ffi.so
	cp target/x86_64-linux-android/release/libmc1_ffi.so target/android/unstripped/x86_64/libmc1_ffi.so
	"$(NDK_LLVM_BIN)/llvm-strip" -o target/android/jniLibs/arm64-v8a/libmc1_ffi.so target/android/unstripped/arm64-v8a/libmc1_ffi.so
	"$(NDK_LLVM_BIN)/llvm-strip" -o target/android/jniLibs/x86_64/libmc1_ffi.so target/android/unstripped/x86_64/libmc1_ffi.so
	@for abi in arm64-v8a x86_64; do \
		so="target/android/jniLibs/$$abi/libmc1_ffi.so"; \
		if "$(NDK_LLVM_BIN)/llvm-nm" -D --defined-only "$$so" | grep -q 'sqlite3_'; then \
			echo "ERROR: sqlite3_* symbol leaked in $$abi .dynsym" >&2; exit 1; \
		fi; \
		if ! "$(NDK_LLVM_BIN)/llvm-readelf" -l "$$so" | grep -iE 'LOAD|Alignment' | grep -qE '0x4000|16384'; then \
			echo "ERROR: $$abi .so is not 16 KB page aligned" >&2; exit 1; \
		fi; \
	done
	rm -rf target/android/kotlin
	mkdir -p target/android/kotlin
	cargo run -p mc1-ffi --features bindgen-cli --bin uniffi-bindgen -- generate --library target/android/unstripped/arm64-v8a/libmc1_ffi.so --language kotlin --out-dir target/android/kotlin
	mkdir -p target/android/kotlin/one/meshcore/rustffi
	cp crates/mc1-ffi/bindings/kotlin/one/meshcore/rustffi/FfiCustomTypes.kt target/android/kotlin/one/meshcore/rustffi/FfiCustomTypes.kt
	$(if $(POST_RUST_ANDROID),$(POST_RUST_ANDROID))

rust-ffi-test-swift: rust-ios ## Run Swift 6 strict-concurrency FFI binding contract tests against MC1FFI.xcframework
	mkdir -p crates/mc1-ffi/contract-tests/swift/GeneratedSources tmp/swift-cache/modules tmp/swift-cache/spm tmp/swift-cache/tmp
	@for f in target/ios/bindings/*.swift; do \
		base="$$(basename "$$f")"; \
		cmp -s "$$f" "crates/mc1-ffi/contract-tests/swift/GeneratedSources/$$base" \
			|| cp "$$f" "crates/mc1-ffi/contract-tests/swift/GeneratedSources/$$base"; \
	done
	@for f in crates/mc1-ffi/contract-tests/swift/GeneratedSources/*.swift; do \
		[ -e "$$f" ] || continue; \
		base="$$(basename "$$f")"; \
		if [ ! -f "target/ios/bindings/$$base" ]; then rm -f "$$f"; fi; \
	done
	CLANG_MODULE_CACHE_PATH="$(WS_ROOT)/tmp/swift-cache/modules" \
	SWIFT_MODULE_CACHE_PATH="$(WS_ROOT)/tmp/swift-cache/modules" \
	TMPDIR="$(WS_ROOT)/tmp/swift-cache/tmp" \
	$(SWIFT) test --disable-sandbox --cache-path "$(WS_ROOT)/tmp/swift-cache/spm" --package-path crates/mc1-ffi/contract-tests/swift

rust-host-kotlin: ## Build host libmc1_ffi cdylib and regenerate host Kotlin UniFFI bindings
	cargo rustc -p mc1-ffi --release --lib --crate-type cdylib
	rm -rf target/host-kotlin
	mkdir -p target/host-kotlin
	cargo run -p mc1-ffi --features bindgen-cli --bin uniffi-bindgen -- generate --library target/release/libmc1_ffi.$(HOST_DYLIB_EXT) --language kotlin --out-dir target/host-kotlin
	mkdir -p target/host-kotlin/one/meshcore/rustffi
	cp crates/mc1-ffi/bindings/kotlin/one/meshcore/rustffi/FfiCustomTypes.kt target/host-kotlin/one/meshcore/rustffi/FfiCustomTypes.kt
	@if [ ! -d target/android/jniLibs ]; then \
		rm -rf target/android/kotlin && mkdir -p target/android/kotlin && cp -R target/host-kotlin/. target/android/kotlin/; \
	fi
	$(if $(POST_RUST_HOST),$(POST_RUST_HOST))

GRADLE ?= gradle
rust-ffi-test-kotlin: rust-host-kotlin ## Run Kotlin/JVM JNA FFI binding contract tests against host libmc1_ffi
	$(GRADLE) -p crates/mc1-ffi/contract-tests/kotlin test

-include .agents/mk/kit.mk
