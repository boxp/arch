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


def spread(rgb, known, region, limit=400):
    """region の中で known でない画素を、隣の known の色の平均で 1 画素ずつ塗り伸ばす。"""
    rgb = rgb.astype(np.float64)
    known = known.copy()
    for _ in range(limit):
        todo = region & ~known
        if not todo.any():
            break
        acc = np.zeros_like(rgb)
        cnt = np.zeros(known.shape)
        for dy, dx in ((-1, 0), (1, 0), (0, -1), (0, 1)):
            k = np.roll(np.roll(known, dy, 0), dx, 1)
            acc += np.roll(np.roll(rgb, dy, 0), dx, 1) * k[:, :, None]
            cnt += k
        grow = todo & (cnt > 0)
        if not grow.any():
            break
        rgb[grow] = acc[grow] / cnt[grow][:, None]
        known |= grow
    return np.round(rgb).astype(np.uint8), known


SEAM = 3  # 継ぎ目の重なり（原画の画素）
# 腕の関節の奥側の部品（上腕・手）は、手前の前腕の下へ SEAM_JOINT 画素広げる（BOXP-1202 M3）。
# 上腕と前腕は L 字の突き合わせで、腕を回すと継ぎ目が V 字の細い割れとして透けた（draft14、肩 45° で確認）。
SEAM_JOINT = int(os.environ.get('SEAM_JOINT', '12'))
JOINT_BACK = ('armL-upper', 'armR-upper', 'armL-hand-', 'armR-hand-')


def load(entry):
    if 'derive' in entry:  # レイアウトで作る層（上腕の埋めなど）。中身は後の処理で作る
        return np.zeros((SRC_H, SRC_W, 4), np.uint8)
    files = entry.get('files') or [entry['file']]
    im = None
    for rel in files:  # files は奥から順に重ねて 1 枚にする（顔の肌など）
        if rel not in expected:
            raise SystemExit(f'{rel} is not listed in parts.sha256')
        part = Image.open(PARTS / rel).convert('RGBA')
        if part.size != (SRC_W, SRC_H):
            raise SystemExit(f'{rel}: expected {SRC_W}x{SRC_H}, got {part.size}')
        im = part if im is None else Image.alpha_composite(im, part)
    a = np.array(im)
    rep = entry.get('replace')
    if rep:  # 手の形: 段1 の差分の handBox [x, y, w, h] の中だけを差し替える（段1 の hands-v11 と同じ組み方）
        if rep['file'] not in expected:
            raise SystemExit(f"{rep['file']} is not listed in parts.sha256")
        d = np.array(Image.open(PARTS / rep['file']).convert('RGBA'))
        x, y, w, h = rep['box']
        a[y:y + h, x:x + w] = d[y:y + h, x:x + w]
    return a


spec = json.loads((RIG / 'parts.json').read_text())
images = [load(entry) for entry in spec['layers']]

# 顔の肌の外側を髪にする: face（head-base 由来）は髪の下の頭全体（耳のふくらみ・頭頂・桜の花の下）まで
# 肌で埋まっており、頭を回すと髪や髪飾りの外へ肌色・暗い塊が出る。中立で手前の髪・髪飾りが不透明（255）に
# 覆い、かつ見えている顔（目・口・眉・頬など顔の細部の下を含む）から FACE_KEEP 画素より遠い所の face を、
# 中立で髪が一番手前に見えている画素の色（髪飾りの下はまわりの髪からの塗り伸ばし）で置き換える。
# 中立の見え方は変わらない（置き換えるのは手前が不透明な画素だけ）。
FACE_KEEP = int(os.environ.get('FACE_KEEP', '6'))
face_cut = face_unfilled = 0
ids = [entry['id'] for entry in spec['layers']]
if 'face' in ids:
    fi = ids.index('face')
    cover = np.zeros((SRC_H, SRC_W), bool)  # 手前の髪・髪飾りが不透明
    hair_top = np.zeros((SRC_H, SRC_W), bool)  # 一番手前の不透明な層が髪
    hair_rgb = np.zeros((SRC_H, SRC_W, 3), np.float64)
    decided = np.zeros((SRC_H, SRC_W), bool)
    for entry, a in reversed(list(zip(spec['layers'], images))[fi + 1:]):
        if entry.get('neutral', True) is False:
            continue
        opaque = a[:, :, 3] == 255
        tags = set(entry['tags'])
        if {'hair', 'headwear'} & tags:
            cover |= opaque
        if 'hair' in tags:
            take = opaque & ~decided
            hair_top |= take
            hair_rgb[take] = a[take, :3]
        decided |= opaque
    fa = images[fi][:, :, 3] > 0
    core = fa & ~cover  # 見えている顔と顔の細部の下
    near = core.copy()
    for _ in range(FACE_KEEP):
        grown = near.copy()
        for dy, dx in ((-1, 0), (1, 0), (0, -1), (0, 1)):
            grown |= np.roll(np.roll(near, dy, 0), dx, 1)
        near = grown
    cut = fa & cover & ~near
    known = cut & hair_top
    rgb, known = spread(np.where(known[:, :, None], hair_rgb, 0.0), known, cut)
    face_img = images[fi]
    face_img[cut & known, :3] = rgb[cut & known]
    face_img[cut & known, 3] = 255
    face_img[cut & ~known, 3] = 0
    face_cut = int(cut.sum())
    face_unfilled = int((cut & ~known).sum())

# 顔の後ろの首: 首の部品は、顔に覆われた所があごの下の茶色い影の色で縦に伸ばしてあり、頭を回すと
# あごの下に茶色の縞の帯が出る。中立で face が不透明（255）に覆う首の画素を、列ごとに「見えている首の
# 上端から NECK_SAMPLE 画素下」の色（首の本体の色）で塗り直す。中立の見え方は変わらない。
NECK_SAMPLE = int(os.environ.get('NECK_SAMPLE', '14'))
neck_recolored = 0
if 'face' in ids:
    fi = ids.index('face')
    face_opaque = images[fi][:, :, 3] == 255
    necks = [a for entry, a in zip(spec['layers'][:fi], images[:fi]) if 'neck' in entry['tags']]
    if necks:
        # 見えている首（首の部品を重ねた色）
        neck_rgb = np.zeros((SRC_H, SRC_W, 3), np.uint8)
        neck_any = np.zeros((SRC_H, SRC_W), bool)
        for a in necks:
            m = a[:, :, 3] == 255
            neck_rgb[m] = a[m, :3]
            neck_any |= m
        visible = neck_any & ~face_opaque
        for a in necks:
            hidden = (a[:, :, 3] > 0) & face_opaque
            for x in np.where(hidden.any(axis=0))[0]:
                vis = np.where(visible[:, x])[0]
                if not len(vis):
                    continue
                top = int(vis.min())
                sy = int(vis[min(NECK_SAMPLE, len(vis) - 1)])
                rows = np.where(hidden[:, x])[0]
                rows = rows[rows < top]
                a[rows, x, :3] = neck_rgb[sy, x]
                neck_recolored += len(rows)

# 顔の後ろの髪の下地（*-under の髪で face より奥のもの）: 顔に覆われた所に、あごの影や肌の色が
# 残っていて、頭を回すとあごの横に赤茶の塊が出る。中立で face が不透明に覆う画素を、同じ部品の
# 覆われていない画素（髪）から塗り伸ばした色にする。中立の見え方は変わらない。
hair_under_recolored = 0
if 'face' in ids:
    fi = ids.index('face')
    face_opaque = images[fi][:, :, 3] == 255
    for entry, a in zip(spec['layers'][:fi], images[:fi]):
        if 'hair' not in entry['tags'] or not entry['id'].endswith('-under'):
            continue
        present = a[:, :, 3] > 0
        hidden = present & face_opaque
        rgb_i = a[:, :, :3].astype(np.int32)
        # 種は髪の色だけ（あごの縁の半透明に残る赤茶・肌の色から塗り伸ばさない）
        seeds = present & ~face_opaque & (a[:, :, 3] == 255) & (rgb_i[:, :, 0] <= rgb_i[:, :, 2] + 4)
        if not hidden.any() or not seeds.any():
            continue
        rgb, known = spread(np.where(seeds[:, :, None], a[:, :, :3], 0), seeds, hidden, limit=600)
        a[hidden & known, :3] = rgb[hidden & known]
        hair_under_recolored += int((hidden & known).sum())

# あごの下の帯（draft13、BOXP-1202 M5）: 顔の後ろの髪の下地（head-under など）があごの線のすぐ上まで髪色で敷いてあり、
# 頭を上に向けると顔だけが持ち上がって、あごの下に髪色の黒い帯とあごの線が出た。中立で face が不透明に覆い、
# 首の部品がある画素のうち、列ごとの face の下端から JAW_CUT 画素以内の下地を透明にして、首（neck・neck-under3）が見えるようにする。
# 中立の見え方は変わらない（face が覆う画素だけ）。
JAW_CUT = int(os.environ.get('JAW_CUT', '28'))
jaw_cut = 0
if 'face' in ids and JAW_CUT:
    fi = ids.index('face')
    face_opaque = images[fi][:, :, 3] == 255
    neck_any = np.zeros((SRC_H, SRC_W), bool)
    for entry, a in zip(spec['layers'][:fi], images[:fi]):
        if 'neck' in entry['tags']:
            neck_any |= a[:, :, 3] > 0
    ys = np.arange(SRC_H)[:, None]
    has_face = face_opaque.any(axis=0)
    bottom = np.where(has_face, SRC_H - 1 - np.argmax(face_opaque[::-1], axis=0), -1)
    band = face_opaque & neck_any & (ys > bottom[None, :] - JAW_CUT)
    for entry, a in zip(spec['layers'][:fi], images[:fi]):
        if 'hair' not in entry['tags'] or not entry['id'].endswith('-under'):
            continue
        m = band & (a[:, :, 3] > 0)
        a[m, 3] = 0
        jaw_cut += int(m.sum())


# あごの線（draft13、M5）: 原画のあごの下の線と影（赤茶）は首の部品の上端に入っており、頭を回す・上に向けると顔だけが動いて、
# 首の上にあごの線が取り残された。列ごとの face の下端から JAW_LINE 画素以内の首の画素で赤み（R − G > 8。首の本体は 4 前後）のものを face へ移し
# （中立で首の上に描かれていたのと同じ色・不透明度。face の画素が透明の所だけ）、首の側はその列の首の本体の色にする。中立の見え方は変わらない。
JAW_LINE = int(os.environ.get('JAW_LINE', '7'))
jaw_line = 0
if 'face' in ids and JAW_LINE:
    fi = ids.index('face')
    face_img = images[fi]
    face_opaque = face_img[:, :, 3] == 255
    ys = np.arange(SRC_H)[:, None]
    has_face = face_opaque.any(axis=0)
    bottom = np.where(has_face, SRC_H - 1 - np.argmax(face_opaque[::-1], axis=0), -10 ** 6)
    zone = (ys > bottom[None, :]) & (ys <= bottom[None, :] + JAW_LINE) & (face_img[:, :, 3] == 0)
    for entry, a in zip(spec['layers'][:fi], images[:fi]):
        if 'neck' not in entry['tags']:
            continue
        rgb_i = a[:, :, :3].astype(np.int32)
        warm = zone & (a[:, :, 3] > 0) & (rgb_i[:, :, 0] - rgb_i[:, :, 1] > 8)
        if not warm.any():
            continue
        face_img[warm] = a[warm]
        zone &= ~warm
        body = (a[:, :, 3] == 255) & (rgb_i[:, :, 0] - rgb_i[:, :, 1] <= 6)
        for x in np.where(warm.any(axis=0))[0]:
            rows = np.where(warm[:, x])[0]
            below = np.where(body[rows.max() + 1:, x])[0]
            if len(below):
                a[rows, x, :3] = a[rows.max() + 1 + below[min(3, len(below) - 1)], x, :3]
                a[rows, x, 3] = 255
        jaw_line += int(warm.sum())


def grow4(m, r=1):
    g = m.copy()
    for _ in range(r):
        h = g.copy()
        for dy, dx in ((-1, 0), (1, 0), (0, -1), (0, 1)):
            h |= np.roll(np.roll(g, dy, 0), dx, 1)
        g = h
    return g


# 頭の後ろのつなぎ（hair-bridge）: 頭と一緒に回る層（head-under〜桜の髪飾り）の下端は y≈552 の水平な切り口で、
# 首・胴は頭の傾き（ParamAngleZ）で回らず、後ろ髪は Back Hair Follow で一部だけ回る。傾けるとあごの横・三つ編みの付け根の外・
# 首の脇に、どの層も無い所ができて背景が透ける（draft5 から）。いちばん奥（描画順の先頭、体の変形器 = 回らない）に、
# 頭の層の BRIDGE_NEAR 画素以内・y が BRIDGE_Y0〜BRIDGE_Y1（原画 px）・中立で手前が不透明に覆う所（縁から BRIDGE_ERODE 画素内側）を
# 埋めた層を置く。色は中立で頭以外の層（首・胴・後ろ髪）が一番手前に見えている画素の色を種にして塗り伸ばす
# （首の脇は首の色、髪の後ろは髪の色）。中立の見え方は変わらない（不透明に覆われた画素だけ）。
BRIDGE_Y0 = int(os.environ.get('BRIDGE_Y0', '420'))
BRIDGE_Y1 = int(os.environ.get('BRIDGE_Y1', '700'))
BRIDGE_NEAR = int(os.environ.get('BRIDGE_NEAR', '60'))
BRIDGE_ERODE = int(os.environ.get('BRIDGE_ERODE', '24'))
BRIDGE_GAP = int(os.environ.get('BRIDGE_GAP', '6'))  # 中立で背景が見える内側のすき間から離す画素
BRIDGE_WARM = int(os.environ.get('BRIDGE_WARM', '4'))  # 種にする色の条件 R <= B + これ（あごの影の赤茶を外す）
bridge_px = 0
for bi, entry in enumerate(spec['layers']):
    if entry.get('derive') != 'head-bridge':
        continue
    h0, h1 = ids.index('head-under'), ids.index('sakura-flower')
    head_m = np.zeros((SRC_H, SRC_W), bool)
    for j, (e2, b) in enumerate(zip(spec['layers'], images)):
        if h0 <= j <= h1 and e2['id'] != 'braid-under' and e2.get('neutral', True) is not False:
            head_m |= b[:, :, 3] > 0
    front = np.zeros((SRC_H, SRC_W), bool)
    seed_m = np.zeros((SRC_H, SRC_W), bool)
    seed_rgb = np.zeros((SRC_H, SRC_W, 3), np.float64)
    decided = np.zeros((SRC_H, SRC_W), bool)
    for j in range(len(images) - 1, bi, -1):
        e2, b = spec['layers'][j], images[j]
        if e2.get('neutral', True) is False:
            continue
        opaque = b[:, :, 3] == 255
        front |= opaque
        if not (h0 <= j <= h1) and 'arm' not in e2['tags'] and 'braid' != e2.get('role'):
            # あごの下の影（首の上端の赤茶）は種にしない: 傾けるとあご下〜首の脇に赤茶の四角として出る（draft8）。
            # 首・胴・髪の本体は紺〜紫で R <= B + BRIDGE_WARM。赤茶の所は周りの紺・髪の色から塗り伸ばされる。
            bi_rgb = b[:, :, :3].astype(np.int32)
            take = opaque & ~decided & (bi_rgb[:, :, 0] <= bi_rgb[:, :, 2] + BRIDGE_WARM)
            seed_m |= take
            seed_rgb[take] = b[take, :3]
        decided |= opaque
    yy = np.arange(SRC_H)[:, None]
    rows = (yy >= BRIDGE_Y0) & (yy < BRIDGE_Y1)
    # 外周 = 画像の端からつながる不透明でない所（中立で背景が見える細いすき間は外周に数えない）
    outside = np.zeros_like(front)
    outside[0, :] = outside[-1, :] = outside[:, 0] = outside[:, -1] = True
    outside &= ~front
    while True:
        nxt = grow4(outside, 8) & ~front
        if (nxt == outside).all():
            break
        outside = nxt
    inner = ~grow4(outside, BRIDGE_ERODE) & ~grow4(~front, BRIDGE_GAP)
    region = inner & rows & grow4(head_m & rows, BRIDGE_NEAR)
    seeds = seed_m & region
    rgb, known = spread(np.where(seeds[:, :, None], seed_rgb, 0.0), seeds, region, limit=600)
    a = images[bi]
    a[region & known, :3] = rgb[region & known]
    a[region & known, 3] = 255
    bridge_px = int((region & known).sum())

# 後ろ髪の奥の埋め（hair-backfill、BOXP-1202 M5・M4）: 頭の傾き・体の回転で後ろ髪の房（鎖ごとに揺れる）どうし・房と肩鎧や腕の間が
# 開き、中立で髪だった所に背景が透ける。体の変形器（回らない・首より下）に付く一番奥の層として、y が BACKFILL_Y0（原画 px）より下で
# 中立の一番手前の不透明な層が後ろ髪（tags に hair、三つ編みを除く）の画素を、髪の色を半径 BACKFILL_BLUR でぼかした色で埋める
# （房の筋をそのまま写すと、ずれたとき二重の筋に見える）。外周から BACKFILL_ERODE 画素・中立の内側のすき間から BRIDGE_GAP 画素は
# 空ける（髪が内側へ振れたとき、外形の外に取り残された髪として出ないように）。中立の見え方は変わらない（手前が不透明な所だけ）。
# hair-bridge（首の変形器）をここまで広げる案は、傾きで首を中心に回って体の下まで残像が出たので使わない（draft14a）。
BACKFILL_Y0 = int(os.environ.get('BACKFILL_Y0', '560'))
BACKFILL_ERODE = int(os.environ.get('BACKFILL_ERODE', '24'))
BACKFILL_BLUR = int(os.environ.get('BACKFILL_BLUR', '6'))
# 体・腕などの髪でない手前の部品の縁から BACKFILL_NEAR 画素以内の髪だけ埋める（穴は髪が体・腕から離れる側で開く。外側の縁に
# 置くと髪が内側へ寄ったとき外形の外に残る: draft14d で ±30° 約 1.6 万画素）。0 で制限なし。
BACKFILL_NEAR = int(os.environ.get('BACKFILL_NEAR', '40'))
backfill_px = 0
for bfi, entry in enumerate(spec['layers']):
    if entry.get('derive') != 'back-fill':
        continue
    top_hair = np.zeros((SRC_H, SRC_W), bool)
    top_other = np.zeros((SRC_H, SRC_W), bool)
    front = np.zeros((SRC_H, SRC_W), bool)
    rgb_h = np.zeros((SRC_H, SRC_W, 3), np.float64)
    decided = np.zeros((SRC_H, SRC_W), bool)
    for j in range(len(images) - 1, bfi, -1):
        e2, b = spec['layers'][j], images[j]
        if e2.get('neutral', True) is False:
            continue
        opaque = b[:, :, 3] == 255
        take = opaque & ~decided
        if 'hair' in e2['tags'] and e2.get('role') != 'braid' and not e2['id'].startswith('braid'):
            top_hair |= take
            rgb_h[take] = b[take, :3]
        elif 'hair' not in e2['tags'] and 'face' not in e2['tags']:
            top_other |= take
        front |= opaque
        decided |= opaque
    outside = np.zeros_like(front)
    outside[0, :] = outside[-1, :] = outside[:, 0] = outside[:, -1] = True
    outside &= ~front
    while True:
        nxt = grow4(outside, 8) & ~front
        if (nxt == outside).all():
            break
        outside = nxt
    yy = np.arange(SRC_H)[:, None]
    region = top_hair & (yy >= BACKFILL_Y0) & ~grow4(outside, BACKFILL_ERODE) & ~grow4(~front, BRIDGE_GAP)
    if BACKFILL_NEAR:
        region &= grow4(top_other & (yy >= BACKFILL_Y0 - BACKFILL_NEAR), BACKFILL_NEAR)
    # ぼかし（髪の画素だけの平均。箱フィルタを縦横に分けて）
    acc = np.where(top_hair[:, :, None], rgb_h, 0.0)
    cnt = top_hair.astype(np.float64)
    for axis in (0, 1):
        a2, c2 = np.zeros_like(acc), np.zeros_like(cnt)
        for d in range(-BACKFILL_BLUR, BACKFILL_BLUR + 1):
            a2 += np.roll(acc, d, axis)
            c2 += np.roll(cnt, d, axis)
        acc, cnt = a2, c2
    col = acc / np.maximum(cnt, 1)[:, :, None]
    out = np.zeros((SRC_H, SRC_W, 4), np.uint8)
    out[region, :3] = np.clip(np.round(col[region]), 0, 255).astype(np.uint8)
    out[region, 3] = 255
    images[bfi] = out
    backfill_px = int(region.sum())

# 上腕の隠れた部分（広袖の下のカプセル）: 段1 では中立で見えないので縁が 2 値の不透明度で、画面左の腕は縁が点線、
# 画面右の腕は下端（肘の上）が二股に切れている（切れ込みは中立で袖の内側が見えている所なので、上腕には足せない）。
# 肩を 75 度より上げると広袖の下から出て、ギザギザの棒・二股に見える。
# (1) 埋め: 同じ腕の上腕の部品を合わせた形を半径 ARM_CLOSE 画素で閉じ（中の穴も埋める）、増えた所を別の層 arm*-upper-fill にする
#     （色は中立で覆われた上腕の画素から塗り伸ばし）。中立では不透明度 0 で、肩を上げると出す（build.py）。
# (2) 縁: 閉じた形の外周から ARM_LINE 画素を主線の色に塗り、外側 1 画素と縁の 1 画素を半透明にしてなめらかにする。
#     上腕の部品では中立で手前の部品が不透明（255）に覆う画素だけを変える（中立の見え方は変わらない）。
#     主線の色は同じ部品の中立で見えている暗い画素（明るさ 60 未満）の中央値。
ARM_LINE = int(os.environ.get('ARM_LINE', '2'))
ARM_CLOSE = int(os.environ.get('ARM_CLOSE', '16'))
arm_edge = {}


for side in sorted({e['id'].split('-')[0] for e in spec['layers'] if 'arm' in e['tags'] and '-upper' in e['id']}):
    members = [i for i, e in enumerate(spec['layers']) if e['id'].startswith(side + '-upper')]
    solid = [i for i in members if spec['layers'][i].get('neutral', True) is not False]
    union = np.zeros((SRC_H, SRC_W), bool)
    for i in solid:
        union |= images[i][:, :, 3] > 0
    front = np.zeros((SRC_H, SRC_W), bool)  # 上腕より手前で中立に不透明な部品
    for e2, b in list(zip(spec['layers'], images))[min(members) + 1:]:
        if e2.get('neutral', True) is not False and not e2['id'].startswith(side + '-upper'):
            front |= b[:, :, 3] == 255
    closed = ~grow4(~grow4(union, ARM_CLOSE), ARM_CLOSE)
    # 閉じた形の中に残った穴（外周につながらない透明）も埋める
    ys, xs = np.where(closed)
    y0, y1, x0, x1 = ys.min() - 1, ys.max() + 2, xs.min() - 1, xs.max() + 2
    sub = closed[y0:y1, x0:x1]
    reach = np.zeros_like(sub)
    reach[0, :] = reach[-1, :] = True
    reach[:, 0] = reach[:, -1] = True
    reach &= ~sub
    while True:
        nxt = grow4(reach) & ~sub
        nxt[0, :] |= ~sub[0, :]
        if (nxt == reach).all():
            break
        reach = nxt
    closed[y0:y1, x0:x1] = ~reach
    fill_ids = [i for i in members if spec['layers'][i].get('derive') == 'upper-fill']
    if fill_ids:
        rgb_u = np.zeros((SRC_H, SRC_W, 3), np.uint8)
        for i in solid:
            m = images[i][:, :, 3] == 255
            rgb_u[m] = images[i][m, :3]
        seeds = union & front
        add = closed & ~union
        rgb, known = spread(np.where(seeds[:, :, None], rgb_u, 0), seeds, add | seeds, limit=600)
        f = images[fill_ids[0]]
        f[add & known, :3] = rgb[add & known]
        f[add & known, 3] = 255
    else:
        closed = union
    depth = np.zeros((SRC_H, SRC_W), np.int32)  # 閉じた形の縁からの深さ（1 = 縁の画素）
    inner = closed.copy()
    for d in range(1, ARM_LINE + 2):
        eroded = inner & ~grow4(~inner)
        depth[inner & ~eroded] = d
        inner = eroded
    outside = ~closed & grow4(closed)
    for i in members:
        entry, a = spec['layers'][i], images[i]
        m = a[:, :, 3] > 0
        may = np.ones_like(m) if i in fill_ids else front  # 上腕の部品は中立で覆われた画素だけ
        lum = a[:, :, :3].astype(np.float64) @ np.array([.299, .587, .114])
        dark = m & ~front & (lum < 60) & (i not in fill_ids)
        line = np.median(a[dark, :3], axis=0) if dark.sum() >= 20 else np.array([28, 24, 38])
        band = m & may & (depth >= 1) & (depth <= ARM_LINE)
        soft = m & may & (depth == ARM_LINE + 1)
        edge1 = m & may & (depth == 1)
        out1 = outside & may & grow4(m) & ~union
        if i in fill_ids:
            out1 &= ~union
        else:
            out1 &= ~(closed & ~union)  # 埋めの層が引く所は上腕の部品では引かない
        a[band, :3] = line.astype(np.uint8)
        a[soft, :3] = np.round((a[soft, :3].astype(np.float64) + line) / 2).astype(np.uint8)
        a[edge1, 3] = np.minimum(a[edge1, 3], 200)
        a[out1, :3] = line.astype(np.uint8)
        a[out1, 3] = np.maximum(a[out1, 3], 70)
        arm_edge[entry['id']] = {'line': [int(v) for v in line], 'band': int(band.sum()), 'outside': int(out1.sum()),
                                 'pixels': int((a[:, :, 3] > 0).sum())}

# 強い頬染め（照れ、ParamCheek）: 段1 の cheek-blush は頬の箱の中を肌ごと不透明に持つ（中立の濃さ。下の face は頬染めを
# 抜いた肌の補間）。自動リグの頬（expression.cheek）は層に桃色の乗算色を掛けるので箱がそのまま桃色の四角に見える。
# そこで「cheek-blush と下の face の差」を頬染めの量とし、その差を CHEEK_GAIN 倍だけ足す半透明の層を作る
# （形は原画の頬染めのまま、箱の縁は差が 0 なので出ない）。中立では出さない（build.py で ParamCheek 0→1 に不透明度 0→1）。
CHEEK_GAIN = float(os.environ.get('CHEEK_GAIN', '1.0'))
CHEEK_ALPHA = float(os.environ.get('CHEEK_ALPHA', '0.75'))
cheek_strong = {}
if 'cheek-blush-strong' in ids:
    ci, fi2, si = ids.index('cheek-blush'), ids.index('face'), ids.index('cheek-blush-strong')
    cb, fc = images[ci].astype(np.float64), images[fi2].astype(np.float64)
    m = (images[ci][:, :, 3] == 255) & (images[fi2][:, :, 3] == 255)
    diff = cb[:, :, :3] - fc[:, :, :3]  # 頬染めは G・B が下がる
    amount = np.clip(-(diff[:, :, 1] + diff[:, :, 2]) / 2, 0, None) * m
    ref = np.percentile(amount[m & (amount > 0)], 98) if (amount > 0).any() else 1.0
    a = np.clip(amount / max(ref, 1e-6), 0, 1) * CHEEK_ALPHA
    want = cb[:, :, :3] + CHEEK_GAIN * diff  # 目標 = 中立 + 差 × GAIN
    color = np.where(a[:, :, None] > 1e-3, cb[:, :, :3] + (want - cb[:, :, :3]) / np.maximum(a, 1e-3)[:, :, None], cb[:, :, :3])
    out = np.zeros((SRC_H, SRC_W, 4), np.uint8)
    out[:, :, :3] = np.clip(np.round(color), 0, 255).astype(np.uint8)
    out[:, :, 3] = np.round(a * 255).astype(np.uint8)
    out[out[:, :, 3] == 0] = 0
    images[si] = out
    cheek_strong = {'pixels': int((out[:, :, 3] > 0).sum()), 'ref': float(ref), 'alpha_max': int(out[:, :, 3].max()),
                    'gain': CHEEK_GAIN}

# 関節の継ぎ目の円板（BOXP-1202 M3）: 肘・手首は上腕と前腕・前腕と手を別々に回すので、曲げると関節の外側に背景が
# V 字に透ける。関節の回転の中心に、関係する部品の形の内側に収まる半径の円板（色は関節のまわりの部品の中立の画素の中央値、
# 縁は主線の色）を置き、奥の部品として描く（parts.json で上腕・手より奥の位置、build.py で曲げたときだけ不透明度 1）。
# 円板は回しても形が変わらないので、どちらの部品と一緒に動いても継ぎ目の奥を埋める。
joint_cap = {}
for ci, entry in enumerate(spec['layers']):
    if entry.get('derive') != 'joint-cap':
        continue
    jx, jy = entry['joint']
    union = np.zeros((SRC_H, SRC_W), bool)
    for pid in entry['from']:
        union |= images[ids.index(pid)][:, :, 3] > 0
    yy, xx = np.mgrid[0:SRC_H, 0:SRC_W]
    dist = np.hypot(xx - jx, yy - jy)
    outside = ~union & (dist < 400)
    radius = float(dist[outside].min()) if outside.any() else 40.0
    radius = max(8.0, min(radius * entry.get('scale', 1.0), entry.get('max_radius', 60)))
    near = union & (dist < radius + 30)
    rgb = np.zeros((SRC_H, SRC_W, 3), np.uint8)
    for pid in entry['color_from']:
        b = images[ids.index(pid)]
        m = b[:, :, 3] == 255
        rgb[m] = b[m, :3]
    lum = rgb.astype(np.float64) @ np.array([.299, .587, .114])
    body = near & (lum >= 40) & rgb.any(axis=2)
    dark = near & (lum < 40) & rgb.any(axis=2)
    fill = np.median(rgb[body], axis=0) if body.sum() >= 20 else np.array([40, 36, 56])
    line = np.median(rgb[dark], axis=0) if dark.sum() >= 20 else np.array([28, 24, 38])
    out = np.zeros((SRC_H, SRC_W, 4), np.uint8)
    disc = dist <= radius
    out[disc, :3] = fill.astype(np.uint8)
    ring = disc & (dist > radius - 2)
    out[ring, :3] = line.astype(np.uint8)
    out[disc, 3] = 255
    aa = (dist > radius) & (dist <= radius + 1)
    out[aa, :3] = line.astype(np.uint8)
    out[aa, 3] = 110
    images[ci] = out
    joint_cap[entry['id']] = {'radius': round(radius, 1), 'fill': [int(v) for v in fill], 'line': [int(v) for v in line]}

# 前腕の縁のとげ（BOXP-1202 の材料で腕を上げたとき）: 段1 の前腕の部品の外側の縁に、後ろを通る髪の色（青みの灰、
# 例 75,85,115）の細い三角が不透明のまま付いていて、腕と一緒に動いてとげに見えた。前腕の主線（ほぼ黒）・紫・金とは色で分かれる。
# 髪の色の画素のつながりのうち、部品の外（透明）に接し THORN_MAX 画素以下のものを外す（外した所は中立では後ろの髪の下地が見える）。
# 大きい塊（画面左の前腕の金の V の内側の暗い裏地、約 1,500 画素）と、上端の切り口（y が部品の上から THORN_TOP 画素以内）は残す。
THORN_MAX = int(os.environ.get('THORN_MAX', '400'))
THORN_TOP = 20
thorn_removed = {}
for entry, a in zip(spec['layers'], images):
    if not (THORN_MAX and entry['id'] in ('armL-forearm', 'armR-forearm')):
        continue
    ys, xs = np.where(a[:, :, 3] > 0)
    y0, y1, x0, x1 = ys.min(), ys.max() + 1, xs.min(), xs.max() + 1
    sub = a[y0:y1, x0:x1].astype(np.int32)
    r, g, b, al = sub[:, :, 0], sub[:, :, 1], sub[:, :, 2], sub[:, :, 3]
    hairish = (al > 0) & (r >= 30) & (r <= 115) & (g >= 30) & (g <= 120) & (b >= 55) & (b <= 160) & (np.abs(r - g) <= 16) & (b - r >= 15)
    h, w = hairish.shape
    seen = np.zeros_like(hairish)
    cut = np.zeros_like(hairish)
    for sy, sx in zip(*np.where(hairish)):
        if seen[sy, sx]:
            continue
        stack, comp, ext = [(sy, sx)], [], False
        seen[sy, sx] = True
        while stack:
            y, x = stack.pop()
            comp.append((y, x))
            for ny, nx in ((y - 1, x), (y + 1, x), (y, x - 1), (y, x + 1)):
                if not (0 <= ny < h and 0 <= nx < w) or al[ny, nx] == 0:
                    ext = True
                    continue
                if hairish[ny, nx] and not seen[ny, nx]:
                    seen[ny, nx] = True
                    stack.append((ny, nx))
        cy = sum(y for y, _ in comp) / len(comp)
        if ext and len(comp) <= THORN_MAX and cy >= THORN_TOP:
            for y, x in comp:
                cut[y, x] = True
    a[y0:y1, x0:x1][cut] = 0
    thorn_removed[entry['id']] = int(cut.sum())

# 部品の切り口どうしが突き合わせ（重なり 0）だと、網目とテクスチャの補間で継ぎ目に背景が線状に透ける。
# 各部品を、中立で手前の部品が不透明に覆っている所へだけ SEAM 画素広げる（中立の見え方は変わらない）。
# 中立で見えない差分（開き口・閉じ線）は手前の覆いに数えない。
covered = np.zeros((SRC_H, SRC_W), bool)
joint_edge_px = {}
seam_added = {}
for entry, a in reversed(list(zip(spec['layers'], images))):
    alpha = a[:, :, 3]
    # 中立で見えない差分は手前の覆いに数えない。手の形（replace）は開きの手と同じく前腕の下へ広げる。
    if entry.get('neutral', True) is False and 'replace' not in entry:
        continue
    region = alpha > 0
    add = np.zeros_like(region)
    cur = alpha.astype(np.int32)
    joint = entry['id'].startswith(JOINT_BACK)
    if joint:
        fore_a = images[ids.index(entry['id'][:4] + '-forearm')][:, :, 3]  # 相手は同じ腕の前腕だけ
        fore, fore_in = fore_a > 0, fore_a >= 128
        # 関節の奥側: 段1 の切り口の縁は半透明なので、縁の不透明度をそのまま広げても下に不透明な面ができない（draft15a で重なり 0）。
        # 同じ腕の前腕が少しでも乗る所（半透明の縁を含む）の自分の画素を不透明にし、そこから前腕の内側（不透明度 128 以上）の下へだけ不透明のまま広げる。
        # 広袖・髪など前腕以外の下へ広げると、腕を回したとき広袖と離れて暗い板が出た（draft15b の画面左の腕）。
        # 中立で変わるのは手前の半透明の縁の下の 1〜2 画素の線だけ（counts.json の joint_edge_px）。
        edge = region & fore & (cur < 255)
        cur[edge] = 255
        joint_edge_px[entry['id']] = int(edge.sum())
    for _ in range(SEAM_JOINT if joint else SEAM):
        nb = np.zeros_like(cur)
        for dy, dx in ((-1, 0), (1, 0), (0, -1), (0, 1)):
            nb = np.maximum(nb, np.roll(np.roll(cur, dy, 0), dx, 1))
        step = (cur == 0) & (nb > 0) & (fore_in if joint else covered)
        cur[step] = 255 if joint else nb[step]
        add |= step
    if joint:
        add |= edge
    if add.any():
        filled = bleed(a, passes=(SEAM_JOINT if joint else SEAM) + 1)
        # 上腕の重なりは別の層 arm*-upper-seam に書く（肘を曲げると前腕の下から暗い板として出るので、肘をまっすぐのときだけ出す。build.py）
        dst = images[ids.index(entry['id'] + '-seam')] if joint and (entry['id'] + '-seam') in ids else a
        dst[add, :3] = filled[add, :3]
        dst[add, 3] = cur[add].astype(np.uint8)
    seam_added[entry['id']] = int(add.sum())
    if entry.get('neutral', True) is not False:
        covered |= alpha == 255

# 検査用の目印色（方針 §4 C2(a)、BOXP-1122 と同じ数え方）: MARKER=1 のときだけ、隠れ部分の下地（id に under を含む層・
# つなぎの層・上腕の埋め）を真緑、ほかの層を真赤に塗る（不透明度はそのまま）。配る p2lrt には使わない。
if os.environ.get('MARKER') == '1':
    for entry, a in zip(spec['layers'], images):
        # BOXP-1202 S4: 動かしたときに見せるために作った層（腕の後ろの下地・上腕の埋め・関節の円板）は真青に分け、
        # 見えてはいけない裏打ち・つなぎの層だけを真緑にする。中立で広袖の下から見える上腕 armL-upper-under3 は見える部品（真赤）。
        rid = entry['id']
        reveal = rid in ('armL-under', 'armR-under') or entry.get('derive') in ('upper-fill', 'joint-cap')
        hidden = not reveal and rid != 'armL-upper-under3' and ('under' in rid or entry.get('derive') in ('head-bridge', 'back-fill'))
        a[:, :, :3] = (0, 0, 255) if reveal else (0, 255, 0) if hidden else (255, 0, 0)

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
(OUT / 'counts.json').write_text(json.dumps({'pixels': counts, 'seam_added': seam_added, 'face_cut': face_cut, 'face_unfilled': face_unfilled, 'face_keep': FACE_KEEP, 'neck_recolored': neck_recolored, 'bridge_px': bridge_px, 'backfill_px': backfill_px, 'bridge_y0': BRIDGE_Y0, 'hair_under_recolored': hair_under_recolored, 'arm_edge': arm_edge, 'cheek_strong': cheek_strong, 'jaw_cut': jaw_cut, 'jaw_line': jaw_line, 'joint_cap': joint_cap, 'thorn_removed': thorn_removed, 'seam_joint': SEAM_JOINT, 'joint_edge_px': joint_edge_px}, indent=2))
print('layers', len(layers))
