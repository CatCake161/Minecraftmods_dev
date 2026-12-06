#!/usr/bin/env python3
"""R5 coverer: merge thin rectangles of the fine ARD partition.

The fine greedy cover is connected but contains 0.75 m slivers that are too
thin for the 6th-order interface.  This pass merges any pair whose union is a
rectangle (same extents on the other two axes), then checks coverage and the
source/receiver connectivity.  Output is the R5 box plan.
"""

from __future__ import annotations

import argparse
import json
from collections import deque
from pathlib import Path


def merge_pair(a, b):
    for axis in range(3):
        i, j = 2 * axis, 2 * axis + 1
        if a[j] + 1 == b[i]:
            lo, hi = a[i], b[j]
        elif b[j] + 1 == a[i]:
            lo, hi = b[i], a[j]
        else:
            continue
        others = [o for o in range(3) if o != axis]
        if all(a[2 * o] == b[2 * o] and a[2 * o + 1] == b[2 * o + 1]
               for o in others):
            merged = list(a)
            merged[i], merged[j] = lo, hi
            return tuple(merged)
    return None


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="src",
                    default="run/cinema-m0/ard/boxes.json")
    ap.add_argument("--out", default="run/cinema-m0/ard/boxes-r5.json")
    ap.add_argument("--min-cells", type=int, default=2)
    args = ap.parse_args()

    plan = json.loads(Path(args.src).read_text(encoding="utf-8"))
    boxes = [tuple(b[k] for k in ("x0", "x1", "y0", "y1", "z0", "z1"))
             for b in plan["boxes"]]
    print("start", len(boxes), "boxes")

    changed = True
    while changed:
        changed = False
        for i in range(len(boxes)):
            for j in range(i + 1, len(boxes)):
                merged = merge_pair(boxes[i], boxes[j])
                if merged is not None:
                    boxes[i] = merged
                    boxes.pop(j)
                    changed = True
                    break
            if changed:
                break

    print("merged", len(boxes), "boxes")
    thin = 0
    for i, b in enumerate(boxes):
        dims = [b[1] - b[0] + 1, b[3] - b[2] + 1, b[5] - b[4] + 1]
        if min(dims) < args.min_cells:
            thin += 1
        print(f"  box {i:2d}: x{b[0]}..{b[1]} y{b[2]}..{b[3]} z{b[4]}..{b[5]} "
              f"{dims} cells")
    print("thin boxes", thin)

    cells = sum((b[1] - b[0] + 1) * (b[3] - b[2] + 1) * (b[5] - b[4] + 1)
                for b in boxes)
    print("covered cells", cells)

    # face connectivity
    def adjacent(a, b):
        for axis in range(3):
            i, j = 2 * axis, 2 * axis + 1
            if a[j] + 1 == b[i] or b[j] + 1 == a[i]:
                others = [o for o in range(3) if o != axis]
                if all(min(a[2 * o + 1], b[2 * o + 1]) >= max(a[2 * o], b[2 * o])
                       for o in others):
                    return True
        return False

    graph = [[] for _ in boxes]
    for i in range(len(boxes)):
        for j in range(i + 1, len(boxes)):
            if adjacent(boxes[i], boxes[j]):
                graph[i].append(j)
                graph[j].append(i)

    def find(cell):
        for i, b in enumerate(boxes):
            if (b[0] <= cell[0] <= b[1] and b[2] <= cell[1] <= b[3]
                    and b[4] <= cell[2] <= b[5]):
                return i
        return None

    src_cell = (8 + int(11.3325 / 0.75), 8 + int(1.73 / 0.75),
                8 + int(0.54 / 0.75))
    rec_cell = (8 + int(6.375 / 0.75), 8 + int(1.8 / 0.75),
                8 + int(3.375 / 0.75))
    s, r = find(src_cell), find(rec_cell)
    print("source box", s, src_cell, "receiver box", r, rec_cell)
    comp = set()
    if s is not None:
        queue = deque([s])
        comp.add(s)
        while queue:
            for n in graph[queue.popleft()]:
                if n not in comp:
                    comp.add(n)
                    queue.append(n)
    print("component", len(comp), "of", len(boxes),
          "connected", r in comp if r is not None else False)

    out = [{"x0": b[0], "x1": b[1], "y0": b[2], "y1": b[3],
            "z0": b[4], "z1": b[5]} for b in boxes]
    Path(args.out).write_text(json.dumps(
        {"originCell": [8, 8, 8], "cellM": 0.75, "boxes": out,
         "interfaces": []}, indent=2), encoding="utf-8")
    print("wrote", args.out)


if __name__ == "__main__":
    main()
