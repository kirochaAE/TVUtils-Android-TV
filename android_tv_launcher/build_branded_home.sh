#!/bin/bash
# Build an unsigned TVUtils Home APK from a local CleanYourTV source checkout.
# Usage: bash android_tv_launcher/build_branded_home.sh UPSTREAM SCRATCH
# Requires a warm Gradle cache (GRADLE_USER_HOME), Android SDK 34, and JDK 21.
set -euo pipefail
umask 077

project=$(cd -- "$(dirname -- "$0")/.." && pwd -P)
upstream=$(cd -- "${1:?Pass a local CleanYourTV checkout}" && pwd -P)
out=$(cd -- "${2:?Pass a fresh project .dart_tool output directory}" && pwd -P)
case "$out/" in
    "$project"/.dart_tool/*/) ;;
    *) echo 'Use an output directory under the project .dart_tool.' >&2; exit 2 ;;
esac
revision=f63a1ebcdcd63aae1ec1b6f62aa4d2a6858c116b
src="$out/source"
mkdir -- "$src"
git -C "$upstream" archive "$revision" LICENSE launcher | tar -xf - -C "$src"
mkdir -p "$out/home" "$out/tmp"
export TMPDIR="$out/tmp"

python3 - "$src" <<'PY'
from pathlib import Path
from shutil import copyfile
import re
import sys
import xml.etree.ElementTree as ET

root = Path(sys.argv[1])
launcher = root / 'launcher'
app = launcher / 'app'
gradle = app / 'build.gradle'
build = gradle.read_text(encoding='utf-8')
debug = '            signingConfig signingConfigs.debug\n'
assert build.count(debug) == 1
debug_comment = '            // Sideloaded over ADB, never published: sign with the debug key so it installs over a debug build.\n'
assert build.count(debug_comment) == 1
gradle.write_text(build.replace(debug_comment + debug, ''), encoding='utf-8')

resources = app / 'src/main/res'
for path in sorted(resources.glob('values*/strings.xml')):
    text = path.read_text(encoding='utf-8')
    localized, count = re.subn(
        r'(<string name="app_name">)[^<]*(</string>)',
        r'\g<1>TVUtils Home\2',
        text.replace('CleanYourTV', 'TVUtils Home'),
    )
    if count > 1 or (path.parent.name == 'values' and count != 1):
        raise ValueError(f'Unexpected app_name resource: {path}')
    ET.fromstring(localized)
    path.write_text(localized, encoding='utf-8')

notices = app / 'src/main/assets/licenses'
notices.mkdir(parents=True)
copyfile(root / 'LICENSE', notices / 'CleanYourTV-MIT.txt')
copyfile(launcher / 'FONT-LICENSE-OFL.txt', notices / 'Outfit-OFL.txt')
PY

# Android TV shows the banner in its app row and the square icon in settings.
res="$src/launcher/app/src/main/res"
sips -z 192 192 "$project/assets/icon.png" --out "$res/mipmap-xhdpi/ic_launcher.png" >/dev/null
swift "$project/android_tv_launcher/render_home_banner.swift" \
    "$project/assets/icon.png" "$res/drawable-nodpi/banner.png"
rm -- "$res/mipmap-xhdpi/ic_launcher.jpg" "$res/drawable-nodpi/banner.jpg"

cd -- "$src/launcher"
# The application ID separates installations; the original Java namespace and
# module protocol identifiers stay intact for compatibility.
bash ./gradlew --offline --no-daemon --max-workers=2 --console=plain \
    -Duser.home="$out/home" -Pandroid.builder.sdkDownload=false \
    -PlauncherApplicationId=com.tvutils.home :app:assembleRelease
cp -- app/build/outputs/apk/release/app-release-unsigned.apk "$out/TVUtilsHome-unsigned.apk"
printf 'Unsigned TVUtils Home: %s\n' "$out/TVUtilsHome-unsigned.apk"
