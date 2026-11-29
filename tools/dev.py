# Small adb helper used during device testing.
#   python tools/dev.py shot <name>            -> test-shots/<name>.png (+ _s.jpg preview)
#   python tools/dev.py tap <x> <y>
#   python tools/dev.py log [tags...]          -> dump filtered logcat
#   python tools/dev.py clearlog
import os, subprocess, sys
ADB = os.environ.get("ADB", r"C:\AndroidDev\sdk\platform-tools\adb.exe")   # same override as tools/test/lib.js
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "test-shots")
os.makedirs(OUT, exist_ok=True)

def adb(*a, **kw):
    return subprocess.run([ADB, *a], capture_output=True, **kw)

def shot(name):
    png = os.path.join(OUT, name + ".png")
    data = adb("exec-out", "screencap", "-p").stdout
    open(png, "wb").write(data)
    try:
        from PIL import Image
        im = Image.open(png).convert("RGB")
        im.thumbnail((540, 1200))
        im.save(os.path.join(OUT, name + "_s.jpg"), quality=70)
    except Exception as e:
        print("preview failed", e)
    print("saved", png, len(data))

if __name__ == "__main__":
    cmd = sys.argv[1]
    if cmd == "shot":
        shot(sys.argv[2])
    elif cmd == "tap":
        adb("shell", "input", "tap", sys.argv[2], sys.argv[3])
    elif cmd == "clearlog":
        adb("logcat", "-c")
    elif cmd == "log":
        tags = sys.argv[2:] or ["BeeSIM", "BeeBLE", "BluetoothGatt", "BluetoothLeScanner", "AndroidRuntime"]
        r = adb("logcat", "-d", "-v", "time", "-s", *[t + ":*" for t in tags], text=True, encoding="utf-8", errors="replace")
        print(r.stdout[-12000:])
