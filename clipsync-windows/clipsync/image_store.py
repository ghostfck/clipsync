"""Image validation, format normalization, Windows DIB/PNG conversion, and safe local storage."""

from __future__ import annotations

import io
import uuid
from dataclasses import dataclass
from pathlib import Path

from PIL import Image, ImageOps

from .config import MAX_IMAGE_BYTES, get_images_dir

FORMAT_TO_META: dict[str, tuple[str, str]] = {
    "PNG": ("png", "image/png"),
    "JPEG": ("jpg", "image/jpeg"),
    "WEBP": ("webp", "image/webp"),
}


@dataclass(frozen=True)
class PreparedImage:
    raw_bytes: bytes
    ext: str
    mime_type: str
    width: int
    height: int


def prepare_image_bytes(raw_bytes: bytes, max_bytes: int = MAX_IMAGE_BYTES) -> PreparedImage:
    """Validate an encoded image and normalize to PNG/JPEG/WEBP within ``max_bytes``."""
    if not raw_bytes:
        raise ValueError("La imagen está vacía.")
    if len(raw_bytes) > max_bytes:
        raise ValueError(f"La imagen supera el límite máximo de {max_bytes // (1024 * 1024)} MB.")

    try:
        with Image.open(io.BytesIO(raw_bytes)) as img:
            img.load()
            fmt = (img.format or "").upper()
            width, height = img.size
            if width <= 0 or height <= 0:
                raise ValueError("Dimensiones de imagen inválidas.")

            # Keep native PNG / JPEG / WEBP untouched if it already fits
            if fmt in FORMAT_TO_META and len(raw_bytes) <= max_bytes:
                ext, mime = FORMAT_TO_META[fmt]
                return PreparedImage(
                    raw_bytes=raw_bytes,
                    ext=ext,
                    mime_type=mime,
                    width=width,
                    height=height,
                )

            return prepare_pil_image(img, max_bytes=max_bytes)
    except ValueError:
        raise
    except Exception as exc:
        raise ValueError(f"Formato de imagen no compatible o dañado: {exc}") from exc


def prepare_pil_image(img: Image.Image, max_bytes: int = MAX_IMAGE_BYTES) -> PreparedImage:
    """Encode an in-memory PIL image (e.g., from Windows clipboard) to PNG or fallback JPEG."""
    normalized = ImageOps.exif_transpose(img)
    width, height = normalized.size
    if width <= 0 or height <= 0:
        raise ValueError("Dimensiones de imagen inválidas.")

    # Prefer lossless PNG first (crisp screenshots)
    png_buf = io.BytesIO()
    save_img = normalized if normalized.mode in ("RGB", "RGBA", "L", "LA") else normalized.convert("RGBA")
    save_img.save(png_buf, format="PNG", optimize=True)
    png_bytes = png_buf.getvalue()
    if len(png_bytes) <= max_bytes:
        return PreparedImage(
            raw_bytes=png_bytes,
            ext="png",
            mime_type="image/png",
            width=width,
            height=height,
        )

    # Fallback to high-quality JPEG if lossless PNG exceeded max_bytes
    rgb = normalized.convert("RGB")
    for quality in (92, 85, 78):
        jpg_buf = io.BytesIO()
        rgb.save(jpg_buf, format="JPEG", quality=quality, optimize=True)
        jpg_bytes = jpg_buf.getvalue()
        if len(jpg_bytes) <= max_bytes:
            return PreparedImage(
                raw_bytes=jpg_bytes,
                ext="jpg",
                mime_type="image/jpeg",
                width=width,
                height=height,
            )

    raise ValueError(f"La imagen supera el límite máximo de {max_bytes // (1024 * 1024)} MB.")


def encode_for_windows_clipboard(raw_bytes: bytes) -> tuple[bytes, bytes, int, int]:
    """Convert any supported image into Windows CF_DIB bytes + PNG bytes + (width, height)."""
    with Image.open(io.BytesIO(raw_bytes)) as opened:
        img = ImageOps.exif_transpose(opened)
        img.load()
        width, height = img.size

        # CF_DIB: 24-bit RGB BMP without the 14-byte BITMAPFILEHEADER (universal Windows paste)
        bmp_buf = io.BytesIO()
        img.convert("RGB").save(bmp_buf, format="BMP")
        dib_bytes = bmp_buf.getvalue()[14:]

        # PNG format: preserves transparency for modern apps (Chrome, Discord, WhatsApp Web, etc.)
        png_buf = io.BytesIO()
        png_img = img if img.mode in ("RGB", "RGBA") else img.convert("RGBA")
        png_img.save(png_buf, format="PNG")
        png_bytes = png_buf.getvalue()

        return dib_bytes, png_bytes, width, height


def save_image_file(
    raw_bytes: bytes,
    ext: str,
    images_dir: Path | None = None,
    image_id: str | None = None,
) -> tuple[str, Path]:
    """Persist image bytes into the managed images directory and return (image_id, file_path)."""
    target_dir = images_dir or get_images_dir()
    target_dir.mkdir(parents=True, exist_ok=True)
    safe_ext = ext.lower().lstrip(".")
    if safe_ext not in ("png", "jpg", "jpeg", "webp"):
        safe_ext = "png"
    img_id = image_id or uuid.uuid4().hex[:14]
    path = target_dir / f"{img_id}.{safe_ext}"
    path.write_bytes(raw_bytes)
    return img_id, path
