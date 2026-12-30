#!/usr/bin/env bash
# Runs in CI on a booted emulator: the end-to-end tests, a slowed down Wi-Fi, and a killed helper.
set -uo pipefail
mkdir -p out
pkg=pl.czekoloczek.lepszasiec
apk=app/build/outputs/apk/debug/app-debug.apk
bad=0
fail() { echo "FAILED: $*"; bad=1; }
default() { adb shell dumpsys connectivity | grep -m1 'Active default network' | tr -d '\r' | awk '{print $NF}'; }
transport() { adb shell dumpsys connectivity | tr -d '\r' | grep -E "NetworkAgentInfo\{network\{$(default)\}" | head -1 | grep -oE 'Transports: [A-Z]+' | head -1; }
waitfor() { for _ in $(seq 1 "$2"); do [ "$(transport)" = "Transports: $1" ] && return 0; sleep 1; done; return 1; }

adb root >/dev/null; sleep 3; adb wait-for-device
# Three buttons instead of gestures: the gesture bar samples the screen, which crashes some software renderers.
adb shell cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.threebutton
adb shell settings put secure adaptive_connectivity_enabled 1
sleep 10
pid=$(adb shell pidof system_server)
adb shell svc wifi enable; adb shell svc data enable
waitfor WIFI 60 || fail "the emulator does not use Wi-Fi at the start: $(transport)"
[ "$(adb shell pidof system_server)" = "$pid" ] || echo "WARNING: Android itself restarted, the emulator is unstable"
adb install -r "$apk" && adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm grant $pkg android.permission.POST_NOTIFICATIONS
adb logcat -c

echo "== end-to-end tests"
timeout 420 adb shell am instrument -w $pkg.test/androidx.test.runner.AndroidJUnitRunner | tee out/instrumentation.txt
grep -q '^OK (' out/instrumentation.txt || fail "instrumentation"

echo "== Wi-Fi slowed down by 1.2 s"
( until adb logcat -d -s LepszaSiecTest | grep -q SLOW; do sleep 1; done
  adb shell tc qdisc add dev wlan0 root netem delay 1200ms && echo "slowed down"
  until adb logcat -d -s LepszaSiecTest | grep -q NORMAL; do sleep 1; done
  adb shell tc qdisc del dev wlan0 root && echo "normal again" ) &
slow=$!
timeout 540 adb shell am instrument -w -e slow 1 -e class $pkg.SwitchingTest#slowWifiIsLeftUntilItRecovers \
  $pkg.test/androidx.test.runner.AndroidJUnitRunner | tee out/slow.txt
grep -q '^OK (' out/slow.txt || fail "slow Wi-Fi"
kill $slow 2>/dev/null; adb shell tc qdisc del dev wlan0 root 2>/dev/null
adb logcat -d -s LepszaSiec AndroidRuntime > out/journal.txt

# Nothing holds the Wi-Fi here, so Android may also disconnect it and needs up to a minute to connect again.
echo "== the helper alone, killed while Wi-Fi is marked as bad"
path=$(adb shell pm path $pkg | tr -d '\r' | sed 's/package://' | head -1)
( echo "wifi bad"; sleep 40 ) | adb shell "CLASSPATH=$path app_process /system/bin --nice-name=lepszasiec $pkg.Helper" > out/helper.txt 2>&1 &
waitfor CELLULAR 20 && echo "moved to mobile data" || fail "helper did not move the traffic"
adb shell 'kill -9 $(pidof lepszasiec)' || fail "no helper to kill"
waitfor WIFI 90 && echo "Wi-Fi is back after the kill" || fail "Wi-Fi did not come back after the kill"
cat out/helper.txt

echo "== measuring when su gives no groups, as KernelSU does for apps"
net=$(default)
handle=$(( (net << 32) | 0xcafed00d ))
( sleep 4; echo "probe a $handle 0"; sleep 8; echo quit ) | adb shell "su 0,0,0 env CLASSPATH=$path app_process /system/bin --nice-name=lepszasiec $pkg.Helper" > out/nogroups.txt 2>&1
echo "groups: $(adb shell su 0,0,0 id)"; cat out/nogroups.txt
grep -qE '^probe a [0-9]+ ' out/nogroups.txt || fail "no measurement without the inet group"

echo "== screenshot"
[ "$(adb shell pidof system_server)" = "$pid" ] || fail "Android restarted during the tests"
adb shell am start -W -n $pkg/.MainActivity >/dev/null; sleep 3
adb exec-out screencap -p > out/screen.png
adb logcat -d > out/logcat.txt
exit $bad
