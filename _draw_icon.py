# -*- coding: utf-8 -*-
"""用代码精确绘制 AeroPad 图标（ChatGPT 式极简：纯色圆角方块 + 单色几何扳手）。"""
from PIL import Image, ImageDraw
import os
import math

os.chdir(os.path.dirname(os.path.abspath(__file__)))

S = 2048          # 画布
RADIUS = int(S * 0.225)   # 方块圆角


def rounded_tile(color):
    im = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle([0, 0, S, S], radius=RADIUS, fill=color)
    return im


def draw_wrench(glyph, hole):
    """在 S 画布上画白色扳手：圆环头（带缺口）+ 圆头柄，45° 朝向。"""
    layer = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)

    hx, hy = 1310, 738           # 扳手头圆心
    outer, inner = 330, 190      # 外/内半径
    stem_w = 190                 # 柄宽
    # 柄：从头圆心往左下 45°，到 (700,1348)
    d.line([(hx, hy), (700, 1348)], fill=glyph, width=stem_w)
    d.ellipse([700 - stem_w // 2, 1348 - stem_w // 2,
               700 + stem_w // 2, 1348 + stem_w // 2], fill=glyph)  # 柄尾圆头
    # 头：外白圆
    d.ellipse([hx - outer, hy - outer, hx + outer, hy + outer], fill=glyph)
    # 内孔
    d.ellipse([hx - inner, hy - inner, hx + inner, hy + inner], fill=hole)
    # 缺口：从头圆心往右上 45° 开一条槽（宽 200，长超出外半径）
    notch = Image.new('L', (S, S), 0)
    nd = ImageDraw.Draw(notch)
    nw, nl = 205, outer + 60
    nd.rectangle([hx - nw // 2, hy - nl, hx + nw // 2, hy], fill=255)
    notch = notch.rotate(-45, center=(hx, hy), resample=Image.BICUBIC)
    # 用 notch 挖掉 layer 上对应区域（把那块涂成透明）
    cut = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    layer.paste(cut, (0, 0), notch)
    return layer


def compose(tile_color, glyph_color):
    im = rounded_tile(tile_color)
    wrench = draw_wrench(glyph_color, tile_color)
    # 按内容包围盒居中
    bbox = wrench.getbbox()
    cx, cy = (bbox[0] + bbox[2]) // 2, (bbox[1] + bbox[3]) // 2
    wrench = wrench.transform(
        (S, S), Image.AFFINE,
        (1, 0, cx - S // 2, 0, 1, cy - S // 2),
        resample=Image.BICUBIC)
    im.alpha_composite(wrench)
    return im


def export(im, prefix):
    for name, px in {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96,
                     'xxhdpi': 144, 'xxxhdpi': 192}.items():
        p = 'res/mipmap-%s' % name
        os.makedirs(p, exist_ok=True)
        im.resize((px, px), Image.LANCZOS).save(os.path.join(p, 'ic_launcher.png'))
    im.resize((1024, 1024), Image.LANCZOS).save('_icon/%s_preview.png' % prefix)
    print('exported', prefix)


# 主方案：深炭底 + 白扳手（ChatGPT 式）
dark = compose((23, 24, 28, 255), (255, 255, 255, 255))
export(dark, 'dark_wrench')

# 备选：纯白底 + 黑扳手
white = compose((255, 255, 255, 255), (17, 18, 22, 255))
export(white, 'white_wrench')
