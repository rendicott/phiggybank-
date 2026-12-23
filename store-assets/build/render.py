#!/usr/bin/env python3
"""Render Play Store graphics for Phiggy Bank.

Source HTML/CSS lives in this folder; outputs land one level up in
phiggy-bank/store-assets/ with Play Console's exact required dimensions.

Requires: google-chrome (or chromium) and Pillow.
"""
import os
import shutil
import subprocess
import sys

from PIL import Image

BUILD = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.dirname(BUILD)
TMP = os.path.join(BUILD, "tmp")
os.makedirs(TMP, exist_ok=True)


def chrome_bin():
    for name in ("google-chrome", "chromium", "chromium-browser"):
        path = shutil.which(name)
        if path:
            return path
    sys.exit("No Chrome/Chromium found")


CHROME = chrome_bin()

# (html, css width, css height, device scale, raw png name, final name, final size)
JOBS = [
    ("icon.html", 512, 512, 2, "icon-raw.png", "icon-master-1024.png", (1024, 1024)),
    ("feature.html", 1024, 500, 2, "feature-raw.png", "feature-graphic-1024x500.png", (1024, 500)),
    ("shot1.html", 1080, 1920, 1, "shot1-raw.png", "phone-screenshot-1-1080x1920.png", (1080, 1920)),
    ("shot2.html", 1080, 1920, 1, "shot2-raw.png", "phone-screenshot-2-1080x1920.png", (1080, 1920)),
    ("shot3.html", 1080, 1920, 1, "shot3-raw.png", "phone-screenshot-3-1080x1920.png", (1080, 1920)),
    ("shot4.html", 1080, 1920, 1, "shot4-raw.png", "phone-screenshot-4-1080x1920.png", (1080, 1920)),
    ("shot5.html", 1080, 1920, 1, "shot5-raw.png", "phone-screenshot-5-1080x1920.png", (1080, 1920)),
    ("shot6.html", 1080, 1920, 1, "shot6-raw.png", "phone-screenshot-6-1080x1920.png", (1080, 1920)),
]


def render(html, w, h, dsf, raw_name):
    raw_path = os.path.join(TMP, raw_name)
    url = "file://" + os.path.join(BUILD, html)
    cmd = [
        CHROME,
        "--headless=new",
        "--no-sandbox",
        "--disable-gpu",
        "--hide-scrollbars",
        "--allow-file-access-from-files",
        "--force-device-scale-factor=%d" % dsf,
        "--window-size=%d,%d" % (w, h),
        "--virtual-time-budget=5000",
        "--run-all-compositor-stages-before-draw",
        "--screenshot=" + raw_path,
        url,
    ]
    subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return raw_path


def to_rgb(img):
    if img.mode in ("RGBA", "LA", "P"):
        img = img.convert("RGBA")
        bg = Image.new("RGB", img.size, (255, 248, 237))
        bg.paste(img, mask=img.split()[-1])
        return bg
    return img.convert("RGB")


def save(img, name, size=None):
    img = to_rgb(img)
    if size and img.size != size:
        img = img.resize(size, Image.LANCZOS)
    out_path = os.path.join(OUT, name)
    img.save(out_path, "PNG", optimize=True)
    kb = os.path.getsize(out_path) / 1024.0
    print("%-42s %5dx%-5d %8.1f KB" % (name, img.size[0], img.size[1], kb))
    return out_path


def main():
    only = sys.argv[1:] if len(sys.argv) > 1 else None
    for html, w, h, dsf, raw_name, final_name, final_size in JOBS:
        if only and not any(key in html or key in final_name for key in only):
            continue
        raw = render(html, w, h, dsf, raw_name)
        img = Image.open(raw)
        img.load()
        if html == "icon.html":
            # keep the 1024 master, then deliver the supersampled 512 icon
            save(img, final_name)
            save(img, "play-icon-512.png", (512, 512))
        else:
            save(img, final_name, final_size)


if __name__ == "__main__":
    main()
