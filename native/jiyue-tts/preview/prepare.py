"""Build a network-disabled local demo from the same sources as the reader."""
from pathlib import Path
from shutil import copyfile, copytree
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from app_assets import ABIS, LOCAL, verify_apk

ROOT = LOCAL.parent
OUT = LOCAL / "build/app/jiyue-tts"
PROJECT = OUT / "preview"
SRC = ROOT / "app/src/main"
MAIN = PROJECT / "app/src/main"
PACKAGE = Path("com/jiyue/reader")
JAVA = MAIN / "java" / PACKAGE
TEST = MAIN.parent / "test/java" / PACKAGE


def edit(path, old, new):
    text = path.read_text(encoding="utf-8")
    if text.count(old) != 1:
        raise ValueError(f"Check the preview adapter against the current {path.name}: {old!r}")
    path.write_text(text.replace(old, new), encoding="utf-8")


def stage():
    TEST.mkdir(parents=True, exist_ok=True)
    for name in ("settings.gradle", "gradle.properties", "build.gradle"):
        copyfile(ROOT / name, PROJECT / name)
    if (ROOT / "local.properties").exists():
        sdk = [line for line in (ROOT / "local.properties").read_text().splitlines()
               if line.startswith("sdk.dir=")]
        (PROJECT / "local.properties").write_text("\n".join(sdk) + "\n")
    copyfile(HERE / "build.gradle", PROJECT / "app/build.gradle")
    copytree(SRC, MAIN, dirs_exist_ok=True)
    edit(MAIN / "AndroidManifest.xml", '    <uses-permission android:name="android.permission.INTERNET" />\n', '')
    edit(MAIN / "res/values/strings.xml", 'name="app_name">极阅<', 'name="app_name">极阅·离线试听<')
    # This demo only exposes the ten bundled voices. Retain selections from earlier demos.
    prefs = JAVA / "ReadAloudPreferences.java"
    edit(prefs, '"jiyue.sid"', '"jiyue8.sid"')
    edit(prefs, "        if (sid == ReadingVoice.SYSTEM.sid) return ReadingVoice.SYSTEM;\n", "")
    edit(JAVA / "VoicePicker.java", '''        owner.action(DialogInterface.BUTTON_NEUTRAL,
                selected.equals(ReadingVoice.SYSTEM) ? "✓ 系统语音" : "使用系统语音",
                () -> choose(ReadingVoice.SYSTEM));
''', "")
    for name in ("ReadAloudSessionTest", "SpeechPcmPlayerTest", "SpeechSegmenterTest",
                 "JiyueAssetsTest", "JiyueSpeechTest"):
        source = SRC.parent / "test/java" / PACKAGE / (name + ".java")
        copyfile(source, TEST / source.name)
    edit(TEST / "JiyueAssetsTest.java", '"com.jiyue.reader"', '"com.jiyue.reader.offlinepreview"')
    for abi in ABIS:
        dst = MAIN / "jniLibs" / abi / "libjiyue_tts.so"
        dst.parent.mkdir(parents=True, exist_ok=True)
        copyfile(OUT / "android" / abi / dst.name, dst)
    print(PROJECT)


if __name__ == "__main__":
    if sys.argv[1:] == ["--verify"]:
        apk = PROJECT / "app/build/outputs/apk/debug/app-debug.apk"
        verify_apk(apk, OUT / "android", offline=True)
    else:
        stage()
