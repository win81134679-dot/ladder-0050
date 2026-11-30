"""0050 加減碼的 LOGO：唯一的原始檔。造型＝App 的簽名「持股比例環」（實線 69%、其餘淡）＋環內往上的三階。
產出（改了這裡就重跑，再到 desktop 跑 `cargo run --example make_icon` 產 Windows 的 icon.ico／icon.png）：
  android/app/src/main/res/drawable/ 與 android/wear/src/main/res/drawable/ 的 ic_launcher_foreground.xml、ic_launcher_background.xml、ic_stat_ladder.xml
  android/app/src/main/res/mipmap-*/ic_launcher.png（圓角方塊，Windows 圖示也從 xxxhdpi 這張縮）
  docs/logo.svg（README、GitHub 用）
用法：python -I -X utf8 tools/make_logo.py
"""
import io
import math
import os

from PIL import Image, ImageDraw

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
RES = os.path.join(ROOT, "android", "app", "src", "main", "res")

BG_FROM, BG_TO = "#2F5FC9", "#1C3C8C"
CX = CY = 54.0
R, RING_W = 23.0, 7.0
FILL = 0.69
FAINT_ALPHA = 0.32
STEPS = [(44.5, 63.5), (50.5, 63.5), (50.5, 57.5), (56.5, 57.5), (56.5, 51.5), (62.5, 51.5), (62.5, 44.5)]
STEP_W = 5.0
CORNER = 0.22


def arc_point(frac):
    a = -math.pi / 2 + 2 * math.pi * frac
    return CX + R * math.cos(a), CY + R * math.sin(a)


def f(v):
    return f"{v:.3f}".rstrip("0").rstrip(".")


def arc_path(f0, f1):
    x0, y0 = arc_point(f0)
    x1, y1 = arc_point(f1)
    large = 1 if (f1 - f0) > 0.5 else 0
    return f"M{f(x0)},{f(y0)} A{f(R)},{f(R)} 0 {large},1 {f(x1)},{f(y1)}"


def steps_path(pts=STEPS):
    return "M" + " L".join(f"{f(x)},{f(y)}" for x, y in pts)


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with io.open(path, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(text)
    print("寫", os.path.relpath(path, ROOT))


def vector_foreground(scale=1.0, size=108, faint=True):
    k = scale
    group_open = f'  <group android:pivotX="54" android:pivotY="54" android:scaleX="{k}" android:scaleY="{k}">\n' if k != 1.0 else "  <group>\n"
    faint_part = (
        f'    <path android:strokeColor="#FFFFFFFF" android:strokeAlpha="{FAINT_ALPHA}" android:strokeWidth="{f(RING_W)}"\n'
        f'      android:pathData="{arc_path(FILL, 1.0)}" />\n'
        if faint
        else ""
    )
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!-- 由 tools/make_logo.py 產生，不要手改。 -->\n"
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        f'  android:width="{size}dp" android:height="{size}dp" android:viewportWidth="108" android:viewportHeight="108">\n'
        + group_open
        + faint_part
        + f'    <path android:strokeColor="#FFFFFFFF" android:strokeWidth="{f(RING_W)}" android:strokeLineCap="round"\n'
        f'      android:pathData="{arc_path(0.0, FILL)}" />\n'
        f'    <path android:strokeColor="#FFFFFFFF" android:strokeWidth="{f(STEP_W)}" android:strokeLineCap="round" android:strokeLineJoin="round"\n'
        f'      android:pathData="{steps_path()}" />\n'
        "  </group>\n</vector>\n"
    )


def vector_background():
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!-- 由 tools/make_logo.py 產生，不要手改。 -->\n"
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        '  xmlns:aapt="http://schemas.android.com/aapt"\n'
        '  android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">\n'
        '  <path android:pathData="M0,0 H108 V108 H0 Z">\n'
        '    <aapt:attr name="android:fillColor">\n'
        '      <gradient android:type="linear" android:startX="0" android:startY="0" android:endX="108" android:endY="108"\n'
        f'        android:startColor="#FF{BG_FROM[1:]}" android:endColor="#FF{BG_TO[1:]}" />\n'
        "    </aapt:attr>\n  </path>\n</vector>\n"
    )


def svg(icon_scale):
    """圓角方塊版（跟 Windows 圖示、legacy PNG 同一張）。icon_scale＝前景相對 108 的放大倍數。"""
    k = icon_scale
    rx = 108 * CORNER
    t = f"translate({f(54 - 54 * k)},{f(54 - 54 * k)}) scale({f(k)})"
    return (
        '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" width="512" height="512">\n'
        "  <!-- 由 tools/make_logo.py 產生，不要手改。 -->\n"
        f'  <defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="{BG_FROM}"/><stop offset="1" stop-color="{BG_TO}"/></linearGradient></defs>\n'
        f'  <rect width="108" height="108" rx="{f(rx)}" fill="url(#g)"/>\n'
        f'  <g transform="{t}" fill="none" stroke="#fff" stroke-linecap="round" stroke-linejoin="round">\n'
        f'    <path d="{arc_path(FILL, 1.0)}" stroke-width="{f(RING_W)}" stroke-opacity="{FAINT_ALPHA}" stroke-linecap="butt"/>\n'
        f'    <path d="{arc_path(0.0, FILL)}" stroke-width="{f(RING_W)}"/>\n'
        f'    <path d="{steps_path()}" stroke-width="{f(STEP_W)}"/>\n'
        "  </g>\n</svg>\n"
    )


def hex_rgb(h):
    return tuple(int(h[i : i + 2], 16) for i in (1, 3, 5))


def thick_polyline(draw, pts, width, color, cap_round=True):
    for (x0, y0), (x1, y1) in zip(pts, pts[1:]):
        draw.line([(x0, y0), (x1, y1)], fill=color, width=int(round(width)))
    if cap_round:
        rr = width / 2
        for x, y in pts:
            draw.ellipse([x - rr, y - rr, x + rr, y + rr], fill=color)


def raster(size, icon_scale):
    ss = 8
    n = size * ss
    u = n / 108.0
    bg = Image.new("RGBA", (n, n))
    a, b = hex_rgb(BG_FROM), hex_rgb(BG_TO)
    g = 256
    small = Image.new("RGBA", (g, g))
    px = small.load()
    for y in range(g):
        for x in range(g):
            t = (x + y) / (2 * (g - 1))
            px[x, y] = tuple(int(a[i] + (b[i] - a[i]) * t) for i in range(3)) + (255,)
    grad = small.resize((n, n), Image.BILINEAR)
    mask = Image.new("L", (n, n), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, n - 1, n - 1], radius=int(n * CORNER), fill=255)
    bg.paste(grad, (0, 0), mask)

    fg = Image.new("RGBA", (n, n), (0, 0, 0, 0))
    d = ImageDraw.Draw(fg)

    def P(x, y):
        return ((54 + (x - 54) * icon_scale) * u, (54 + (y - 54) * icon_scale) * u)

    ring_w = RING_W * icon_scale * u
    rr = R * icon_scale * u
    c = P(CX, CY)
    box = [c[0] - rr - ring_w / 2, c[1] - rr - ring_w / 2, c[0] + rr + ring_w / 2, c[1] + rr + ring_w / 2]
    faint = Image.new("RGBA", (n, n), (0, 0, 0, 0))
    ImageDraw.Draw(faint).arc(box, -90 + 360 * FILL, 270, fill=(255, 255, 255, 255), width=int(round(ring_w)))
    faint.putalpha(faint.getchannel("A").point(lambda v: int(v * FAINT_ALPHA)))
    fg = Image.alpha_composite(fg, faint)
    d = ImageDraw.Draw(fg)
    d.arc(box, -90, -90 + 360 * FILL, fill=(255, 255, 255, 255), width=int(round(ring_w)))
    for fr in (0.0, FILL):
        x, y = arc_point(fr)
        x, y = P(x, y)
        h = ring_w / 2
        d.ellipse([x - h, y - h, x + h, y + h], fill=(255, 255, 255, 255))
    thick_polyline(d, [P(x, y) for x, y in STEPS], STEP_W * icon_scale * u, (255, 255, 255, 255))
    out = Image.alpha_composite(bg, fg)
    return out.resize((size, size), Image.LANCZOS)


def main():
    draw = os.path.join(RES, "drawable")
    write(os.path.join(draw, "ic_launcher_foreground.xml"), vector_foreground(scale=1.0))
    write(os.path.join(draw, "ic_launcher_background.xml"), vector_background())
    stat = vector_foreground(scale=1.5, size=24)
    write(os.path.join(draw, "ic_stat_ladder.xml"), stat)
    wear = os.path.join(ROOT, "android", "wear", "src", "main", "res", "drawable")
    write(os.path.join(wear, "ic_launcher_foreground.xml"), vector_foreground(scale=1.0))
    write(os.path.join(wear, "ic_launcher_background.xml"), vector_background())
    write(os.path.join(wear, "ic_stat_ladder.xml"), stat)
    full = 1.45
    for name, size in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)]:
        p = os.path.join(RES, f"mipmap-{name}", "ic_launcher.png")
        raster(size, full).save(p, optimize=True)
        print("寫", os.path.relpath(p, ROOT))
    write(os.path.join(ROOT, "docs", "logo.svg"), svg(full))
    big = os.path.join(ROOT, "docs", "logo-512.png")
    raster(512, full).save(big, optimize=True)
    print("寫", os.path.relpath(big, ROOT))


if __name__ == "__main__":
    main()
