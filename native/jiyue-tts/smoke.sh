#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
out="$root/other/build/jiyue-tts"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [[ -z "$sdk" && -f "$root/local.properties" ]]; then
    sdk=$(sed -n 's/^sdk\.dir=//p' "$root/local.properties")
fi
mkdir -p "$out/classes" "$out/pcm"
javac --release 8 -encoding UTF-8 -d "$out/classes" "$here/java/Smoke.java" \
    "$root/app/src/main/java/com/jiyue/reader/JiyueTts.java"
if [[ ${1:-} != --device ]]; then
    host=libjiyue_tts.so
    if [[ $(uname -s) == Darwin ]]; then host=libjiyue_tts.dylib; fi
    exec java -cp "$out/classes" com.jiyue.reader.Smoke "$out/host/$host" "$out/models" "$out/pcm"
fi
for d8 in "$sdk"/build-tools/*/d8; do :; done
src="$root/app/src/main/java/com/jiyue/reader"
android="$sdk/platforms/android-34/android.jar"
javac --release 8 -encoding UTF-8 -classpath "$android" -d "$out/classes" \
    "$here/java/DeviceAudioCheck.java" "$src/SpeechPcmPlayer.java" "$src/JiyueVoiceData.java" \
    "$src/SpeechTempo.java" "$src/VoiceLoudness.java" "$src/TencentVoiceQuality.java"
"$d8" --min-api 26 --lib "$android" --output "$out/smoke.zip" "$out"/classes/com/jiyue/reader/*.class
abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')
remote=$(adb shell mktemp -d /data/local/tmp/jiyue-tts.XXXXXXXX | tr -d '\r')
[[ $remote =~ ^/data/local/tmp/jiyue-tts\.[a-zA-Z0-9]+$ ]] || exit 1
trap 'adb shell rm -rf "$remote"' EXIT
adb push "$out/android/$abi/libjiyue_tts.so" "$out/smoke.zip" "$out"/models/*.jys "$out"/models/*.jyx "$out"/models/*.jyt "$remote/"
adb shell "CLASSPATH=$remote/smoke.zip app_process /system/bin com.jiyue.reader.Smoke $remote/libjiyue_tts.so $remote $remote"
adb shell "CLASSPATH=$remote/smoke.zip app_process /system/bin com.jiyue.reader.DeviceAudioCheck"
mkdir -p "$out/device"
for voice in yunlong guishu jialin linglan yaxin xiaoyan xiaozhang yifei shixiong shimei shixiong_22k shimei_22k; do
    adb pull "$remote/$voice.pcm" "$out/device/"
done
