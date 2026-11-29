#!/bin/bash
# Opens YouTube in "TV version" mode in the real app on the Android TV emulator and drives it with the remote.
set -x
PKG=com.example.webtv
mkdir -p results
adb install -r apk/WebTV-debug.apk
adb shell am force-stop $PKG
adb shell pm clear $PKG
cat > /tmp/webtv.xml <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
<string name="url">https://www.youtube.com/</string>
<boolean name="hinted" value="true" />
<set name="tv"><string>youtube.com</string></set>
<int name="mode:youtube.com" value="2" />
</map>
XML
printf "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n<long name=\"updated\" value=\"%s000\" />\n</map>\n" "$(date +%s)" > /tmp/shields.xml
adb push /tmp/webtv.xml /tmp/shields.xml /data/local/tmp/
adb shell chmod 644 /data/local/tmp/webtv.xml /data/local/tmp/shields.xml
adb shell "run-as $PKG mkdir -p shared_prefs"
adb shell "run-as $PKG cp /data/local/tmp/webtv.xml shared_prefs/webtv.xml"
adb shell "run-as $PKG cp /data/local/tmp/shields.xml shared_prefs/shields.xml"
adb logcat -c
adb shell am start -n $PKG/.MainActivity
sleep 40
adb exec-out screencap -p > results/tv-1-home.png
adb shell input keyevent 20; sleep 2; adb shell input keyevent 22; sleep 2; adb shell input keyevent 22; sleep 3
adb exec-out screencap -p > results/tv-2-moved.png
adb shell input keyevent 23; sleep 30
adb exec-out screencap -p > results/tv-3-playing.png
sleep 20
adb exec-out screencap -p > results/tv-4-later.png
adb shell input keyevent 4; sleep 4
adb exec-out screencap -p > results/tv-5-back.png
adb logcat -d | grep -E "WebTV|WebTvShields|AndroidRuntime" > results/tv-log.txt
adb logcat -d -b crash > results/tv-crash.txt
true
