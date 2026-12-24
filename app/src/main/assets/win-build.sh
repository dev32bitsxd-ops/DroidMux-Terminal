#!/bin/sh
# DroidMux: builds a UEFI-bootable Windows installer disk image (GPT + FAT32) from a Windows ISO.
# Runs inside a Linux distro. The image is a plain file; droidmux-flash writes it to the USB drive afterwards.
# usage: build.sh check|build <iso> <workdir>
#   check  installs missing tools, reads the ISO, writes <workdir>/win.meta, builds nothing
#   build  does the check and then builds <workdir>/windows.img
MODE="$1"
ISO="$2"
W="$3"
T="$W/tmp"
IMG="$W/windows.img"
MI="$IMG@@1M"
LIM=4294967295

say() { printf '%s\n' "$*"; }
fail() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

[ -f "$ISO" ] || fail "ISO not found: $ISO"
mkdir -p "$W" || fail "cannot create $W"

# ------------------------------------------------------------------ 1. tools
find_tools() {
  Z=""
  for n in 7z 7zz; do
    if command -v "$n" >/dev/null 2>&1; then Z="$n"; break; fi
  done
  WS=""
  if command -v wimlib-imagex >/dev/null 2>&1; then
    WS="wimlib-imagex split"
  elif command -v wimsplit >/dev/null 2>&1; then
    WS="wimsplit"
  fi
  MISSING=""
  for t in mcopy mmd mdir mkfs.fat sfdisk truncate awk sort; do
    command -v "$t" >/dev/null 2>&1 || MISSING="$MISSING $t"
  done
  [ -n "$Z" ] || MISSING="$MISSING 7z"
  [ -n "$WS" ] || MISSING="$MISSING wimlib"
}

install_tools() {
  say "[1/5] Installing missing tools (needs internet): $MISSING"
  if command -v apk >/dev/null 2>&1; then
    apk update >/dev/null 2>&1
    for p in 7zip wimlib mtools dosfstools sfdisk; do
      apk add -q "$p" >/dev/null 2>&1 || say "  (could not install $p)"
    done
    find_tools
    [ -n "$Z" ] || apk add -q p7zip >/dev/null 2>&1
  elif command -v apt-get >/dev/null 2>&1; then
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -qq >/dev/null 2>&1
    for p in p7zip-full wimtools mtools dosfstools fdisk; do
      apt-get install -y -qq "$p" >/dev/null 2>&1 || say "  (could not install $p)"
    done
    find_tools
    [ -n "$Z" ] || apt-get install -y -qq 7zip >/dev/null 2>&1
  elif command -v pacman >/dev/null 2>&1; then
    pacman -Sy --noconfirm >/dev/null 2>&1
    for p in 7zip wimlib mtools dosfstools util-linux; do
      pacman -S --noconfirm --needed "$p" >/dev/null 2>&1 || say "  (could not install $p)"
    done
    find_tools
    [ -n "$Z" ] || pacman -S --noconfirm --needed p7zip >/dev/null 2>&1
  else
    fail "no known package manager in this distro"
  fi
}

find_tools
if [ -n "$MISSING" ]; then
  install_tools
  find_tools
fi
[ -z "$MISSING" ] || fail "these tools are still missing: $MISSING"

# ------------------------------------------------------------------ 2. read the ISO
say "[2/5] Reading the ISO..."
: > "$W/dirs.txt"
: > "$W/files.txt"
"$Z" l -slt -bd "$ISO" > "$W/list.txt" 2> "$W/list.err" || { cat "$W/list.err" >&2; fail "cannot read the ISO (is it a Windows ISO?)"; }
awk -v D="$W/dirs.txt" -v F="$W/files.txt" '
  function emit() {
    if (path != "" && path !~ /^\[/) {
      if (dir) print path >> D; else print size "\t" path >> F
    }
    path = ""; dir = 0; size = 0
  }
  /^----------/ { on = 1; next }
  !on { next }
  /^Path = / { emit(); path = substr($0, 8); next }
  /^Folder = / { dir = ($3 == "+"); next }
  /^Size = / { size = $3; next }
  END { emit() }
' "$W/list.txt"
LC_ALL=C sort -u "$W/dirs.txt" -o "$W/dirs.txt"

FILES=$(wc -l < "$W/files.txt" | tr -d ' ')
[ "$FILES" -gt 0 ] 2>/dev/null || fail "the ISO has no readable files"
TOTAL=$(awk -F'\t' '{ s += $1 } END { printf "%.0f", s }' "$W/files.txt")
WIMPATH=$(awk -F'\t' 'tolower($2) == "sources/install.wim" { print $2; exit }' "$W/files.txt")
WIMSZ=$(awk -F'\t' 'tolower($2) == "sources/install.wim" { printf "%.0f", $1; exit }' "$W/files.txt")
ESDSZ=$(awk -F'\t' 'tolower($2) == "sources/install.esd" { printf "%.0f", $1; exit }' "$W/files.txt")
EFIPATH=$(awk -F'\t' 'tolower($2) == "efi/boot/bootx64.efi" || tolower($2) == "efi/boot/bootaa64.efi" { print $2; exit }' "$W/files.txt")
[ -n "$WIMSZ" ] || WIMSZ=0
[ -n "$ESDSZ" ] || ESDSZ=0
[ -n "$EFIPATH" ] || fail "this ISO has no UEFI boot file (efi/boot/bootx64.efi), so it cannot make a UEFI installer"
[ "$ESDSZ" -le "$LIM" ] || fail "install.esd is larger than 4 GiB and cannot be split. Use an ISO that contains install.wim."
BIG=$(awk -F'\t' -v L="$LIM" 'tolower($2) != "sources/install.wim" && $1 > L { print $2; exit }' "$W/files.txt")
[ -z "$BIG" ] || fail "file too large for FAT32: $BIG"

SPLIT=0
[ "$WIMSZ" -gt "$LIM" ] && SPLIT=1

PART=$(awk -v t="$TOTAL" -v n="$FILES" 'BEGIN { b = t * 1.02 + n * 8192 + 96 * 1048576; m = 1048576; printf "%.0f", int((b + m - 1) / m) * m }')
IMGB=$((PART + 2 * 1048576))
NEED=$((PART + WIMSZ + 1073741824))

{
  echo "image_bytes=$IMGB"
  echo "part_bytes=$PART"
  echo "need_bytes=$NEED"
  echo "wim_bytes=$WIMSZ"
  echo "total_bytes=$TOTAL"
  echo "files=$FILES"
  echo "split=$SPLIT"
  echo "efi=$EFIPATH"
} > "$W/win.meta"
say "  $FILES files, $TOTAL bytes, boot file $EFIPATH, install.wim split: $SPLIT"

[ "$MODE" = "check" ] && exit 0

# ------------------------------------------------------------------ 3. split install.wim (if it is over 4 GiB)
rm -rf "$T"
mkdir -p "$T/split" "$T/x" || fail "cannot create $T"

if [ "$SPLIT" = 1 ]; then
  say "[3/5] Splitting install.wim, this is the slowest part..."
  "$Z" x -y -bd -o"$T/x" "$ISO" "$WIMPATH" > /dev/null || fail "cannot extract install.wim (not enough free space?)"
  $WS "$T/x/$WIMPATH" "$T/split/install.swm" 3800 || fail "splitting install.wim failed"
  rm -rf "$T/x"
else
  say "[3/5] install.wim fits in FAT32, no split needed."
fi

# ------------------------------------------------------------------ 4. disk image: GPT + one FAT32 partition
say "[4/5] Creating the disk image..."
rm -f "$IMG"
truncate -s "$IMGB" "$IMG" || fail "cannot create the image file"
SECT=$((PART / 512))
printf 'label: gpt\nfirst-lba: 2048\n\nstart=2048, size=%s, type=U, name="WINDOWS"\n' "$SECT" | sfdisk -q "$IMG" > /dev/null 2> "$W/sfdisk.err" || { cat "$W/sfdisk.err" >&2; fail "partitioning failed"; }
mkfs.fat -F 32 -S 512 -n WINDOWS --offset 2048 "$IMG" $((PART / 1024)) > /dev/null || fail "formatting failed"
export MTOOLS_SKIP_CHECK=1

# ------------------------------------------------------------------ 5. copy the files
say "[5/5] Copying files into the image..."
while IFS= read -r d; do
  mmd -i "$MI" "::$d" || fail "cannot create folder: $d"
done < "$W/dirs.txt"

if [ "$SPLIT" = 1 ]; then
  WIMDIR=$(dirname "$WIMPATH")
  for p in "$T"/split/*.swm; do
    bn=$(basename "$p")
    mcopy -n -i "$MI" "$p" "::$WIMDIR/$bn" || fail "copy failed: $bn"
    rm -f "$p"
    say "  copied $bn"
  done
fi

: > "$W/batch.txt"
ACC=0
N=0
flush() {
  [ -s "$W/batch.txt" ] || return 0
  "$Z" x -y -bd -o"$T" "$ISO" @"$W/batch.txt" > /dev/null || fail "extracting files from the ISO failed"
  while IFS= read -r f; do
    mcopy -n -i "$MI" "$T/$f" "::$f" || fail "copy failed: $f"
    rm -f "$T/$f"
    N=$((N + 1))
  done < "$W/batch.txt"
  : > "$W/batch.txt"
  ACC=0
  say "  $N of $FILES files"
}

TAB=$(printf '\t')
while IFS="$TAB" read -r sz f; do
  if [ "$SPLIT" = 1 ] && [ "$f" = "$WIMPATH" ]; then
    N=$((N + 1))
    continue
  fi
  printf '%s\n' "$f" >> "$W/batch.txt"
  ACC=$((ACC + sz))
  [ "$ACC" -ge 134217728 ] && flush
done < "$W/files.txt"
flush

say "Checking the image..."
mdir -i "$MI" "::$EFIPATH" > /dev/null 2>&1 || fail "the boot file is missing in the image"
rm -rf "$T"
sync
say "Image ready."
exit 0
