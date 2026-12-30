#!/usr/bin/env bash
# Build a release APK from a tag in a fresh clone and sign it with your own key.
# Usage: scripts/build-release.sh <tag> <keystore> <key-alias>
# apksigner asks for the password on the terminal; it is never stored or passed as an argument.
set -euo pipefail

[ $# -eq 3 ] || { echo "usage: $0 <tag> <keystore> <key-alias>" >&2; exit 2; }
tag=$1
keystore=$(realpath -- "$2")
alias=$3

repo=$(cd "$(dirname "$0")/.." && pwd)
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
export JAVA_HOME=${JAVA_HOME:-$HOME/.jdks/temurin-17}
export PATH=$JAVA_HOME/bin:$PATH
# build-tools 35+ apksigner produces APKs that F-Droid cannot verify.
apksigner=$ANDROID_HOME/build-tools/34.0.0/apksigner

work=$(mktemp -d "${XDG_CACHE_HOME:-$HOME/.cache}/characterchat-release.XXXXXX")
trap 'rm -rf "$work"' EXIT

git clone -q --branch "$tag" "$repo" "$work/src"
git -C "$work/src" submodule update -q --init --recursive
# Never let Gradle sign: the unsigned APK must match what F-Droid builds.
unset RELEASE_STORE_FILE RELEASE_STORE_PASSWORD RELEASE_KEY_ALIAS RELEASE_KEY_PASSWORD
(cd "$work/src" && ./gradlew --no-daemon --no-build-cache clean :app:assembleRelease)

mkdir -p "$repo/build/release"
out=$repo/build/release/characterchat-${tag#v}.apk
"$apksigner" sign --ks "$keystore" --ks-key-alias "$alias" --out "$out" \
    "$work/src/app/build/outputs/apk/release/app-release-unsigned.apk"
rm -f "$out.idsig"
"$apksigner" verify --print-certs "$out"
echo "Signed APK: $out"
