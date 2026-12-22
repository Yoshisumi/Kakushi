"""Render Kakushi's VectorDrawable subset offline. Requires Pillow and CairoSVG."""
import argparse
from io import BytesIO
from pathlib import Path
import xml.etree.ElementTree as ET

import cairosvg
from PIL import Image, ImageDraw, ImageFont, ImageChops

RES = Path(__file__).resolve().parents[1] / "app/src/main/res"
A = "{http://schemas.android.com/apk/res/android}"
PATHS = {"@string/" + s.get("name"): s.text for s in ET.parse(RES / "values/launcher_paths.xml").getroot()}


def render(resource, scale=12, colors=None):
    file = RES / f"{resource}.xml"
    if not file.is_file():
        file = RES / "drawable-v31" / file.name
    vector = ET.parse(file).getroot()
    w, h = (int(vector.get(A + "viewport" + key)) for key in ("Width", "Height"))
    svg = ET.Element("svg", xmlns="http://www.w3.org/2000/svg", viewBox=f"0 0 {w} {h}")
    defs = ET.SubElement(svg, "defs")

    def draw(parent, dest):
        for node in parent:
            attr = {k.removeprefix(A): v for k, v in node.items()}
            if node.tag == "group":
                translate = f"translate({attr['translateX']} {attr['translateY']})"
                draw(node, ET.SubElement(dest, "g", transform=translate))
                continue
            assert node.tag == "path"
            data = attr["pathData"]
            path = ET.SubElement(dest, "path", d=PATHS.get(data, data),
                                 fill=attr.get("fillColor", "none").replace("#FFFFFFFF", "#FFFFFF"))
            if "strokeColor" in attr:
                path.attrib.update({"stroke": attr["strokeColor"], "stroke-width": attr["strokeWidth"],
                                    "stroke-linecap": attr["strokeLineCap"], "stroke-linejoin": attr["strokeLineJoin"]})
            for g in node.iter("gradient"):
                name = f"g{len(defs)}"
                gradient = ET.SubElement(defs, "linearGradient", id=name, gradientUnits="userSpaceOnUse",
                                         x1=g.get(A+"startX"), y1=g.get(A+"startY"),
                                         x2=g.get(A+"endX"), y2=g.get(A+"endY"))
                for i, key in enumerate(("startColor", "centerColor", "endColor")):
                    if color := g.get(A + key):
                        if color.startswith("@android:color/system_"):
                            color = colors[color.removeprefix("@android:color/system_")]
                        ET.SubElement(gradient, "stop", offset=str(i/2), **{"stop-color": color})
                path.set("fill", f"url(#{name})")

    draw(vector, svg)
    png = cairosvg.svg2png(bytestring=ET.tostring(svg), output_width=w*scale, output_height=h*scale)
    return Image.open(BytesIO(png)).convert("RGBA")


def adaptive(api, name="ic_launcher"):
    root = ET.parse(RES / f"mipmap-anydpi-v{api}/{name}.xml").getroot()
    return {child.tag: child.get(A+"drawable").removeprefix("@") for child in root}


def palette(primary, tertiary):
    # Example system tonal palettes, not hard-coded colors used by the APK.
    return {f"accent{number}_{tone}": "#" + color for number, tones, values in (
        (1, (50, 100, 200, 300, 400, 500, 800, 900), primary),
        (3, (100, 300, 800), tertiary),
    ) for tone, color in zip(tones, values.split(), strict=True)}


def shortcut_preview():
    bg = render("drawable/launcher_background")
    assert bg.size == (1296, 1296) and bg.getchannel("A").getextrema() == (255, 255)
    safe = Image.new("L", bg.size)
    ImageDraw.Draw(safe).ellipse((252, 252, 1043, 1043), fill=255)
    crop = (216, 216, 1080, 1080)
    circle = Image.new("L", (864, 864))
    ImageDraw.Draw(circle).ellipse((0, 0, 863, 863), fill=255)
    square = Image.new("L", circle.size)
    ImageDraw.Draw(square).rounded_rectangle((0, 0, 863, 863), 192, fill=255)
    sheet = Image.new("RGB", (1120, 358), "#EDF1F5")
    pen = ImageDraw.Draw(sheet)
    font = ImageFont.truetype("DejaVuSans.ttf", 21)
    glyphs = []
    fallbacks = {24: [], 48: []}
    for i, (key, label) in enumerate((("", "Kakushi"), ("toggle", "Toggle"),
                                       ("start", "Start"), ("stop", "Disconnect"))):
        name = "drawable/launcher"
        if key:
            name = f"drawable/quick_{key}_glyph"
            for folder in ("drawable", "drawable-anydpi-v26"):
                layers = ET.parse(RES / folder / f"quick_{key}.xml").getroot()
                if folder == "drawable":
                    assert layers.tag == "layer-list" and [n.tag for n in layers] == ["item", "item"]
                    expected = ["@drawable/launcher_background", "@" + name]
                else:
                    assert layers.tag == "adaptive-icon" and [n.tag for n in layers] == [
                        "background", "foreground", "monochrome"]
                    expected = ["@drawable/launcher_background", "@" + name, "@" + name]
                assert [n.get(A+"drawable") for n in layers] == expected
        fg = render(name)
        alpha = fg.getchannel("A")
        assert fg.size == bg.size and not ImageChops.subtract(alpha, safe).getbbox(), name
        small = alpha.crop(crop).resize((24, 24), Image.Resampling.LANCZOS)
        assert all(ImageChops.difference(small, other).getbbox() for other in glyphs), name
        glyphs.append(small)
        full = Image.alpha_composite(bg, fg)
        if key:
            # Android 7 draws the entire layer-list without the adaptive icon crop.
            for size, previous in fallbacks.items():
                tile = full.resize((size, size), Image.Resampling.LANCZOS)
                assert tile.getchannel("A").getextrema() == (255, 255), name
                mask = alpha.resize(tile.size, Image.Resampling.LANCZOS).point(lambda a: 255 if a >= 128 else 0)
                assert mask.getbbox() and all(ImageChops.difference(mask, m).getbbox() for m in previous), name
                previous.append(mask)
        icon = full.crop(crop)
        alpha = alpha.crop(crop)
        dark = Image.composite(Image.new("RGBA", icon.size, "#F4F4F4"),
                               Image.new("RGBA", icon.size, "#181818"), alpha)
        light = Image.composite(Image.new("RGBA", icon.size, "#171717"),
                                Image.new("RGBA", icon.size, "#FFFFFF"), alpha)
        center = 140 + 280*i
        pen.text((center, 230), label, fill="#22334B", font=font, anchor="mm")
        for source, mask, size, x, y in ((icon, circle, 174, center, 117),
                                         (icon, square, 48, center-82, 299),
                                         (icon, circle, 24, center-28, 299),
                                         (dark, circle, 48, center+24, 299),
                                         (light, circle, 48, center+86, 299)):
            tile = source.copy()
            tile.putalpha(mask)
            tile = tile.resize((size, size), Image.Resampling.LANCZOS)
            sheet.paste(tile, (x-size//2, y-size//2), tile)
    return sheet


def preview():
    layers = adaptive(33)
    assert adaptive(26) == {k: layers[k] for k in ("foreground", "background")}
    bg, fg, mono = (render(layers[key]) for key in ("background", "foreground", "monochrome"))
    assert bg.size == fg.size == mono.size == (1296, 1296)
    assert bg.getchannel("A").getextrema() == (255, 255)
    safe = Image.new("L", fg.size)
    ImageDraw.Draw(safe).ellipse((252, 252, 1043, 1043), fill=255)
    for layer in (fg, mono):
        assert not ImageChops.subtract(layer.getchannel("A"), safe).getbbox(), "Outside 66dp safe circle"
    diff = ImageChops.difference(fg.getchannel("A"), mono.getchannel("A"))
    assert sum(i * count for i, count in enumerate(diff.histogram())) < 255 * 100, "Monochrome outline mismatch"

    crop = (216, 216, 1080, 1080)
    icon = Image.alpha_composite(bg, fg).crop(crop)
    colors = adaptive(33, "ic_launcher_dynamic")
    assert adaptive(31, "ic_launcher_dynamic") == {k: colors[k] for k in ("foreground", "background")}
    assert colors["monochrome"] == layers["monochrome"]

    def monet(tones):
        background = render(colors["background"], colors=tones)
        foreground = render(colors["foreground"], colors=tones)
        assert background.getchannel("A").getextrema() == (255, 255)
        assert max(v for _, v in background.convert("RGB").getextrema()) < 160
        assert foreground.getchannel("A").tobytes() == fg.getchannel("A").tobytes()
        return Image.alpha_composite(background, foreground).crop(crop)

    def themed(ink, paper):
        return Image.composite(Image.new("RGBA", icon.size, ink), Image.new("RGBA", icon.size, paper),
                               mono.crop(crop).getchannel("A"))

    items = [
        ("Original", icon, "circle"),
        ("Original", icon, "squircle"),
        ("Nothing · dark", themed("#F4F4F4", "#181818"), "circle"),
        ("Nothing · light", themed("#171717", "#F9F9F9"), "circle"),
        ("Dynamic · iris", monet(palette("F6EEFF E9DDFF D0BCFF B69DF8 9A82DB 8064BA 381E72 21005D",
                                        "FFD8E4 F3A6C1 5C2440")), "circle"),
        ("Dynamic · jade", monet(palette("C8FFEA 94F8D7 76DBBC 56BFA1 35A387 00886F 00382D 002119",
                                        "CBE6FF 87BEEC 153754")), "round"),
        ("Dynamic · amber", monet(palette("FFEFE2 FFDEB4 FCBF67 E2A44F C68B37 A66C1E 482900 2A1700",
                                         "FFDADF FF9EAA 5C1B2B")), "circle"),
        ("System themed", themed("#284C54", "#BDEAF0"), "circle"),
    ]
    sheet = Image.new("RGB", (1120, 834), "#EDF1F5")
    pen = ImageDraw.Draw(sheet)
    font = ImageFont.truetype("DejaVuSans.ttf", 18)
    for i, (label, source, shape) in enumerate(items):
        mask = Image.new("L", icon.size)
        brush = ImageDraw.Draw(mask)
        if shape == "round":
            brush.rounded_rectangle((0, 0, 863, 863), 192, fill=255)
        elif shape == "squircle":
            for y in range(864):
                dx = round(432 * (1 - ((y - 431.5)/432)**4)**0.25)
                brush.line((432-dx, y, 431+dx, y), fill=255)
        else:
            brush.ellipse((0, 0, 863, 863), fill=255)
        item = source.copy()
        item.putalpha(mask)
        x, y = 140 + (i % 4)*280, (i // 4)*302
        pen.text((x, y+209), label, fill="#254359", font=font, anchor="mm")
        for size, cx, cy in ((156, x, y+106), (48, x-22, y+260), (24, x+32, y+260)):
            tile = item.resize((size, size), Image.Resampling.LANCZOS)
            sheet.paste(tile, (cx-size//2, cy-size//2), tile)
    banner = render("drawable/banner", 3).resize((320, 180), Image.Resampling.LANCZOS)
    sheet.paste(banner, (24, 630))
    legacy = render("mipmap-anydpi/ic_launcher").resize((94, 94), Image.Resampling.LANCZOS)
    sheet.paste(legacy, (924, 658), legacy)
    pen.text((971, 778), "Android 7", fill="#254359", font=font, anchor="mm")
    mark = render("drawable/mark")
    for x, color, ink in ((368, "#192435", "#FFFFFF"), (610, "#C4F5E7", "#163E44")):
        pen.rectangle((x, 630, x+241, 809), fill=color)
        for offset, size in ((55, 84), (135, 48), (196, 24)):
            mask = mark.getchannel("A").resize((size, size), Image.Resampling.LANCZOS)
            sheet.paste(ink, (x+offset-size//2, 720-size//2, x+offset+size//2, 720+size//2), mask)
    return sheet


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--shortcuts", action="store_true")
    parser.add_argument("output", nargs="?", type=Path)
    args = parser.parse_args()
    output = args.output or Path("shortcuts-preview.png" if args.shortcuts else "preview-icon.png")
    (shortcut_preview() if args.shortcuts else preview()).save(output)
    print(f"Layers, opacity, safe circle and silhouettes checked: {output}")
