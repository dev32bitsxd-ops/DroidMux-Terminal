#!/usr/bin/env bash
# Downloads proot and libtalloc (aarch64) from the Termux package repository and installs them as
# lib*.so files in app/src/main/jniLibs/arm64-v8a, so Android extracts them to nativeLibraryDir
# (the only place an app may execute binaries from on every Android version).
set -euo pipefail

REPO="https://packages.termux.dev/apt/termux-main"
OUT="app/src/main/jniLibs/arm64-v8a"
WORK="$(mktemp -d)"
mkdir -p "$OUT"

curl -fsSL "$REPO/dists/stable/main/binary-aarch64/Packages" -o "$WORK/Packages"

deb_path() { # package name -> Filename from the index
  awk -v pkg="$1" '
    /^Package: / { cur = $2 }
    /^Filename: / { if (cur == pkg) { print $2; exit } }
  ' "$WORK/Packages"
}

for pkg in proot libtalloc; do
  f="$(deb_path "$pkg")"
  [ -n "$f" ] || { echo "package $pkg not found in the Termux index" >&2; exit 1; }
  echo "fetching $pkg: $f"
  curl -fsSL "$REPO/$f" -o "$WORK/$pkg.deb"
  mkdir -p "$WORK/$pkg"
  (cd "$WORK/$pkg" && ar x "../$pkg.deb" && tar -xf data.tar.* )
done

P="$WORK/proot/data/data/com.termux/files/usr"
T="$WORK/libtalloc/data/data/com.termux/files/usr"
cp "$P/bin/proot" "$OUT/libproot.so"
cp "$P/libexec/proot/loader" "$OUT/libproot-loader.so"
TAL="$(ls "$T"/lib/libtalloc.so.* | head -n1)"
cp -L "$TAL" "$OUT/libtalloc.so"

# proot looks for libtalloc.so.2 next to a Termux prefix; point it at our renamed copy instead.
patchelf --replace-needed libtalloc.so.2 libtalloc.so "$OUT/libproot.so"
patchelf --set-rpath '$ORIGIN' "$OUT/libproot.so"
chmod 755 "$OUT"/*.so

echo "--- bundled files"
ls -l "$OUT"
echo "--- libproot.so NEEDED / RPATH"
patchelf --print-needed "$OUT/libproot.so"
patchelf --print-rpath "$OUT/libproot.so"
echo "--- loader file type"
file "$OUT/libproot-loader.so" || true
