#!/usr/bin/env bash
# Installs the Android SDK packages and NDK on Linux x86_64. Each step is skipped when already
# installed, so a restored cache only pays for what is missing.
#
# Exports ANDROID_HOME, ANDROID_SDK_ROOT, and ANDROID_NDK_HOME to $GITHUB_ENV when set, otherwise prints them.
set -euo pipefail

multiplatform_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tools_dir="${MC1_ANDROID_TOOLS_DIR:-$HOME/mc1-android-tools}"
skip_ndk=false
for arg in "$@"; do
    case "$arg" in
        --skip-ndk) skip_ndk=true ;;
        *)
            echo "Unknown option: $arg" >&2
            exit 2
            ;;
    esac
done

read_pin() { sed -n "s/^$2 = \"\(.*\)\"$/\1/p" "$1"; }
compile_sdk="$(read_pin "$multiplatform_dir/gradle/libs.versions.toml" compileSdk)"
compile_sdk_minor="$(read_pin "$multiplatform_dir/gradle/libs.versions.toml" compileSdkMinor)"
platform_spec="${compile_sdk}${compile_sdk_minor:+.$compile_sdk_minor}"
ndk_version="$(read_pin "$multiplatform_dir/gradle/libs.versions.toml" ndk)"
if [ -z "$compile_sdk" ] || [ -z "$ndk_version" ]; then
    echo "Failed to read compileSdk or ndk version from $multiplatform_dir/gradle/libs.versions.toml" >&2
    exit 1
fi

# Google publishes only SHA-1 for the command-line tools.
cmdline_tools_url="https://dl.google.com/android/repository/commandlinetools-linux-16111833_latest.zip"
cmdline_tools_sha1=e025545c62a8e64c7559119566a569fb1dec5f60

if [ "$(uname -m)" != x86_64 ]; then
    echo "The Android NDK and build tools ship Linux binaries for x86_64 only." >&2
    exit 1
fi

download() { # url sha-command checksum destination
    curl -fsSL --retry 3 -o "$4" "$1"
    echo "$3  $4" | "$2" -c - >/dev/null
}

mkdir -p "$tools_dir"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT

missing_packages=()
for tool in curl unzip make python3; do command -v "$tool" >/dev/null || missing_packages+=("$tool"); done
if [ "${#missing_packages[@]}" -gt 0 ]; then
    sudo apt-get update -qq
    sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends ca-certificates \
        "${missing_packages[@]}" >/dev/null
fi

export ANDROID_HOME="$tools_dir/android-sdk"
sdkmanager="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$sdkmanager" ]; then
    download "$cmdline_tools_url" sha1sum "$cmdline_tools_sha1" "$scratch/cmdline-tools.zip"
    unzip -q "$scratch/cmdline-tools.zip" -d "$scratch"
    mkdir -p "$ANDROID_HOME/cmdline-tools"
    mv "$scratch/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
fi
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$ndk_version"
packages=("platforms;android-$platform_spec")
needs_install=false
if [ ! -d "$ANDROID_HOME/platforms/android-$platform_spec" ]; then
    needs_install=true
fi
if [ "$skip_ndk" = false ]; then
    packages+=("ndk;$ndk_version")
    if [ ! -d "$ANDROID_NDK_HOME" ]; then
        needs_install=true
    fi
fi
if [ "$needs_install" = true ]; then
    yes | "$sdkmanager" --licenses >/dev/null || true
    "$sdkmanager" --install "${packages[@]}" >/dev/null
fi

export ANDROID_SDK_ROOT="$ANDROID_HOME"
if [ "$skip_ndk" = false ]; then
    env_vars=(ANDROID_HOME ANDROID_SDK_ROOT ANDROID_NDK_HOME)
else
    env_vars=(ANDROID_HOME ANDROID_SDK_ROOT)
fi
for name in "${env_vars[@]}"; do
    if [ -n "${GITHUB_ENV:-}" ]; then
        echo "$name=${!name}" >>"$GITHUB_ENV"
    else
        echo "export $name=${!name}"
    fi
done
echo "Android toolchain ready under $tools_dir." >&2
