#!/bin/bash
# Runs the phone tests, then prints small screenshots into the log.
gradle --no-daemon :app:connectedDebugAndroidTest; result=$?
if [ $result != 0 ]; then
  head -c 12000 app/build/outputs/androidTest-results/connected/debug/*.xml
  adb logcat -d -s SaveScum SaveScumTest AndroidRuntime | tail -120
fi
adb pull /data/local/tmp/shots shots && python3 -m pip install -q pillow && python3 - <<'P'
import base64, glob, io
from PIL import Image
for f in sorted(glob.glob("shots/*.png")):
    i = Image.open(f).convert("RGB"); i.thumbnail((400, 900)); b = io.BytesIO(); i.save(b, "JPEG", quality=70)
    print("SHOT", f.split("/")[-1][:-4], base64.b64encode(b.getvalue()).decode())
P
exit $result
