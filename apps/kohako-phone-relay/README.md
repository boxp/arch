# コハコ中継（Android・試作 v1、BOXP-1304）

家（kohako-home）の依頼箱に置かれた決まった依頼だけを、スマホのほうから取りに来て実行する小さなアプリです。
決まりの正本は Obsidian の `Projects/kohako-android-relay/relay-spec.md`（現行仕様）です。

## できること・できないこと

| 依頼 | 端末ですること |
|---|---|
| `status` | 電池・充電中か・省電力・音楽の音量・マナーモード・おやすみモード・画面・ロック・回線の種類・空き容量を返す（Wi-Fi 名・端末 ID・位置は返さない） |
| `media` | 再生・一時停止・次の曲・前の曲のメディアキーを送る（イヤホンのボタンと同じ。届くのは最後に音を出したアプリ） |
| `search` | 「YouTube Music で『曲名』を探す」通知を出す。タップで検索結果が開く（ロック中は解除が要る） |

- 宣言する権限は `INTERNET`・`ACCESS_NETWORK_STATE`・`FOREGROUND_SERVICE`・`FOREGROUND_SERVICE_SPECIAL_USE`・`POST_NOTIFICATIONS` だけ。画面補助（ユーザー補助）・通知の読み取り・位置・重ねて表示は使いません（単体テストで確かめています）。
- スマホの起動時に自動では動きません。アプリを開いて「開始」を押した時だけ動きます。
- 通知の「止める」かアプリの「止める」で、家やコハコが落ちていても圏外でも、その場で受け取りをやめます。止めた後に受け取ってしまった依頼は実行せず `device_stopped` で断ります。止めた状態は再起動しても残り、スマホでしか戻せません。

## 導入手順（本人の操作）

スマホの設定変更・有効化はご本人が行います。

1. **APK を受け取る**: GitHub Actions の「Build Kohako Phone Relay」の実行結果から `kohako-phone-relay-debug` を取得し、中の `app-debug.apk` をスマホへ移します。
2. **入れる**（Galaxy の場合）:
   - 「設定 › セキュリティとプライバシー › オートブロッカー」が ON だと入れられません。入れる間だけ OFF にし、入れたら ON に戻せます。
   - APK を開いたアプリ（マイファイルなど）に「提供元不明のアプリのインストール」を許可して入れます。
3. **通知を許可する**: アプリの「通知を許可する」。止めるボタンと曲名検索の通知に使います。
4. **止められないようにする**: アプリの「電池の最適化の設定を開く」で「コハコ中継」を「制限なし」に。Galaxy は「設定 › バッテリー › バックグラウンドでの使用制限 › スリープさせないアプリ」にも入れます。
5. **家の資格を入れる**: 家の URL（既定 `https://kohako-studio.b0xp.io`）と、端末用の Cloudflare Access service token の client id・secret を入れて「設定を保存」。値は AWS Systems Manager の Parameter Store（東京 ap-northeast-1）の SecureString `kohako-phone-relay-access`（JSON の `client_id`・`client_secret`）にあります。AWS コンソールで「値を表示」するか `aws ssm get-parameter --name kohako-phone-relay-access --with-decryption --region ap-northeast-1 --query Parameter.Value --output text` で読みます（`aud` は家の側の設定用で、スマホには入れません）。secret はスマホの安全な領域の鍵で包んで保存します。
6. **登録する**: 家の画面で「スマホを登録」を押して出た 8 文字の合い言葉（5 分有効）を入れ、「この端末を登録」。スマホの中で鍵を作り、公開鍵だけを家へ送ります。
7. **始める**: 「開始」（端末で止めていた時は「止めるのをやめて開始」）。家の画面の登録の行に「スマホとつながっています」と出れば使えます。常時表示の通知に「コハコ中継」と「止める」が出ます。
8. **家で機能を ON にする**: 家の画面で `status`・`media`・`search` を必要なものだけ ON にします（既定は全部 OFF）。

登録がうまくいかない時: アプリの一番上の「いまの状態」と「次にすること」、「この端末を登録」のすぐ下の結果を見てください。結果は「Cloudflare Access で断られました」（client id・secret の誤り）、「合い言葉の期限が切れました」「合い言葉が違います」（家の画面で出し直す・入れ直す）、「家の名前が引けません」「時間切れ」（回線）などに分かれます。家の画面の登録の行にも、家に届いた最後の登録の結果が出ます。家の画面に何も出ていなければ、要求は家に届いていません（Access の入口か回線で止まっています）。最後の結果はアプリを閉じても端末を再起動しても残ります。登録に失敗しても前の登録は消えません。

## 更新（0.1.0・0.2.0 から 0.2.1 へ）

0.2.0 は開いた直後に落ちて起動しません（登録の応答を読む正規表現が Android では組み立てられなかったため。0.2.1 で修正）。0.2.0 を入れた人も 0.2.1 に入れ替えてください。

CI の APK は毎回使い捨ての debug 鍵で署名されるため、前の APK に上書きでは入りません（上書きしようとすると「アプリはインストールされていません」と出ます）。

1. いまの「コハコ中継」をアンインストールする（端末の鍵と設定も消えます）。
2. 新しい APK を上の 1〜2 と同じ手順で入れる。
3. 3〜6 をやり直す（client id・secret を入れ直し、家の画面で新しい合い言葉を出して登録。家では前の端末が置き換わります）。
4. アプリの「次にすること」に従って「開始」。

やめる時: 家の画面で「登録を取り消す」、スマホでは「この端末の鍵を消す」、要らなければアンインストール。紛失時は Cloudflare 側の service token も失効させます（boxp/arch `terraform/cloudflare/b0xp.io/even-g2-lab/kohako_phone_relay.tf`）。

## 試作の制限

- **APK は CI の使い捨てのデバッグ鍵で署名されます。** 作り直した APK は上書きで入れられないことがあります。その時はアンインストールしてから入れ直し、登録をやり直してください（本番用の署名鍵の置き場は別の判断）。
- 端末の口（`/kohako/api/v1/phone-relay/device/…`）は端末用の Access application の内側にあり、この token でだけ通ります（本人のログインでは通りません）。家の BFF の設定 `KOHAKO_PHONE_RELAY_ACCESS_CLIENT_ID`・`KOHAKO_PHONE_RELAY_ACCESS_AUD` は boxp/lolice が同じ SSM から渡します。どちらかが無い間は登録が 404 で失敗します。
- 「スマホを登録」・機能の ON/OFF・確認待ちの許可は、家の画面の設定「スマホ中継」欄で行います。
- 実機での動き（ロック中のメディアキー、YouTube Music が終了している時の「再生」、通知のタップ、電池の減り）は本人の実機で確かめます。

## 開発

JDK 17 と Android SDK（platform 35。build-tools は Android Gradle Plugin の既定版）で:

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

- 依頼の読み取り・端末側の一覧・停止の判定・署名の対象・結果の本文は `RelayCore`（Android に依存しない）にあり、単体テストの期待値は仕様から取っています。
- 署名は Android Keystore の P-256（`SHA256withECDSA`、DER を base64）、公開鍵は SPKI DER の base64url。家の BFF（`apps/kohako-studio/bff/src/phone-relay.ts`）の検証と同じ形です。
