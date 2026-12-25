#!/bin/sh
# DroidMux: Android APK toolchain helper (no Gradle). Runs inside an apt-based Linux distro.
# usage:
#   apk-build.sh setup
#   apk-build.sh build <projectdir> <outdir> <name>
say() { printf '%s\n' "$*"; }
fail() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

find_jar() {
  find /usr/lib/android-sdk /usr/share/android-sdk -name android.jar 2>/dev/null | sort | tail -n 1
}

case "$1" in
setup)
  command -v apt-get >/dev/null 2>&1 || fail "this distro has no apt-get"
  export DEBIAN_FRONTEND=noninteractive
  say "[1/2] Updating the package lists..."
  apt-get update -qq || fail "cannot update the package lists (is the internet working?)"
  say "[2/2] Installing the build tools (this takes a few minutes)..."
  ERR="${TMPDIR:-/tmp}/droidmux-apk-setup.err"
  for p in default-jdk-headless aapt apksigner zipalign dalvik-exchange android-sdk-platform-23; do
    if apt-get install -y -qq --no-install-recommends "$p" > /dev/null 2> "$ERR"; then
      say "  installed $p"
    else
      say "  MISSING   $p"
      tail -n 2 "$ERR"
    fi
  done
  bad=0
  for t in javac keytool aapt dx zipalign apksigner; do
    if command -v "$t" >/dev/null 2>&1; then say "  found     $t"; else say "  NOT FOUND $t"; bad=1; fi
  done
  J=$(find_jar)
  if [ -n "$J" ]; then say "  found     android.jar ($J)"; else say "  NOT FOUND android.jar"; bad=1; fi
  [ "$bad" = 0 ] || fail "some tools are missing (see the list above)"
  say "Toolchain ready."
  ;;

build)
  PROJ="$2"
  OUT="$3"
  NAME="$4"
  [ -f "$PROJ/AndroidManifest.xml" ] || fail "no AndroidManifest.xml in the project folder"
  for t in javac keytool aapt dx zipalign apksigner; do
    command -v "$t" >/dev/null 2>&1 || fail "$t is missing. Run: droidmux-apk setup"
  done
  AJAR=$(find_jar)
  [ -n "$AJAR" ] || fail "android.jar is missing. Run: droidmux-apk setup"

  # Your own app signing key: created once, kept inside this Linux home, never shared.
  KDIR="${HOME:-/root}/.droidmux-apk"
  KS="$KDIR/debug.keystore"
  PF="$KDIR/pass"
  if [ ! -f "$KS" ]; then
    say "Creating your private app signing key (first time only)..."
    mkdir -p "$KDIR" && chmod 700 "$KDIR"
    tr -dc 'A-Za-z0-9' < /dev/urandom | head -c 24 > "$PF"
    chmod 600 "$PF"
    keytool -genkeypair -keystore "$KS" -storetype PKCS12 -alias app -keyalg RSA -keysize 2048 -validity 36500 \
      -storepass:file "$PF" -keypass:file "$PF" -dname "CN=DroidMux app, O=DroidMux" > /dev/null 2>&1 \
      || { rm -f "$KS"; fail "cannot create the signing key"; }
  fi

  B="$PROJ/build"
  rm -rf "$B"
  mkdir -p "$B/gen" "$B/classes" "$OUT" || fail "cannot create the build folders"
  cd "$PROJ" || fail "cannot enter the project folder"

  say "[1/6] Packing resources (aapt)..."
  RES=""
  [ -d res ] && RES="-S res"
  AS=""
  [ -d assets ] && AS="-A assets"
  aapt package -f -m -J "$B/gen" -M AndroidManifest.xml $RES $AS -I "$AJAR" -F "$B/unsigned.apk" || fail "aapt failed (see the message above)"

  say "[2/6] Compiling Java (javac)..."
  find src "$B/gen" -name '*.java' > "$B/sources.txt" 2>/dev/null
  [ -s "$B/sources.txt" ] || fail "no .java files found in the src folder"
  LIBCP=""
  LIBS=""
  for j in libs/*.jar; do
    if [ -f "$j" ]; then LIBCP="$LIBCP:$j"; LIBS="$LIBS $j"; fi
  done
  CPX="${LIBCP#:}"
  javac -source 8 -target 8 -bootclasspath "$AJAR" -classpath "${CPX:-.}" -d "$B/classes" @"$B/sources.txt" > "$B/javac.log" 2>&1 \
    || { cat "$B/javac.log"; fail "javac failed (see the messages above)"; }

  say "[3/6] Converting to Dalvik (dx)..."
  dx --dex --output="$B/classes.dex" "$B/classes" $LIBS > "$B/dx.log" 2>&1 \
    || { cat "$B/dx.log"; fail "dx failed (see the messages above)"; }

  say "[4/6] Adding classes.dex..."
  (cd "$B" && aapt add unsigned.apk classes.dex > /dev/null) || fail "aapt add failed"

  say "[5/6] Aligning (zipalign)..."
  zipalign -f 4 "$B/unsigned.apk" "$B/aligned.apk" || fail "zipalign failed"

  say "[6/6] Signing (apksigner)..."
  apksigner sign --ks "$KS" --ks-pass "file:$PF" --key-pass "file:$PF" --out "$OUT/$NAME.apk" "$B/aligned.apk" || fail "signing failed"
  apksigner verify "$OUT/$NAME.apk" > /dev/null 2>&1 || fail "the signature check failed"
  say "Built: $OUT/$NAME.apk"
  ;;

*)
  fail "usage: apk-build.sh setup | build <projectdir> <outdir> <name>"
  ;;
esac
exit 0
