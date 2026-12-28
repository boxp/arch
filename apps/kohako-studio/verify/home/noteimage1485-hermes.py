"""BOXP-1485: serve the real kohako-vault-image plugin with aiohttp, without Hermes. usage: <plugin __init__.py> <port>"""
import importlib.util
import sys
import types

from aiohttp import web

spec = importlib.util.spec_from_file_location('plugin', sys.argv[1])
plugin = importlib.util.module_from_spec(spec)
spec.loader.exec_module(plugin)
app = web.Application()
adapter = types.SimpleNamespace(
    _api_key='k',
    _check_auth=lambda r: None if r.headers.get('Authorization') == 'Bearer k' else web.json_response({}, status=401))
plugin._wire(app, adapter)
web.run_app(app, host='127.0.0.1', port=int(sys.argv[2]), print=None)
