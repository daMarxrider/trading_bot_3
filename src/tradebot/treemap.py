# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Rectangles for a heat map (#439): each as large as its value, as square as possible (Bruls, Huizing, van Wijk)."""

from __future__ import annotations

Box = tuple[float, float, float, float]  #: x, y, width, height


def _worst(row: list[float], side: float) -> float:
    """How far from square the worst field of a row along ``side`` is; 1 is a square."""
    s, total = side * side, sum(row) ** 2
    return max(max(s * v / total, total / (s * v)) for v in row)


def squarify(values: list[float], box: Box) -> list[Box]:
    """A box for each of ``values`` inside ``box``. They have to be above 0; largest first looks best."""
    x, y, w, h = box
    if not values or w <= 0 or h <= 0:
        return [(x, y, 0.0, 0.0)] * len(values)
    scale = w * h / sum(values)
    areas, out, i = [v * scale for v in values], [], 0
    while i < len(areas):
        side = min(w, h)
        if side <= 1e-6:  # rounding used the last of the room up
            out += [(x, y, 0.0, 0.0)] * (len(areas) - i)
            break
        row = [areas[i]]
        while i + len(row) < len(areas) and _worst([*row, areas[i + len(row)]], side) <= _worst(row, side):
            row.append(areas[i + len(row)])
        thick, along = sum(row) / side, 0.0
        for area in row:
            long = area / thick
            out.append((x, y + along, thick, long) if w >= h else (x + along, y, long, thick))
            along += long
        if w >= h:
            x, w = x + thick, w - thick
        else:
            y, h = y + thick, h - thick
        i += len(row)
    return out
