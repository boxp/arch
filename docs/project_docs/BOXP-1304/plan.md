# BOXP-1304: コハコ用 Android 中継アプリ試作（端末状態・メディア操作と曲名検索通知）

仕様の正本: Obsidian `Projects/kohako-android-relay/relay-spec.md`（spec_feature: `kohako-android-relay`）。
BOXP-1301 の本人回答（owner-entry の推奨 6 点すべて採用）を反映済み。

## 方針

家の BFF（`apps/kohako-studio/bff`）に「スマホ中継の依頼箱」を置き、本人の Android 中継アプリが受け取って実行し、結果を返す。
画面補助・通知読取・位置取得は使わない。Even AI は依頼のみ（状態・再生操作）、承認は kohako-home の画面だけ。
本人が機能別に ON にした後の状態確認と再生操作だけは都度の承認なし。曲名指定は端末の通知から YouTube Music の検索結果を開く（1〜2 タップ）。
端末の認証（登録した鍵の署名）と端末側の即時停止を維持する。

## 段階

1. PR1（#17012、マージ済み）: 依頼箱の本体 `src/phone-relay.ts`、仕様の例のテスト、Lean モデル（`contract/phone-relay-model`）と並びの照合、Lean の CI。
2. PR2（#17013、マージ済み）: 依頼箱の HTTP 口（本人・Even・端末）と端末の資格確認、server への組み込み。
3. PR3: Android 中継アプリ（`apps/kohako-phone-relay`、Kotlin・追加ライブラリなし）と本人用の導入手順（README）、受け取りの処理待ち中の切断の修正。
4. PR4: APK を作る CI（`.github/workflows/build-kohako-phone-relay.yml`）。CI 定義の変更なのでマージは本人確認（D-4）。
5. 以降: 配備（端末用 Access service token・家の設定）、家の画面（登録・機能の ON/OFF・許可）、Hermes 道具（コハコ起点の依頼）。

本人端末への導入・設定変更・機能の有効化は本人に委ねる。

## 検証の分担

- 仕様: relay-spec.md の例と状態遷移図・決まり 1〜8。
- Lean: 不変条件（停止中・機能 OFF・未登録で待ちが残らない）、終わった依頼は変わらない、受付・受け取り・結果・許可の条件、1 回だけ渡す、期限後は渡さない。
- 実装: 仕様の例の unit test と、Lean が出す長さ 4 までの並び 88,740 本の照合（並びの上でだけ一致）。
- TLA+ は使わない: 実装は操作を 1 本の待ち行列で 1 つずつ行い、BFF は 1 つだけ動く。本当の並行・複数 BFF・保存失敗は対象外。
