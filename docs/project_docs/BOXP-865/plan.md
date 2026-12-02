# BOXP-865: VRChat アバター用 Unity Editor を lolice で動かす（段階 1・1.5）

正本の計画は Obsidian vault `Projects/vrchat-avatar-on-lolice/plan.md`（BOXP-866 で具体化）。
今回の承認範囲は **段階 1（基盤）と段階 1.5（公開サンプルの空プロジェクトでの Windows 向けビルド）だけ**。

## 変更（2 リポジトリ）

- boxp/arch
  - `docker/vrchat-unity/`: `unityci/editor:ubuntu-2022.3.22f1-windows-mono-3.2.2`（digest 固定）に
    Xvfb / openbox / x11vnc / noVNC と Unity Hub 3.22.6（Electron 版、公式 deb、sha256 固定）と gnome-keyring を足したイメージ。非 root。
    Hub 4.0.x（GPUI ネイティブ版）は Xvfb + llvmpipe で窓が黒いまま描画されなかったので使わない（ローカル検証）。
    プロジェクト・素材・認証情報は入れない（workflow で COPY/ADD を検査）。
  - `.github/workflows/build-vrchat-unity-image.yml`: `ghcr.io/boxp/arch/vrchat-unity`（main のみ push）。
  - `terraform/cloudflare/b0xp.io/vrchat-unity/`: 専用 tunnel・DNS・本人限定 Access（session 4h）・
    cloudflared の JWT 検証・SSM `vrchat-unity-tunnel-token`。lean-reading を雛形にした。
- boxp/lolice
  - `argoproj/vrchat-unity/`: namespace、PVC 2 本、Deployment `unity-editor`（replicas 0 既定、golyat-4）、
    noVNC Service（操作 6080 / 閲覧専用 6081）、cloudflared、ExternalSecret、Calico NetworkPolicy、
    段階 1.5 用の決まった操作の口（`ops/`）、README。
  - `argoproj/codex-workspace/networkpolicy.yaml`: 閲覧専用 noVNC（6081）への egress だけを追加。

## 判断

- PVC は 2 本に分ける（BOXP-865 TD-01）。`vrchat-unity-project`（/work）はプロジェクト一式で将来の
  Longhorn Backup（既存 BackupTarget default）候補。`vrchat-unity-home`（/home/unity）は Unity / VRChat の
  再利用できる認証状態と machine-id で、バックアップ対象にしない。いまはどちらにも backup job を付けない。
- runner（codex-workspace）の SA は他 namespace の exec / patch を持たないので、権限は足さない。
  replicas と段階 1.5 の試験要求（`ops/request-id`）は git の PR で切り替える。画面確認は閲覧専用 noVNC だけ。
- machine-id は HOME の PVC 上の値を subPath で `/etc/machine-id` に差し込み、hostname も固定する。
- requests は golyat-4 の空き（CPU 約 2.9 / メモリ約 27GiB）に収まる 2 CPU / 8Gi、limits 8 CPU / 16Gi。

## 段階 1.5 の流れ

1. arch の PR を merge → イメージ build・tunnel 作成。
2. lolice の PR でイメージタグを固定して merge（replicas 0 のまま）。
3. replicas 1 の PR → noVNC で Hub が出ることを確認 → Owner に Hub サインインと Personal 取得を依頼。
4. Pod 作り直しでライセンスが残ることを確認。
5. `ops/request-id` を変える PR → 空プロジェクト作成・SDK 3.10.1・Robot Avatar を `Build`（アップロードなし）。
6. 結果を Notes に記録し、replicas 0 に戻して報告。段階 2 以降へは自動で進まない。

## 仕様先行・Lean / TLA+ の判断

インフラ構成（マニフェスト・イメージ・Terraform）と、外部（Unity / VRChat SDK）の応答で決まる試験手順だけで、
小さな状態機械として述べられる規則が無いので、Lean モデルと TLA+ は使わない。検証は kustomize build /
kubectl dry-run / 静的ゲート / ローカルのイメージ build と起動、配備後の実機確認で行う。

## TD-02: Unity Hub の Sign in が「Signing in...」で止まる

- 原因（配備中イメージ `sha-4137839` で再現）: Hub 3.x の Sign in は外部ブラウザで Unity ID のページを開き、
  ログイン後に `unityhub://` で Hub に戻る方式。イメージにブラウザが無く、`xdg-open https://…` が
  `no method available`（rc=3）で失敗するため、Hub は待ったまま進まない。`unityhub://` の受け手（unityhub.desktop）は登録済み。
- 対処: Firefox ESR 153.8.0esr（日本語版、Mozilla 公式 tarball を sha256 固定）を入れ、`/etc/xdg/mimeapps.list` と
  `BROWSER` で既定ブラウザにする。`unityhub://` で起動される Hub は `--no-sandbox --disable-gpu` を付ける
  （Pod は no_new_privs なので SUID sandbox が使えない）。Firefox の自動更新・テレメトリ・パスワード保存は policies.json で切る。
- 確認（ローカル、Pod と同じく no-new-privileges / cap-drop ALL）: `xdg-open https://example.com/` で Firefox が開いて描画、
  `xdg-open unityhub://v1/…` で 2 つ目の Hub が起動直後に閉じ、URL が先に動いている Hub に渡ることを Hub のログで確認。
  利用規約の同意・Unity ID でのログインはしていない（Owner が noVNC で行う）。
- Firefox のプロファイル（Unity ID のセッションを含み得る）は HOME の PVC（`vrchat-unity-home`、バックアップ対象外）に残る。

## TD-05: 公式 Unity CLI 1.1.0 を Editor 環境に入れる（Owner 選択 A）

- 範囲: イメージに CLI を入れて配備し、実環境で版と `--help` が出ること、既存 PVC・Hub のサインイン・ライセンスが
  残ることを確かめるまで。runner は CLI のログイン・Editor 操作・ビルド・VRChat 関連の操作をしない（チケットの CD-01 / CD-02）。
  CLI を使うのは Owner 本人（noVNC の端末）。
- arch: `docker/vrchat-unity/Dockerfile` に公式 apt（hub.unity3d.com、suite unstable）の `unity-cli_1.1.0_amd64.deb` を
  sha256 固定（`191c017c…497ec`。Unity の鍵 `A08C A7CD 4D00 6A41 28EC 2850 BE3E 6EA5 34E8 243F` で署名された
  InRelease → Packages の値と一致）で入れる。postinst が足す apt の更新元（`unity-cli.sources`）は消して版を固定する。
  `UNITY_CLI_SKIP_SETUP=1` で AI クライアント向けの自動設定をしない。
- 送信停止: `DO_NOT_TRACK=1`・`UNITY_NO_CLI_INVOKED_TELEMETRY=1`・`UNITY_NO_CRASH_REPORT=1`・`UNITY_NO_UPDATE_CHECK=1`・
  `UGS_CLI_TELEMETRY_DISABLED=1`・`UNITY_NO_AGENT_HINTS=1` をイメージの ENV に入れる（Pod の egress は 443 が開いているため）。
- lolice: イメージのタグ更新（Pod 作り直し）。init container が termination message に `unity-cli: version=… help-rc=…` を書く
  （一時 HOME・送信停止の環境変数つきで `--version` と `--help` だけ実行。home PVC の Hub の設定に CLI のログを書かない）。
  あわせてライセンスの確認パスを実際の置き場所 `~/.config/unity3d/Unity/licenses` に直す。
- 確認（手元、配備中イメージ sha-eff83c6 に同じ層を足したもの、`--network none`・cap-drop ALL・no-new-privileges・uid 1000）:
  init スクリプトが `unity-cli: version=1.1.0 help-rc=0 help-lines=116 has-build=1` を出し、HOME には machine-id と
  ライセンスしか残らない。CLI の無い旧イメージでは `unity-cli: not installed`。
- Lean / TLA+: イメージとマニフェストの変更だけで、状態機械として述べる規則が無いので使わない。
