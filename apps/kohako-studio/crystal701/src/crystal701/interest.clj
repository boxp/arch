(ns crystal701.interest
  "BOXP-1082（spec crystal701-clock §7.11.4）: 関心の語の表。本人が見て直す、公開してよい語だけの決まった表。
  **いまの中身は下書き**（BOXP-1080 の提案 §3.3。vault の Projects のフォルダ名と票の題から作った。会話や X の控えは読んでいない）。
  golyat-4 の候補の点数付けにだけ使う。画面・紙・外への通信には出さない。
  英字の語は前後が英字でない所だけで当たり、大小は区別しない。")

(def wanted
  "出したい話の語。"
  ["AIエージェント" "コーディングエージェント" "エージェント" "Claude" "Codex" "MCP" "LLM" "Qwen" "Gemma" "Llama"
   "Kubernetes" "k8s" "自宅サーバ" "ArgoCD" "Argo CD" "Cloudflare" "Grafana" "Prometheus" "Renovate" "Terraform"
   "障害調査" "障害対応" "ポストモーテム" "形式手法" "形式検証" "Lean" "TLA+"
   "Clojure" "Babashka" "GraalVM" "Rust" "Zig" "Wasm" "WebAssembly" "Linux" "カーネル"
   "ゲームボーイ" "ファミコン" "Z80" "ドット絵" "レトロゲーム" "ホームブリュー"
   "VRChat" "アバター" "画像生成" "スマートグラス"])

(def blocked
  "出さない話の語（題か冒頭にあれば候補にしない）。"
  ["首相" "大臣" "政府" "選挙" "議員" "大使" "政党" "逮捕" "容疑" "事件" "芸能"
   "情報漏えい" "情報漏洩" "おわび" "お詫び"
   "ガチャ" "配信日" "【PR】" "[PR]" "試遊"])
