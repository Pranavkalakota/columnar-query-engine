#!/usr/bin/env python3
"""Turns a JFR recording into a flame graph SVG and a hot-method table.

Usage: flame.py <recording.jfr> <out.svg> <title>
"""
import collections
import html
import json
import subprocess
import sys

# Colour by where the time goes; JDK frames stay gray.
GROUPS = [("columnar.exec.vec", "vector operators", "#257de0"),
          ("columnar.expr.vec", "vector operators", "#257de0"),
          ("columnar.exec.row", "row operators", "#f47230"),
          ("columnar.expr", "row expressions", "#f2a600"),
          ("columnar", "other engine code", "#00b894")]
JDK = ("JDK", "#b8b8b8")
WIDTH, ROW, FONT = 1200, 17, 11


def frame_name(frame):
    method = frame["method"]
    cls = method["type"]["name"].replace("/", ".")
    return cls + "." + method["name"]


def group(name):
    for prefix, label, colour in GROUPS:
        if name.startswith(prefix + "."):
            return label, colour
    return JDK


def stacks(recording):
    out = subprocess.run(["jfr", "print", "--json", "--stack-depth", "128", "--events",
                          "jdk.ExecutionSample", recording], capture_output=True, text=True, check=True)
    counts = collections.Counter()
    for event in json.loads(out.stdout)["recording"]["events"]:
        if event["values"]["sampledThread"]["javaName"] != "main":
            continue
        frames = event["values"]["stackTrace"]["frames"]
        counts[tuple(frame_name(f) for f in reversed(frames))] += 1
    return counts


def tree(counts):
    root = {"name": "all", "n": 0, "kids": {}}
    for stack, n in counts.items():
        root["n"] += n
        node = root
        for name in stack:
            node = node["kids"].setdefault(name, {"name": name, "n": 0, "kids": {}})
            node["n"] += n
    return root


def draw(node, x, depth, scale, rects):
    w = node["n"] * scale
    if w < 0.3:
        return depth
    rects.append((x, depth, w, node))
    deepest = depth
    for kid in sorted(node["kids"].values(), key=lambda k: k["name"]):
        deepest = max(deepest, draw(kid, x, depth + 1, scale, rects))
        x += kid["n"] * scale
    return deepest


def svg(root, title, path):
    rects = []
    depth = draw(root, 0, 0, WIDTH / root["n"], rects)
    top = 44
    height = top + (depth + 1) * ROW + 30
    parts = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{WIDTH}" height="{height}" '
             f'viewBox="0 0 {WIDTH} {height}" '
             f'font-family="Helvetica, Arial, sans-serif" font-size="{FONT}">',
             f'<rect width="100%" height="100%" fill="#ffffff"/>',
             f'<text x="0" y="18" font-size="15" fill="#191919">{html.escape(title)}</text>']
    seen = []
    for prefix, label, colour in GROUPS + [("", *JDK)]:
        if (label, colour) not in seen:
            seen.append((label, colour))
    for i, (label, colour) in enumerate(seen):
        parts.append(f'<rect x="{i * 190}" y="26" width="10" height="10" rx="2" fill="{colour}"/>'
                     f'<text x="{i * 190 + 14}" y="35" fill="#666666">{label}</text>')
    for x, d, w, node in rects:
        label, colour = group(node["name"]) if d else ("", "#dddddd")
        y = height - 30 - (d + 1) * ROW
        share = 100.0 * node["n"] / root["n"]
        tip = html.escape(f'{node["name"]}: {node["n"]} samples, {share:.1f}%')
        parts.append(f'<g><title>{tip}</title><rect x="{x:.2f}" y="{y}" width="{max(w - 1, 0.5):.2f}" '
                     f'height="{ROW - 2}" rx="2" fill="{colour}"/>')
        short = node["name"].rsplit(".", 2)
        text = ".".join(short[-2:]) if len(short) > 1 else node["name"]
        chars = int((w - 6) / (FONT * 0.58))
        if chars >= 4:
            text = text if len(text) <= chars else text[:chars - 2] + ".."
            parts.append(f'<text x="{x + 3:.2f}" y="{y + ROW - 6}" fill="#191919">{html.escape(text)}</text>')
        parts.append('</g>')
    parts.append(f'<text x="0" y="{height - 8}" fill="#666666">{root["n"]} samples of the main thread; '
                 f'width is time, bottom is the caller</text></svg>')
    with open(path, "w") as f:
        f.write("\n".join(parts))


def table(counts, total):
    own = collections.Counter()
    groups = collections.Counter()
    for stack, n in counts.items():
        own[stack[-1]] += n
        caller = next((f for f in reversed(stack) if f.startswith("columnar.")), stack[-1])
        groups[group(caller)[0]] += n
    print(f"{total} samples, JDK time counted under its engine caller")
    for label, n in groups.most_common():
        print(f"  {100.0 * n / total:5.1f}%  {label}")
    print("hottest methods, own time:")
    for name, n in own.most_common(12):
        print(f"  {100.0 * n / total:5.1f}%  {name}")


def main():
    recording, out, title = sys.argv[1:4]
    counts = stacks(recording)
    root = tree(counts)
    svg(root, title, out)
    table(counts, root["n"])


if __name__ == "__main__":
    main()
