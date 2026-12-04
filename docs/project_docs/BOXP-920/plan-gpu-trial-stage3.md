# BOXP-920 段階3: golyat-3 隔離 Unity の本人限定入口と検証用イメージ（CD-10）

仕様: Obsidian vault `Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md` §6。

## 目的
golyat-3 の内蔵 GPU（VirtualGL 経由、段階2b で vgl-ok）で、Unity の UI Toolkit（上部ツールバー・VRChat SDK パネル）が白くならずに描けるかを、公開サンプルだけの試験プロジェクトで本人が確かめる。

## この PR（arch）
1. `terraform/cloudflare/b0xp.io/vrchat-unity/gpu-trial.tf`: `vrchat-unity-gpu-trial.b0xp.io` の専用 tunnel・本人限定 Access（既存と同じ email＋GitHub IdP）・tunnel 側 JWT 検証・DNS・SSM token。既存資源は変えない（plan は追加だけが合格条件）。
2. `docker/vrchat-unity-gpu-trial`: Hub を `vrchat-unity-vgl`（vglrun -d の決め方は §5.2 と同じ）経由で起動、Sign in 用 Firefox は VirtualGL を外す。本番イメージ・Deployment は不変。
3. 部品の試験 `tests/vgl-test.sh` を ローカルで実行（CI 定義と terraform を同じ PR で変えられないため workflow への追加は別途）。

## 次（lolice、別 PR）
隔離名前空間に cloudflared・ExternalSecret・検証用 Unity（golyat-3・i915 1・特権なし）・PVC 2つ・試験プロジェクト作成 init。本人が Hub サインイン→試験プロジェクトでツールバーと SDK パネルを確認→ライセンス返却。試験後に入口・名前空間・プラグインを撤去。

## 範囲外
代理ログイン・Build・アップロード・現用環境への適用・VRChat ログイン。

## 形式手法
Lean・TLA+ 不使用（宣言的な追加と1回きりの作成処理のみで、並行・順序の規則が無い）。
