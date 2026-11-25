import sys
from PIL import Image
# usage: pair.py out.jpg a.jpg b.jpg [c.jpg]
out, files = sys.argv[1], sys.argv[2:]
ims = [Image.open(f).convert('RGB') for f in files]
w = 360
ims = [i.resize((w, int(i.height * w / i.width))) for i in ims]
h = max(i.height for i in ims)
c = Image.new('RGB', (w * len(ims) + 10 * (len(ims) - 1), h), (128, 128, 128))
x = 0
for i in ims:
    c.paste(i, (x, 0)); x += w + 10
c.save(out, quality=72)
print('ok', c.size)
