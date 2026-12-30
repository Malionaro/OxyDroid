set -x; mkdir -p shots; P=com.oxydroid.nativeunity
adb install -g app.apk > shots/install.txt 2>&1; adb install -r app.apk >> shots/install.txt 2>&1
adb shell appops set $P MANAGE_EXTERNAL_STORAGE allow
adb shell settings put system accelerometer_rotation 0
shot(){ sleep ${2:-3}; adb exec-out screencap -p > shots/$1.png; }
tap(){ adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb pull -q /sdcard/u.xml u.xml; read X Y < <(python3 - "$1" <<'PY'
import re,sys
s=open('u.xml',encoding='utf-8').read()
m=re.search(r'text="'+re.escape(sys.argv[1])+r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',s)
print((int(m[1])+int(m[3]))//2,(int(m[2])+int(m[4]))//2) if m else print('','')
PY
); [ -n "$X" ] && adb shell input tap $X $Y || echo "NOT FOUND: $1" >> shots/problems.txt; }
start(){ adb shell am force-stop $P; adb shell am start -W -n $P/com.oxydroid.LauncherActivity; }
# Quest window: 1024x640dp, drawn 1.2 times larger = 853x533dp
adb shell wm size 1536x960; adb shell wm density 288
adb shell cmd uimode night yes
# a stand-in instance, for its card
start; shot 1_quest_first 8
for t in Game Mods Import "Steam and multiplayer" Settings Home; do tap "$t"; shot "2_quest_$(echo $t | tr ' ' '_')"; done
tap "Steam and multiplayer"; sleep 2; adb shell input swipe 1000 800 1000 200 300; shot 3_quest_bridge
adb shell wm size 1024x1600; start; shot 4_quest_narrow 5
adb shell wm size 1080x2340; adb shell wm density 420; start; shot 5_phone 5
adb shell wm size 2340x1080; start; shot 6_phone_side 5
adb logcat -d | grep -E "AndroidRuntime|FATAL|OxyDroid" | tail -150 > shots/log.txt
exit 0
