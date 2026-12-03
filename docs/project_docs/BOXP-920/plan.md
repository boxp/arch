# BOXP-920: vrchat-unity の noVNC 操作反映を軽くする（案B）

## 背景

本人が noVNC 上の Unity で VRChat のワンタイム認証を通せないほど操作の反映が遅かった。
TD-02 の調査（読み取りのみ）でホストのリソース圧は否定され、Unity の CPU 描画（llvmpipe）と
x11vnc の画面走査・圧縮が原因候補になった。閲覧専用 VNC で全画面を ZRLE で取ると 1 回
約 530ms（初回約 1030ms、141KiB）かかっていた。

## 変更（本人承認済みの案B・CD-06 の範囲）

- `docker/vrchat-unity/rootfs/etc/vrchat-unity/supervisord.conf`
  - Xvfb を 1920x1080 から 1600x900 に下げる（画素数 約 31% 減）。
  - x11vnc（操作用 5900・閲覧専用 5901）の `-noxdamage` を外し、X DAMAGE の通知で変化箇所を探す。
- それ以外（認証、Unity の起動方法、権限、他 Pod）は変えない。

## 反映と確認

1. この PR を merge → `build-vrchat-unity-image` が `sha-<short>` を push。
2. lolice `argoproj/vrchat-unity/kustomization.yaml` の `newTag` をそのタグに更新する PR。
3. merge 前に、本人の操作中・未保存作業がないこと（noVNC の同時接続 0、Editor のタイトルに未保存印なし）を確かめる。確かめられなければ止める。
4. Argo 同期で Pod を作り直し、閲覧専用 VNC で全画面取得を変更前と同じ測り方で比べ、描画欠け・noVNC の接続退行がないことを画面で確かめる。
5. 本人に案内（ログイン・OTP・アップロードは本人だけ）。

## 仕様・モデル

設定値の変更だけで、状態や順序を持つ規則の追加がないため、仕様の追加・Lean・TLA+ は使わない。確認は実機の比較で行う。
