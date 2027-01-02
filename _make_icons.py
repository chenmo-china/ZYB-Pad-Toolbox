# -*- coding: utf-8 -*-
"""从生成的图标导出 AeroPad 全套 mipmap PNG，并清掉旧 adaptive/vector 图标。"""
from PIL import Image, ImageDraw
import os
import shutil

os.chdir(os.path.dirname(os.path.abspath(__file__)))

im = Image.open('_icon/aeropad_icon.png').convert('RGBA')
w, h = im.size
# 玻璃方块大约占 4.8%~95.2%，裁掉外圈背景
m = int(w * 0.048)
tile = im.crop((m, m, w - m, h - m))
tw, th = tile.size
s = min(tw, th)
tile = tile.crop(((tw - s) // 2, (th - s) // 2, (tw + s) // 2, (th + s) // 2))

# 透明圆角 mask（半径约 23%）
S = 1024
tile = tile.resize((S, S), Image.LANCZOS)
r = int(S * 0.23)
mask = Image.new('L', (S, S), 0)
d = ImageDraw.Draw(mask)
d.rounded_rectangle([0, 0, S, S], radius=r, fill=255)
tile.putalpha(mask)

dens = {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}
for name, px in dens.items():
    p = 'res/mipmap-%s' % name
    os.makedirs(p, exist_ok=True)
    img = tile.resize((px, px), Image.LANCZOS)
    img.save(os.path.join(p, 'ic_launcher.png'))
    print('wrote', p, px)

# 删掉自适应 vector 方案（v26+ 会盖过 PNG）和旧 vector 图标
shutil.rmtree('res/mipmap-anydpi-v26', ignore_errors=True)
for f in ['res/drawable/ic_launcher.xml', 'res/drawable/ic_launcher_foreground.xml',
          'res/drawable-night/ic_launcher.xml']:
    if os.path.exists(f):
        os.remove(f)
        print('removed', f)
