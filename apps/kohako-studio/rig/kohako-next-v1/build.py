"""BOXP-1179 段2: kohako-next-v1 のリグを素材一式のレイアウトから 1 回で組む（psd2live MCP）。

手順: レイアウトの読み込み → 網目の外周の余白 → parts.json の役割（part）を layer_classify
→ rig_generate（legacy-standard。modern-standard は袖の布シミュレーションが「動かない」で止まる）
→ 口の差分の不透明度キー → 保存。差分の積み重ね（v1→v11r）は使わない。
"""
import json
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


# 口: 段1 の差分（閉じ口・開き口）を不透明度で切り替える。psd2live の口の生成器は使わない
# （閉じ口の部品は肌ごとの矩形なので、生成器の輪郭線が矩形に付く）。
for target, values in [(mesh('mouth-closed'), [(0, 1), (.08, 0), (1, 0)]), (mesh('mouth-open'), [(0, 0), (.08, 1), (1, 1)])]:
    changes = [{'op': 'set', 'target': target, 'key': {'ParamMouthOpenY': v}, 'channels': {'opacity': o}} for v, o in values]
    run('keyform_apply', {'changes': changes}, 'mouth-key-' + target.replace(':', '-'), True, True)
# 目: 閉じきる手前で上まつ毛・まつ毛の先と白目・虹彩・光を消し、段1 の閉じ線（P6a の差分）だけにする。
# 自動の変形だけだと、つぶした上まつ毛と閉じ線が重なって太く二重の線になる。
# 部品名は画面基準（eyeL = 画面左 = キャラの右目 = ParamEyeROpen）。
for side, param in (('eyeL', 'ParamEyeROpen'), ('eyeR', 'ParamEyeLOpen')):
    for layer, on in ((side + '-lashup', .12), (side + '-lashtip', .12),
                      (side + '-white', .08), (side + '-iris', .08), (side + '-hl', .08)):
        changes = [{'op': 'set', 'target': mesh(layer), 'key': {param: v}, 'channels': {'opacity': o}}
                   for v, o in [(0, 0), (on, 1), (1, 1)]]
        run('keyform_apply', {'changes': changes}, 'eye-key-' + layer, True, True)
for scope in ['parameters', 'layers', 'objects', 'physics', 'project']:
    inspect_all(scope, scope) if scope in ('layers', 'objects') else run('workspace_inspect', {'scope': scope}, scope)
run('expression_list', {}, 'expressions')
run('motion_list', {}, 'motions')
run('project_save_as', {'path': str(OUT / (NAME + '.psd2live'))}, 'save', True, True)
c.close()
