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
JAW_DARK = int(os.environ.get('JAW_DARK', '24'))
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
        lum = rgb_i.sum(axis=2)
        # 暗い無彩色のあごの線（BOXP-1210 M2'）: 列ごとの首の本体（zone のすぐ下 JAW_LINE+2〜+8 行の中央値）より
        # JAW_DARK 以上暗い画素も移す。首の本体より明るいシアンの回路線は移さない。
        body_lum = np.full(SRC_W, -1.0)
        for x in np.where(zone.any(axis=0))[0]:
            b = bottom[x]
            rows = np.arange(b + JAW_LINE + 2, min(SRC_H, b + JAW_LINE + 9))
            ok = rows[a[rows, x, 3] == 255]
            if len(ok):
                body_lum[x] = float(np.median(lum[ok, x]))
        dark = (body_lum[None, :] >= 0) & (lum < body_lum[None, :] - JAW_DARK)
        warm = zone & (a[:, :, 3] > 0) & ((rgb_i[:, :, 0] - rgb_i[:, :, 1] > 8) | dark)
        if not warm.any():
            continue
        face_img[warm] = a[warm]
        zone &= ~warm
        body = (a[:, :, 3] == 255) & (rgb_i[:, :, 0] - rgb_i[:, :, 1] <= 6) & ~dark
        for x in np.where(warm.any(axis=0))[0]:
            rows = np.where(warm[:, x])[0]
            below = np.where(body[rows.max() + 1:, x])[0]
            if len(below):
                a[rows, x, :3] = a[rows.max() + 1 + below[min(3, len(below) - 1)], x, :3]
                a[rows, x, 3] = 255
        jaw_line += int(warm.sum())

# 頭の髪 hair-back の中のあごの線（draft16、BOXP-1210 M2'）: hair-back は face より手前に描かれ、あごの輪郭の線（赤茶）の一部を
# 持っていた。hair-back は Back Hair Follow で頭の傾き・回転に一部しか付いていかないので、顔だけが回ってあごの線が首の上に取り残された。
# 列ごとの face の下端から上 JAW_HB_UP 画素〜下 JAW_LINE 画素で、hair-back の画素のうち髪の色（青み B > R + 6）でないものを、
# face の上に重ねた色で face へ移して hair-back から消す（face と hair-back の間の層はあごの輪郭には無いので中立の見え方は変わらない）。
JAW_HB_UP = int(os.environ.get('JAW_HB_UP', '40'))
jaw_hb = 0
if 'face' in ids and 'hair-back' in ids and JAW_HB_UP:
    face_img = images[ids.index('face')]
    hb = images[ids.index('hair-back')]
    fo = face_img[:, :, 3] == 255
    has_face = fo.any(axis=0)
    bottom = np.where(has_face, SRC_H - 1 - np.argmax(fo[::-1], axis=0), -10 ** 6)
    ys = np.arange(SRC_H)[:, None]
    zone = (ys >= bottom[None, :] - JAW_HB_UP) & (ys <= bottom[None, :] + JAW_LINE)
    c = hb[:, :, :3].astype(np.int32)
    mv = zone & (hb[:, :, 3] > 0) & ~(c[:, :, 2] > c[:, :, 0] + 6)
    if mv.any():
        ha = hb[mv, 3:4].astype(np.float64) / 255.0
        fa_ = face_img[mv, 3:4].astype(np.float64) / 255.0
        oa = ha + fa_ * (1 - ha)
        orgb = (hb[mv, :3] * ha + face_img[mv, :3] * fa_ * (1 - ha)) / np.maximum(oa, 1e-6)
        face_img[mv, :3] = np.clip(np.round(orgb), 0, 255).astype(np.uint8)
        face_img[mv, 3] = np.clip(np.round(oa[:, 0] * 255), 0, 255).astype(np.uint8)
        hb[mv] = 0
        jaw_hb = int(mv.sum())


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
FILL_OVER = int(os.environ.get('FILL_OVER', '3'))
arm_fill_over = {}
# 肩・肘の位置（原画 px、build.py の ARMS と同じ値）
UPPER_TAPER = {'armR': ((575, 700), (520, 985))} if int(os.environ.get('UPPER_TAPER', '1')) else {}
UPPER_TAPER_R0 = float(os.environ.get('UPPER_TAPER_R0', '28'))
UPPER_TAPER_R1 = float(os.environ.get('UPPER_TAPER_R1', '48'))
upper_taper_px = {}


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
    # 上腕の太さの段（draft16 b16h、BOXP-1210 M3'）: 画面左の腕（armR）の上腕は袖の下で幅 ±28 画素の棒で、肘の近くで前腕と合わせて
    # ±50 画素に急に太くなるため、肩を 90° 以上上げると肘の手前で細い棒の段に見えた。肩→肘の線に沿って、t=0.4 で半径 UPPER_TAPER_R0、
    # t=0.9 で UPPER_TAPER_R1 へ太くなる円錐の形を閉じた形に足す（足した所は埋めの層 arm*-upper-fill。中立では不透明度 0）。
    if side in UPPER_TAPER:
        (sx, sy), (ex, ey) = UPPER_TAPER[side]
        yy, xx = np.mgrid[0:SRC_H, 0:SRC_W]
        vx, vy = ex - sx, ey - sy
        L2 = vx * vx + vy * vy
        t = ((xx - sx) * vx + (yy - sy) * vy) / L2
        perp = np.abs((xx - sx) * vy - (yy - sy) * vx) / np.sqrt(L2)
        r = UPPER_TAPER_R0 + (UPPER_TAPER_R1 - UPPER_TAPER_R0) * np.clip((t - 0.4) / 0.5, 0, 1)
        cone = (t >= 0.3) & (t <= 1.0) & (perp <= r)
        cone_add = cone & ~closed
        upper_taper_px[side] = int(cone_add.sum())
        closed |= cone
    else:
        cone_add = None
    fill_ids = [i for i in members if spec['layers'][i].get('derive') == 'upper-fill']
    if fill_ids:
        rgb_u = np.zeros((SRC_H, SRC_W, 3), np.uint8)
        for i in solid:
            m = images[i][:, :, 3] == 255
            rgb_u[m] = images[i][m, :3]
        seeds = union & front
        add = closed & ~union
        # 上腕の部品の縁が半透明（段1 の切り口）で、埋めとの境目に背景が細い割れ線として透けた（BOXP-1210 M3'）。
        # 埋めの層は上腕より手前なので、埋めに接する FILL_OVER 画素以内の上腕の画素も埋めの層で不透明に覆う（中立は埋めの不透明度 0）。
        ua = np.zeros((SRC_H, SRC_W), np.uint8)
        for i in solid:
            ua = np.maximum(ua, images[i][:, :, 3])
        # 網目の境目は画素の境目と一致しないので、不透明な上腕の画素にも FILL_OVER 画素重ねる（色は上腕の画素そのもの）。
        thin = union & grow4(add, FILL_OVER) if FILL_OVER else np.zeros_like(add)
        target = add | thin
        rgb, known = spread(np.where(seeds[:, :, None], rgb_u, 0), seeds, target | seeds, limit=600)
        own = thin & (ua == 255)
        rgb[own] = rgb_u[own]
        known |= own
        f = images[fill_ids[0]]
        f[target & known, :3] = rgb[target & known]
        f[target & known, 3] = 255
        # 円錐で足した所は塗り伸ばしだと遠い種の色の筋（縞）になったので、上腕の布の色の中央値一色にする（縁は下の主線の処理で引く）
        if cone_add is not None and cone_add.any():
            cloth = seeds & (rgb_u.astype(np.float64) @ np.array([.299, .587, .114]) >= 40)
            f[cone_add, :3] = np.median(rgb_u[cloth], axis=0).astype(np.uint8) if cloth.sum() >= 20 else rgb_u[seeds].mean(0)
            f[cone_add, 3] = 255
        arm_fill_over[side] = int((thin & known).sum())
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

# 手首（BOXP-1210 M3'）: 手の部品（開きの手と、それを元にした手の形の層）の上端は前腕の金の帯の下に入っており、
# (1) 帯の外の左上に後ろの髪の色の三角（とげ）と小さな切れ端が付いていて、腕を上げると手と一緒に出た。
#     手の画素のうち前腕が覆わない所のつながりで、HAND_FRAG 画素以下のものを外す（大きいつながり＝手の本体は残す）。
# (2) 帯の下の上端は淡い茶色の切り口の縞で、手首を ±60° 曲げると帯の下から飛び出した。前腕が不透明度 128 以上で覆う手の画素を、
#     手の見えている画素から塗り伸ばした色（手袋の色）にする（中立は前腕が覆うので変わらない）。
HAND_FRAG = int(os.environ.get('HAND_FRAG', '600'))
HAND_BAND = int(os.environ.get('HAND_BAND', '55'))
HAND_UNDER_A = int(os.environ.get('HAND_UNDER_A', '40'))
HAND_THIN = int(os.environ.get('HAND_THIN', '2'))
HAND_REACH = int(os.environ.get('HAND_REACH', '8'))
hand_deep = {}
hand_tan = {}
hand_frag = {}
hand_moved = {}
hand_under = {}
for entry, a in zip(spec['layers'], images):
    hid = entry['id']
    if not (hid.startswith(('armL-hand-', 'armR-hand-')) and HAND_FRAG):
        continue
    fore_a = images[ids.index(hid[:4] + '-forearm')][:, :, 3]
    present = a[:, :, 3] > 0
    if not present.any():
        continue
    ys, xs = np.where(present)
    y0, y1, x0, x1 = ys.min(), ys.max() + 1, xs.min(), xs.max() + 1
    sub = present[y0:y1, x0:x1] & (fore_a[y0:y1, x0:x1] < 128)
    h, w = sub.shape
    lab = np.zeros((h, w), np.int32)
    sizes = [0]
    n = 0
    for sy, sx in zip(*np.where(sub)):
        if lab[sy, sx]:
            continue
        n += 1
        stack = [(sy, sx)]
        lab[sy, sx] = n
        cnt = 0
        while stack:
            y, x = stack.pop()
            cnt += 1
            for ny, nx in ((y - 1, x), (y + 1, x), (y, x - 1), (y, x + 1)):
                if 0 <= ny < h and 0 <= nx < w and sub[ny, nx] and not lab[ny, nx]:
                    lab[ny, nx] = n
                    stack.append((ny, nx))
        sizes.append(cnt)
    sizes = np.array(sizes)
    small = (lab > 0) & (sizes[lab] <= HAND_FRAG)
    removed = np.zeros((SRC_H, SRC_W), bool)
    removed[y0:y1, x0:x1] = small
    # 帯の外に突き出た三角（画面右の腕＝armL の手首の左上）: 手の上端から HAND_BAND 行のうち、その下の行の手袋の左端より左で
    # 前腕が覆わない画素を外す（とげは前腕の下の切り口の縞とつながっていて、つながりの大きさでは分けられない）。
    if hid.startswith('armL-hand-'):
        top = int(np.where(a[:, :, 3].any(axis=1))[0].min())
        row = np.where(a[top + HAND_BAND, :, 3] == 255)[0]
        if len(row):
            yy, xx = np.mgrid[0:SRC_H, 0:SRC_W]
            spike = (a[:, :, 3] > 0) & (yy < top + HAND_BAND) & (xx < row.min() - 2) & (fore_a < 128)
            removed |= spike
    # 金の帯の縁の主線（暗い無彩色で前腕の不透明な所に接する）は手に残す
    lum_h = a[:, :, :3].astype(np.int32).sum(axis=2)
    chroma = np.abs(a[:, :, 2].astype(np.int32) - a[:, :, 0])
    removed &= ~((lum_h < 3 * 75) & (chroma < 18) & grow4(fore_a >= 128, 3))
    # 外した画素は原画では後ろの髪の房の先（中立で見えている）なので、消さずに近くの髪の部品（下地でないもの）へ移す（中立の見え方は変わらない）
    if removed.any() and entry.get('neutral', True) is not False:
        near = grow4(removed, 8)
        best, bc = None, 0
        for e2, b2 in zip(spec['layers'], images):
            if 'hair' not in e2['tags'] or 'under' in e2['id'] or e2.get('neutral', True) is False:
                continue
            c = int((near & (b2[:, :, 3] == 255)).sum())
            if c > bc:
                best, bc = b2, c
        if best is not None:
            # 髪の色（青み）の画素だけ移す。帯の下の切り口の茶色の縞は髪へ移すと体の回転で髪と一緒に浮いた点線になったので消す（draft16）
            hc = a[:, :, :3].astype(np.int32)
            mv = removed & (best[:, :, 3] < a[:, :, 3]) & (hc[:, :, 2] > hc[:, :, 0] + 6)
            best[mv] = a[mv]
            hand_moved[hid] = int(mv.sum())
    # 外す処理は中立でない手の形（half/fist/point）にも当てる（BOXP-1215 M2''。draft16 は上の if の内側にあり非中立の形で消えていなかった）
    a[removed] = 0
    # 手首の帯の近くの細いとげ（draft16）: 帯の外の手の輪郭に幅 HAND_THIN×2 画素以下の暗いとげ（髪の筋の先）が付いていて、
    # 腕と一緒に動いた。帯（前腕）から 24 画素以内で前腕が覆わない所の、形の開き（半径 HAND_THIN）で消える細い出っ張りを外す。
    if HAND_THIN:
        pres = a[:, :, 3] > 0
        opened = grow4(~grow4(~pres, HAND_THIN), HAND_THIN)
        thin = pres & ~opened & grow4(fore_a > 0, 24) & (fore_a < 128)
        a[thin] = 0
        removed |= thin
    # 帯の下の淡い茶色の切り口の塊（draft16）: 手の形の開き（半径 2）で残る太さの淡い茶色（R > B + 25、B > 100）で帯に接するものを
    # 手袋の色にする（手の甲の V 字の金の細い縁は細いので残る）。
    hc = a[:, :, :3].astype(np.int32)
    tan = (a[:, :, 3] > 0) & (hc[:, :, 0] > hc[:, :, 2] + 25) & (hc[:, :, 2] > 100) & (hc[:, :, 0] > 140)
    wedge = tan & grow4(~grow4(~tan, 2), 2) & grow4(fore_a > 0, 6)
    if wedge.any():
        glove = (a[:, :, 3] == 255) & (hc.sum(axis=2) < 3 * 90) & ~tan
        rgb, known = spread(np.where(glove[:, :, None], a[:, :, :3], 0), glove, wedge, limit=40)
        m = wedge & known
        a[m, :3] = rgb[m]
        hand_tan[hid] = int(m.sum())
    hand_frag[hid] = int(removed.sum())
    under = (a[:, :, 3] > 0) & (fore_a >= HAND_UNDER_A)
    seeds = (a[:, :, 3] == 255) & (fore_a == 0)
    rgb, known = spread(np.where(seeds[:, :, None], a[:, :, :3], 0), seeds, under, limit=80)
    m = under & known
    a[m, :3] = rgb[m]
    hand_under[hid] = int(m.sum())

# 広袖の先の欠片（draft16 b16h、BOXP-1210 M3'）: 画面左の腕（armR）の広袖 armR-sleeve の裏地の先（原画 x 460〜495・y 935〜990）に、
# 前腕の上端の薄紫・淡い金と点々の主線が袖の部品として切り出されていて、肩を上げると袖の裏地の角に浮いた欠片として見えた。
# この箱の中の袖の画素のうち薄紫（B > R + 8）・淡い金（R > 175）とその 1 画素のまわりを、前腕 armR-forearm へ「前腕を上に重ねた色」で移す
# （袖と前腕の間の層は中立で不透明度 0 か、この箱に画素が無いので、中立の見え方は変わらない）。
SLEEVE_FRAG = int(os.environ.get('SLEEVE_FRAG', '1'))
sleeve_frag_px = 0
if SLEEVE_FRAG and 'armR-sleeve' in ids and 'armR-forearm' in ids:
    sl, fo = images[ids.index('armR-sleeve')], images[ids.index('armR-forearm')]
    bx = (slice(935, 990), slice(460, 495))
    sub = sl[bx]
    c = sub[:, :, :3].astype(np.int32)
    m = sub[:, :, 3] > 0
    seed = m & ((c[:, :, 2] > c[:, :, 0] + 8) | (c[:, :, 0] > 175))
    sel = m & grow4(seed, 1)
    # 欠片の下の点々の主線（裏地の茶色から 2 画素より離れた暗い画素）も一緒に移す
    brown = m & (c[:, :, 0] > c[:, :, 2] + 15) & (c[:, :, 0] < 175) & (c.sum(axis=2) > 200) & ~sel
    sel |= m & ~grow4(brown, 2)
    sel[0, :] = sel[-1, :] = False
    sel[:, 0] = sel[:, -1] = False
    fs = fo[bx].astype(np.float64)
    ss = sub.astype(np.float64)
    fa, sa = fs[:, :, 3:4] / 255, ss[:, :, 3:4] / 255
    oa = fa + sa * (1 - fa)
    oc = (fs[:, :, :3] * fa + ss[:, :, :3] * sa * (1 - fa)) / np.maximum(oa, 1e-6)
    newf = fo[bx].copy()
    newf[sel, :3] = np.round(oc[sel]).astype(np.uint8)
    newf[sel, 3] = np.round(oa[sel, 0] * 255).astype(np.uint8)
    fo[bx] = newf
    sub[sel] = 0
    sleeve_frag_px = int(sel.sum())

# 後ろ裾の裏の幅（BOXP-1210 M1'）: 股下〜内腿の間に見える後ろ裾 coat-back は脚と別の変形器で動き、体を左右に回す（ParamBodyAngleX ±10・
# body-lean）と脚との間がずれて背景の縦の穴が開いた（股下の箱の透明 中立 763 → ±10 で約 2,450 画素）。中立で脚・足の部品が不透明に覆う所へ、
# coat-back を横方向にだけ COAT_WIDEN 画素広げる（色は coat-back の不透明な画素から塗り伸ばし）。中立の見え方は変わらない（脚が覆う所だけ）。
COAT_WIDEN = int(os.environ.get('COAT_WIDEN', '40'))
COAT_SEED_LUM = int(os.environ.get('COAT_SEED_LUM', '70'))
coat_widened = 0
if COAT_WIDEN and 'coat-back' in ids:
    ca = images[ids.index('coat-back')]
    legs_cover = np.zeros((SRC_H, SRC_W), bool)
    for entry, a in zip(spec['layers'], images):
        if {'leg', 'foot'} & set(entry['tags']) and entry.get('neutral', True) is not False:
            legs_cover |= a[:, :, 3] == 255
    cur = ca[:, :, 3] > 0
    grow = np.zeros_like(cur)
    for _ in range(COAT_WIDEN):
        step = (np.roll(cur, 1, 1) | np.roll(cur, -1, 1)) & ~cur & legs_cover
        if not step.any():
            break
        cur |= step
        grow |= step
    if grow.any():
        # 色の種は裾の布の色だけ（主線・影の暗い画素を種にすると、体を回したとき股下が黒い板に見えた: b16a〜b16i）
        cs = ca[:, :, :3].astype(np.int32).sum(axis=2)
        seeds = (ca[:, :, 3] == 255) & (cs >= 3 * COAT_SEED_LUM)
        # 種から広げる所まで、裾の中（主線・影の上）を通って届くようにする（色を決めるのは布の色の種だけ）
        rgb, known = spread(np.where(seeds[:, :, None], ca[:, :, :3], 0), seeds, grow | (ca[:, :, 3] > 0), limit=COAT_WIDEN + 16)
        m = grow & known
        # 行ごとに塗り伸ばすと種の明暗が横縞になった（b16l）ので、広げた所の近く（外接矩形 ±COAT_WIDEN）の布の色の種の中央値 1 色で塗る
        ys_, xs_ = np.where(m)
        if len(ys_):
            y0_, y1_ = max(0, ys_.min() - COAT_WIDEN), ys_.max() + COAT_WIDEN + 1
            x0_, x1_ = max(0, xs_.min() - COAT_WIDEN), xs_.max() + COAT_WIDEN + 1
            near_seed = seeds[y0_:y1_, x0_:x1_]
            if near_seed.sum() >= 20:
                rgb[m] = np.median(ca[y0_:y1_, x0_:x1_, :3][near_seed], axis=0)
        ca[m, :3] = rgb[m]
        ca[m, 3] = 255
        coat_widened = int(m.sum())

# 前腕の切り口の縁（BOXP-1210 M3'）: 前腕の上端・手首の切り口は半透明（不透明度 86 前後）で、継ぎ目の処理で奥の上腕・手を不透明にしたため
# （上腕は arm*-upper-seam の層）、中立で縁の下に奥の暗い色が透け、L 字の 1 画素の線に見えた。継ぎ目の処理の前の中立の色を覚えておき、
# 継ぎ目の処理の後で、前腕の半透明の縁のうち同じ腕の上腕・継ぎ目・手が奥にある画素をその色で不透明にする（中立の見え方は継ぎ目の処理の前に戻る）。
acc = np.zeros((SRC_H, SRC_W, 3))
for entry, a in zip(spec['layers'], images):
    if entry.get('neutral', True) is False and not entry['id'].endswith('-seam'):
        continue
    al = a[:, :, 3:4] / 255.0
    acc = acc * (1 - al) + a[:, :, :3] * al
neutral_comp = np.round(acc).astype(np.uint8)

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

# 帯の下の深い所（draft16 b16h、BOXP-1210 M3'）: 手の上端は前腕の金の帯の下に入り込み、さらに上の継ぎ目の処理で前腕の下へ SEAM_JOINT 画素
# 塗り伸ばされる。その塊（帯の幅より左右にはみ出す淡い茶色・暗い色）が手首 ±60° で帯の脇・下から突き出た。継ぎ目の処理の後で、
# 前腕が完全に覆う（不透明度 255）手の画素のうち見えている手（前腕の不透明度 128 未満）から HAND_REACH 画素より遠いものを外し、
# 残した帯の下の画素は見えている手袋の色から塗り伸ばした色で不透明にする（中立は前腕が覆うので変わらない。帯の下の残りの隙間は手首の円板が埋める）。
for entry, a in zip(spec['layers'], images):
    hid = entry['id']
    if not (hid.startswith(('armL-hand-', 'armR-hand-')) and HAND_REACH):
        continue
    fore_a = images[ids.index(hid[:4] + '-forearm')][:, :, 3]
    vis = (a[:, :, 3] > 0) & (fore_a < 128)
    if not vis.any():
        continue
    near = grow4(vis, HAND_REACH)
    deep = (a[:, :, 3] > 0) & (fore_a == 255) & ~near
    a[deep] = 0
    closed = ~grow4(~grow4(a[:, :, 3] > 0, 3), 3)
    under = closed & (fore_a >= 128) & near
    # 色の種は手袋の暗い色だけ（茶色の切り口・金の縁を種にすると帯の下が茶色の出っ張りになった）
    hc = a[:, :, :3].astype(np.int32)
    seeds = vis & (a[:, :, 3] == 255) & (fore_a == 0) & (hc[:, :, 0] <= hc[:, :, 2] + 8) & (hc.sum(axis=2) < 3 * 120)
    rgb, known = spread(np.where(seeds[:, :, None], a[:, :, :3], 0), seeds, under | seeds, limit=40)
    m = under & known
    a[m, :3] = rgb[m]
    a[m, 3] = 255
    hand_deep[hid] = [int(deep.sum()), int(m.sum())]

UPPER_SOLID = int(os.environ.get('UPPER_SOLID', '3'))
FORE_RIM = int(os.environ.get('FORE_RIM', '3'))
fore_rim = {}
fore_baked = {}
for side in ('armL', 'armR'):
    fid = side + '-forearm'
    if fid not in ids:
        continue
    fa = images[ids.index(fid)]
    back = np.zeros((SRC_H, SRC_W), bool)
    for bid in (side + '-upper', side + '-upper-seam', side + '-hand-open'):
        if bid in ids:
            back |= images[ids.index(bid)][:, :, 3] > 0
    edge = (fa[:, :, 3] > 0) & (fa[:, :, 3] < 255) & back
    fa[edge, :3] = neutral_comp[edge]
    fa[edge, 3] = 255
    fore_baked[fid] = int(edge.sum())
    # 上腕の切り口（draft16、BOXP-1210 M3'）: 上腕 armX-upper の肘側の切り口も半透明で、前腕の半透明の縁と突き合わせになっており、
    # 肩を上げると肘当ての上に斜めの細い割れ（背景）が透けた。上腕・継ぎ目の層の半透明の画素のうち前腕が乗る所（前腕の不透明度 > 0）を、
    # 自分の色のまま不透明にする（前腕から UPPER_SOLID 画素以内まで。中立は前腕の下がほとんど。前腕の縁は上で不透明にしてある）。
    fa_any = grow4(fa[:, :, 3] > 0, UPPER_SOLID)
    for uid in (side + '-upper', side + '-upper-seam'):
        if uid not in ids:
            continue
        ua_ = images[ids.index(uid)]
        semi = (ua_[:, :, 3] > 0) & (ua_[:, :, 3] < 255) & fa_any
        ua_[semi, 3] = 255
        fore_baked[uid] = int(semi.sum())
    # 前腕の網の縁（draft16 b16h、BOXP-1210 M3'）: 層の画像では前腕の縁は不透明でも、描画では網の外周でテクスチャの補間が外の透明と混ざり
    # 1 画素ほど薄くなり、奥の上腕・継ぎ目の暗い色が L 字の直線として透けた（中立の左前腕、min alpha 86）。前腕の外周から FORE_RIM 画素以内で
    # 前腕の下にある上腕・継ぎ目の画素を、中立の見え方の色（＝前腕の色）にする。前腕の下なので中立の見え方は変わらない。
    if FORE_RIM:
        rim = (fa[:, :, 3] > 0) & grow4(fa[:, :, 3] == 0, FORE_RIM)
        for uid in (side + '-upper', side + '-upper-seam'):
            if uid not in ids:
                continue
            ua_ = images[ids.index(uid)]
            m = rim & (ua_[:, :, 3] > 0)
            ua_[m, :3] = neutral_comp[m]
            fore_rim[uid] = int(m.sum())

# 前髪の上端（BOXP-1210 M2'）: 前髪 hair-fringe の上端は頭頂の髪との不透明な切り口で、上を向く（AngleY +20）と前髪と頭頂が
# 別々にずれ、切り口が水平な直線として見えた。前髪の上端から FRINGE_FEATHER 画素を、下に頭頂の髪の続き（hair-back-under3）が
# 不透明にある所だけ上から下へ不透明度 0→255 で溶かす（中立は前髪と下の髪の続きが混ざる。変わった画素は counts.json）。
FRINGE_FEATHER = int(os.environ.get('FRINGE_FEATHER', '14'))
fringe_feather_px = 0
if FRINGE_FEATHER and 'hair-fringe' in ids and 'hair-back-under3' in ids:
    fr = images[ids.index('hair-fringe')]
    ub = images[ids.index('hair-back-under3')]
    hbk = images[ids.index('hair-back')]
    fa = fr[:, :, 3] > 0
    # 上から数えた前髪の中の深さ（上の画素が前髪でなく頭頂の髪が不透明な列だけ）
    depth = np.zeros((SRC_H, SRC_W), np.int32)
    above_ok = np.zeros(SRC_W, bool)
    for y in range(1, SRC_H):
        start = fa[y] & ~fa[y - 1]
        above_ok = np.where(start, hbk[y - 1, :, 3] == 255, above_ok)
        depth[y] = np.where(fa[y], np.where(start, 1, depth[y - 1] + (depth[y - 1] > 0)), 0)
        depth[y] = np.where(above_ok, depth[y], 0)
    zone = (depth > 0) & (depth <= FRINGE_FEATHER) & (ub[:, :, 3] == 255)
    ramp = depth.astype(np.float64) / (FRINGE_FEATHER + 1)
    fr[zone, 3] = np.round(fr[zone, 3] * ramp[zone]).astype(np.uint8)
    fringe_feather_px = int(zone.sum())

# 桜の花の下の髪の外形（BOXP-1210 M2'）: 原画では桜の花が頭の髪 hair-back の外形の上に描かれ、花の下の髪の外形は描かれていない。
# 頭を回す（AngleX ±30）と花と髪が別々にずれ、花の右脇に髪の外形のえぐれ（背景）が見えた。花が不透明に覆う所のうち、
# hair-back の形を半径 SAKURA_CLOSE で閉じた（凹みを埋めた）形に入る所を hair-back の色で埋め、新しい外形の縁 SAKURA_LINE 画素は
# hair-back の外形の主線の色にする。中立では花が不透明に覆うので見え方は変わらない。
SAKURA_CLOSE = int(os.environ.get('SAKURA_CLOSE', '40'))
SAKURA_LINE = int(os.environ.get('SAKURA_LINE', '3'))
SAKURA_EXT = int(os.environ.get('SAKURA_EXT', '16'))
sakura_hair_px = 0
if SAKURA_CLOSE and 'sakura-flower' in ids and 'hair-back' in ids:
    hb = images[ids.index('hair-back')]
    fl = images[ids.index('sakura-flower')]
    hm = hb[:, :, 3] > 0
    closed = ~grow4(~grow4(hm, SAKURA_CLOSE), SAKURA_CLOSE)
    under = ~grow4(fl[:, :, 3] < 255, 1)
    # 花の下で髪の外形の外側（draft16）: 頭を回すと花が髪の外形から外へずれ、花と髪の外形の間に背景の細い隙間が出た（X −30）。
    # 花が不透明に覆う所のうち hair-back から SAKURA_EXT 画素以内も髪の形に足す（中立では花の下で見えない）。
    if SAKURA_EXT:
        closed = closed | (under & grow4(hm, SAKURA_EXT))
    region = closed & ~hm & under
    if region.any():
        seeds = hb[:, :, 3] == 255
        rgb, known = spread(np.where(seeds[:, :, None], hb[:, :, :3], 0).astype(np.float64), seeds, region | seeds, limit=200)
        # 外形の主線の色: hair-back の不透明な画素のうち外（透明）に接する画素の中央値
        rim = seeds & grow4(~hm, 1)
        line = np.median(hb[rim, :3].reshape(-1, 3), axis=0) if rim.any() else np.array([30, 28, 45])
        edge = region & grow4(~closed, SAKURA_LINE)
        rgb[edge] = line
        put = region & known
        hb[put, :3] = np.clip(rgb[put], 0, 255)
        hb[put, 3] = 255
        sakura_hair_px = int(put.sum())

# 首の裏打ち（neck-backfill、BOXP-1210 M2'）: 首 neck は首の変形器で頭の傾き・回転に少し付いていき、白襟の内側で
# 首だけが覆っていた所に背景の三角が開いた（AngleZ ±18〜30°）。つなぎの層 hair-bridge も首の変形器に付くので埋まらない。
# 胴の変形器（tags top = 回らない）に付き首のすぐ奥に置く層として、首（と首の下地）の不透明な所を、首の本体の色
# （シアンの回路線と赤茶のあごの影を除いた画素を種に塗り伸ばした色）で埋める。中立では首が不透明に覆うので見え方は変わらない。
NECK_FILL_Y0 = int(os.environ.get('NECK_FILL_Y0', str(BRIDGE_Y0)))
neck_fill_px = 0
for nfi, entry in enumerate(spec['layers']):
    if entry.get('derive') != 'neck-fill':
        continue
    region = np.zeros((SRC_H, SRC_W), bool)
    seeds = np.zeros((SRC_H, SRC_W), bool)
    seed_rgb = np.zeros((SRC_H, SRC_W, 3), np.float64)
    for e2, b in zip(spec['layers'], images):
        if e2['id'] not in ('neck', 'neck-under3'):
            continue
        op = b[:, :, 3] == 255
        region |= op
        if e2['id'] == 'neck':
            c = b[:, :, :3].astype(np.int32)
            body = op & (c[:, :, 1] - c[:, :, 0] < 20) & (c[:, :, 0] <= c[:, :, 2] + BRIDGE_WARM) & (c.sum(axis=2) < 3 * 90)
            seeds |= body
            seed_rgb[body] = b[body, :3]
    yy = np.arange(SRC_H)[:, None]
    region &= yy >= NECK_FILL_Y0
    seeds &= region
    rgb, known = spread(np.where(seeds[:, :, None], seed_rgb, 0.0), seeds, region, limit=600)
    a = images[nfi]
    a[region & known, :3] = rgb[region & known]
    a[region & known, 3] = 255
    neck_fill_px = int((region & known).sum())

# あご脇の後ろ髪を顔の奥へ（draft17、BOXP-1215 M1''）: hair-back は face より手前に描かれ、Back Hair Follow で頭の傾き・回転に
# 一部しか付いていかないので、あごの左右の縦の髪の柱が頭を傾けた・回したときに顎〜頬の前へ被さり顎を縦に斬った。
# hair-back のうち y >= JAWCOL_Y0 で中立に見えている顔（face が不透明で手前の髪・髪飾りに覆われない所）から JAWCOL_D 画素以内の画素を、
# face のすぐ奥の層 hair-back-low（build.py で hair-back と同じ鎖の warp に付け替える）へ移す。中立の見え方を変えないため、
# 移した画素と face が重なる所は、見えている顔から FACE_KEEP 画素以内なら face に重ねた色を焼き込み（顔の縁は顔と一緒に動く）、
# それより遠い所（face が髪の色で埋めてあった所）は移した髪が不透明なら face を透明にする（髪の柱そのものが奥で見える）。
JAWCOL_Y0 = int(os.environ.get('JAWCOL_Y0', '430'))
JAWCOL_D = int(os.environ.get('JAWCOL_D', '40'))
JAWCOL_SKIN_Y0 = int(os.environ.get('JAWCOL_SKIN_Y0', '350'))
jawcol_px = jawcol_baked = jawcol_cleared = jawcol_skin = 0
if JAWCOL_D and 'hair-back-low' in ids and 'hair-back' in ids and 'face' in ids:
    fi = ids.index('face')
    face_img = images[fi]
    hb = images[ids.index('hair-back')]
    hb_orig = hb.copy()
    low = images[ids.index('hair-back-low')]
    cover = np.zeros((SRC_H, SRC_W), bool)
    for entry, a in list(zip(spec['layers'], images))[fi + 1:]:
        if entry.get('neutral', True) is False:
            continue
        if {'hair', 'headwear'} & set(entry['tags']):
            cover |= a[:, :, 3] == 255
    core = (face_img[:, :, 3] == 255) & ~cover
    near_d = grow4(core, JAWCOL_D)
    near_k = grow4(core, FACE_KEEP)
    yy = np.arange(SRC_H)[:, None]
    mv = (hb[:, :, 3] > 0) & near_d & (yy >= JAWCOL_Y0)
    low[mv] = hb[mv]
    ov = mv & (face_img[:, :, 3] > 0)
    bake = ov & near_k
    if bake.any():
        ha = hb[bake, 3:4].astype(np.float64) / 255.0
        fa_ = face_img[bake, 3:4].astype(np.float64) / 255.0
        oa = ha + fa_ * (1 - ha)
        orgb = (hb[bake, :3] * ha + face_img[bake, :3] * fa_ * (1 - ha)) / np.maximum(oa, 1e-6)
        face_img[bake, :3] = np.clip(np.round(orgb), 0, 255).astype(np.uint8)
        face_img[bake, 3] = np.clip(np.round(oa[:, 0] * 255), 0, 255).astype(np.uint8)
    clear = ov & ~near_k & (hb[:, :, 3] == 255)
    face_img[clear, 3] = 0
    # 顔の縁の外に残る隠れた肌（draft17 の最初の版 b17a）: face は見えている顔から FACE_KEEP 画素まで肌のまま持つので、
    # 頭を回すと遅れて動く後ろ髪の隙間（hair-back と hair-back-low の境 y=JAWCOL_Y0 のまわり）に肌色の四角が出た。
    # y >= JAWCOL_SKIN_Y0 で、中立で手前の不透明な髪・髪飾りに覆われ、見えている顔から 1 画素より離れた face の画素を、
    # 中立でその上に見えている一番手前の髪の色にする（覆われているので中立の見え方は変わらない）。
    top_rgb = np.zeros((SRC_H, SRC_W, 3), np.uint8)
    top_hit = np.zeros((SRC_H, SRC_W), bool)
    for entry, a in list(zip(spec['layers'], images))[fi + 1:]:
        if entry.get('neutral', True) is False or not ({'hair', 'headwear'} & set(entry['tags'])):
            continue
        src = hb_orig if entry['id'] == 'hair-back' else a
        op = src[:, :, 3] == 255
        top_rgb[op] = src[op, :3]
        top_hit |= op
    hidden = (face_img[:, :, 3] > 0) & top_hit & ~grow4(core, 1) & (yy >= JAWCOL_SKIN_Y0)
    face_img[hidden, :3] = top_rgb[hidden]
    jawcol_skin = int(hidden.sum())
    hb[mv] = 0
    jawcol_px, jawcol_baked, jawcol_cleared = int(mv.sum()), int(bake.sum()), int(clear.sum())

# 三つ編みを顔の奥へ・境のぼかし（draft18、BOXP-1216 M1'''）: draft17 で三つ編みの付け根（hair-back の y>=JAWCOL_Y0）だけを face の奥
# （hair-back-low）へ移し、三つ編み本体 braidL/R（上端 y=465 で水平に切れている）は face より手前のままだったので、頭を傾けた・回したときに
# 頬が付け根の上へ台形に出て、三つ編みの水平な上端が頬を L 字にえぐった。また hair-back（face の手前）と hair-back-low（face の奥）の
# 境 y=JAWCOL_Y0 が水平な段として頬の脇に出た。
# (1) JAWCOL_FEATHER: 境の上 JAWCOL_FEATHER 画素の帯（顔から JAWCOL_D 以内）の hair-back を hair-back-low へ写し、hair-back 側は
#     上から下へ不透明度を 1→0 に落とす。重なる face の画素（顔から FACE_KEEP 以内）は髪を重ねた色を焼き込む（中立はほぼ同じ）。
# (2) BRAID_BEHIND: braidL/R の描画順を hair-back-low のすぐ後（face より奥）へ移す。中立を変えないため、三つ編みに重なる
#     y>=JAWCOL_Y0 の hair-back は hair-back-low へ移し（三つ編みの奥になる）、ほかの face〜三つ編みの間の層（face・袖など）が三つ編みと
#     重なる画素は「三つ編みをその層の上に重ねた色」を焼き込む（三つ編みが不透明な所は三つ編みの色、半透明の縁は合成）。
BRAID_BEHIND = os.environ.get('BRAID_BEHIND', '1') == '1'
JAWCOL_FEATHER = int(os.environ.get('JAWCOL_FEATHER', '30'))
braid_moved_hb = braid_baked = feather_px = 0


def over(top, bot, m):
    ta = top[m, 3:4].astype(np.float64) / 255.0
    ba = bot[m, 3:4].astype(np.float64) / 255.0
    oa = ta + ba * (1 - ta)
    rgb = (top[m, :3] * ta + bot[m, :3] * ba * (1 - ta)) / np.maximum(oa, 1e-6)
    out = np.zeros((int(m.sum()), 4), np.uint8)
    out[:, :3] = np.clip(np.round(rgb), 0, 255)
    out[:, 3] = np.clip(np.round(oa[:, 0] * 255), 0, 255)
    return out


if JAWCOL_D and JAWCOL_FEATHER and {'hair-back', 'hair-back-low', 'face'} <= set(ids):
    hb = images[ids.index('hair-back')]
    low = images[ids.index('hair-back-low')]
    face_img = images[ids.index('face')]
    yy = np.arange(SRC_H)[:, None]
    band = (hb[:, :, 3] > 0) & near_d & (yy >= JAWCOL_Y0 - JAWCOL_FEATHER) & (yy < JAWCOL_Y0)
    fb = band & (face_img[:, :, 3] > 0) & near_k
    if fb.any():
        face_img[fb] = over(hb, face_img, fb)
    low[band] = over(hb, low, band)
    ramp = np.broadcast_to(((JAWCOL_Y0 - yy) / float(JAWCOL_FEATHER)).clip(0, 1), (SRC_H, SRC_W))
    hb[band, 3] = np.round(hb[band, 3] * ramp[band]).astype(np.uint8)
    feather_px = int(band.sum())
if BRAID_BEHIND and {'braidL', 'braidR', 'hair-back', 'hair-back-low', 'face'} <= set(ids):
    hb = images[ids.index('hair-back')]
    low = images[ids.index('hair-back-low')]
    yy = np.arange(SRC_H)[:, None]
    for bid in ('braidL', 'braidR'):
        bimg = images[ids.index(bid)]
        bm = bimg[:, :, 3] > 0
        m = bm & (hb[:, :, 3] > 0) & (yy >= JAWCOL_Y0)
        low[m] = over(hb, low, m)
        hb[m] = 0
        braid_moved_hb += int(m.sum())
        for k in range(ids.index('face'), ids.index(bid)):
            if ids[k] in ('braidL', 'braidR'):
                continue
            a = images[k]
            m2 = bm & (a[:, :, 3] > 0)
            if m2.any():
                a[m2] = over(bimg, a, m2)
                braid_baked += int(m2.sum())
    li = ids.index('hair-back-low') + 1
    for bid in ('braidR', 'braidL'):
        k = ids.index(bid)
        e, im = spec['layers'].pop(k), images.pop(k)
        ids.pop(k)
        spec['layers'].insert(li, e)
        images.insert(li, im)
        ids.insert(li, bid)

# 検査用の目印色（方針 §4 C2(a)、BOXP-1122 と同じ数え方）: MARKER=1 のときだけ、隠れ部分の下地（id に under を含む層・
# つなぎの層・上腕の埋め）を真緑、ほかの層を真赤に塗る（不透明度はそのまま）。配る p2lrt には使わない。
if os.environ.get('MARKER') == '1':
    for entry, a in zip(spec['layers'], images):
        # BOXP-1202 S4: 動かしたときに見せるために作った層（腕の後ろの下地・上腕の埋め・関節の円板）は真青に分け、
        # 見えてはいけない裏打ち・つなぎの層だけを真緑にする。中立で広袖の下から見える上腕 armL-upper-under3 は見える部品（真赤）。
        rid = entry['id']
        # BOXP-1210 S4': 頭のかしげ・体の回転で見せるために置いた埋め（hair-backfill・neck-backfill）も真青に。
        reveal = rid in ('armL-under', 'armR-under') or entry.get('derive') in ('upper-fill', 'joint-cap', 'back-fill', 'neck-fill')
        hidden = not reveal and rid != 'armL-upper-under3' and ('under' in rid or entry.get('derive') == 'head-bridge')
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
(OUT / 'counts.json').write_text(json.dumps({'pixels': counts, 'seam_added': seam_added, 'face_cut': face_cut, 'face_unfilled': face_unfilled, 'face_keep': FACE_KEEP, 'neck_recolored': neck_recolored, 'bridge_px': bridge_px, 'backfill_px': backfill_px, 'bridge_y0': BRIDGE_Y0, 'hair_under_recolored': hair_under_recolored, 'arm_edge': arm_edge, 'cheek_strong': cheek_strong, 'jaw_cut': jaw_cut, 'jaw_line': jaw_line, 'joint_cap': joint_cap, 'thorn_removed': thorn_removed, 'seam_joint': SEAM_JOINT, 'joint_edge_px': joint_edge_px, 'coat_widened': coat_widened, 'hand_frag': hand_frag, 'hand_under': hand_under, 'fore_baked': fore_baked, 'jaw_dark': JAW_DARK, 'arm_fill_over': arm_fill_over, 'hand_moved': hand_moved, 'neck_fill_px': neck_fill_px, 'sakura_hair_px': sakura_hair_px, 'fringe_feather_px': fringe_feather_px, 'jaw_hb': jaw_hb, 'hand_tan': hand_tan, 'hand_deep': hand_deep, 'upper_taper_px': upper_taper_px, 'sleeve_frag_px': sleeve_frag_px, 'fore_rim': fore_rim, 'jawcol_px': jawcol_px, 'jawcol_baked': jawcol_baked, 'jawcol_cleared': jawcol_cleared, 'jawcol_skin': jawcol_skin, 'braid_moved_hb': braid_moved_hb, 'braid_baked': braid_baked, 'feather_px': feather_px}, indent=2))
print('layers', len(layers))
