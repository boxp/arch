# BOXP-1557: kohako CLI の「登録した端末」

仕様の正本: Obsidian `Projects/is01/kohako-cui-trusted-device.md`（**提案。本人の判断の前**）。ここには作り方と反映の順だけを書く。

## 何をするか

IS01・PC で QR の本人ログインを 1 回通した後、`^G` でその端末を登録する。以後は CLI や端末を再起動しても QR なしで開ける。失くした端末は、家の画面の 設定 →「登録した端末」から 1 台ずつ失効する。登録しなければ、これまでどおり。

## 反映の前に本人が決めること

1. 端末に鍵のファイルを 1 つ残してよいか（「長期の秘密を端末に残さない」の例外）
2. Cloudflare Access に、登録端末だけが通れる入口を 1 つ足してよいか
3. 期限（提案: 登録から 90 日、30 日使わなければそれより早く）
4. 登録端末の発言で使える道具（提案: 眼鏡と同じ範囲）

**決まるまで、この PR と lolice の PR は merge しない**（この PR を merge すると Terraform が適用される）。

## 作り方

| 部分 | 場所 |
|---|---|
| 端末の鍵と署名、`^G` の画面 | `docker/codex-workspace/kohako-cui/src/device.mjs`・`api.mjs`・`app.mjs` |
| 登録簿（公開鍵・名前・時刻だけ）、署名の確認、できることの絞り込み | `apps/kohako-studio/bff/src/cli-devices.ts`・`cli-devices-http.ts` |
| 一覧と失効の画面、履歴の「登録端末 IS01」 | `apps/kohako-studio/web/src/home/cli-devices.ts` |
| 入口 | `apps/kohako-studio/nginx.conf`、`terraform/cloudflare/b0xp.io/even-g2-lab/kohako_cli_device.tf`・`tunnel.tf` |
| 合い鍵を BFF へ渡す | lolice `argoproj/kohako-studio/` |
| 順序のモデル（TLA+） | `tests/codex-workspace/tla-kohako-cui-model/KohakoCliDevice.tla` |
| 署名する文の約束（家と CLI の試験が同じ物を見る） | `apps/kohako-studio/bff/contract/cli-device-v1.json` |

- 入口は 2 重。外側は Access の service token（登録した端末で共通）、内側は端末ごとの P-256 の鍵の署名。スマホ中継（BOXP-1304）と同じ形。
- 登録端末の発言は、Hermes へ渡す本文の 1 行目で眼鏡と同じ道具の表に絞られる（lolice の `kohako-g2-context` は変えない）。操作の許可は、登録端末の入口に口が無い。
- 合い鍵の環境変数が無い間、BFF はこの機能を閉じたまま動く。CLI の `^G` は「この家では、まだ登録できません」と出る。

## 反映の順（決まった後）

1. この PR を merge する。Terraform が入口・合い鍵・SSM を作り、家の画面・BFF のイメージと `dist/kohako` が新しくなる。
2. lolice の PR を merge する。BFF が 1 回再起動し、合い鍵を受け取って機能が開く。合い鍵の Secret が後からできた時は、reloader が BFF を起動し直す。
3. 登録・再起動・失効・再接続の拒否を、検証用の PC の環境から本番の入口で確かめ、試しの登録を失効する。
4. 仕様の提案を現行の仕様（`kohako-cui-spec.md`）へ移す。実機（IS01）の確認は BOXP-1509 の窓口で行う。

## 入口の合い鍵の手入れ

- 期限は 1 年。切れる前に Cloudflare の service token を [Refresh](https://developers.cloudflare.com/cloudflare-one/access-controls/service-credentials/service-tokens/#renew-service-tokens) すると、番号も秘密も変わらずに延びる。端末の作業は要らない。
- 切れても端末の鍵は消えない。CLI は「入口で断られました」と出し、QR ログインで使える。
- 漏れた時は Terraform の `client_secret_version` を上げる。5 分以内に家へ届き、reloader が BFF を起動し直す。登録した端末は、その後に QR を通して `^G` で新しい合い鍵を受け取る。

## 戻し方

lolice の PR を戻すと機能が閉じる（登録簿は残るが使われない）。入口ごと消す時は、その後でこの PR の Terraform の部分を戻す。逆の順でも、家のほかの更新は止まらない（入口は Cloudflare で閉じ、BFF は次の起動から閉じる）。
