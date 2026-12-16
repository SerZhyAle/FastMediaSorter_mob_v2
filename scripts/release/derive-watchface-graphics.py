#!/usr/bin/env python
"""Derive all watch face preview, launcher, store icon and feature graphic icon-tile PNGs from one capture (S5562).

Contract: PRODUCT-IDENTITY 0.13 section 14 item 5 and GOOGLE-PLAY rule 25. Every picture of the single-face app
com.sza.fastmediasorter.watchface comes from one 480 x 480 screenshot of the real face on the Wear_OS_XL_Round
emulator (nothing bound, clock 10:08, notifications cleared). Never composites an emblem onto an older capture.

Outputs under --root:
  watchface/src/main/res/drawable/preview.png                              480 x 480 RGBA copy of the capture
  watchface/src/main/res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_watch_face_launcher.png
                                                                           inscribed circle, transparent corners
                                                                           (48, 72, 96, 144, 192 px)
  play/watchface/listing/{en-US,ru-RU,uk-UA}/images/icon.png               inscribed circle, transparent corners (512 px)
  play/watchface/listing/{en-US,ru-RU,uk-UA}/images/featureGraphic.png     replaces only the 200 x 200 circular icon
                                                                           tile at (53, 150) over the interpolated
                                                                           background gradient; headlines and mockup
                                                                           outside the tile stay untouched

Usage:
    py -3 scripts/release/derive-watchface-graphics.py --capture <480x480.png> [--root <repo_root>]

Exit codes:
    0   all 12 graphics written and read back at their expected dimensions.
    1   capture is missing, unreadable, not 480 x 480, or a required featureGraphic.png is missing or not 1024 x 500.
    2   tooling or unexpected runtime error.
"""
import argparse
import os
import sys

from PIL import Image, ImageDraw

CAPTURE_SIZE = 480
LOCALES = ('en-US', 'ru-RU', 'uk-UA')
MIPMAPS = (
    ('mdpi', 48),
    ('hdpi', 72),
    ('xhdpi', 96),
    ('xxhdpi', 144),
    ('xxxhdpi', 192),
)
STORE_ICON_SIZE = 512
FEATURE_W, FEATURE_H = 1024, 500
# Exact icon tile position in scripts/release/compose-feature-graphic.py (left_w=307, icon_size=200).
TILE_X, TILE_Y, TILE_SIZE = 53, 150, 200
MASK_SUPERSAMPLE = 4


class InputError(Exception):
    """Invalid capture or missing listing graphic - exit 1."""


def make_circle_icon(capture_rgba, size):
    """Scale the 480x480 capture to size x size and clip to an anti-aliased inscribed circle."""
    scaled = capture_rgba.resize((size, size), Image.LANCZOS)
    hi = size * MASK_SUPERSAMPLE
    mask_hi = Image.new('L', (hi, hi), 0)
    ImageDraw.Draw(mask_hi).ellipse([(0, 0), (hi - 1, hi - 1)], fill=255)
    mask = mask_hi.resize((size, size), Image.LANCZOS)
    out = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    out.paste(scaled, (0, 0), mask)
    return out


def replace_feature_icon_tile(feature_rgb, icon_tile_rgba):
    """Replace only the 200x200 icon tile at (53, 150) while preserving every pixel outside it."""
    if feature_rgb.size != (FEATURE_W, FEATURE_H):
        raise InputError(f'featureGraphic size is {feature_rgb.size}, expected {(FEATURE_W, FEATURE_H)}')
    canvas = feature_rgb.convert('RGB').copy()
    px = canvas.load()
    left_x = TILE_X - 1
    right_x = TILE_X + TILE_SIZE
    span = float(right_x - left_x)
    # Reconstruct the smooth background gradient under the tile from its clean flanking columns so no fringe from
    # the previous icon survives behind the anti-aliased circle edge.
    for y in range(TILE_Y, TILE_Y + TILE_SIZE):
        l_r, l_g, l_b = px[left_x, y]
        r_r, r_g, r_b = px[right_x, y]
        for dx in range(TILE_SIZE):
            x = TILE_X + dx
            t = (x - left_x) / span
            px[x, y] = (
                int(round(l_r + (r_r - l_r) * t)),
                int(round(l_g + (r_g - l_g) * t)),
                int(round(l_b + (r_b - l_b) * t)),
            )
    canvas.paste(icon_tile_rgba, (TILE_X, TILE_Y), icon_tile_rgba)
    return canvas


def save_png(img, path):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    img.save(path, format='PNG', optimize=False, compress_level=9)


def derive_all(capture_path, repo_root):
    if not os.path.isfile(capture_path):
        raise InputError(f'capture file not found: {capture_path}')
    try:
        with Image.open(capture_path) as raw:
            if raw.size != (CAPTURE_SIZE, CAPTURE_SIZE):
                raise InputError(
                    f'{capture_path} is {raw.width} x {raw.height}, expected {CAPTURE_SIZE} x {CAPTURE_SIZE}'
                )
            capture = raw.convert('RGBA')
    except InputError:
        raise
    except OSError as exc:
        raise InputError(f'cannot read capture image {capture_path}: {exc}') from exc

    written = []

    preview_path = os.path.join(repo_root, 'watchface', 'src', 'main', 'res', 'drawable', 'preview.png')
    save_png(capture, preview_path)
    written.append((preview_path, (CAPTURE_SIZE, CAPTURE_SIZE)))

    for density, size in MIPMAPS:
        out_path = os.path.join(
            repo_root, 'watchface', 'src', 'main', 'res', f'mipmap-{density}', 'ic_watch_face_launcher.png'
        )
        save_png(make_circle_icon(capture, size), out_path)
        written.append((out_path, (size, size)))

    store_icon = make_circle_icon(capture, STORE_ICON_SIZE)
    feature_tile = make_circle_icon(capture, TILE_SIZE)

    for locale in LOCALES:
        img_dir = os.path.join(repo_root, 'play', 'watchface', 'listing', locale, 'images')
        icon_path = os.path.join(img_dir, 'icon.png')
        save_png(store_icon, icon_path)
        written.append((icon_path, (STORE_ICON_SIZE, STORE_ICON_SIZE)))

        fg_path = os.path.join(img_dir, 'featureGraphic.png')
        if not os.path.isfile(fg_path):
            raise InputError(f'existing feature graphic not found: {fg_path}')
        with Image.open(fg_path) as fg_in:
            updated = replace_feature_icon_tile(fg_in, feature_tile)
        save_png(updated, fg_path)
        written.append((fg_path, (FEATURE_W, FEATURE_H)))

    for path, expected in written:
        with Image.open(path) as verify:
            if verify.size != expected:
                raise InputError(f'{path} read back as {verify.size}, expected {expected}')
        rel = os.path.relpath(path, repo_root).replace('\\', '/')
        print(f'  {rel}: {expected[0]}x{expected[1]} ({os.path.getsize(path)} bytes)')

    return len(written)


def main():
    default_root = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
    parser = argparse.ArgumentParser(description='Derive watchface preview, icons and feature-graphic tiles.')
    parser.add_argument('--capture', required=True, help='Path to the 480x480 PNG capture of the real watch face.')
    parser.add_argument('--root', default=default_root, help='Repository root to write derived files under.')
    args = parser.parse_args()

    try:
        count = derive_all(args.capture, os.path.abspath(args.root))
    except InputError as exc:
        print(f'derive-watchface-graphics: FAIL ({exc})')
        return 1
    except Exception as exc:
        print(f'derive-watchface-graphics: COULD NOT VERIFY ({exc})')
        return 2

    print(f'derive-watchface-graphics: PASS ({count} file(s) written)')
    return 0


if __name__ == '__main__':
    sys.exit(main())
