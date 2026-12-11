#!/bin/bash
# Standalone receiver; no Flutter/Gradle bootstrap, SDK download, keystore or device required.
# Usage: bash android_tv_mirror_receiver/build_unsigned.sh <existing project .dart_tool/scratch-dir>
# Optional offline inputs (all hash checked): WEBRTC_AAR, WEBRTC_NOTICES,
# WEBRTC_PACKAGING_LICENSE, ZXING_CORE_JAR, ZXING_LICENSE and ZXING_NOTICE.
set -euo pipefail
umask 077

src=$(cd -- "$(dirname -- "$0")" && pwd -P)
project=$(cd -- "$src/.." && pwd -P)
output=$(cd -- "${1:?Pass an existing scratch directory under the project .dart_tool}" && pwd -P)
case "$output/" in
    "$project"/.dart_tool/*/) ;;
    *) printf 'Choose a scratch directory under %s/.dart_tool.\n' "$project" >&2; exit 2 ;;
esac
apk="$output/TVUtilsMirror-unsigned.apk"
[[ ! -e "$apk" ]] || { echo 'Unsigned APK already exists; choose a fresh output directory.' >&2; exit 2; }

sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-"$HOME/Library/Android/sdk"}}
jdk=${JAVA_HOME:-"$HOME/Applications/Android Studio.app/Contents/jbr/Contents/Home"}
tools="$sdk/build-tools/36.0.0"
platform="$sdk/platforms/android-37.0/android.jar"
for tool in "$jdk/bin/javac" "$jdk/bin/jar" "$tools/aapt2" "$tools/d8" "$tools/zipalign"; do
    [[ -x "$tool" ]] || { printf 'Required installed tool not found: %s\n' "$tool" >&2; exit 2; }
done
[[ -r "$platform" ]] || { printf 'Required installed platform not found: %s\n' "$platform" >&2; exit 2; }

work=$(mktemp -d "$output/.receiver.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
export JAVA_HOME="$jdk" PATH="$jdk/bin:/usr/bin:/bin" TMPDIR="$work"
export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$work"
mkdir -p "$work/classes" "$work/dex" "$work/pack/lib" "$work/assets/licenses"

# Maven Central POM identifies the AAR as BSD-3-Clause. Packaging project is MIT.
# https://central.sonatype.com/artifact/io.github.webrtc-sdk/android/150.7871.08
# https://github.com/webrtc-sdk/android/releases/tag/v150.7871.08
# Native source: https://github.com/webrtc-sdk/webrtc/tree/7c1a802ab4e0d74f28ee997678346b3e753ef42a
version=150.7871.08
repo="https://repo.maven.apache.org/maven2/io/github/webrtc-sdk/android/$version"
legal="https://raw.githubusercontent.com/webrtc-sdk/android/v$version"

input() {
    local local_file=$1 url=$2 expected=$3 dest=$4 actual
    if [[ -n "$local_file" ]]; then
        cp -- "$local_file" "$dest"
    else
        /usr/bin/curl --proto '=https' --proto-redir '=https' --tlsv1.2 --fail --silent --show-error \
            --location --connect-timeout 8 --max-time 180 --output "$dest" "$url"
    fi
    actual=$(/usr/bin/shasum -a 256 "$dest")
    [[ "${actual%% *}" == "$expected" ]] || { echo 'Pinned input integrity check failed.' >&2; exit 2; }
}

echo '=== Verify pinned WebRTC library and distribution notices'
input "${WEBRTC_AAR:-}" "$repo/android-$version.aar" \
    05f20dac7586b99e148258d43fb1cecb6c308a888de1621e473cc12f5e09109f "$work/webrtc.aar"
input "${WEBRTC_NOTICES:-}" "$legal/Licenses/WEBRTC.md" \
    d1f9382c6878ac024155fd6d44a5977329108bb8b0a01cea40e4a2f1d7de252e "$work/assets/licenses/WEBRTC.md"
input "${WEBRTC_PACKAGING_LICENSE:-}" "$legal/LICENSE" \
    e6b282fe6c0fb353928923470457f31b44cbab203effd60c0cde4a5bb96c8aec "$work/assets/licenses/WEBRTC-PACKAGING.txt"

# com.google.zxing:core (Apache-2.0); core only, no Android scanner or runtime downloads.
zxing_version=3.5.3
zxing_repo="https://repo.maven.apache.org/maven2/com/google/zxing/core/$zxing_version"
zxing_legal="https://raw.githubusercontent.com/zxing/zxing/zxing-$zxing_version"
echo '=== Verify pinned ZXing QR encoder and distribution notices'
input "${ZXING_CORE_JAR:-}" "$zxing_repo/core-$zxing_version.jar" \
    8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82 "$work/zxing.jar"
input "${ZXING_LICENSE:-}" "$zxing_legal/LICENSE" \
    3f62881f0566227a24b12e5a754cc79f39aaa94883038e95c94812e1f50af42f "$work/assets/licenses/ZXING-LICENSE.txt"
input "${ZXING_NOTICE:-}" "$zxing_legal/NOTICE" \
    4db4b60aace29ec6c5c4f13ca9cac1930d3c0c54bcc67dceead0c10771120e66 "$work/assets/licenses/ZXING-NOTICE.txt"

unzip -p "$work/webrtc.aar" classes.jar > "$work/webrtc.jar"
for abi in arm64-v8a armeabi-v7a x86_64 x86; do
    mkdir -p "$work/pack/lib/$abi"
    unzip -p "$work/webrtc.aar" "jni/$abi/libjingle_peerconnection_so.so" \
        > "$work/pack/lib/$abi/libjingle_peerconnection_so.so"
done

echo '=== Compile standalone Android TV receiver'
"$jdk/bin/javac" --release 17 -encoding UTF-8 -classpath "$platform:$work/webrtc.jar:$work/zxing.jar" \
    -d "$work/classes" "$src"/src/com/tvutils/mirrorreceiver/*.java
"$jdk/bin/jar" cf "$work/receiver.jar" -C "$work/classes" .
"$tools/d8" --release --min-api 29 --lib "$platform" --output "$work/dex" \
    "$work/receiver.jar" "$work/webrtc.jar" "$work/zxing.jar"

echo '=== Package unsigned APK with WebRTC native libraries and licenses'
"$tools/aapt2" compile --dir "$src/res" -o "$work/resources.zip"
"$tools/aapt2" link -I "$platform" --manifest "$src/AndroidManifest.xml" -A "$work/assets" \
    -o "$work/unsigned.apk" "$work/resources.zip"
(cd -- "$work/dex" && /usr/bin/zip -q -0 "$work/unsigned.apk" classes*.dex)
(cd -- "$work/pack" && /usr/bin/zip -q -0 "$work/unsigned.apk" lib/*/*.so)
"$tools/zipalign" -P 16 -f 4 "$work/unsigned.apk" "$work/aligned.apk"
"$tools/zipalign" -c -P 16 4 "$work/aligned.apk"
mv -n -- "$work/aligned.apk" "$apk"
[[ ! -e "$work/aligned.apk" ]]
printf 'Unsigned only (not installable until separately signed): %s\n' "$apk"
