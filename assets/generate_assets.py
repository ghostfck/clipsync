"""Generate Windows (.ico/.png) and Android (mipmap + adaptive + status XML) assets from the Doble Hoja pastel design."""

from __future__ import annotations

import shutil
import xml.etree.ElementTree as ET
from pathlib import Path
from PIL import Image, ImageChops, ImageDraw, ImageFilter

ROOT = Path(__file__).resolve().parent.parent
ASSETS_DIR = Path(__file__).resolve().parent
SVG_PATH = ASSETS_DIR / "clipsync_logo.svg"
GEN_DIR = ASSETS_DIR / "generated"
WIN_OUT = GEN_DIR / "windows"
ANDROID_OUT = GEN_DIR / "android" / "res"

WIN_APP_ASSETS = ROOT / "clipsync-windows" / "assets"
ANDROID_APP_RES = ROOT / "clipsync-android" / "app" / "src" / "main" / "res"

# Refined pastel palette per application state: (base, light_blur_orb, deep_blur_orb)
STATE_PALETTES: dict[str, tuple[tuple[int, int, int], tuple[int, int, int], tuple[int, int, int]]] = {
    "active": ((107, 174, 146), (164, 223, 198), (74, 138, 111)),     # Salvia  #6BAE92
    "syncing": ((115, 167, 216), (170, 212, 248), (80, 132, 184)),    # Cielo   #73A7D8 (also master app icon)
    "searching": ((223, 164, 106), (246, 204, 160), (194, 132, 72)),  # Durazno #DFA46A
    "paused": ((147, 157, 174), (189, 198, 214), (115, 126, 145)),    # Niebla  #939DAE
    "error": ((218, 127, 133), (242, 173, 178), (186, 94, 100)),      # Coral   #DA7F85
}

MASTER_STATE = "syncing"
WHITE = (255, 255, 255, 255)


def _verify_svg() -> None:
    if not SVG_PATH.exists():
        raise FileNotFoundError(f"Missing master SVG logo: {SVG_PATH}")
    tree = ET.parse(SVG_PATH)
    root = tree.getroot()
    if not root.tag.endswith("svg"):
        raise ValueError("clipsync_logo.svg is not a valid SVG document")


def _draw_rounded_stroke_l_frame(
    mask_draw: ImageDraw.ImageDraw,
    ox: float,
    oy: float,
    scale: float,
    stroke_w: float,
) -> None:
    """Draw the back clipboard L-frame with rounded corners and rounded terminals onto an L-mode mask."""
    # Geometry in 256x256 space:
    # M 168 78 V 74 A 18 18 0 0 0 150 56 H 74 A 18 18 0 0 0 56 74 V 178 A 18 18 0 0 0 74 196 H 82
    sw = max(2, round(stroke_w * scale))
    r_cap = sw / 2.0
    x1 = ox + 56 * scale
    y1 = oy + 56 * scale
    x2 = ox + 168 * scale
    y2 = oy + 196 * scale
    rad = round(18 * scale)

    # Draw full rounded rectangle outline, then erase the bottom-right opening cleanly
    # Using a temporary mask so we never disturb surrounding pixels
    w_img, h_img = mask_draw._image.size
    tmp = Image.new("L", (w_img, h_img), 0)
    td = ImageDraw.Draw(tmp)
    # Pillow rounded_rectangle draws outline inward; expand box by sw/2 to match SVG centered stroke
    half = sw / 2.0
    td.rounded_rectangle(
        [round(x1 - half), round(y1 - half), round(x2 + half), round(y2 + half)],
        radius=round(rad + half),
        outline=255,
        width=sw,
    )
    # Cut out the open bottom-right quadrant: x > 82 (below y > 78)
    cut_x = round(ox + 82 * scale)
    cut_y = round(oy + 78 * scale)
    td.rectangle([cut_x, cut_y, w_img, h_img], fill=0)

    # Add crisp rounded caps at the two open terminals: (168, 78) and (82, 196)
    for tx, ty in [(168, 78), (82, 196)]:
        cx = ox + tx * scale
        cy = oy + ty * scale
        td.ellipse(
            [round(cx - r_cap), round(cy - r_cap), round(cx + r_cap), round(cy + r_cap)],
            fill=255,
        )

    # Composite into target mask
    merged = ImageChops.lighter(mask_draw._image, tmp)
    mask_draw._image.paste(merged)


def _render_doble_hoja_mask(
    canvas_size: int,
    mark_size: float,
    *,
    simplified: bool = False,
    stroke_w: float = 20.0,
) -> Image.Image:
    """Render pure white Doble Hoja mark as an anti-aliased alpha mask (L mode)."""
    mask = Image.new("L", (canvas_size, canvas_size), 0)
    d = ImageDraw.Draw(mask)
    s = mark_size / 256.0
    ox = (canvas_size - mark_size) / 2.0
    oy = (canvas_size - mark_size) / 2.0

    # 1. Top clip pill: x=80..144, y=34..60, rx=13
    d.rounded_rectangle(
        [round(ox + 80 * s), round(oy + 34 * s), round(ox + 144 * s), round(oy + 60 * s)],
        radius=max(2, round(13 * s)),
        fill=255,
    )

    # 2. Back clipboard L-frame
    _draw_rounded_stroke_l_frame(d, ox, oy, s, stroke_w=stroke_w)

    # 3. Front synced sheet: x=104..210, y=96..222, rx=24
    d.rounded_rectangle(
        [round(ox + 104 * s), round(oy + 96 * s), round(ox + 210 * s), round(oy + 222 * s)],
        radius=max(3, round(24 * s)),
        fill=255,
    )

    # 4. Crisp negative-space lines inside front sheet (omitted in tiny 16px simplified cut)
    if not simplified:
        # Line 1: x=123..191 (pill endpoints 132..182, r=9), y=142..160
        d.rounded_rectangle(
            [round(ox + 123 * s), round(oy + 142 * s), round(ox + 191 * s), round(oy + 160 * s)],
            radius=max(2, round(9 * s)),
            fill=0,
        )
        # Line 2: x=123..173 (pill endpoints 132..164, r=9), y=174..192
        d.rounded_rectangle(
            [round(ox + 123 * s), round(oy + 174 * s), round(ox + 173 * s), round(oy + 192 * s)],
            radius=max(2, round(9 * s)),
            fill=0,
        )

    return mask


def render_pastel_blur_tile(
    state: str,
    size: int = 512,
    *,
    round_mask: bool = False,
    padding_ratio: float = 0.047,
    with_blur_layers: bool = True,
    simplified_mark: bool = False,
) -> Image.Image:
    """Render a pastel tile with soft blur layers, frosted inner ring, and crisp white Doble Hoja mark."""
    base_rgb, light_rgb, deep_rgb = STATE_PALETTES[state]
    ss = 4 if size <= 128 else 2
    s = size * ss

    # 1. Build pastel background with soft blurred tonal orbs (blur L-masks to avoid dark RGBA halos)
    bg = Image.new("RGBA", (s, s), (*base_rgb, 255))
    if with_blur_layers:
        blur_r = max(2, round(0.14 * s))
        # Top-left light pastel orb
        light_mask = Image.new("L", (s, s), 0)
        ImageDraw.Draw(light_mask).ellipse(
            [round(-0.14 * s), round(-0.18 * s), round(0.62 * s), round(0.58 * s)],
            fill=218,
        )
        light_mask = light_mask.filter(ImageFilter.GaussianBlur(radius=blur_r))
        light_layer = Image.new("RGBA", (s, s), (*light_rgb, 255))
        light_layer.putalpha(light_mask)
        bg = Image.alpha_composite(bg, light_layer)

        # Bottom-right deep pastel orb
        deep_mask = Image.new("L", (s, s), 0)
        ImageDraw.Draw(deep_mask).ellipse(
            [round(0.42 * s), round(0.46 * s), round(1.16 * s), round(1.20 * s)],
            fill=184,
        )
        deep_mask = deep_mask.filter(ImageFilter.GaussianBlur(radius=blur_r))
        deep_layer = Image.new("RGBA", (s, s), (*deep_rgb, 255))
        deep_layer.putalpha(deep_mask)
        bg = Image.alpha_composite(bg, deep_layer)

        # Subtle frosted inner glass layer
        glass = Image.new("RGBA", (s, s), (0, 0, 0, 0))
        gd = ImageDraw.Draw(glass)
        inset = round((padding_ratio + 0.078) * s)
        glass_r = round(0.165 * s)
        gd.rounded_rectangle(
            [inset, inset, s - inset, s - inset],
            radius=glass_r,
            fill=(255, 255, 255, 24),
            outline=(255, 255, 255, 58),
            width=max(1, round(0.008 * s)),
        )
        bg = Image.alpha_composite(bg, glass)

    # 2. Clip background to rounded squircle or circle
    tile_mask = Image.new("L", (s, s), 0)
    md = ImageDraw.Draw(tile_mask)
    pad = round(padding_ratio * s)
    if round_mask:
        md.ellipse([pad, pad, s - pad, s - pad], fill=255)
    else:
        radius = round(0.24 * (s - 2 * pad))
        md.rounded_rectangle([pad, pad, s - pad, s - pad], radius=radius, fill=255)

    out = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    out.paste(bg, (0, 0), tile_mask)

    # 3. Render pure white Doble Hoja mark (with very soft grounding shadow on large tiles)
    mark_ratio = 0.68 if simplified_mark else 0.625
    stroke_w = 24.0 if simplified_mark else 20.0
    mark_mask = _render_doble_hoja_mask(s, s * mark_ratio, simplified=simplified_mark, stroke_w=stroke_w)

    if with_blur_layers:
        shadow_layer = Image.new("RGBA", (s, s), (0, 0, 0, 0))
        shadow_fill = Image.new("RGBA", (s, s), (20, 30, 46, 36))
        shadow_layer.paste(shadow_fill, (0, round(0.008 * s)), mark_mask)
        shadow_layer = shadow_layer.filter(ImageFilter.GaussianBlur(radius=max(1, round(0.012 * s))))
        out = Image.alpha_composite(out, shadow_layer)

    white_layer = Image.new("RGBA", (s, s), WHITE)
    mark_rgba = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    mark_rgba.paste(white_layer, (0, 0), mark_mask)
    out = Image.alpha_composite(out, mark_rgba)

    return out.resize((size, size), Image.Resampling.LANCZOS)


def _write_text(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content.strip() + "\n", encoding="utf-8")


def generate_android_vectors(res_dir: Path) -> None:
    """Create Android adaptive launcher XMLs (pastel sky + layered gradient + white Doble Hoja) and 24dp monochrome status icons."""
    # Adaptive icon background with soft pastel layered radial gradients (API 26+)
    _write_text(
        res_dir / "drawable" / "ic_launcher_background.xml",
        """<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:fillColor="#73A7D8"
        android:pathData="M0,0h108v108h-108z" />
    <!-- Top-left soft pastel highlight layer -->
    <path android:pathData="M0,0h108v108h-108z">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="radial"
                android:centerX="24"
                android:centerY="20"
                android:gradientRadius="68">
                <item android:offset="0.0" android:color="#D9AAD4F8" />
                <item android:offset="0.6" android:color="#40AAD4F8" />
                <item android:offset="1.0" android:color="#00AAD4F8" />
            </gradient>
        </aapt:attr>
    </path>
    <!-- Bottom-right soft deep pastel layer -->
    <path android:pathData="M0,0h108v108h-108z">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="radial"
                android:centerX="86"
                android:centerY="88"
                android:gradientRadius="64">
                <item android:offset="0.0" android:color="#B85084B8" />
                <item android:offset="0.6" android:color="#335084B8" />
                <item android:offset="1.0" android:color="#005084B8" />
            </gradient>
        </aapt:attr>
    </path>
    <!-- Subtle frosted inner glass ring -->
    <path
        android:fillColor="#1AFFFFFF"
        android:strokeColor="#3DFFFFFF"
        android:strokeWidth="1"
        android:pathData="M30,18 L78,18 A12,12 0 0 1 90,30 L90,78 A12,12 0 0 1 78,90 L30,90 A12,12 0 0 1 18,78 L18,30 A12,12 0 0 1 30,18 Z" />
</vector>""",
    )

    # Shared Doble Hoja foreground geometry mapped from 256x256 into 108dp safe zone (scale=0.225, translate=25.2)
    doble_hoja_fg_group = """    <group
        android:translateX="25.2"
        android:translateY="25.2"
        android:scaleX="0.225"
        android:scaleY="0.225">
        <!-- Top clip pill -->
        <path
            android:fillColor="#FFFFFF"
            android:pathData="M93,34 L131,34 A13,13 0 0 1 144,47 L144,47 A13,13 0 0 1 131,60 L93,60 A13,13 0 0 1 80,47 L80,47 A13,13 0 0 1 93,34 Z" />
        <!-- Back clipboard L-frame -->
        <path
            android:pathData="M168,78 L168,74 A18,18 0 0 0 150,56 L74,56 A18,18 0 0 0 56,74 L56,178 A18,18 0 0 0 74,196 L82,196"
            android:strokeWidth="20"
            android:strokeColor="#FFFFFF"
            android:strokeLineCap="round"
            android:strokeLineJoin="round" />
        <!-- Front synced sheet with negative-space lines -->
        <path
            android:fillColor="#FFFFFF"
            android:fillType="evenOdd"
            android:pathData="M128,96 L186,96 A24,24 0 0 1 210,120 L210,198 A24,24 0 0 1 186,222 L128,222 A24,24 0 0 1 104,198 L104,120 A24,24 0 0 1 128,96 Z M132,142 L182,142 A9,9 0 0 1 182,160 L132,160 A9,9 0 0 1 132,142 Z M132,174 L164,174 A9,9 0 0 1 164,192 L132,192 A9,9 0 0 1 132,174 Z" />
    </group>"""

    _write_text(
        res_dir / "drawable" / "ic_launcher_foreground.xml",
        f"""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
{doble_hoja_fg_group}
</vector>""",
    )

    _write_text(
        res_dir / "drawable" / "ic_launcher_monochrome.xml",
        f"""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
{doble_hoja_fg_group}
</vector>""",
    )

    adaptive_xml = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>"""
    _write_text(res_dir / "mipmap-anydpi-v26" / "ic_launcher.xml", adaptive_xml)
    _write_text(res_dir / "mipmap-anydpi-v26" / "ic_launcher_round.xml", adaptive_xml)

    # Monochrome 24dp Android status bar icons: Doble Hoja silhouette with subtle state cutout inside front sheet
    # Front sheet in 24x24 viewport: x=9.8..20.4, y=8.8..21.2, r=2.4
    front_card_outer = (
        "M12.2,8.8 L18.0,8.8 A2.4,2.4 0 0 1 20.4,11.2 L20.4,18.8 A2.4,2.4 0 0 1 18.0,21.2 "
        "L12.2,21.2 A2.4,2.4 0 0 1 9.8,18.8 L9.8,11.2 A2.4,2.4 0 0 1 12.2,8.8 Z"
    )

    state_cutouts = {
        # Active: signature two horizontal lines
        "active": "M12.4,13.4 L17.8,13.4 A0.9,0.9 0 0 1 17.8,15.2 L12.4,15.2 A0.9,0.9 0 0 1 12.4,13.4 Z M12.4,16.6 L16.2,16.6 A0.9,0.9 0 0 1 16.2,18.4 L12.4,18.4 A0.9,0.9 0 0 1 12.4,16.6 Z",
        # Syncing: crisp bidirectional bars/chevrons
        "syncing": "M12.2,13.0 L16.6,13.0 L15.5,11.9 L16.6,10.9 L18.9,13.7 L16.6,16.5 L15.5,15.5 L16.6,14.4 L12.2,14.4 Z M11.8,16.6 L18.2,16.6 L18.2,18.0 L11.8,18.0 Z",
        # Searching: centered radar ring
        "searching": "M15.1,12.2 A2.8,2.8 0 1 1 15.09,12.2 Z M15.1,13.7 A1.3,1.3 0 1 0 15.11,13.7 Z",
        # Paused: two clean pause bars
        "paused": "M12.7,12.2 L14.4,12.2 L14.4,17.8 L12.7,17.8 Z M15.8,12.2 L17.5,12.2 L17.5,17.8 L15.8,17.8 Z",
        # Error: clean exclamation mark
        "error": "M14.2,11.6 L16.0,11.6 L16.0,15.6 L14.2,15.6 Z M14.2,16.8 L16.0,16.8 L16.0,18.5 L14.2,18.5 Z",
    }

    for state, cutout in state_cutouts.items():
        _write_text(
            res_dir / "drawable" / f"ic_status_{state}.xml",
            f"""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="24"
    android:viewportHeight="24">
    <!-- Top clip pill -->
    <path
        android:fillColor="#FFFFFF"
        android:pathData="M8.5,2.6 L12.5,2.6 A1.2,1.2 0 0 1 13.7,3.8 L13.7,3.8 A1.2,1.2 0 0 1 12.5,5.0 L8.5,5.0 A1.2,1.2 0 0 1 7.3,3.8 L7.3,3.8 A1.2,1.2 0 0 1 8.5,2.6 Z" />
    <!-- Back clipboard L-frame -->
    <path
        android:pathData="M16.1,7.0 L16.1,6.6 A1.8,1.8 0 0 0 14.3,4.8 L6.8,4.8 A1.8,1.8 0 0 0 5.0,6.6 L5.0,16.8 A1.8,1.8 0 0 0 6.8,18.6 L7.6,18.6"
        android:strokeWidth="2.0"
        android:strokeColor="#FFFFFF"
        android:strokeLineCap="round"
        android:strokeLineJoin="round" />
    <!-- Front synced sheet with state cutout -->
    <path
        android:fillColor="#FFFFFF"
        android:fillType="evenOdd"
        android:pathData="{front_card_outer} {cutout}" />
</vector>""",
        )


def main() -> None:
    _verify_svg()
    WIN_OUT.mkdir(parents=True, exist_ok=True)
    ANDROID_OUT.mkdir(parents=True, exist_ok=True)

    # 1. Master app icon (Pastel Sky + blur layers + white Doble Hoja)
    master_square = render_pastel_blur_tile(MASTER_STATE, size=512, round_mask=False, with_blur_layers=True)
    master_round = render_pastel_blur_tile(MASTER_STATE, size=512, round_mask=True, with_blur_layers=True)

    master_square.resize((256, 256), Image.Resampling.LANCZOS).save(WIN_OUT / "clipsync_256.png")
    master_square.save(
        WIN_OUT / "clipsync.ico",
        format="ICO",
        sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)],
    )

    # 2. Per-state assets (Windows tray + Windows taskbar/header + Android large notification/in-app logo)
    drawable_nodpi = ANDROID_OUT / "drawable-nodpi"
    drawable_nodpi.mkdir(parents=True, exist_ok=True)

    for state in STATE_PALETTES:
        # Full pastel + blur layers for Windows header, Windows dynamic taskbar, and Android drawer/in-app logo
        full_tile = render_pastel_blur_tile(state, size=256, round_mask=False, with_blur_layers=True)
        full_tile.resize((68, 68), Image.Resampling.LANCZOS).save(WIN_OUT / f"logo_{state}.png")
        full_tile.save(
            WIN_OUT / f"taskbar_{state}.ico",
            format="ICO",
            sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128)],
        )
        full_tile.resize((128, 128), Image.Resampling.LANCZOS).save(drawable_nodpi / f"notif_large_{state}.png")

        # Crisp high-contrast pastel tile for 16-32px Windows system tray
        tray_tile = render_pastel_blur_tile(
            state,
            size=128,
            round_mask=False,
            padding_ratio=0.04,
            with_blur_layers=False,
            simplified_mark=True,
        )
        tray_tile.resize((64, 64), Image.Resampling.LANCZOS).save(WIN_OUT / f"tray_{state}.png")
        tray_tile.save(
            WIN_OUT / f"tray_{state}.ico",
            format="ICO",
            sizes=[(16, 16), (24, 24), (32, 32), (48, 48)],
        )

    # 3. Android launcher mipmaps (legacy/fallback densities)
    densities = {
        "mipmap-mdpi": 48,
        "mipmap-hdpi": 72,
        "mipmap-xhdpi": 96,
        "mipmap-xxhdpi": 144,
        "mipmap-xxxhdpi": 192,
    }
    for folder, px in densities.items():
        out_dir = ANDROID_OUT / folder
        out_dir.mkdir(parents=True, exist_ok=True)
        master_square.resize((px, px), Image.Resampling.LANCZOS).save(out_dir / "ic_launcher.png")
        master_round.resize((px, px), Image.Resampling.LANCZOS).save(out_dir / "ic_launcher_round.png")

    # 4. Android adaptive icon + monochrome notification status vectors
    generate_android_vectors(ANDROID_OUT)

    # 5. Copy generated assets directly into clipsync-windows and clipsync-android
    WIN_APP_ASSETS.mkdir(parents=True, exist_ok=True)
    for item in WIN_OUT.iterdir():
        shutil.copy2(item, WIN_APP_ASSETS / item.name)

    if ANDROID_APP_RES.exists():
        shutil.copytree(ANDROID_OUT, ANDROID_APP_RES, dirs_exist_ok=True)
    else:
        ANDROID_APP_RES.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(ANDROID_OUT, ANDROID_APP_RES)

    print(f"Assets generated successfully in {GEN_DIR}")
    print(f"Copied Windows icons to {WIN_APP_ASSETS}")
    print(f"Copied Android resources to {ANDROID_APP_RES}")


if __name__ == "__main__":
    main()
