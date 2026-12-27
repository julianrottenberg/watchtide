"""Writes the signs of well-known apps into the app, so that no other host is asked for them.

    python3 -I tools/app_signs.py <simple-icons-16.41.0.tgz> <Nod's source>

The package comes from https://registry.npmjs.org/simple-icons/-/simple-icons-16.41.0.tgz. The
coloured signs in COLOURED come from Nod's source. A line of the result is
`app<TAB>x y width height<TAB>paths`, a path is `aarrggbb d`, paths are separated by `|`.
"""
import base64
import hashlib
import json
import pathlib
import re
import sys
import tarfile
import xml.etree.ElementTree as ET

SHA512 = "29nOUWjDlGmcPn2IOPbYRsvDDPnQgtI3WHv2Fm/BD4eVe8rtdf+h07v4rAEco0B/jx9H3vsFjPbKZzrbzs/xbQ=="
RESULT = "app/src/main/res/raw/app_signs.txt"
COLOURED = {
    name: f"public/logos/{name}.svg"
    for name in ("gmail", "googlecalendar", "googledocs", "googledrive", "googlesheets", "n8n", "outlook", "slack")
} | {"qontext": "src/apps/qontext/io.n8n.nod/icon.svg"}

NUMBER = re.compile(r"[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")
ARGUMENTS = {"m": 2, "l": 2, "h": 1, "v": 1, "c": 6, "s": 4, "q": 4, "t": 2, "a": 7, "z": 0}


def spaced(d):
    """The same path with every number apart. SVG lets the two flags of an arc stick to what follows."""
    out, at, command, count = [], 0, None, 0
    while True:
        while at < len(d) and d[at] in " ,\t\r\n":
            at += 1
        if at >= len(d):
            break
        if d[at].isalpha():
            if command and ARGUMENTS[command.lower()] and count % ARGUMENTS[command.lower()]:
                raise ValueError(f"cut short: {d[:60]}")
            command, count = d[at], 0
            ARGUMENTS[command.lower()]
            out.append(command)
            at += 1
            continue
        if command is None or command in "zZ":
            raise ValueError(f"number without a command: {d[:60]}")
        if command in "aA" and count % 7 in (3, 4):
            if d[at] not in "01":
                raise ValueError(f"no flag: {d[at:at + 20]}")
            out.append(d[at])
            at += 1
        else:
            found = NUMBER.match(d, at)
            if not found:
                raise ValueError(f"no number: {d[at:at + 20]}")
            out.append(found.group())
            at = found.end()
        count += 1
    if command and ARGUMENTS[command.lower()] and count % ARGUMENTS[command.lower()]:
        raise ValueError(f"cut short: {d[:60]}")
    return " ".join(out)


def colour(value, opacity, gradients):
    if value.startswith("url(#"):
        value = gradients[value[5:-1]]
    value = value.lstrip("#").lower()
    if len(value) == 3:
        value = "".join(c * 2 for c in value)
    if not re.fullmatch("[0-9a-f]{6}", value):
        raise ValueError(f"unknown colour {value}")
    return f"{round(float(opacity) * 255):02x}{value}"


def shape(node, tag):
    if tag == "path":
        return node.get("d")
    if tag == "polygon":
        return "M" + node.get("points") + "Z"
    x, y, w, h, r = (float(node.get(key, 0)) for key in ("x", "y", "width", "height", "rx"))
    if not r:
        return f"M{x:g} {y:g}h{w:g}v{h:g}h{-w:g}z"
    a, b = w - 2 * r, h - 2 * r
    arc = f"a{r:g} {r:g} 0 0 1"
    return f"M{x + r:g} {y:g}h{a:g}{arc} {r:g} {r:g}v{b:g}{arc} {-r:g} {r:g}h{-a:g}{arc} {-r:g} {-r:g}v{-b:g}{arc} {r:g} {-r:g}z"


def drawing(text, only=None):
    root = ET.fromstring(text)
    gradients, paths = {}, []
    for node in root.iter():
        if node.tag.endswith("linearGradient"):
            stops = [stop.get("stop-color", "#000") for stop in node]
            gradients[node.get("id")] = stops[len(stops) // 2]

    def walk(node):
        tag = node.tag.rpartition("}")[2]
        if tag in ("defs", "title"):
            return
        if tag in ("path", "polygon", "rect"):
            fill = only or node.get("fill", "#000")
            if fill != "none":
                paths.append(f"{colour(fill, node.get('opacity', 1), gradients)} {spaced(shape(node, tag))}")
        elif tag not in ("svg", "g"):
            raise ValueError(f"unknown element {tag}")
        if node.get("transform") or "evenodd" in (node.get("fill-rule"), node.get("clip-rule")):
            raise ValueError("a transform or a fill rule this script does not know")
        for child in node:
            walk(child)

    walk(root)
    return root.get("viewBox") + "\t" + "|".join(paths)


def main(package, nod):
    raw = pathlib.Path(package).read_bytes()
    if base64.b64encode(hashlib.sha512(raw).digest()).decode() != SHA512:
        sys.exit("This is not the expected simple-icons package.")
    here = pathlib.Path(__file__).resolve().parent
    wanted = dict(line.split() for line in (here / "app_signs.txt").read_text().splitlines() if not line.startswith("#"))
    signs = {}
    with tarfile.open(package) as tar:
        icons = json.load(tar.extractfile("package/data/simple-icons.json"))
        colours = {icon["slug"]: icon["hex"] for icon in icons}
        for app, icon in wanted.items():
            signs[app] = drawing(tar.extractfile(f"package/icons/{icon}.svg").read(), only="#" + colours[icon])
    for app, path in COLOURED.items():
        signs[app] = drawing((pathlib.Path(nod) / path).read_text())
    (here.parent / RESULT).write_text("".join(f"{app}\t{sign}\n" for app, sign in sorted(signs.items())))
    print(len(signs), "signs")


if __name__ == "__main__":
    main(*sys.argv[1:])
