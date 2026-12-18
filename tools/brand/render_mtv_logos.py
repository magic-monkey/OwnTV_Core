"""Renders the MaorTV README lockups: the new M tile, then the "Maor" + "TV" wordmark.

The app's own brand scripts draw the launcher art (render_mtv.py) and the in-app vectors
(make_inapp_brand.py); this one owns what the READMEs show, in extras/brand/app-logos:

    maortv_logo_<theme>.png        for dark backgrounds: "Maor" in cream, "TV" in brand pink
    maortv_logo_<theme>_light.png  for light backgrounds: "Maor" near-black, "TV" in deep brand pink

The mark sits on its theme-coloured disc, exactly as the app draws it inside the UI: several themes'
ink is dark (eggshell's teal, sunflower's brown), which only reads on the pale disc it was designed
against. Geometry is imported from render_mtv.py, so the README mark can never drift from the icon.

    python tools/brand/render_mtv_logos.py --out <app>/extras \
        --font /System/Library/Fonts/SFNSRounded.ttf
"""
import argparse
import os

from PIL import Image, ImageDraw, ImageFont

import render_mtv as R

SS = R.SS
MARK_PX = 150          # the mark's box; the README shows the lockup at width 360, drawn at 2x
PAD = 10
GAP_RATIO = 0.26       # gap between mark and wordmark, in mark widths
WORD_RATIO = 0.60      # the wordmark's cap height as a share of the mark box
TRACKING_EM = -0.025
PART_GAP_EM = 0.10     # gap between "Maor" and "TV", in em

DARK_OWN = '#FFF6EE'   # "Maor" on a dark page
LIGHT_OWN = '#16181D'  # "Maor" on a light page
DARK_TV = '#FFB0C0'    # the pink end of the MaorTV brand gradient
LIGHT_TV_COLOR = '#C94F6A'

# "TV" on a light page: the theme's UI colour, dark enough to read on white. These are the old brand
# palette's ui values, kept because they were chosen against a light background.
LIGHT_TV = {
    'petrol': '#1B6E6A', 'sunflower': '#946500', 'cobalt': '#3558C8', 'tomato': '#C4412C',
    'board': '#13806F', 'eggshell': '#17616C', 'olive': '#5E7F1B', 'olive_cream': '#5E7F1B',
    'pixel': '#13806F',
}


def rgb(h, a=255):
    return R.rgb(h, a)


def mark_tile(px):
    """The new MaorTV M-only dark tile, transparent rounded corners, at px square."""
    src = Image.open(os.path.join(os.path.dirname(__file__), 'maortv_mark_master.png')).convert('RGBA')
    return src.resize((px, px), Image.LANCZOS)


def wordmark(font_path, cap_px, own, tv):
    """'My' + 'TV' as one transparent strip whose cap height is cap_px. Returns (image, baseline_y)."""
    fpx = round(cap_px / 0.72)          # Plus Jakarta Sans' cap height is ~0.72 em
    f = ImageFont.truetype(font_path, fpx)
    try:
        f.set_variation_by_name('Bold')          # SF Rounded variable: pick the Bold named axis
    except Exception:
        try:
            f.set_variation_by_axes([800, 100])
        except Exception:
            pass
    tr = TRACKING_EM * fpx
    gap = PART_GAP_EM * fpx
    parts = (('Maor', own), ('TV', tv))
    width = (sum(f.getlength(t) for t, _ in parts)
             + tr * (sum(len(t) for t, _ in parts) - 1) + gap)
    asc, desc = f.getmetrics()
    img = Image.new('RGBA', (int(width) + 8, asc + desc + 8), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    x = 4.0
    baseline = 4 + asc
    for i, (text, colour) in enumerate(parts):
        if i:
            x += gap
        for ch in text:
            d.text((x, baseline), ch, font=f, fill=rgb(colour), anchor='ls')
            x += f.getlength(ch) + tr
    # Cap height from the "M" itself, so the strip is cropped on the caps and not on the "y" descender.
    cap_top = baseline + f.getbbox('M', anchor='ls')[1]
    cap_bottom = baseline + f.getbbox('M', anchor='ls')[3]
    return img, cap_top, cap_bottom


def lockup(p, font_path, own, tv):
    mark = mark_tile(MARK_PX)
    word, cap_top, cap_bottom = wordmark(font_path, round(MARK_PX * WORD_RATIO), own, tv)
    gap = round(MARK_PX * GAP_RATIO)
    w = PAD * 2 + MARK_PX + gap + word.width
    h = PAD * 2 + MARK_PX
    img = Image.new('RGBA', (w, h), (0, 0, 0, 0))
    img.alpha_composite(mark, (PAD, PAD))
    # Centre the caps on the mark's centre line, not the strip's ink box.
    y = round(PAD + MARK_PX / 2 - (cap_top + cap_bottom) / 2)
    img.alpha_composite(word, (PAD + MARK_PX + gap, y))
    return img


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', required=True, help='the repo extras folder (brand/app-logos is created under it)')
    ap.add_argument('--font', required=True, help='Plus Jakarta Sans variable TTF')
    ap.add_argument('--themes', default=','.join(R.PAL))
    a = ap.parse_args()
    d = os.path.join(a.out, 'brand', 'app-logos')
    os.makedirs(d, exist_ok=True)

    for key in [t.strip() for t in a.themes.split(',') if t.strip()]:
        lockup(R.PAL[key], a.font, DARK_OWN, DARK_TV).save(os.path.join(d, f'maortv_logo_{key}.png'))
        lockup(R.PAL[key], a.font, LIGHT_OWN, LIGHT_TV_COLOR).save(
            os.path.join(d, f'maortv_logo_{key}_light.png'))
        print('logo', key, 'ok')


if __name__ == '__main__':
    main()
