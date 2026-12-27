"""Genera los iconos PNG (API < 26) de la app a partir del mismo diseño del vector adaptativo.

Uso (desde la raíz del repositorio):
    venv\\Scripts\\python.exe android\\tools\\gen_icons.py
"""
from pathlib import Path

from PIL import Image, ImageDraw

RES = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "res"
BG = (0x15, 0x39, 0x5B, 255)
FG = (0xFF, 0xFF, 0xFF, 255)
DOT = (0xFF, 0xB7, 0x4D, 255)
WAVE = [(24, 58), (33, 58), (38, 44), (45, 74), (52, 34), (59, 70), (64, 50), (69, 58), (84, 58)]
SIZES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}


def draw_icon(size: int, round_icon: bool) -> Image.Image:
    ss = 8  # supermuestreo
    s = size * ss
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    k = s / 108.0
    if round_icon:
        d.ellipse([0, 0, s - 1, s - 1], fill=BG)
    else:
        d.rounded_rectangle([0, 0, s - 1, s - 1], radius=int(22 * k), fill=BG)
    pts = [(x * k, y * k) for x, y in WAVE]
    w = max(1, int(round(5 * k)))
    d.line(pts, fill=FG, width=w, joint="curve")
    # Extremos redondeados del trazo
    r = w / 2
    for (x, y) in (pts[0], pts[-1]):
        d.ellipse([x - r, y - r, x + r, y + r], fill=FG)
    cx, cy, dr = 72 * k, 78 * k, 4 * k
    d.ellipse([cx - dr, cy - dr, cx + dr, cy + dr], fill=DOT)
    return img.resize((size, size), Image.LANCZOS)


def main() -> None:
    for density, size in SIZES.items():
        out = RES / f"mipmap-{density}"
        out.mkdir(parents=True, exist_ok=True)
        draw_icon(size, round_icon=False).save(out / "ic_launcher.png")
        draw_icon(size, round_icon=True).save(out / "ic_launcher_round.png")
        print(f"{out}: {size}x{size}")


if __name__ == "__main__":
    main()
