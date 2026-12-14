# Small adb helper used during device testing.
#   python tools/dev.py shot <name>            -> test-shots/<name>.png (+ _s.jpg preview)
#   python tools/dev.py tap <x> <y>
#   python tools/dev.py log [tags...]          -> dump filtered logcat
#   python tools/dev.py clearlog
import os, re, subprocess, sys


def find_adb():
    """same lookup as tools/test/lib.js: $ADB, then <sdk>/platform-tools from $ANDROID_HOME /
    $ANDROID_SDK_ROOT / local.properties sdk.dir (gitignored), else "adb" from PATH"""
    if os.environ.get("ADB"):
        return os.environ["ADB"]
    exe = "adb.exe" if os.name == "nt" else "adb"
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        lp = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "local.properties")
        try:
            with open(lp, encoding="utf-8") as f:
                for line in f:
                    if line.startswith("sdk.dir="):
                        sdk = re.sub(r"\\(.)", r"\1", line[len("sdk.dir="):].strip())
        except OSError:
            pass
    p = os.path.join(sdk, "platform-tools", exe) if sdk else None
    return p if p and os.path.isfile(p) else exe


ADB = find_adb()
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
