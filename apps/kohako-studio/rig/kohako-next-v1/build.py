"""BOXP-1179 段2: kohako-next-v1 のリグを素材一式のレイアウトから 1 回で組む（psd2live MCP）。

手順: レイアウトの読み込み → 網目の外周の余白 → parts.json の役割（part）を layer_classify
→ rig_generate（legacy-standard。modern-standard は袖の布シミュレーションが「動かない」で止まる）
→ 口の差分の不透明度キー → 保存。差分の積み重ね（v1→v11r）は使わない。
"""
import json
import math
import os
import sys
import time
import traceback
from pathlib import Path

sys.path.insert(0, os.environ['P2L'])
from mcp_proxy import Client  # noqa: E402

OUT = Path(os.environ['OUT'])
LAYOUT = Path(os.environ['LAYOUT'])
RIG = Path(__file__).resolve().parent
NAME = os.environ.get('NAME', 'kohako-next-v1')
OUT.mkdir(parents=True, exist_ok=True)

for _ in range(300):
    try:
        c = Client(endpoint='http://127.0.0.1:18767/mcp', token=os.environ['PSD2LIVE_MCP_TOKEN'], timeout=600)
        c.tools()
        break
    except Exception:
        time.sleep(2)
else:
    raise RuntimeError('MCP unavailable')


def run(op, req, key, edit=False, required=False):
    try:
        if edit:
            req = dict(req, state=c.state())
        d, imgs = c.call(op, req)
        (OUT / (key + '.json')).write_text(json.dumps(d, ensure_ascii=False, indent=2, default=str))
        for i, b in enumerate(imgs):
            (OUT / (key + ('-' + str(i) if i else '') + '.png')).write_bytes(b)
        print(key, 'ok', flush=True)
        return d
    except Exception:
        (OUT / (key + '-error.txt')).write_text(traceback.format_exc())
        print(key, 'failed', flush=True)
        if required:
            raise


spec = json.loads((RIG / 'parts.json').read_text())
run('project_import_layout', {'path': str(LAYOUT / 'layout.json'), 'discard_unsaved': True}, 'import', True, True)
# 網目の外周に余白を持たせる（継ぎ目の白線そのものは create_layout.py の重なりで直す）。
for entry in spec['layers']:
    run('layer_mesh_update', {'layer_id': entry['id'], 'changes': {'outerMargin': float(os.environ.get('MARGIN', '3'))}},
        'mesh-' + entry['id'], True, True)
for entry in spec['layers']:
    if 'role' in entry:
        run('layer_classify', {'layer_id': entry['id'], 'part': entry['role']}, 'classify-' + entry['id'], True, True)
run('rig_generate', {'preset_group': os.environ.get('PRESET', 'legacy-standard')}, 'rig', True, True)
# 頭の傾き（Angle Z）: あごより下の髪が傾きを打ち消す割合。既定の 80% では膝まである後ろ髪の先が 20% ぶん
# 頭の軸で回って大きく振れ、腕・肩の後ろに穴が出るので 100%（髪先は動かず、根元だけ頭に付いていく）にする。
HAIR_ROLL_HOLD = float(os.environ.get('HAIR_ROLL_HOLD', '100'))
generated = run('modifier_stack', {}, 'modifier-stack-generated', required=True)['entries']
hair_mod = [e for e in generated if e['type'] == 'hair/legacy']
assert len(hair_mod) == 1, hair_mod
# 髪の物理（HAIR_PHYS）: legacy-standard の髪（hair/legacy）は後ろ髪全体・前髪全体を 1 つずつの振り子で揺らすだけで、
# この素材では振り子の物理グループすら作られない（ParamHairFront/Back を動かすものが無い）。
# 'chains' では hair/legacy を外して hair/chains に替え、髪の層ごとに根元から 2〜4 段の振り子の鎖（幅の広い後ろ髪は
# 左・中・右の 3 本）を作る。頭に付いていく Back/Front Hair Follow は足場（rig.scaffold）のものなので残る。
HAIR_PHYS = os.environ.get('HAIR_PHYS', 'chains')
if HAIR_PHYS == 'chains':
    run('modifier_remove', {'id': hair_mod[0]['id']}, 'hair-legacy-remove', True, True)
    chains = run('modifier_plan', {'type': 'hair/chains', 'targets': generated[0]['targets']}, 'hair-chains-plan', required=True)
    # HAIR_SWING: 鎖の曲がる大きさ（hair/chains の swing、30〜200%、既定 100）。頭を 30° 急に回すと各段の出力は端（±1）に
    # 届くので、端での曲がりが三つ編みの下地や腕の後ろの下地を大きく見せない大きさにする。
    for entry in chains['entries']:
        entry['config'] = dict(entry['config'], values={'swing': float(os.environ.get('HAIR_SWING', '60'))})
        run('modifier_add', entry, 'hair-chains-' + entry['id'], True, True)
else:
    run('modifier_update', {'id': hair_mod[0]['id'], 'type': 'hair/legacy',
                            'config': dict(hair_mod[0]['config'], tuning={'hairRollHold': HAIR_ROLL_HOLD})}, 'hair-roll-hold', True, True)


# 頬（ParamCheek）: 自動リグの expression.cheek は頬染めの層・顔に桃色の乗算色を掛けるだけで、段1 の cheek-blush は
# 頬の箱の中を肌ごと不透明に持つので箱が桃色の四角に見える（review-v1）。expression.cheek を外し、
# create_layout.py の cheek-blush-strong（原画の頬染めの形のまま濃くする半透明の層）の不透明度で照れを出す。
cheek_mod = [e for e in run('modifier_stack', {}, 'modifier-stack-cheek', required=True)['entries'] if e['type'] == 'expression.cheek']
for e in cheek_mod:
    run('modifier_remove', {'id': e['id']}, 'cheek-remove', True, True)


# 生成されたメッシュ ID を層 ID から引く（各編集は必須）。
def inspect_all(scope, key):
    items, offset = [], 0
    while offset is not None:
        d = run('workspace_inspect', {'scope': scope, 'offset': offset}, f'{key}-{offset}', required=True)
        items += d['items']
        offset = d.get('next')
    return items


objects = inspect_all('objects', 'objects-before')


def mesh(layer):
    matches = [x for x in objects if x.get('layerId') == layer]
    assert len(matches) == 1, (layer, matches)
    return matches[0]['target']


# 目: 半目で上まつ毛をつぶさず、形のまま閉じ線の位置まで下げる（段1 の head-proto-v2 と同じ考え方）。
# 自動の変形は上まつ毛を縦につぶし、閉じ線も開き 0〜1 で線形に薄くなるため、半目でつぶれた帯と閉じ線が重なる。
# 上まつ毛・まつ毛の先: 開き 0 の形を「元の形を LASH_DROP（親の変形器の正規化単位、約 23 原画 px）だけ下げた形」にする。
# 開き 0.18 → 0.17 で閉じ線（P6a の差分）を上まつ毛の下に出し、0.151 → 0.149 で上まつ毛を消す（形が違うので、半透明で重なる幅はほぼ切替にする）。0.12 以下で白目・虹彩・光を消す。
# 部品名は画面基準（eyeL = 画面左 = キャラの右目 = ParamEyeROpen）。
LASH_DROP = float(os.environ.get('LASH_DROP', '0.4'))
for side, param in (('eyeL', 'ParamEyeROpen'), ('eyeR', 'ParamEyeLOpen')):
    for layer in (side + '-lashup', side + '-lashtip'):
        run('keyform_apply', {'changes': [{'op': 'reset', 'target': mesh(layer), 'key': {param: 0}, 'to': 'rest'}]},
            'eye-rest-' + layer, True, True)
        run('rig_deform', {'changes': [{'target': mesh(layer), 'key': {param: 0},
                                        'operations': [{'type': 'translate', 'delta': [0, LASH_DROP]}]}]},
            'eye-drop-' + layer, True, True)
    # 閉じ線を上まつ毛のすぐ下の描画順に移し、不透明のまま下に敷いてから上まつ毛を消す
    # （自動では閉じ線が上まつ毛より手前で、薄い間は灰色に透ける）。
    lash_order = run('workspace_inspect', {'scope': 'objects', 'target': mesh(side + '-lashup')},
                     'eye-order-' + side, required=True)['static']['draw_order']
    run('rig_edit_structure', {'edits': [{'action': 'static', 'kind': 'mesh', 'id': mesh(side + '-closed').split(':', 1)[1],
                                          'draw_order': int(lash_order) - 5}]}, 'eye-closed-order-' + side, True, True)
    # 上まつ毛と閉じ線の不透明度は下の表情の差分（驚き目・笑い目）と組で付ける。
    fades = [(side + '-lashtip', [(0, 0), (.149, 0), (.151, 1), (1, 1)])]
    fades += [(side + part, [(0, 0), (.12, 0), (.16, 1), (1, 1)]) for part in ('-white', '-hl')]  # 虹彩は驚き目と組で付ける
    for layer, values in fades:
        changes = [{'op': 'set', 'target': mesh(layer), 'key': {param: v}, 'channels': {'opacity': o}} for v, o in values]
        run('keyform_apply', {'changes': changes}, 'eye-key-' + layer, True, True)
# 表情の差分（段1 の diff。中立では出さない）。2 つのパラメータの組で不透明度を切り替える。
# 形が違う絵を半透明で重ねると二重に見えるので、切替の幅は狭くする（目・口とも 0.1 以下）。
def grid(layer, axes, value):
    """axes: [(param, [keys...]), (param, [keys...])]、value(a, b) -> 不透明度"""
    (pa, ka), (pb, kb) = axes
    changes = [{'op': 'set', 'target': mesh(layer), 'key': {pa: x, pb: y}, 'channels': {'opacity': value(x, y)}}
               for x in ka for y in kb]
    run('keyform_apply', {'changes': changes}, 'expr-key-' + layer, True, True)


def step(v, on, off):
    """on 以上で 1、off 以下で 0（on > off）。on < off なら逆向き。"""
    if on > off:
        return 1 if v >= on else 0 if v <= off else (v - off) / (on - off)
    return 1 if v <= on else 0 if v >= off else (off - v) / (off - on)


for name, (lo, hi) in (('ParamEyeLSmile', (0, 1)), ('ParamEyeRSmile', (0, 1)), ('ParamEyeSurprise', (0, 1)),
                       ('ParamMouthVowel', (0, 4)), ('ParamMouthShape', (-1, 1))):
    run('parameter_create', {'parameter_id': name, 'name': name, 'min': lo, 'max': hi, 'default': 0}, 'param-' + name, True, True)
SW = (.49, .51)  # 0〜1 の切替（ほぼ切替。形の違う絵を半透明で重ねない）
for side, op, sm in (('eyeL', 'ParamEyeROpen', 'ParamEyeRSmile'), ('eyeR', 'ParamEyeLOpen', 'ParamEyeLSmile')):
    # 笑い目: 閉じたとき（開き 0.17 以下）に、笑い 0.51 以上なら閉じ線の代わりに笑い目の弧を出す。
    smk = [0, SW[0], SW[1], 1]
    grid(side + '-closed', [(op, [0, .17, .18, 1]), (sm, smk)], lambda o, s: step(o, .17, .18) * step(s, SW[0], SW[1]))
    grid(side + '-smile', [(op, [0, .17, .18, 1]), (sm, smk)], lambda o, s: step(o, .17, .18) * step(s, SW[1], SW[0]))
    lash_order = run('workspace_inspect', {'scope': 'objects', 'target': mesh(side + '-lashup')},
                     'eye-order2-' + side, required=True)['static']['draw_order']
    run('rig_edit_structure', {'edits': [{'action': 'static', 'kind': 'mesh', 'id': mesh(side + '-smile').split(':', 1)[1],
                                          'draw_order': int(lash_order) - 5}]}, 'eye-smile-order-' + side, True, True)
    # 驚き目: 上まつ毛を 4px 上げ虹彩を 0.86 倍にした差分。上まつ毛は通常の上まつ毛と同じ半目の下げ方にし、驚き 0.51 以上で入れ替える。
    run('keyform_apply', {'changes': [{'op': 'reset', 'target': mesh(side + '-lashup-surprise'), 'key': {op: 0}, 'to': 'rest'}]},
        'eye-rest-surprise-' + side, True, True)
    run('rig_deform', {'changes': [{'target': mesh(side + '-lashup-surprise'), 'key': {op: 0},
                                    'operations': [{'type': 'translate', 'delta': [0, LASH_DROP]}]}]}, 'eye-drop-surprise-' + side, True, True)
    lk = [0, .149, .151, 1]
    grid(side + '-lashup', [(op, lk), ('ParamEyeSurprise', smk)], lambda o, s: step(o, .151, .149) * step(s, SW[0], SW[1]))
    grid(side + '-lashup-surprise', [(op, lk), ('ParamEyeSurprise', smk)], lambda o, s: step(o, .151, .149) * step(s, SW[1], SW[0]))
    # 驚き目の虹彩は小さいので、元の虹彩を消さないと縁が暗い輪として残る。
    grid(side + '-iris', [(op, [0, .12, .16, 1]), ('ParamEyeSurprise', smk)],
         lambda o, s: step(o, .16, .12) * step(s, SW[0], SW[1]))
    grid(side + '-iris-surprise', [(op, [0, .12, .16, 1]), ('ParamEyeSurprise', smk)],
         lambda o, s: step(o, .16, .12) * step(s, SW[1], SW[0]))
# 口: 開き（ParamMouthOpenY）× 母音（ParamMouthVowel 0 あ・1 い・2 う・3 え・4 お）。「あ」は開きの量で 25%・50%・全開の絵を替える。
# 閉じ口（開き 0.07 以下）は形（ParamMouthShape -1 への字・-0.5 締めた口・0 以上 ふだん）で替える。
OPEN_ON = (.07, .08)
VOWELS = {'open': 0, 'i': 1, 'u': 2, 'e': 3, 'o': 4}


def vowel_keys(k):
    return sorted({0, 4} | {round(k + d, 3) for d in (-.51, -.49, .49, .51) if 0 < k + d < 4})


A_LEVELS = {'a25': (.08, .30), 'a50': (.31, .60), 'open': (.61, 1)}
for layer, k in [('mouth-' + n, k) for n, k in VOWELS.items()] + [('mouth-a25', 0), ('mouth-a50', 0)]:
    if k == 0:
        lo, hi = A_LEVELS[layer.split('-', 1)[1]]
        ok = sorted({0, 1} | {OPEN_ON[0] if lo == .08 else round(lo - .01, 3), lo, hi} | ({round(hi + .01, 3)} if hi < 1 else set()))
        fo = lambda o, lo=lo, hi=hi: 1 if lo <= o <= hi else 0  # noqa: E731
    else:
        ok = [0, OPEN_ON[0], OPEN_ON[1], 1]
        fo = lambda o: step(o, OPEN_ON[1], OPEN_ON[0])  # noqa: E731
    grid(layer, [('ParamMouthOpenY', ok), ('ParamMouthVowel', vowel_keys(k))],
         lambda o, v, fo=fo, k=k: fo(o) * step(abs(v - k), .49, .51))
SHAPES = {'mouth-frown': (-1, -.6, -.5), 'mouth-flat': (-.5, -.2, -.1), 'mouth-closed': (-.1, 1, 1)}
for layer, (a0, a1, _) in SHAPES.items():
    sk = [-1, -.6, -.5, -.2, -.1, 1]

    def fs(s, a0=a0, a1=a1):
        return 1 if a0 <= s <= a1 else 0
    grid(layer, [('ParamMouthOpenY', [0, OPEN_ON[0], OPEN_ON[1], 1]), ('ParamMouthShape', sk)],
         lambda o, s, fs=fs: step(o, OPEN_ON[0], OPEN_ON[1]) * fs(s))
# 腕の関節（方針 §6.3）。自動リグ（legacy-standard の modifier stack）の腕は ParamArm*Swing の揺れだけで関節が無く、
# skeleton は modifier stack では組まれず、足場（rig.scaffold）は腕のメッシュを別の親へ移すのを拒む。
# そこで modifier stack を最後まで適用して通常の内容に確定し（psd2live が適用前後で結果が同じことを検証する）、
# 肩・肘・手首の回転デフォーマと広袖の回転を足す。角度は画面上の時計回りが正。
# 部品名の腕はキャラクター基準（armL = キャラの左 = 画面右）。関節は段1 の腕の試作と同じ原画 px。
stack = run('modifier_stack', {}, 'modifier-stack', required=True)
run('modifier_apply', {'id': stack['entries'][-1]['id']}, 'modifier-apply', True, True)
# 隠れ部分の下地を持ち主の髪の鎖に乗せる（draft11）。hair/chains は下地の層にも別の振り子の鎖を作るので、
# 下地が持ち主と違う長さ・違う位相で揺れ、髪を振ると腕の後ろ・三つ編みの付け根で下地（筋・金の縁の色）が
# 持ち主の外へはみ出したり持ち主の後ろから出たりする。下地のメッシュを持ち主の鎖の warp の子へ付け替え
# （canvas の位置のまま。中立は変わらない）、空になった下地の鎖の warp と振り子を消す。
# 持ち主は段1 の部品で下地の外周 6px に接する画素がいちばん多い髪の層（armL-under は hairSR-rest 4,884 > hairR-back 3,024）。
UNDER_OWNER = {
    'hairR-under': 'hairR-back', 'hairR-back-under3': 'hairR-back', 'hairSR-rest-under3': 'hairSR-rest',
    'armL-under': 'hairSR-rest', 'armR-under': 'hairSL-back', 'hairSL-back-under3': 'hairSL-back',
    'head-under': 'hair-back', 'hair-back-under3': 'hair-back', 'sakura-tassel-under': 'sakura-tassel',
}
if os.environ.get('UNDER_FOLLOW', '1') == '1':
    applied = inspect_all('objects', 'objects-applied')
    by_layer = {x.get('layerId'): x for x in applied if x.get('layerId')}
    own_warps = {}
    for under, owner in UNDER_OWNER.items():
        own_warps[under] = by_layer[under]['parentId']
        run('object_edit_appearance', {'edits': [{'action': 'bind', 'kind': 'mesh', 'id': by_layer[under]['target'].split(':', 1)[1],
                                                  'parent_id': by_layer[owner]['parentId'], 'space': 'canvas'}]},
            'under-follow-' + under, True, True)
    # 下地だけの鎖（振り子とその warp）を消す。warp 名・振り子 ID は層 ID を含む（…:Back:10:armL-under:…）。
    groups = run('workspace_inspect', {'scope': 'physics'}, 'physics-before-under', required=True)['groups']
    for under in UNDER_OWNER:
        for g in groups:
            if (':' + under + ':') in bytes.fromhex(g['id'].rsplit(':', 1)[1]).decode(errors='ignore'):
                run('physics_delete', {'id': g['id']}, 'under-physics-' + under + '-' + g['id'][-8:], True, True)
        run('rig_edit_structure', {'edits': [{'action': 'delete', 'kind': 'warp', 'id': own_warps[under]}]},
            'under-warp-' + under, True, True)
# 三つ編みの振れ幅（BRAID_SWING、振り子の出力の倍率）。三つ編みは胸の上に乗って垂れるので、ほかの髪と同じ大きさで
# 振ると胸を横切り、下の下地（braid-under: 三つ編みの形に塗った胸の布の続き）が大きく見える。
BRAID_SWING = float(os.environ.get('BRAID_SWING', '0.5'))
if BRAID_SWING != 1:
    groups = run('workspace_inspect', {'scope': 'physics'}, 'physics-before-braid', required=True)['groups']
    for g in groups:
        name = bytes.fromhex(g['id'].rsplit(':', 1)[1]).decode(errors='ignore')
        if ':Tail:' in name and ':braid' in name and not name.endswith(':Y'):
            for o in g['outputs']:
                o['scale'] = round(o['scale'] * BRAID_SWING, 4)
            run('physics_put', {'id': g['id'], 'outputs': g['outputs']}, 'braid-swing-' + name.rsplit(':', 2)[-2] + '-' + name[-1], True, True)
params_now = {p.get('id') for p in inspect_all('parameters', 'parameters-cheek')}
if 'ParamCheek' not in params_now:
    run('parameter_create', {'parameter_id': 'ParamCheek', 'name': 'ParamCheek', 'min': 0, 'max': 1, 'default': 0}, 'param-ParamCheek', True, True)
run('keyform_apply', {'changes': [{'op': 'set', 'target': mesh('cheek-blush-strong'), 'key': {'ParamCheek': v}, 'channels': {'opacity': v}}
                                  for v in (0, 1)]}, 'cheek-key', True, True)
# 眉の上下（ParamBrowLY/RY、-1 下げ〜1 上げ）: 自動リグ（brow/legacy）の眉の動きは小さく（review-v1 で ±1 の変化 516 画素）、
# 怒り・困りが中立と同じに見えた。段1 で確かめた範囲（上げ 6・下げ 4 原画 px、眉の下は face の肌）に合わせ、
# 眉のメッシュの ±1 のキーを中立の形から縦に平行移動した形に作り直す。眉の角度（ParamBrowLAngle/RAngle、-1 内側下げ〜1 内側上げ）は
# 内側の端だけ BROW_TILT 原画 px 上下させる。部品名は画面基準（browL = 画面左 = キャラの右眉 = ParamBrowRY）。
BROW_UP, BROW_DOWN, BROW_TILT = (float(os.environ.get(k, d)) for k, d in (('BROW_UP', '6'), ('BROW_DOWN', '4'), ('BROW_TILT', '4')))
brow_info = {}
for layer, side, inner in (('browL', 'R', 1), ('browR', 'L', 0)):
    y, ang = f'ParamBrow{side}Y', f'ParamBrow{side}Angle'
    for pid in (y, ang):
        if pid not in params_now:
            run('parameter_create', {'parameter_id': pid, 'name': pid, 'min': -1, 'max': 1, 'default': 0}, 'param-' + pid, True, True)
    im = next(x for x in json.loads((LAYOUT / 'layout.json').read_text())['layers'] if x['id'] == layer)
    h = im['image']['height']  # 原画 px（切り出しの余白込み）。landmarks の縦はメッシュの入力範囲の高さに対する割合
    brow_info[layer] = h
    # 眉のメッシュは ParamBrow?Y に直接つながっているので、角度も同じメッシュに 2 軸（Y × 角度）の 9 通りのキーで持たせる。
    for v in (-1, 0, 1):
        for t in (-1, 0, 1):
            dy = -BROW_UP / h if v > 0 else BROW_DOWN / h if v < 0 else 0
            ti = -t * BROW_TILT / h
            key = {y: v, ang: t}
            run('keyform_apply', {'changes': [{'op': 'reset', 'target': mesh(layer), 'key': key, 'to': 'rest'}]},
                f'brow-rest-{layer}-{v}-{t}', True, True)
            if v or t:
                run('rig_deform', {'changes': [{'target': mesh(layer), 'key': key, 'operations': [
                    {'type': 'landmarks', 'from': [[inner, .5], [1 - inner, .5]],
                     'to': [[inner, round(.5 + dy + ti, 4)], [1 - inner, round(.5 + dy, 4)]]}]}]},
                    f'brow-move-{layer}-{v}-{t}', True, True)
PX = 1536 / 1143  # 原画 px → キャンバス単位


def canvas(p):
    return [round(p[0] / PX, 2), round(p[1] / PX, 2)]


ARMS = {
    # side: (画面上で外へ上げる向き, 関節 [肩, 肘, 手首] の原画 px, 上腕側の部品)
    'L': (-1, [(985, 750), (1040, 1045), (1130, 1242)], ['armL-upper', 'armL-upper-under3', 'armL-upper-fill']),
    'R': (1, [(575, 700), (520, 985), (408, 1238)], ['armR-upper', 'armR-upper-fill']),
}
HAND_FORMS = ('open', 'half', 'fist', 'point')
HAND_EDGE = 0.45
FILL_FROM, FILL_TO = 30, 60
SLEEVE_CAP = float(os.environ.get('SLEEVE_CAP', '30'))  # 広袖・肩鎧は 30·tanh(上腕の角度/30) 度まで（段1 の腕の試作 v1）
for side, (out, (shoulder, elbow, wrist), upper) in ARMS.items():
    a, b, h = f'ParamArm{side}A', f'ParamArm{side}B', f'ParamHand{side}'
    for pid, name, lo, hi in ((a, f'Arm {side} shoulder', -30, 120), (b, f'Arm {side} elbow', 0, 140), (h, f'Hand {side} wrist', -60, 60)):
        run('parameter_create', {'parameter_id': pid, 'name': name, 'min': lo, 'max': hi, 'default': 0}, 'param-' + pid, True, True)
    fore, sleeve = f'arm{side}-forearm', f'arm{side}-sleeve'
    hands = [f'arm{side}-hand-{h}' for h in HAND_FORMS]
    plain = lambda layers: [mesh(x).split(':', 1)[1] for x in layers]  # noqa: E731
    rotations = [
        (f'RotArm{side}Shoulder', upper + [fore] + hands, shoulder, a, [(-30, -30 * out), (0, 0), (120, 120 * out)]),
        (f'RotArm{side}Sleeve', [sleeve], shoulder, a,
         [(v, round(SLEEVE_CAP * math.tanh(v / SLEEVE_CAP) * out, 3)) for v in (-30, -15, 0, 15, 30, 45, 60, 90, 120)]),
        (f'RotArm{side}Elbow', [fore] + hands, elbow, b, [(0, 0), (140, -140 * out)]),
        (f'RotHand{side}', hands, wrist, h, [(-60, -60), (0, 0), (60, 60)]),
    ]
    for rid, layers, origin, param, keys in rotations:
        run('canvas_rotation', {'id': rid, 'name': rid, 'meshes': plain(layers), 'add_to': 'parent_of_selected',
                                'origin': canvas(origin)}, 'rot-' + rid, True, True)
        run('keyform_apply', {'changes': [{'op': 'set', 'target': 'rotation:' + rid, 'key': {param: v}, 'geometry': {'angle': ang}}
                                          for v, ang in keys]}, 'rot-key-' + rid, True, True)
    # 上腕の埋め（create_layout.py）: 中立では出さず、肩 FILL_FROM〜FILL_TO 度で出す（広袖の下から上腕が出る角度）。
    run('keyform_apply', {'changes': [{'op': 'set', 'target': mesh(f'arm{side}-upper-fill'), 'key': {a: v}, 'channels': {'opacity': o}}
                                      for v, o in ((-30, 0), (FILL_FROM, 0), (FILL_TO, 1), (120, 1))]}, f'fill-key-{side}', True, True)
    # 手の形: ParamHand{L,R}Form（0 開き・1 半握り・2 拳・3 指さし）で段1 の差分を不透明度で切り替える。
    # 形が違う手を半透明で重ねると二重に見えるので、整数の ±HAND_EDGE の外はほぼ切替（幅 0.1）。
    form = f'ParamHand{side}Form'
    run('parameter_create', {'parameter_id': form, 'name': f'Hand {side} form', 'min': 0, 'max': len(HAND_FORMS) - 1, 'default': 0},
        'param-' + form, True, True)
    for k, layer in enumerate(hands):
        keys = sorted({(0, 0), (len(HAND_FORMS) - 1, 0)} - {(k, 0)} | {(k, 1)}
                      | {(round(k + sgn * HAND_EDGE, 3), 1) for sgn in (-1, 1) if 0 < k + sgn * HAND_EDGE < len(HAND_FORMS) - 1}
                      | {(round(k + sgn * (HAND_EDGE + .1), 3), 0) for sgn in (-1, 1) if 0 < k + sgn * (HAND_EDGE + .1) < len(HAND_FORMS) - 1})
        run('keyform_apply', {'changes': [{'op': 'set', 'target': mesh(layer), 'key': {form: v}, 'channels': {'opacity': o}} for v, o in keys]},
            'hand-key-' + layer, True, True)
    # 肘: 見えている上腕と前腕の継ぎ目の頂点を glue でつなぐ（つながないと肘を曲げたとき継ぎ目が離れる）。
    run('canvas_glue', {'mesh_a': plain([upper[0]])[0], 'mesh_b': plain([fore])[0], 'distance': 8}, 'glue-elbow-' + side, True, True)
# 頭の傾き（ParamAngleZ）で三つ編みが頭と一緒に丸ごと振れ、さらに下の後ろ髪の補正（FOLLOW_SHIFT）も三つ編みに及ぶ
# （三つ編みは Back Hair Follow → Physics の下）。三つ編みのメッシュに傾きのキーを足し、根元（上端の中央）と先（下端の中央）を
# 別々にずらして（landmarks）、根元は頭に付いて動き、先は胸の上にほぼ垂れたままにする。
# BRAID_TOP / BRAID_BOT: 傾き +30 での根元・先の横の移動（三つ編みの入力範囲の幅に対する割合）。
# 根元は 0（draft8）: 三つ編みは上端で hair-back と突き合わせで、どちらも同じ後ろ髪の変形器の下なので、根元を動かさなければ
# hair-back と一緒に動き切り口がずれない。draft6/7 の -0.9 は根元を横にだけずらしたため、傾けると上端の水平な切り口が
# hair-back から縦横にずれて角ばった段・暗い下地が見えた。先は -1.1 のまま（胸の上にほぼ垂れる）。
# 回転デフォーマを後ろ髪の warp の下に入れる案は、三つ編みが剛体になって中立の見え方が変わる（先が約 7 単位ずれる）ので使わない。
BRAID_TOP = float(os.environ.get('BRAID_TOP', '0'))
BRAID_BOT = float(os.environ.get('BRAID_BOT', '-1.1'))
for layer in ('braidL', 'braidR'):
    for v in (-30, 30):
        s = v / 30
        run('keyform_apply', {'changes': [{'op': 'reset', 'target': mesh(layer), 'key': {'ParamAngleZ': v}, 'to': 'rest'}]},
            f'braid-rest-{layer}-{v}', True, True)
        run('rig_deform', {'changes': [{'target': mesh(layer), 'key': {'ParamAngleZ': v},
                                        'operations': [{'type': 'landmarks', 'from': [[0.5, 0], [0.5, 1]],
                                                        'to': [[round(0.5 + BRAID_TOP * s, 4), 0], [round(0.5 + BRAID_BOT * s, 4), 1]]}]}]},
            f'braid-tilt-{layer}-{v}', True, True)
# 後ろ髪（膝まで）: hairRollHold 100% でも、頭の傾き 13° で肩〜腰の髪の外形が 40〜80 キャンバス単位横へ動く
# （回転の打ち消しの中心が頭の回転の中心と違うため、平行移動が残る）。Back Hair Follow の格子の傾きのキーで、
# 肩下〜腰の帯（格子の正規化 y が FOLLOW_Y0〜FOLLOW_Y1、FOLLOW_FEATHER でなじませる）だけを逆向きにずらす
# （FOLLOW_SHIFT: 傾き +30 での格子の幅に対する割合。ずれは肩下〜腰の中ほどが膨らむ形で、髪先はあまり動かない）。
FOLLOW_SHIFT = float(os.environ.get('FOLLOW_SHIFT', '0.15'))
if FOLLOW_SHIFT:
    follow = [x['target'] for x in objects if x['target'].startswith('warp:') and 'HairBackFollow' in bytes.fromhex(x['target'].rsplit(':', 1)[1]).decode(errors='ignore')]
    assert len(follow) == 1, follow
    y0, y1, feather = (float(os.environ.get(k, d)) for k, d in (('FOLLOW_Y0', '0.43'), ('FOLLOW_Y1', '0.78'), ('FOLLOW_FEATHER', '0.08')))
    changes = [{'target': follow[0], 'key': {'ParamAngleZ': z, 'ParamAngleX': ax, 'ParamAngleY': ay, 'ParamBodyLean': bl},
                'operations': [{'type': 'translate', 'delta': [round(FOLLOW_SHIFT * z / 30, 4), 0],
                                'selection': {'rect': [-0.5, y0, 2, y1], 'feather': feather}}]}
               for z in (-30, 30) for ax in (-45, 0, 45) for ay in (-30, 0, 30) for bl in (-10, 0, 10)]
    run('rig_deform', {'changes': changes}, 'follow-shift', True, True)
for scope in ['parameters', 'layers', 'objects', 'physics', 'project']:
    inspect_all(scope, scope) if scope in ('layers', 'objects') else run('workspace_inspect', {'scope': scope}, scope)
run('expression_list', {}, 'expressions')
run('motion_list', {}, 'motions')
run('project_save_as', {'path': str(OUT / (NAME + '.psd2live'))}, 'save', True, True)
c.close()
