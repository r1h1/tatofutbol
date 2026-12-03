#!/usr/bin/env python3
"""Ícono de EnderTV SIN cadena ni candado (2 dic 2026, pedido del dueño): televisor plano (antenas, pantalla clara con play)
sobre naranja, con los mismos colores del ícono anterior. Genera íconos web/PWA, favicons, Android TV (mipmaps + banner)
e iPhone (AppIcon). Uso: python3 tools/make_tv_icon.py"""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont, ImageFilter

ROOT = Path(__file__).resolve().parents[1]
ORANGE, NAVY, BEZEL, SCREEN, SHADOW = (251, 110, 2), (28, 44, 68), (73, 88, 112), (245, 243, 244), (214, 88, 0)

def tv(size, bg=ORANGE, scale=1.0):
    S = 4 * size; im = Image.new("RGBA", (S, S), bg + (255,) if bg else (0, 0, 0, 0)); d = ImageDraw.Draw(im)
    k = S / 1024 * scale; ox = S / 2 - 512 * k; oy = S / 2 - 512 * k
    P = lambda x, y: (ox + x * k, oy + y * k)
    def R(x0, y0, x1, y1): return [*P(x0, y0), *P(x1, y1)]
    d.ellipse(R(250, 800, 774, 860), fill=SHADOW + (255,))                                  # sombra
    w = int(34 * k)
    d.line([P(512, 300), P(380, 175)], fill=NAVY, width=w); d.line([P(512, 300), P(644, 175)], fill=NAVY, width=w)   # antenas
    for cx in (375, 649): d.ellipse(R(cx - 38, 132, cx + 38, 208), fill=NAVY)
    d.rounded_rectangle(R(310, 760, 380, 820), int(18 * k), fill=NAVY); d.rounded_rectangle(R(644, 760, 714, 820), int(18 * k), fill=NAVY)   # patas
    d.rounded_rectangle(R(190, 290, 834, 790), int(86 * k), fill=NAVY)                     # cuerpo
    d.rounded_rectangle(R(226, 326, 798, 754), int(62 * k), fill=BEZEL)                    # bisel
    d.rounded_rectangle(R(262, 360, 700, 720), int(52 * k), fill=SCREEN)                   # pantalla
    d.polygon([P(430, 450), P(430, 630), P(580, 540)], fill=NAVY)                           # play
    for cy in (430, 520): d.ellipse(R(728, cy - 26, 780, cy + 26), fill=SCREEN)            # perillas
    d.rounded_rectangle(R(732, 600, 776, 690), int(14 * k), fill=SCREEN)
    return im.resize((size, size), Image.LANCZOS)

def rounded(img, r):
    m = Image.new("L", img.size, 0); ImageDraw.Draw(m).rounded_rectangle((0, 0, img.width - 1, img.height - 1), int(img.width * r), fill=255)
    out = Image.new("RGBA", img.size, (0, 0, 0, 0)); out.paste(img, (0, 0), m); return out

ic = ROOT / "icons"
for n in (48, 72, 96, 128, 144, 152, 192, 256, 384, 512):
    tv(n).convert("RGB").save(ic / f"icon-{n}.png", optimize=True)
for n in (192, 512):
    tv(n, scale=0.78).convert("RGB").save(ic / f"maskable-{n}.png", optimize=True)
tv(180).convert("RGB").save(ic / "apple-touch-icon.png", optimize=True)
for n in (16, 32):
    tv(n, scale=1.18).convert("RGB").save(ic / f"favicon-{n}.png", optimize=True)
if (ROOT / "favicon.ico").exists(): tv(64, scale=1.18).convert("RGB").save(ROOT / "favicon.ico", sizes=[(16, 16), (32, 32), (48, 48), (64, 64)])
res = ROOT / "android-tv/app/src/main/res"
for dd, n in {"xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}.items():
    p = res / f"mipmap-{dd}"
    if p.exists():
        for f in p.glob("ic_launcher*.png"):
            (rounded(tv(n), 0.22) if "round" not in f.name else tv(n)).save(f, optimize=True)
# banner de Android TV (640×360): televisor + «EnderTV»
bn = Image.new("RGB", (640, 360), ORANGE); bn.paste(tv(260, bg=None), (40, 50), tv(260, bg=None))
d = ImageDraw.Draw(bn); NAME, X0, X1 = "EnderTV", 310, 620          # el nombre cabe entre x=310 y x=620, centrado en alto
size = 92
while size > 40:
    f = ImageFont.truetype("/System/Library/Fonts/Supplemental/Arial Bold.ttf", size)
    if f.getbbox(NAME)[2] <= X1 - X0: break
    size -= 2
b = f.getbbox(NAME); d.text((X0, 180 - (b[1] + b[3]) / 2), NAME, font=f, fill=(17, 17, 17))
bn.save(res / "drawable-xhdpi/banner.png", optimize=True)
ios = ROOT / "ios/TatoTV/Assets.xcassets/AppIcon.appiconset"
if ios.exists():
    for f in ios.glob("*.png"):
        n = Image.open(f).width; tv(n).convert("RGB").save(f, optimize=True)
print("ícono de EnderTV sin cadena listo")
