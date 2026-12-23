#!/bin/bash
# Builds the two files of a release into dist/ and writes the checksum that install.sh checks.
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
version=$(jq -r .version manifest.json)
if ! grep -q "^version = \"$version\"" laptop/Cargo.toml ||
  ! grep -q "versionName = \"$version\"" phone/app/build.gradle.kts ||
  ! grep -q "version: \"$version\"" plugin/BarWidget.qml; then
  echo "The version is not the same everywhere" >&2
  exit 1
fi
mkdir -p dist
# Keeps the folder names of this computer out of the program.
(cd laptop && RUSTFLAGS="--remap-path-prefix=$HOME=/build" cargo build --release --locked --target-dir target/dist)
install -m755 laptop/target/dist/release/perch "dist/perch-$version-linux-x86_64"
sha256sum "dist/perch-$version-linux-x86_64" | cut -d' ' -f1 >laptop/perch-x86_64.sha256
(cd phone && mise exec -- gradle -q :app:assembleRelease)
apk=phone/app/build/outputs/apk/release/app-release.apk
[[ -f $apk ]] || { echo "The APK is not signed: the release key is missing" >&2; exit 1; }
cp "$apk" "dist/perch-$version.apk"
(cd dist && sha256sum "perch-$version"* | tee SHA256SUMS)
