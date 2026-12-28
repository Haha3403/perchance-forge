#!/usr/bin/env bash
set -euo pipefail
exec > >(tee -a forge-smoke.log) 2>&1

PKG="io.github.haha3403.perchanceforge.debug"
APK=$(ls app/build/outputs/apk/open/debug/*.apk | head -1)
echo "APK=$APK"
test -s "$APK"

adb install -r "$APK"
adb shell am force-stop "$PKG" || true
adb logcat -c

echo "== Launching app"
adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1
sleep 8

echo "== Forwarding bridge port"
adb forward tcp:38921 tcp:38921
OK=0
for i in $(seq 1 25); do
  if curl -sf --max-time 3 http://127.0.0.1:38921/ping -o ping.json; then OK=1; break; fi
  sleep 2
done
if [ "$OK" != "1" ]; then
  echo "FAIL: bridge did not start on 127.0.0.1:38921"
  adb logcat -d -t 200
  exit 1
fi
echo "PING: $(cat ping.json)"
curl -sf --max-time 10 http://127.0.0.1:38921/schema -o schema.json
echo "SCHEMA bytes: $(wc -c < schema.json)"

echo "== Bridge term tests"
for spec in 'pwd|term_pwd.json' 'help|term_help.json' 'ls|term_ls.json'; do
  CMD="${spec%%|*}"
  OUT="${spec##*|}"
  if ! curl -sf --max-time 20 -X POST http://127.0.0.1:38921/autopilot/run \
      -H 'Content-Type: application/json' \
      -d "{\"cmd\":\"term\",\"args\":{\"cmd\":\"$CMD\"}}" -o "$OUT"; then
    echo "FAIL: term $CMD request failed"
    exit 1
  fi
  echo "TERM $CMD -> $(cat "$OUT")"
done
grep -q '"ok":true' term_pwd.json
grep -q 'Forge X terminal' term_help.json
grep -q '"ok":true' term_help.json

echo "== ForgeTerminalActivity launch"
adb shell am start -n "$PKG/ru.playsoftware.j2meloader.studio.ForgeTerminalActivity" || true
sleep 4
adb exec-out screencap -p > forge-screen.png || true
echo "SCREEN bytes: $(wc -c < forge-screen.png)"

echo "== Crash check"
adb logcat -b crash -d > crash.log || true
if [ -s crash.log ]; then
  echo "FAIL: crash log non-empty"
  cat crash.log
  exit 1
fi
echo "SMOKE TEST PASSED"
