"""S0555: Meta Horizon Store listing images - covers, logo, icon and screenshots - into meta/listing/images/.

PRODUCT-IDENTITY rule 6: a store graphic is composed from the master, the product's name and, where the surface
takes one, a real screenshot, on the master's declared background - no other illustration. The covers, the hero
and the mini-landscape therefore stand on a flat fill of the dark `family.background` token (0.8 section 9 item 2,
read from assets/identity/family/tokens.json, as compose-feature-graphic.py does), with the dark tone set from
assets/identity/master/mark-dark.svg on the dark plate and transparent logo (0.11 rule 28, S5522) and the name in
the family typeface (rule 27). Every identity image this script writes is stamped with the master it was drawn from
(scripts/identity/composed_stamps.py), and scripts/identity/build-identity.ps1 records it in the identity manifest.
Sizes and content rules: developers.meta.com/horizon/resources/asset-guidelines/.

Usage:
    python scripts/release/compose-meta-store-assets.py [title] [--identity-only]

--identity-only skips the five screenshots, whose raw tablet captures live in a gitignored scratch folder.

Exit codes:
    0   every image written.
    1   an input (the dark master, the Play icon, the tokens, the font or a capture) is missing.
    2   PyMuPDF is missing from the Python environment.
"""
import io
import json
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter, ImageFont

try:
    import pymupdf
except ImportError:
    pymupdf = None

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts" / "identity"))
from composed_stamps import stamp  # noqa: E402
from identity_family import view  # noqa: E402

OUT = ROOT / "meta" / "listing" / "images"
# Raw tablet captures shared with the Play composer (compose-play-screenshots.py --tablet).
SHOTS = ROOT / "temp" / "play-shots-tablet"
ARGS = [a for a in sys.argv[1:] if not a.startswith("--")]
IDENTITY_ONLY = "--identity-only" in sys.argv[1:]
TITLE = ARGS[0] if ARGS else "Fast Media Sorter"
FONT = str(ROOT / "assets/identity/font/Manrope-ExtraBold.ttf")
# PRODUCT-IDENTITY 0.11 rule 28: dark-plate and dark-surface transparent graphics draw the dark tone set.
MASTER_DARK = ROOT / "assets/identity/master/mark-dark.svg"
MARK_ORIGIN = 96
MARK_SPAN = 240
SUPERSAMPLE = 4
# The white logo title needs an outline to stay legible on a light page.
LOGO_OUTLINE = 6
ICON = ROOT / "play/listing/en-US/images/icon.png"
TOKENS = ROOT / "assets/identity/family/tokens.json"


def background():
    value = json.loads(TOKENS.read_text(encoding="utf-8"))["tokens"]["family.background"]["dark"]
    return tuple(int(value.lstrip("#")[i:i + 2], 16) for i in (0, 2, 4))


def arrows(size):
    if pymupdf is None:
        raise RuntimeError("PyMuPDF missing (py -3 -m pip install pymupdf)")
    svg = view(MASTER_DARK.read_text(encoding="utf-8"), MARK_ORIGIN, MARK_ORIGIN, MARK_SPAN, MARK_SPAN, size, size)
    doc = pymupdf.open(stream=svg.encode("utf-8"), filetype="svg")
    page = doc[0]
    zoom = size * SUPERSAMPLE / page.rect.width
    pix = page.get_pixmap(matrix=pymupdf.Matrix(zoom, zoom), alpha=True)
    img = Image.open(io.BytesIO(pix.tobytes("png"))).convert("RGBA")
    doc.close()
    if img.size != (size, size):
        img = img.resize((size, size), Image.LANCZOS)
    return img


def shadowed_text(img, xy, text, font):
    layer = Image.new("L", img.size, 0)
    ImageDraw.Draw(layer).text(xy, text, font=font, fill=255)
    glow = layer.filter(ImageFilter.GaussianBlur(max(4, font.size // 10)))
    img.paste(Image.new("RGB", img.size, (0, 0, 0)), (0, 0), glow.point(lambda v: min(255, v * 2)))
    ImageDraw.Draw(img).text(xy, text, font=font, fill=(255, 255, 255))


def fit_font(text, max_w, max_h):
    size = int(max_h)
    while size > 10:
        font = ImageFont.truetype(FONT, size)
        l, t, r, b = font.getbbox(text)
        if r - l <= max_w and b - t <= max_h:
            return font
        size -= 2
    return ImageFont.truetype(FONT, 10)


def cover(name, w, h, layout, title_share):
    # title_share keeps the title inside the horizontal safe area of Meta's PSD template for this slot.
    img = Image.new("RGB", (w, h), background())
    if layout == "stack":
        # Title and mark kept inside the vertical 20-80% band: no text in the top or bottom 20%.
        mark = int(min(w, h) * 0.20)
        font = fit_font(TITLE, w * title_share, h * 0.11)
        l, t, r, b = font.getbbox(TITLE)
        gap = int(h * 0.04)
        total = mark + gap + (b - t)
        y0 = (h - total) // 2
        mark_img = arrows(mark)
        img.paste(mark_img, ((w - mark) // 2, y0), mark_img)
        shadowed_text(img, ((w - (r - l)) // 2 - l, y0 + mark + gap - t), TITLE, font)
    else:
        mark = int(h * 0.34)
        font = fit_font(TITLE, w * title_share, h * 0.22)
        l, t, r, b = font.getbbox(TITLE)
        gap = int(h * 0.06)
        total = mark + gap + (r - l)
        x0 = (w - total) // 2
        mark_img = arrows(mark)
        img.paste(mark_img, (x0, (h - mark) // 2), mark_img)
        shadowed_text(img, (x0 + mark + gap - l, (h - (b - t)) // 2 - t), TITLE, font)
    OUT.mkdir(parents=True, exist_ok=True)
    img.save(OUT / name, "PNG")
    print(name, img.size, img.mode)
    return OUT / name


def logo():
    h = 480
    font = ImageFont.truetype(FONT, int(h * 0.5))
    l, t, r, b = font.getbbox(TITLE)
    mark = int(h * 0.8)
    gap = int(h * 0.12)
    w = mark + gap + (r - l) + 40
    OUT.mkdir(parents=True, exist_ok=True)
    img = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    mark_img = arrows(mark)
    img.paste(mark_img, (20, (h - mark) // 2), mark_img)
    ImageDraw.Draw(img).text((20 + mark + gap - l, (h - (b - t)) // 2 - t), TITLE, font=font,
                             fill=(255, 255, 255, 255), stroke_width=LOGO_OUTLINE, stroke_fill=background() + (255,))
    img.save(OUT / "logo_transparent.png", "PNG")
    print("logo_transparent.png", img.size, img.mode)
    return OUT / "logo_transparent.png"


def icon():
    src = Image.open(ICON).convert("RGBA")
    flat = Image.new("RGB", src.size, (0, 0, 0))
    flat.paste(src, (0, 0), src)
    flat.resize((512, 512), Image.LANCZOS).save(OUT / "icon_512.png", "PNG")
    print("icon_512.png", flat.size, flat.mode)
    return OUT / "icon_512.png"


# Meta takes exactly five 2560x1440 frames with no text. Slots name only screens the vr flavor has:
# the launcher and the paired-watch row are absent there (docs/FLAVOR_MATRIX.md).
SCREENSHOT_SLOTS = [
    ("01_browse", "en-US/browse.png"),
    ("02_video_player", "video-player.png"),
    ("03_image_viewer", "image-viewer.png"),
    ("04_music_player", "music-player.png"),
    ("05_streams", "en-US/streams.png"),
]


def screenshots():
    out = OUT / "screenshots"
    out.mkdir(parents=True, exist_ok=True)
    for name, rel in SCREENSHOT_SLOTS:
        # Drop the tablet status bar (cellular icons name non-Quest hardware) and the gesture strip.
        im = Image.open(SHOTS / rel).convert("RGB").crop((0, 52, 2560, 1540))
        h = 1440
        w = round(im.width * h / im.height)
        im = im.resize((w, h), Image.LANCZOS)
        pad = (2560 - w) // 2
        canvas = Image.new("RGB", (2560, 1440))
        canvas.paste(im.crop((0, 0, 1, h)).resize((pad, h)), (0, 0))
        canvas.paste(im.crop((w - 1, 0, w, h)).resize((2560 - pad - w, h)), (pad + w, 0))
        canvas.paste(im, (pad, 0))
        canvas.save(out / f"{name}_2560x1440.png", "PNG")
        print(f"screenshots/{name}_2560x1440.png", canvas.size)


def main():
    try:
        written = [
            cover("cover_landscape_2560x1440.png", 2560, 1440, "stack", 0.82),
            cover("cover_square_1440x1440.png", 1440, 1440, "stack", 0.75),
            cover("cover_portrait_1008x1440.png", 1008, 1440, "stack", 0.68),
            cover("hero_3000x900.png", 3000, 900, "row", 0.50),
            cover("mini_landscape_1080x360.png", 1080, 360, "row", 0.62),
            logo(),
            icon(),
        ]
        stamp(written)
        if not IDENTITY_ONLY:
            screenshots()
    except RuntimeError as e:
        print(f"compose-meta-store-assets: COULD NOT VERIFY ({e})")
        return 2
    except (FileNotFoundError, OSError, KeyError) as e:
        print(f"compose-meta-store-assets: input missing ({e})")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
