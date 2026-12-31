#!/usr/bin/env python3
"""Makes awkward photos for ManyPhotosTest. Needs Pillow, and pillow_heif for the HEIC ones.
Usage: make-test-photos.py <folder> <any large photo or picture>"""
import io, os, sys
from PIL import Image, PngImagePlugin, ImageDraw

out, base = sys.argv[1:3]
os.makedirs(out, exist_ok=True)
im = Image.open(base).convert("RGB")
im.thumbnail((1600, 1600))
P = lambda n: os.path.join(out, n)

exif = Image.Exif()
exif[0x10F] = "Maker"; exif[0x110] = "Model X"; exif[0x132] = "2024:05:06 07:08:09"; exif[0x112] = 1
exif.get_ifd(0x8769).update({0x9003: "2024:05:06 07:08:09", 0x829A: (1, 120), 0xA002: im.width, 0xA003: im.height, 0x9286: b"ASCII\0\0\0a note"})
exif.get_ifd(0x8825).update({1: "N", 2: (30.0, 2.0, 40.5), 3: "E", 4: (31.0, 14.0, 8.9), 5: 0, 6: 23.0})
E = exif.tobytes()
from PIL import ImageCms
icc = ImageCms.ImageCmsProfile(ImageCms.createProfile("sRGB")).tobytes()
xmp = b"<?xpacket begin=''?><x:xmpmeta xmlns:x='adobe:ns:meta/'><rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'><rdf:Description xmlns:dc='http://purl.org/dc/elements/1.1/' dc:source='kova'/></rdf:RDF></x:xmpmeta>"

for name, sub in (("444", 0), ("422", 1), ("420", 2)):
    im.save(P(f"jpeg-{name}.jpg"), quality=92, subsampling=sub, exif=E, icc_profile=icc, xmp=xmp, comment=b"hello")
im.save(P("jpeg-411.jpg"), quality=92, subsampling="4:1:1", exif=E)
im.save(P("jpeg-progressive.jpg"), quality=92, progressive=True, exif=E)
im.save(P("jpeg-restarts.jpg"), quality=92, restart_marker_blocks=7, exif=E)
im.save(P("jpeg-restarts-progressive.jpg"), quality=92, restart_marker_rows=1, progressive=True)
im.save(P("jpeg-low.jpg"), quality=20)
im.save(P("jpeg-100.jpg"), quality=100, subsampling=0)
im.save(P("jpeg-rgb.jpg"), quality=92, keep_rgb=True)
im.convert("L").save(P("jpeg-gray.jpg"), quality=92, exif=E)
im.convert("CMYK").save(P("jpeg-cmyk.jpg"), quality=92)
for w, h in ((1, 1), (7, 9), (16, 16), (17, 13), (333, 1), (1, 333), (641, 359)):
    im.resize((w, h)).save(P(f"jpeg-{w}x{h}.jpg"), quality=95)
    im.resize((w, h)).save(P(f"jpeg-{w}x{h}-422.jpg"), quality=95, subsampling=1)
upright = im.resize((800, 600))
turns = {1: [], 2: [0], 3: [3], 4: [1], 5: [5], 6: [2], 7: [6], 8: [4]}
for o, ops in turns.items():
    x = upright
    for t in ops: x = x.transpose(Image.Transpose(t))
    e = Image.Exif(); e[0x112] = o
    x.save(P(f"jpeg-turn{o}.jpg"), quality=93, exif=e.tobytes())
b = io.BytesIO(); im.save(b, "JPEG", quality=92); b = b.getvalue()
open(P("bad-cut-jpeg.jpg"), "wb").write(b[:len(b) // 2])
open(P("bad-empty.jpg"), "wb").write(b"")
open(P("bad-text.jpg"), "wb").write(b"this is not a photo at all, only some words" * 9)
open(P("jpeg-trailer.jpg"), "wb").write(b + b"SOMETHING THE PHONE STORED" * 1000)
open(P("name-says-png.png"), "wb").write(b)
noise = Image.effect_noise((900, 700), 90)
noise.save(P("jpeg-noise.jpg"), quality=90)
Image.new("RGB", (3000, 2000), (10, 200, 90)).save(P("jpeg-flat.jpg"), quality=95)
im.resize((9000, 6000)).save(P("jpeg-54mp.jpg"), quality=88, exif=E)

info = PngImagePlugin.PngInfo()
info.add_text("Software", "Some phone"); info.add_itxt("Title", "Zażółć"); info.add_itxt("XML:com.adobe.xmp", xmp.decode()); info.add_text("Long", "word " * 400, zip=True)
im.save(P("png-photo.png"), exif=E, icc_profile=icc, pnginfo=info)
im.convert("RGBA").save(P("png-solid-alpha.png"), pnginfo=info)
clear = im.convert("RGBA"); clear.putalpha(Image.linear_gradient("L").resize(im.size)); clear.save(P("png-clear.png"), exif=E, pnginfo=info)
im.quantize(64).save(P("png-palette.png"), pnginfo=info)
q = im.quantize(32); q.save(P("png-palette-clear.png"), transparency=3)
im.convert("L").save(P("png-gray.png")); im.convert("1").save(P("png-black-white.png"))
im.convert("L").convert("I;16").save(P("png-16bit.png"))
shot = Image.new("RGB", (1080, 2340), "white"); d = ImageDraw.Draw(shot)
for y in range(60, 2300, 46): d.text((40, y), "The quick brown fox jumps over the lazy dog " * 3, fill=(20, 20, 20))
d.rectangle((0, 0, 1080, 40), fill=(255, 209, 26)); shot.save(P("png-screenshot.png"), pnginfo=info)
im.save(P("png-moving.png"), save_all=True, append_images=[im.transpose(Image.Transpose.FLIP_LEFT_RIGHT)])
b = open(P("png-photo.png"), "rb").read(); open(P("bad-cut-png.png"), "wb").write(b[:len(b) // 2])

im.save(P("webp-photo.webp"), quality=90, exif=E, icc_profile=icc, xmp=xmp)
im.save(P("webp-exact.webp"), lossless=True); clear.save(P("webp-clear.webp"), quality=90); im.save(P("webp-low.webp"), quality=20)
im.save(P("webp-moving.webp"), save_all=True, append_images=[im.transpose(Image.Transpose.FLIP_LEFT_RIGHT)])
im.save(P("bmp-photo.bmp")); im.save(P("tiff-photo.tif")); im.save(P("gif-photo.gif"))
im.save(P("avif-photo.avif"))

try:
    import pillow_heif
    pillow_heif.register_heif_opener()
    im.save(P("heic-notes.heic"), quality=90, exif=E, icc_profile=icc, xmp=xmp)
    im.save(P("heic-444.heic"), quality=90, chroma=444); clear.save(P("heic-clear.heic"), quality=90)
    im.convert("L").save(P("heic-gray.heic"), quality=90)
    for w, h in ((64, 64), (71, 65), (641, 359)): im.resize((w, h)).save(P(f"heic-{w}x{h}.heic"), quality=92)
    b = open(P("heic-notes.heic"), "rb").read(); open(P("bad-cut-heic.heic"), "wb").write(b[:len(b) // 2])
except ImportError:
    print("pillow_heif is missing, so no HEIC photos were made")
