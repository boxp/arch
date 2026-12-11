"""BOXP-1179 段2: 素材正本（段1 で Neon 合格の parts-v15/m1）から psd2live のレイアウトを 1 回で作る。

v1〜v11r の差分の積み重ねは使わない。入力は部品 PNG の一式（原画 1536x2752 の座標に置いた全面 PNG）だけ。
画像素材はリポジトリに入れない（PARTS は vault 外の素材正本）。入力の sha256 は parts.sha256 と照合する。

出力: OUT/layout.json、OUT/<id>.png（部品の外接矩形で切り出し、画素は変えない）、OUT/counts.json
キャンバスは v11r と同じ 1143x2048（全身枠・家の座標系を揃える）。部品は原画の画素のまま置き、
1 キャンバス単位あたり約 1.344 画素の密度で持つ（縮小しない）。
"""
import hashlib
import json
import os
from pathlib import Path

import numpy as np
from PIL import Image

PARTS = Path(os.environ['PARTS'])
OUT = Path(os.environ['OUT'])
RIG = Path(__file__).resolve().parent
OUT.mkdir(parents=True, exist_ok=True)

SRC_W, SRC_H = 1536, 2752
CANVAS_W, CANVAS_H = 1143, 2048
SX, SY = CANVAS_W / SRC_W, CANVAS_H / SRC_H

# 入力の照合（部品の取り違え・書き換えを拒否する）
expected = {}
for line in (RIG / 'parts.sha256').read_text().splitlines():
    if line.strip():
        digest, name = line.split(None, 1)
        expected[name.strip()] = digest
for name, digest in expected.items():
    actual = hashlib.sha256((PARTS / name).read_bytes()).hexdigest()
    if actual != digest:
        raise SystemExit(f'SHA-256 mismatch: {name}')

PAD = 4  # 切り出しの余白（網目の外側の補間用）


def bleed(rgba, passes=PAD + 2):
    """透明画素の RGB を隣の不透明側の色で埋める（不透明度は変えない）。

    部品の透明画素には白などの色が残っており、テクスチャの双一次補間で縁ににじむと
    継ぎ目に白い線が出る。見え方（不透明度 × 色）は変わらない。
    """
    rgb = rgba[:, :, :3].astype(np.float64)
    known = rgba[:, :, 3] > 0
    for _ in range(passes):
        acc = np.zeros_like(rgb)
        cnt = np.zeros(known.shape)
        for dy, dx in ((-1, 0), (1, 0), (0, -1), (0, 1), (-1, -1), (-1, 1), (1, -1), (1, 1)):
            k = np.roll(np.roll(known, dy, 0), dx, 1)
            acc += np.roll(np.roll(rgb, dy, 0), dx, 1) * k[:, :, None]
            cnt += k
        grow = (~known) & (cnt > 0)
        rgb[grow] = acc[grow] / cnt[grow][:, None]
        known = known | grow
    out = rgba.copy()
    out[:, :, :3] = np.round(rgb).astype(np.uint8)
    out[:, :, :3][rgba[:, :, 3] > 0] = rgba[:, :, :3][rgba[:, :, 3] > 0]
    return out


SEAM = 3  # 継ぎ目の重なり（原画の画素）


def load(entry):
    files = entry.get('files') or [entry['file']]
    im = None
    for rel in files:  # files は奥から順に重ねて 1 枚にする（顔の肌など）
        if rel not in expected:
            raise SystemExit(f'{rel} is not listed in parts.sha256')
        part = Image.open(PARTS / rel).convert('RGBA')
        if part.size != (SRC_W, SRC_H):
            raise SystemExit(f'{rel}: expected {SRC_W}x{SRC_H}, got {part.size}')
        im = part if im is None else Image.alpha_composite(im, part)
    return np.array(im)


spec = json.loads((RIG / 'parts.json').read_text())
images = [load(entry) for entry in spec['layers']]

# 部品の切り口どうしが突き合わせ（重なり 0）だと、網目とテクスチャの補間で継ぎ目に背景が線状に透ける。
# 各部品を、中立で手前の部品が不透明に覆っている所へだけ SEAM 画素広げる（中立の見え方は変わらない）。
# 中立で見えない差分（開き口・閉じ線）は手前の覆いに数えない。
covered = np.zeros((SRC_H, SRC_W), bool)
seam_added = {}
for entry, a in reversed(list(zip(spec['layers'], images))):
    alpha = a[:, :, 3]
    if entry.get('neutral', True) is False:
        continue
    region = alpha > 0
    add = np.zeros_like(region)
    cur = alpha.astype(np.int32)
    for _ in range(SEAM):
        nb = np.zeros_like(cur)
        for dy, dx in ((-1, 0), (1, 0), (0, -1), (0, 1)):
            nb = np.maximum(nb, np.roll(np.roll(cur, dy, 0), dx, 1))
        step = (cur == 0) & (nb > 0) & covered
        cur[step] = nb[step]
        add |= step
    if add.any():
        filled = bleed(a, passes=SEAM + 1)
        a[add, :3] = filled[add, :3]
        a[add, 3] = cur[add].astype(np.uint8)
    seam_added[entry['id']] = int(add.sum())
    covered |= alpha == 255

layers = []
counts = {}
for entry, a in zip(spec['layers'], images):
    rel = entry['id']
    ys, xs = np.where(a[:, :, 3] > 0)
    if not len(xs):
        raise SystemExit(f'{rel} is empty')
    x0, x1 = max(0, int(xs.min()) - PAD), min(SRC_W, int(xs.max()) + 1 + PAD)
    y0, y1 = max(0, int(ys.min()) - PAD), min(SRC_H, int(ys.max()) + 1 + PAD)
    crop = Image.fromarray(bleed(a[y0:y1, x0:x1]))
    path = entry['id'] + '.png'
    crop.save(OUT / path)
    layer = {
        'id': entry['id'],
        'name': entry['id'],
        'image': {'path': path, 'width': x1 - x0, 'height': y1 - y0},
        'rect': {'left': x0 * SX, 'top': y0 * SY, 'width': (x1 - x0) * SX, 'height': (y1 - y0) * SY},
        'tags': entry['tags'],
    }
    for key in ('group', 'variant', 'opacity', 'visible'):
        if key in entry:
            layer[key] = entry[key]
    layers.append(layer)
    counts[entry['id']] = int(len(xs))

manifest = {
    'format': 'psd2live-layout',
    'version': 1,
    'name': spec['name'],
    'canvas': {'width': CANVAS_W, 'height': CANVAS_H},
    'layers': layers,
}
(OUT / 'layout.json').write_text(json.dumps(manifest, indent=2, ensure_ascii=False))
(OUT / 'counts.json').write_text(json.dumps({'pixels': counts, 'seam_added': seam_added}, indent=2))
print('layers', len(layers))
