# BOXP-1238 資料から戻る

現行仕様 note-preview-spec の F4 に対し、木を深さ0として T（行選択）は tree_replaces、L（文中リンク）は link_pushes、B（戻る）は back_one、X（閉じる）は close_all で証明する。
Lean 4.36 で `lean --run Files.lean > traces.txt`。linknav.test.ts で有効な5操作88列の終端の深さを照合する。木に戻れば次は行選択だけ。実際のブラウザーの非同期遷移、並行操作、描画、スクロール、取得失敗や下書き確認はモデル外。この照合は列挙した範囲に限る。
