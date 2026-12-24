#!/bin/bash
# Installs the laptop part of Perch for this user only. No password needed.
#   ./install.sh           downloads the program of this version and checks it
#   ./install.sh --build   builds the program here instead (needs Rust)
#   ./install.sh --remove  removes the program, and the pairing if you say yes
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
repo=AhmadRun/perch
version=$(jq -r .version manifest.json)
bin=~/.local/bin/perch
unit=~/.config/systemd/user/perch.service
data=~/.local/share/perch

if [[ ${1:-} == --remove ]]; then
  systemctl --user disable --now perch 2>/dev/null || true
  rm -f "$bin" "$unit"
  systemctl --user daemon-reload
  if gum confirm "Also forget the paired phone and the rules?"; then rm -rf "$data" ~/.cache/perch; fi
  echo "Removed. To remove the bar icon too: omarchy plugin remove io.github.ahmadrun.perch"
  exit 0
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

build() {
  command -v cargo >/dev/null || { echo "Rust is needed to build Perch: omarchy install dev-env rust" >&2; exit 1; }
  (cd laptop && cargo build --release --locked)
  cp laptop/target/release/perch "$work/perch"
}

download() {
  local name=perch-$version-linux-x86_64
  echo "Downloading Perch $version"
  # gh is only needed while the repo is private.
  curl -fsSL --proto '=https' --max-time 120 -o "$work/perch" "https://github.com/$repo/releases/download/v$version/$name" 2>/dev/null ||
    gh release download "v$version" --repo "$repo" --pattern "$name" --output "$work/perch" --clobber ||
    { echo "The download did not work. Check the internet and try again." >&2; exit 1; }
  # The expected sum comes with the plugin, not with the download.
  echo "$(cat laptop/perch-x86_64.sha256)  $work/perch" | sha256sum --check --quiet ||
    { echo "The downloaded file is not the right one. Nothing was installed." >&2; exit 1; }
}

if [[ ${1:-} == --build || $(uname -m) != x86_64 ]]; then build; else download; fi

install -Dm755 "$work/perch" "$bin"
install -Dm644 perch.service "$unit"
for d in plugins/*/; do
  for f in phone.json phone.js; do install -Dm644 "$d$f" "$data/plugins/$(basename "$d")/$f"; done
done
systemctl --user daemon-reload
# "reenable" also moves the start link of older versions.
systemctl --user reenable --quiet perch
systemctl --user restart perch
echo "Perch $version is ready. Click the phone icon in the bar to pair your phone."

missing=()
command -v scrcpy >/dev/null || missing+=(scrcpy)
command -v bwrap >/dev/null || missing+=(bubblewrap)
if ((${#missing[@]})); then echo "For the phone screen and plugins, also run: omarchy pkg add ${missing[*]}"; fi
