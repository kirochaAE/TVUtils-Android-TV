#!/bin/bash
set -euo pipefail
umask 077

source_dir=$(cd -- "$(dirname -- "$0")" && pwd -P)
project=$(cd -- "$source_dir/.." && pwd -P)
output=$(cd -- "${1:?Pass an existing output directory under the project .dart_tool}" && pwd -P)
case "$output/" in
    "$project"/.dart_tool/*/) ;;
    *) echo 'The output must be a scratch directory under .dart_tool.' >&2; exit 2 ;;
esac
[[ ! -e "$output/TVUtilsHome.apk" ]] || { echo 'APK already exists.' >&2; exit 2; }

sdk="$HOME/Library/Android/sdk"
jbr="$HOME/Applications/Android Studio.app/Contents/jbr/Contents/Home"
tools="$sdk/build-tools/36.0.0"
platform="$sdk/platforms/android-37.0/android.jar"
for bin in "$tools/aapt2" "$tools/d8" "$tools/zipalign" "$tools/apksigner" "$jbr/bin/javac" "$jbr/bin/keytool"; do
    [[ -x "$bin" ]] || { printf 'Missing local SDK tool: %s\n' "$bin" >&2; exit 2; }
done
[[ -r "$platform" ]] || { echo 'Missing local Android platform android.jar.' >&2; exit 2; }

work=$(mktemp -d "$output/.build.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
export JAVA_HOME="$jbr"
export PATH="$JAVA_HOME/bin:/usr/bin:/bin"
export TMPDIR="$work"
export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$work"
mkdir -p "$work/classes" "$work/dex"

sources=("$source_dir"/src/com/tvutils/tvlauncher/*.java)
"$jbr/bin/javac" --release 11 -Xlint:all -Werror -classpath "$platform" \
    -d "$work/classes" "${sources[@]}"
"$jbr/bin/jar" cf "$work/classes.jar" -C "$work/classes" .
"$tools/d8" --min-api 29 --lib "$platform" --output "$work/dex" "$work/classes.jar"
"$tools/aapt2" link -I "$platform" --manifest "$source_dir/AndroidManifest.xml" -o "$work/unsigned.apk"
(cd -- "$work/dex" && /usr/bin/zip -q -j "$work/unsigned.apk" classes.dex)
"$tools/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"

/usr/bin/openssl rand -hex 24 > "$work/key-password"
"$jbr/bin/keytool" -genkeypair -alias tvutils -keyalg RSA -keysize 2048 -validity 30 \
    -dname 'CN=TVUtils AVD' -storetype PKCS12 -keystore "$work/key.p12" \
    -storepass:file "$work/key-password" -noprompt
"$tools/apksigner" sign --ks "$work/key.p12" --ks-key-alias tvutils \
    --ks-pass "file:$work/key-password" --v4-signing-enabled false \
    --out "$work/verified.apk" "$work/aligned.apk"
"$tools/apksigner" verify --verbose "$work/verified.apk"
"$tools/zipalign" -c 4 "$work/verified.apk"
mv -n -- "$work/verified.apk" "$output/TVUtilsHome.apk"
[[ ! -e "$work/verified.apk" ]]
printf 'Built %s\n' "$output/TVUtilsHome.apk"
