#!/usr/bin/env bb
;; BOXP-1144: the home apply port's `note_write` (create / edit a vault note after the Owner
;; confirmed the path and the diff in the home note consult).
;; Expected values come from the vault spec Projects/kohako-home/note-consult-spec.md
;; (段 3: 書き込みの決まり・口・例 S7〜S9・S11). All notes here are synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs]
         '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/home_apply.bb")

(def token "tok-0123456789abcdef")
(defn sha [s] (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes ^String s "UTF-8"))]
                (apply str (map #(format "%02x" (bit-and % 0xff)) d))))
(defn req [body]
  {:request-method :post :uri "/apply" :headers {"authorization" (str "Bearer " token)}
   :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8"))})
(defn w [m] (merge {:op_id "op-w0000001" :op "note_write"} m))
(defn reason [m] (:reason (home-apply/validate (w m))))

(deftest validate-where-and-what
  (testing "書ける所: vault の .md"
    (is (nil? (home-apply/validate (w {:path "Projects/x/memo.md" :mode "create" :text "# メモ\n"}))))
    (is (nil? (home-apply/validate (w {:path "Projects/x/memo.md" :mode "edit" :base_version (sha "a") :text "b"})))))
  (testing "書けない所（票・盤・ドット・.md 以外・外へ出るパス）"
    (doseq [p ["Tickets/BOXP-1.md" "Boards/Task Board.md" ".obsidian/x.md" "Projects/.hidden/x.md"
               "Projects/x/a.canvas" "../x.md" "/etc/x.md" "Projects//x.md" "a\\b.md" "Projects/x/a (Conflicted copy).md" ""]]
      (is (= "bad_path" (reason {:path p :mode "create" :text "a"})) p)))
  (testing "形"
    (is (= "bad_mode" (reason {:path "a.md" :mode "delete" :text "a"})))
    (is (= "bad_text" (reason {:path "a.md" :mode "create" :text ""})) "空にはできない")
    (is (= "bad_text" (reason {:path "a.md" :mode "create" :text "  \n"})))
    (is (= "bad_text" (reason {:path "a.md" :mode "create" :text (apply str (repeat 48001 "a"))})))
    (is (nil? (reason {:path "a.md" :mode "create" :text (apply str (repeat 48000 "a"))})))
    (is (= "bad_text" (reason {:path "a.md" :mode "create" :text (apply str (repeat 16001 "あ"))})) "48,000 バイトを超える")
    (is (= "bad_base" (reason {:path "a.md" :mode "edit" :text "a"})) "edit には基の版が要る")
    (is (= "bad_base" (reason {:path "a.md" :mode "create" :base_version (sha "a") :text "a"})) "create に基の版は付けない")))

(deftest pure-decision
  (let [base (sha "古い本文\n")]
    (testing "S7 作る: 無ければ作る、あれば上書きしない"
      (is (= {:result :applied :text "新しい\n"} (home-apply/note-write {:exists? false} (w {:path "a.md" :mode "create" :text "新しい\n"}))))
      (is (= {:result :conflict :reason "exists"} (home-apply/note-write {:exists? true :text "x"} (w {:path "a.md" :mode "create" :text "新しい\n"})))))
    (testing "edit: 基の版と今の版が同じ時だけ"
      (is (= {:result :applied :text "新\n"} (home-apply/note-write {:exists? true :text "古い本文\n"} (w {:path "a.md" :mode "edit" :base_version base :text "新\n"}))))
      (is (= {:result :conflict :reason "changed"} (home-apply/note-write {:exists? true :text "Obsidian で書き換え\n"} (w {:path "a.md" :mode "edit" :base_version base :text "新\n"}))) "S8")
      (is (= {:result :conflict :reason "missing"} (home-apply/note-write {:exists? false} (w {:path "a.md" :mode "edit" :base_version base :text "新\n"})))))
    (testing "衝突の写しがあれば止める"
      (is (= :held (:result (home-apply/note-write {:exists? true :text "古い本文\n" :copy? true} (w {:path "a.md" :mode "edit" :base_version base :text "新\n"}))))))))

(deftest http-write-through-runner-env
  (let [dir (fs/create-temp-dir) vault-dir (str (fs/path dir "vault"))]
    (fs/create-dirs (fs/path vault-dir "Projects" "x"))
    (fs/create-dirs (fs/path vault-dir "Tickets"))
    (spit (str (fs/path vault-dir "Projects" "x" "old.md")) "古い本文\n")
    (with-redefs [vault (constantly vault-dir)]
      (let [h (home-apply/handler (home-apply-env token (str (fs/path dir "ledger" "ops.jsonl"))))
            post (fn [b] (let [r (h (req b))] (assoc (json/parse-string (:body r) true) :status (:status r))))]
        (testing "作る"
          (let [r (post (w {:op_id "op-w0000010" :path "Projects/x/new.md" :mode "create" :text "# 新\n本文"}))]
            (is (= ["applied" (sha "# 新\n本文")] [(:result r) (:version r)]))
            (is (= "# 新\n本文" (slurp (str (fs/path vault-dir "Projects" "x" "new.md")))) "書いた文はそのまま（末尾の改行を足さない）")))
        (testing "S11 同じ op_id の 2 回目は 1 回目の結果（書き込みは 1 回）"
          (spit (str (fs/path vault-dir "Projects" "x" "new.md")) "本人が書き換えた")
          (let [r (post (w {:op_id "op-w0000010" :path "Projects/x/new.md" :mode "create" :text "# 新\n本文"}))]
            (is (= ["applied" true] [(:result r) (:replayed r)]))
            (is (= "本人が書き換えた" (slurp (str (fs/path vault-dir "Projects" "x" "new.md")))))))
        (testing "作る先にあれば上書きしない"
          (let [r (post (w {:op_id "op-w0000011" :path "Projects/x/old.md" :mode "create" :text "上書き"}))]
            (is (= ["conflict" "exists"] [(:result r) (:reason r)]))
            (is (= "古い本文\n" (slurp (str (fs/path vault-dir "Projects" "x" "old.md")))))))
        (testing "edit: 基の版が同じなら書く"
          (let [r (post (w {:op_id "op-w0000012" :path "Projects/x/old.md" :mode "edit" :base_version (sha "古い本文\n") :text "直した本文\n"}))]
            (is (= "applied" (:result r)))
            (is (= "直した本文\n" (slurp (str (fs/path vault-dir "Projects" "x" "old.md")))))))
        (testing "S8 edit: 基の版が違えば書かない"
          (let [r (post (w {:op_id "op-w0000013" :path "Projects/x/old.md" :mode "edit" :base_version (sha "古い本文\n") :text "もう一度\n"}))]
            (is (= ["conflict" "changed"] [(:result r) (:reason r)]))
            (is (= "直した本文\n" (slurp (str (fs/path vault-dir "Projects" "x" "old.md")))))))
        (testing "S9 票は書かない"
          (spit (str (fs/path vault-dir "Tickets" "BOXP-1.md")) "status: ready\n")
          (let [r (post (w {:op_id "op-w0000014" :path "Tickets/BOXP-1.md" :mode "edit" :base_version (sha "status: ready\n") :text "status: done\n"}))]
            (is (= ["rejected" "bad_path" 400] [(:result r) (:reason r) (:status r)]))
            (is (= "status: ready\n" (slurp (str (fs/path vault-dir "Tickets" "BOXP-1.md")))))))
        (testing "vault の直下にも作れる"
          (let [r (post (w {:op_id "op-w0000019" :path "top.md" :mode "create" :text "直下"}))]
            (is (= "applied" (:result r)))
            (is (= "直下" (slurp (str (fs/path vault-dir "top.md")))))))
        (testing "無いフォルダーには作らない"
          (let [r (post (w {:op_id "op-w0000015" :path "Projects/new-dir/a.md" :mode "create" :text "a"}))]
            (is (= ["rejected" "no_dir"] [(:result r) (:reason r)]))
            (is (not (fs/exists? (fs/path vault-dir "Projects" "new-dir"))))))
        (testing "symlink で vault の外へ出ない"
          (let [outside (fs/path dir "outside")]
            (fs/create-dirs outside)
            (fs/create-sym-link (fs/path vault-dir "Projects" "link") outside)
            (let [r (post (w {:op_id "op-w0000016" :path "Projects/link/a.md" :mode "create" :text "a"}))]
              (is (= "rejected" (:result r)))
              (is (not (fs/exists? (fs/path outside "a.md")))))
            (spit (str (fs/path outside "t.md")) "外")
            (fs/create-sym-link (fs/path vault-dir "Projects" "x" "t.md") (fs/path outside "t.md"))
            (let [r (post (w {:op_id "op-w0000017" :path "Projects/x/t.md" :mode "edit" :base_version (sha "外") :text "書いた"}))]
              (is (= "rejected" (:result r)))
              (is (= "外" (slurp (str (fs/path outside "t.md"))))))))
        (testing "衝突の写しがあれば止める"
          (spit (str (fs/path vault-dir "Projects" "x" "old (Conflicted copy).md")) "写し")
          (let [r (post (w {:op_id "op-w0000018" :path "Projects/x/old.md" :mode "edit" :base_version (sha "直した本文\n") :text "x"}))]
            (is (= ["held" "conflict_copy"] [(:result r) (:reason r)]))
            (is (= "直した本文\n" (slurp (str (fs/path vault-dir "Projects" "x" "old.md")))))))
        (testing "台帳にパス・本文を書かない"
          (let [ledger (slurp (str (fs/path dir "ledger" "ops.jsonl")))]
            (is (not (str/includes? ledger "Projects/x")))
            (is (not (str/includes? ledger "直した本文")))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
