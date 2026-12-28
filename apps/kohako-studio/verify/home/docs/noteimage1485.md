# noteimage1485.mjs（BOXP-1485: 資料の画像 13 枚と 1 枚 30 MiB）

合成のノート（画像 13 枚、うち 8 枚が 5 MiB 超、最大 30 MiB ちょうど、`../../` と `attachments/` の参照）を、`nginx.conf` → 家の BFF → Hermes の plugin（`noteimage1485-hermes.py` が本物の plugin を aiohttp で動かす）の順に通し、PC（1440×900）とスマホ（390×844）で全数出ること・原本と同じバイトであること・開いた瞬間に全部を取りに行かないことを確かめる。BFF と plugin の最大メモリも出す。

```sh
(cd apps/kohako-studio/bff && npm run build) && (cd apps/kohako-studio/web && npm run build)
# Playwright 1.56 と aiohttp の入った Python、nginx.conf で動く 8080 の nginx（上流 127.0.0.1:8787、/srv/www/kohako = web/dist）を用意して
PLUGIN=<lolice の plugins/kohako-vault-image/__init__.py> PYTHON=<python> node apps/kohako-studio/verify/home/noteimage1485.mjs <出力先（vault の外）>
```

`VAULT` と `NOTE_PATH`（vault 相対パス）を渡すと実際のノートで同じ確認をする。結果にパスや本文は出ないが、画面の写しには写るので公開しない。
