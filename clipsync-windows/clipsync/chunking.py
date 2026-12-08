"""Smart Unicode-safe text chunking for Android Binder clipboard limits."""

from __future__ import annotations

from .config import (
    CHUNK_TARGET_BYTES,
    CHUNK_TARGET_UTF16_UNITS,
    MAX_SINGLE_UTF16_UNITS,
    MAX_TEXT_BYTES,
)


def utf8_byte_length(text: str) -> int:
    return len(text.encode("utf-8"))


def utf16_code_units(text: str) -> int:
    return len(text.encode("utf-16-le")) // 2


def fits_android_clipboard(
    text: str,
    max_utf8_bytes: int = MAX_TEXT_BYTES,
    max_utf16_units: int = MAX_SINGLE_UTF16_UNITS,
) -> bool:
    return utf8_byte_length(text) <= max_utf8_bytes and utf16_code_units(text) <= max_utf16_units


def _find_hard_end(text: str, start: int, max_utf8_bytes: int, max_utf16_units: int) -> int:
    """Return the largest end index > start whose slice fits both UTF-8 and UTF-16 limits."""
    n = len(text)
    hi = min(n, start + max_utf8_bytes, start + max_utf16_units)
    lo = start + 1

    # Fast check if the upper bound already fits
    candidate = text[start:hi]
    if utf8_byte_length(candidate) <= max_utf8_bytes and utf16_code_units(candidate) <= max_utf16_units:
        return hi

    best = lo
    while lo <= hi:
        mid = (lo + hi) // 2
        piece = text[start:mid]
        if utf8_byte_length(piece) <= max_utf8_bytes and utf16_code_units(piece) <= max_utf16_units:
            best = mid
            lo = mid + 1
        else:
            hi = mid - 1
    return best


def split_text_for_android(
    text: str,
    single_max_utf8_bytes: int = MAX_TEXT_BYTES,
    single_max_utf16_units: int = MAX_SINGLE_UTF16_UNITS,
    chunk_max_utf8_bytes: int = CHUNK_TARGET_BYTES,
    chunk_max_utf16_units: int = CHUNK_TARGET_UTF16_UNITS,
) -> list[str]:
    """Split oversized text cleanly at line/word boundaries without adding any prefix or suffix.

    - Returns ``[text]`` unchanged if it fits in a single Android clipboard write.
    - Otherwise splits into pure-text chunks respecting both UTF-8 bytes and UTF-16 code units,
      preferring newline boundaries, then spaces/tabs, falling back to exact character boundaries
      only when no separator exists in the trailing 20% window.
    """
    if not text:
        return []

    if fits_android_clipboard(text, single_max_utf8_bytes, single_max_utf16_units):
        return [text]

    parts: list[str] = []
    n = len(text)
    pos = 0

    while pos < n:
        remaining = text[pos:]
        if fits_android_clipboard(remaining, chunk_max_utf8_bytes, chunk_max_utf16_units):
            parts.append(remaining)
            break

        hard_end = _find_hard_end(text, pos, chunk_max_utf8_bytes, chunk_max_utf16_units)
        span = hard_end - pos
        window_start = pos + int(span * 0.80)

        split_idx = -1
        next_pos = hard_end

        # 0. Exact boundary right at hard_end (next char is already a line break or space)
        if hard_end < n and text[hard_end] in ("\n", "\r", " ", "\t"):
            if text[hard_end] == "\r" and hard_end + 1 < n and text[hard_end + 1] == "\n":
                split_idx = hard_end
                next_pos = hard_end + 2
            elif text[hard_end] == "\n":
                split_idx = hard_end
                next_pos = hard_end + 1
            else:
                candidate_end = hard_end
                while candidate_end > pos and text[candidate_end - 1] in (" ", "\t"):
                    candidate_end -= 1
                if candidate_end > pos:
                    split_idx = candidate_end
                    advance = hard_end
                    while advance < n and text[advance] in (" ", "\t"):
                        advance += 1
                    next_pos = advance

        # 1. Prefer cutting cleanly on a newline inside the trailing 20% window
        if split_idx == -1:
            nl_idx = text.rfind("\n", window_start, hard_end)
            if nl_idx > pos:
                end_trim = nl_idx - 1 if (nl_idx > pos and text[nl_idx - 1] == "\r") else nl_idx
                if end_trim > pos:
                    split_idx = end_trim
                    next_pos = nl_idx + 1

        # 2. Otherwise prefer cutting on whitespace so words are not broken in half
        if split_idx == -1:
            for i in range(hard_end - 1, window_start - 1, -1):
                if text[i] in (" ", "\t"):
                    candidate_end = i
                    while candidate_end > pos and text[candidate_end - 1] in (" ", "\t"):
                        candidate_end -= 1
                    if candidate_end > pos:
                        split_idx = candidate_end
                        advance = i + 1
                        while advance < n and text[advance] in (" ", "\t"):
                            advance += 1
                        next_pos = advance
                        break

        if split_idx != -1:
            chunk = text[pos:split_idx]
            pos = next_pos
        else:
            # No separator found (e.g., long token/base64): exact Unicode-safe cut
            chunk = text[pos:hard_end]
            pos = hard_end

        if chunk:
            parts.append(chunk)

    return parts
