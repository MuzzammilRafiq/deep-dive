"""Writes the README's download-count badge as a flat SVG.

GitHub's image proxy times out on shields.io's live download badge, so the site builds its own once a day
(see .github/workflows/pages.yml). Usage: downloads_badge.py <total> <out.svg>
"""
import sys


def short(n: int) -> str:
    """8470 -> 8.5k, 1234567 -> 1.2M, like shields.io."""
    for size, unit in ((1_000_000, "M"), (1_000, "k")):
        if n >= size:
            value = f"{n / size:.1f}".rstrip("0").rstrip(".")
            return value + unit
    return str(n)


def width(text: str) -> int:
    """Rough width of 11px Verdana text plus padding."""
    return int(len(text) * 7 + 10)


def badge(total: int) -> str:
    label, value = "downloads", short(total)
    lw, vw = width(label), width(value)
    w = lw + vw
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="20" role="img" aria-label="{label}: {value}">'
        f"<title>{label}: {value}</title>"
        f'<clipPath id="r"><rect width="{w}" height="20" rx="3" fill="#fff"/></clipPath>'
        f'<g clip-path="url(#r)"><rect width="{lw}" height="20" fill="#555"/>'
        f'<rect x="{lw}" width="{vw}" height="20" fill="#3DDC84"/></g>'
        f'<g fill="#fff" text-anchor="middle" font-family="Verdana,Geneva,DejaVu Sans,sans-serif" font-size="11">'
        f'<text x="{lw / 2}" y="14">{label}</text><text x="{lw + vw / 2}" y="14">{value}</text></g></svg>'
    )


if __name__ == "__main__":
    total = int(sys.argv[1] or 0)
    with open(sys.argv[2], "w", encoding="utf-8") as f:
        f.write(badge(total))
