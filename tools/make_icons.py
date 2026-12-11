"""Draws the NotedAway pixel-art icon (16x16 grid) and writes the PNGs the app and mod use.

Run from the repository root: python3 tools/make_icons.py
"""
from PIL import Image, ImageDraw

BG = (28, 32, 36, 255)
PAPER = (241, 231, 201, 255)
PAPER_EDGE = (205, 191, 152, 255)
SHADOW = (14, 16, 18, 255)
LINE = (138, 127, 102, 255)
CHECK = (108, 191, 63, 255)
CHECK_DARK = (52, 102, 30, 255)

def art():
    px = {}
    for x in range(3, 12):
        for y in range(2, 14):
            px[(x, y)] = PAPER_EDGE if x in (3, 11) or y in (2, 13) else PAPER
    for y in range(3, 15):
        px[(12, y)] = SHADOW
    for x in range(4, 13):
        px[(x, 14)] = SHADOW
    for y, length in ((5, 5), (7, 5), (9, 3)):
        for x in range(5, 5 + length):
            px[(x, y)] = LINE
    # A two-pixel-thick check mark with a dark edge underneath, like a Minecraft item.
    check = [(5, 10), (6, 11), (7, 12), (8, 11), (9, 10), (10, 9), (11, 8), (12, 7), (13, 6)]
    for (x, y) in check:
        px[(x, y + 2)] = CHECK_DARK
        px[(x + 1, y + 2)] = CHECK_DARK
    for (x, y) in check:
        px[(x, y)] = CHECK
        px[(x, y + 1)] = CHECK
    return px

def render(size, grid=16, pad=0, rounded=True, bg=BG):
    """pad: empty grid cells around the art (for maskable icons)."""
    total = grid + 2 * pad
    cell = size / total
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    if rounded:
        d.rounded_rectangle([0, 0, size - 1, size - 1], radius=int(size * 0.18), fill=bg)
    else:
        d.rectangle([0, 0, size, size], fill=bg)
    for (x, y), color in art().items():
        if 0 <= x < grid and 0 <= y < grid:
            x0 = round((x + pad) * cell)
            y0 = round((y + pad) * cell)
            x1 = round((x + pad + 1) * cell) - 1
            y1 = round((y + pad + 1) * cell) - 1
            d.rectangle([x0, y0, x1, y1], fill=color)
    return img

if __name__ == "__main__":
    render(192).save("web/icons/icon-192.png")
    render(512).save("web/icons/icon-512.png")
    render(512, pad=3, rounded=False).save("web/icons/maskable-512.png")
    render(128).save("mod/src/main/resources/assets/notedaway/icon.png")
    print("icons written")
