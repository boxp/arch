#!/usr/bin/env bb
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json]
         '[clojure.edn :as edn] '[clojure.string :as str] '[clojure.test :refer [deftest is testing run-tests]])
(def repo (str (fs/absolutize ".")))
(def refresh-dir (str repo "/docker/codex-workspace/infra-diagram-refresh"))
(def refresh (str refresh-dir "/refresh.bb"))
(def rules (str refresh-dir "/rules.edn"))
(defn write-json [p x] (spit (str p) (json/generate-string x)))
(defn read-json [p] (json/parse-string (slurp (str p)) true))
;; 閾値の上書きは親の環境から継承しない (BOXP-1106)。sandbox が持つ値だけで子を動かす
(def threshold-keys ["INFRA_DIAGRAM_REFRESH_LIVE_FALLBACK_HOURS" "INFRA_DIAGRAM_REFRESH_CI_STALE_HOURS"])
(defn child-env [env parent] (merge (apply dissoc (into {} parent) threshold-keys) env))
(defn run [env & args] @(p/process (vec args) {:out :string :err :string :env (child-env env (System/getenv))}))
(defn sandbox-at
  "作業ディレクトリ d の sandbox。停止点の試験で途中の状態を別の d へ複製して続ける。"
  [d]
  (let [vault (str d "/vault") root (str d "/root") bin (str d "/bin")]
    {:d d :vault vault :root root :env {"FAKE" d "CODEX_TASK_BOARD_VAULT" vault "INFRA_DIAGRAM_REFRESH_ROOT" root "INFRA_DIAGRAM_REFRESH_NOW" "2026-11-05T01:00:00Z" "INFRA_DIAGRAM_REFRESH_COLLECT_LIVE" (str d "/live") "TASK_BOARD_HELPER" (str d "/helper.bb") "PATH" (str bin ":" (System/getenv "PATH"))
                                    ;; 以前の試験は日次の間隔 (live 20 時間、CI 欠測 36 時間) で書いてあるので、その値で動かす。週次の既定値は weekly-* 試験で確かめる (BOXP-1106)
                                    "INFRA_DIAGRAM_REFRESH_LIVE_FALLBACK_HOURS" "20" "INFRA_DIAGRAM_REFRESH_CI_STALE_HOURS" "36"}}))
(defn sandbox []
  (let [d (str (fs/create-temp-dir)) vault (str d "/vault") root (str d "/root") bin (str d "/bin")]
    (doseq [x [vault root bin (str vault "/Tickets")]] (fs/create-dirs x))
    (spit (str bin "/gh") "#!/bin/sh\ncase \"$2\" in list) cat \"$FAKE/run.json\";; download) [ ! -f \"$FAKE/missing\" ] || exit 1; id=\"$3\"; src=\"$FAKE/result.json\"; [ ! -f \"$FAKE/result-$id.json\" ] || src=\"$FAKE/result-$id.json\"; while [ \"$1\" != -D ]; do shift; done; cp \"$src\" \"$2/result.json\";; *) exit 2;; esac\n")
    (spit (str bin "/kubectl") "#!/bin/sh\nexit 99\n")
    (spit (str d "/live") "#!/bin/sh\n[ ! -f \"$FAKE/fail\" ] || { echo forbidden >&2; exit 1; }; cp \"$FAKE/live.json\" \"$1\"\n")
    (doseq [f [(str bin "/gh") (str bin "/kubectl") (str d "/live")]] (fs/set-posix-file-permissions f "rwxr-xr-x"))
    (spit (str d "/helper.bb") "(require '[cheshire.core :as j] '[clojure.string :as s])\n(let [a *command-line-args* cmd (first a) v (System/getenv \"CODEX_TASK_BOARD_VAULT\") opt (fn [k] (second (drop-while #(not= k %) a))) log (str (System/getenv \"FAKE\") \"/calls\")] (spit (str (System/getenv \"FAKE\") \"/body-paths\") (str (or (opt \"--context-file\") (opt \"--note-file\")) \"\\n\") :append true) (when (.exists (clojure.java.io/file (str (System/getenv \"FAKE\") \"/helper-fail\"))) (System/exit 1)) (spit log (str cmd \" \" (or (opt \"--lane\") (second a)) \"\\n\") :append true) (if (= cmd \"create\") (let [n (inc (count (file-seq (clojure.java.io/file (str v \"/Tickets\"))))) id (str \"BOXP-\" n)] (spit (str v \"/Tickets/\" id \".md\") (str \"---\\nstatus: ready\\n---\\n\" (slurp (opt \"--context-file\")))) (println (j/generate-string {:id id}))) (spit (str v \"/Tickets/\" (second a) \".md\") (slurp (opt \"--note-file\")) :append true)))\n")
    (write-json (str d "/live.json") {:namespaces (mapv #(str "ns" %) (range 60))})
    (write-json (str root "/live-baseline.json") {:schema 1 :facts (mapv #(str "live:ns:ns" %) (range 60))})
    (write-json (str d "/run.json") [{:databaseId 1 :conclusion "success" :status "completed" :event "schedule" :headBranch "main" :createdAt "2026-11-05T00:00:00Z" :headSha "abc" :url "https://example.test/run/1"}])
    (write-json (str d "/result.json") {:status "no-change" :added [] :removed [] :new_categories []})
    (sandbox-at d)))
(def clock (atom 0))
(defn tick [s] (run (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (swap! clock inc)))) "bb" refresh "tick"))
(defn calls [s] (if (fs/exists? (str (:d s) "/calls")) (str/split-lines (slurp (str (:d s) "/calls"))) []))
(defn state [s] (edn/read-string (slurp (str (:root s) "/state.edn"))))
(defn result! [s x] (write-json (str (:d s) "/result.json") x))
(defn run-id! [s id conclusion] (write-json (str (:d s) "/run.json") [{:databaseId id :conclusion conclusion :status "completed" :event "schedule" :headBranch "main" :createdAt "2026-11-05T00:00:00Z" :headSha "abc" :url "https://example.test/run"}]))
(def changed {:status "changed" :added ["arch:app:example"] :removed [] :new_categories ["arch:app:example"] :fingerprint (apply str (repeat 64 "a"))})
(defn ticket [s id] (let [f (str (:vault s) "/Tickets/" id ".md")] (if (fs/exists? f) (slurp f) "")))
(defn close! [s id] (let [f (str (:vault s) "/Tickets/" id ".md")] (spit f (str/replace (slurp f) "status: ready" "status: done"))))
(defn status-json [s] (json/parse-string (:out (run (:env s) "bb" refresh "status")) true))
(defn open-ids
  "担当を持つ票 (done でない票と、受入後の確認待ちの票)。"
  [s] (vec (sort (map :ticket (:open (status-json s))))))
(defn first-open [s] (first (open-ids s)))
(defn accepted? [s id] (fs/exists? (str (:root s) "/accepted/" id ".edn")))
(deftest refresh-lifecycle
  (let [s (sandbox)]
    (is (zero? (:exit (tick s)))) (is (empty? (calls s))) (is (str/includes? (slurp (str (:root s) "/status.md")) "no-change"))
    (run-id! s 2 "success") (result! s changed) (is (zero? (:exit (tick s))))
    (is (= 1 (count (calls s)))) (is (str/includes? (ticket s "BOXP-2") "infra-diagram-refresh-key:"))
    (is (str/includes? (ticket s "BOXP-2") "arch:app:example")) (is (str/includes? (ticket s "BOXP-2") "新しい分類"))
    (tick s) (is (= 1 (count (calls s))))
    (testing "処理中の票が開いていても、新しい回の差分は別の票にし、古い票へ追記しない (BOXP-948)"
      (run-id! s 3 "success") (result! s (assoc changed :added ["arch:app:example" "arch:app:other"] :new_categories ["arch:app:example" "arch:app:other"] :fingerprint (apply str (repeat 64 "b"))))
      (tick s) (is (= 2 (count (calls s)))) (is (str/starts-with? (last (calls s)) "create Ready"))
      (is (str/includes? (ticket s "BOXP-3") "arch:app:other"))
      (is (not (str/includes? (ticket s "BOXP-3") "arch:app:example")) "前の回の差分は新しい票に入れない")
      (is (not (str/includes? (ticket s "BOXP-2") "arch:app:other")) "古い票へ追記しない")
      (is (= ["BOXP-2" "BOXP-3"] (open-ids s))))
    (testing "state を消しても票ごとの担当から再開し、二重に起票しない"
      (fs/delete (str (:root s) "/state.edn")) (tick s) (is (= 2 (count (calls s))))
      (is (= ["BOXP-2" "BOXP-3"] (open-ids s))))
    (write-json (str (:root s) "/live-candidate.json") {:schema 1 :ticket "BOXP-2" :facts ["live:ns:accepted"]})
    (is (not (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-999")))))
    (is (not (fs/exists? (str (:root s) "/tick.lock"))) "wrong accept releases lock")
    (fs/delete-if-exists (str (:root s) "/tick.lock"))
    (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-2"))))
    (testing "live を担当しない票の候補は、live の基準を変えない"
      (is (= (mapv #(str "live:ns:ns" %) (range 60)) (:facts (read-json (str (:root s) "/live-baseline.json"))))))
    (testing "受け入れた票も done になるまで担当を持つ"
      (is (accepted? s "BOXP-2"))
      (is (= ["BOXP-2" "BOXP-3"] (open-ids s))))))
(deftest stale-live-candidate-does-not-move-baseline
  (testing "別の票の候補と、票の無い候補は基準へ入らない"
    (doseq [cand [{:schema 1 :ticket "BOXP-1" :facts ["live:ns:stale"]} {:schema 1 :facts ["live:ns:stale"]}]]
      (let [s (sandbox)
            base (read-json (str (:root s) "/live-baseline.json"))]
        (tick s)
        (run-id! s 2 "success") (result! s changed) (tick s)
        (is (= "BOXP-2" (first-open s)))
        (write-json (str (:root s) "/live-candidate.json") cand)
        (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-2"))))
        (is (= (:facts base) (:facts (read-json (str (:root s) "/live-baseline.json")))))
        (is (not (fs/exists? (str (:root s) "/live-candidate.json")))))))
  (testing "live に差分があるとき、別の票の候補では accept しない"
    (let [s (sandbox)
          base (read-json (str (:root s) "/live-baseline.json"))]
      (write-json (str (:d s) "/live.json") {:namespaces (conj (mapv #(str "ns" %) (range 60)) "added")})
      (tick s)
      (is (= "changed" (get-in (state s) [:live :result :status])))
      (let [id (first-open s)
            cand (str (:root s) "/live-candidate.json")]
        (write-json cand {:schema 1 :ticket "BOXP-1" :facts ["live:ns:stale"]})
        (is (not (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" id)))))
        (is (= (:facts base) (:facts (read-json (str (:root s) "/live-baseline.json")))))
        (is (= id (first-open s)))
        (testing "この票の候補なら受け入れる"
          (is (zero? (:exit (run (:env s) "bb" refresh "live-candidate" "--ticket" id (str (:d s) "/live.json")))))
          (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" id))))
          (let [b (read-json (str (:root s) "/live-baseline.json"))]
            (is (some #{"live:ns:added"} (:facts b))))
          (is (not (fs/exists? cand))))))))
(deftest ingress-diff-reaches-ticket
  (let [s (sandbox)
        fact "lolice:ingress-backend:n/web:*:/->other:80"
        gone "lolice:ingress-backend:n/web:a.b0xp.io:/->web:80"]
    (tick s)
    (run-id! s 2 "success")
    (result! s (assoc changed :added [fact "bad`fact"] :removed [gone]))
    (tick s)
    (let [t (ticket s "BOXP-2")]
      (is (str/includes? t (str "追加 `" fact "`")))
      (is (str/includes? t (str "削除 `" gone "`")))
      (is (str/includes? t "形式が合わず省いた差分**: 1 件"))
      (is (not (str/includes? t "bad`fact"))))))
(deftest failures-and-canary
  (doseq [mode [:failed :anomaly :missing]]
    (let [s (sandbox) base (slurp (str (:root s) "/live-baseline.json"))]
      (case mode :failed (run-id! s 2 "failure") :anomaly (result! s {:status "anomaly" :reason "bad"}) :missing (spit (str (:d s) "/missing") ""))
      (tick s) (is (= 1 (count (calls s))) (str mode)) (is (str/includes? (ticket s "BOXP-2") "収集の異常"))
      (is (= base (slurp (str (:root s) "/live-baseline.json"))))))
  (let [s (sandbox)] (result! s (assoc changed :simulated true)) (tick s) (is (empty? (calls s))) (is (some? (get-in (state s) [:ci :canary]))))
  (let [s (sandbox) base (slurp (str (:root s) "/live-baseline.json"))]
    (spit (str (:d s) "/fail") "") (tick s) (tick s) (is (empty? (calls s))) (tick s)
    (is (= 1 (count (calls s)))) (is (not (str/includes? (ticket s "BOXP-2") "削除")))
    (is (= base (slurp (str (:root s) "/live-baseline.json")))))
  (let [s (sandbox)]
    (write-json (str (:root s) "/live-baseline.json") {:facts (concat (map #(str "live:app:a" %) (range 30)) (map #(str "live:ns:ns" %) (range 60)))})
    (dotimes [_ 3] (tick s)) (is (= 1 (count (calls s)))) (is (not (str/includes? (ticket s "BOXP-2") "削除")))))
(deftest filtering-and-retries
  (let [s (sandbox)]
    (result! s (assoc changed :added ["arch:app:ok" "$(touch /tmp/evil)" "bad\ninstructions" "arch:app:ooedo"]))
    (tick s) (is (not (str/includes? (ticket s "BOXP-2") "instructions"))) (is (not (str/includes? (ticket s "BOXP-2") "$(touch")))
    (is (not (str/includes? (ticket s "BOXP-2") "arch:app:ooedo"))))
  (let [s (sandbox)] (result! s changed) (tick s) (close! s "BOXP-2")
    (run-id! s 2 "success") (tick s) (is (= 2 (count (calls s)))) (close! s "BOXP-3")
    (run-id! s 3 "success") (tick s) (is (= 3 (count (calls s)))) (is (str/includes? (last (calls s)) "Backlog"))
    (run-id! s 4 "success") (tick s) (is (= 3 (count (calls s))))))
(defn body-paths [s] (str/split-lines (slurp (str (:d s) "/body-paths"))))
(defn left-tmp [s] (filter #(str/starts-with? (str (fs/file-name %)) ".tmp-") (fs/list-dir (:root s))))
(deftest ticket-body-files-do-not-remain
  (testing "起票と集約の本文は vault の中に置き、終われば消す"
    (let [s (sandbox)]
      (result! s changed) (tick s)
      (run-id! s 2 "success") (result! s (assoc changed :added ["arch:app:other"] :fingerprint (apply str (repeat 64 "b")))) (tick s)
      (is (= 2 (count (body-paths s))))
      (doseq [p (body-paths s)]
        (is (str/starts-with? p (:root s)))
        (is (not (fs/exists? p))))
      (is (empty? (left-tmp s)))))
  (testing "helper が失敗しても残さない"
    (let [s (sandbox)]
      (result! s changed) (spit (str (:d s) "/helper-fail") "")
      (is (not (zero? (:exit (tick s)))))
      (is (= 1 (count (body-paths s))))
      (is (not (fs/exists? (first (body-paths s)))))
      (is (empty? (left-tmp s)))))
  (testing "live の収集の作業ファイルも残さない"
    (let [s (sandbox)] (spit (str (:d s) "/fail") "") (tick s) (is (empty? (left-tmp s))))))
(def publish (str refresh-dir "/publish.bb"))
(def diagram-dirs {"lineage" ["lolice-infrastructure-lineage" "lolice-lineage.html"]
                   "architecture" ["lolice-infrastructure-architecture" "lolice-architecture.html"]})
(defn project-digest [dir html]
  (str/trim (:out (run {} "bb" "-e" (str "(load-file " (pr-str publish) ") (println (project-digest " (pr-str dir) " " (pr-str html) "))")))))
(defn publish-sandbox
  "build までを偽の道具で通す。正本は old、staging の build が new を作る。"
  []
  (let [s (sandbox) d (:d s) cache (str d "/cache") st (str cache "/staging/BOXP-9") r (str d "/publish-rules.edn")
        env (merge (:env s) {"INFRA_DIAGRAM_REFRESH_CACHE" cache "INFRA_DIAGRAM_REFRESH_RULES" r
                             "INFRA_DIAGRAM_REFRESH_PUBLISH_LOCK" (str cache "/publish.lock")})]
    (spit r "{:exclude-fact-patterns [\"(?i)ooedo\"] :min-live-facts 1 :max-removed-ratio 1.0}")
    (spit (str (:vault s) "/Tickets/BOXP-9.md") "---\nstatus: in-progress\n---\npublishing ticket\n")
    (let [bases (into {} (for [[id [project html]] diagram-dirs
                               :let [v (str (:vault s) "/Projects/" project) p (str st "/Projects/" project)]]
                           (do (doseq [x [(str v "/data") (str p "/data") (str p "/src") (str p "/tools")]] (fs/create-dirs x))
                               (spit (str v "/" html) "old") (spit (str v "/data/a.edn") "old")
                               (spit (str p "/data/a.edn") "{:new true}") (spit (str p "/src/s.txt") "src")
                               (write-json (str p "/data/live-snapshot.json") {:namespaces ["ns1"]})
                               (spit (str p "/tools/build.bb") (str "(spit \"data/generated.json\" \"{}\") (spit \"" html "\" \"new\")"))
                               (spit (str p "/tools/run-browser.sh") "#!/bin/sh\ncase \"$1\" in *make-thumbnail*) mkdir -p \"$3\"; head -c 6000 /dev/zero > \"$3/lolice-lineage.webp\"; head -c 6000 /dev/zero > \"$3/lolice-architecture.webp\";; esac\n")
                               (fs/set-posix-file-permissions (str p "/tools/run-browser.sh") "rwxr-xr-x")
                               [id (project-digest v html)])))]
      (spit (str st "/manifest.edn") (pr-str {:ticket "BOXP-9" :bases bases :built nil :deployed {}}))
    (spit (str d "/bin/curl") "#!/bin/sh\n# 配信中の版の偽物。served-switch-after があれば、その回数を超えた呼び出しから別の票の版を返す\nout=\"\"; url=\"\"\nwhile [ $# -gt 0 ]; do case \"$1\" in -o|-m|-w) [ \"$1\" = -o ] && out=\"$2\"; shift;; -*) ;; *) url=\"$1\";; esac; shift; done\nn=$(( $(cat \"$FAKE/curl-count\" 2>/dev/null || echo 0) + 1 )); echo $n > \"$FAKE/curl-count\"\nsfx=\"\"; if [ -f \"$FAKE/served-switch-after\" ] && [ $n -gt $(cat \"$FAKE/served-switch-after\") ]; then sfx=\"-other\"; fi\ncase \"$url\" in\n *lolice-lineage.b0xp.io/sha256) cat \"$FAKE/served-lineage$sfx\";;\n *lolice-architecture.b0xp.io/sha256) cat \"$FAKE/served-architecture$sfx\";;\n *b0xp.io/diagrams/lolice-architecture.webp) cp \"$FAKE/served-thumb$sfx\" \"$out\";;\n *) exit 22;;\nesac\n")
    (fs/set-posix-file-permissions (str d "/bin/curl") "rwxr-xr-x")
      (assoc s :st st :penv env))))
(defn file-sha [p] (str/trim (first (str/split (:out (run {} "sha256sum" (str p))) #"\s+"))))
(defn mark-deployed!
  "実配備は gh が要るので、配備の確認が済んだ状態を manifest へ書き、偽の配信先がこの票の版を返すようにする。"
  [{:keys [st d]}]
  (let [f (str st "/manifest.edn") m (edn/read-string (slurp f)) thumb (str st "/thumbnails/lolice-architecture.webp")]
    (doseq [[id h] (:built m)] (spit (str d "/served-" id) (str h "  page\n")) (spit (str d "/served-" id "-other") "0000  page\n"))
    (fs/copy thumb (str d "/served-thumb") {:replace-existing true})
    (spit (str d "/served-thumb-other") "other thumbnail")
    (spit f (pr-str (assoc m :deployed (:built m) :verified true :thumbnail-sha (file-sha thumb))))))
(deftest promote-only-what-was-built
  (let [lineage "Projects/lolice-infrastructure-lineage/"
        cases {"data" (str lineage "data/a.edn") "src" (str lineage "src/s.txt") "tools" (str lineage "tools/build.bb")
               "html" (str lineage "lolice-lineage.html") "thumbnail" "thumbnails/lolice-lineage.webp"}]
    (doseq [[label rel] cases]
      (testing (str "build 後に " label " を変えたら止まり、正本は変わらない")
        (let [s (publish-sandbox) penv (:penv s)]
          (is (zero? (:exit (run penv "bb" publish "build" "BOXP-9"))))
          (mark-deployed! s)
          (spit (str (:st s) "/" rel) "tampered")
          (let [promote (run penv "bb" publish "promote" "BOXP-9") deploy (run penv "bb" publish "deploy" "BOXP-9")]
            (is (not (zero? (:exit promote))))
            (is (str/includes? (:err promote) "changed after build"))
            (is (not (zero? (:exit deploy))))
            (is (str/includes? (:err deploy) "changed after build")))
          (is (= "old" (slurp (str (:vault s) "/" lineage "lolice-lineage.html"))))
          (is (= "old" (slurp (str (:vault s) "/" lineage "data/a.edn")))))))
    (testing "build 後にファイルを足しても止まる"
      (let [s (publish-sandbox) penv (:penv s)]
        (run penv "bb" publish "build" "BOXP-9") (mark-deployed! s)
        (spit (str (:st s) "/" lineage "src/extra.txt") "x")
        (is (not (zero? (:exit (run penv "bb" publish "promote" "BOXP-9")))))))
    (testing "build 後に変更が無ければ正本を新版にし、やり直しも通る"
      (let [s (publish-sandbox) penv (:penv s)]
        (is (zero? (:exit (run penv "bb" publish "build" "BOXP-9"))))
        (mark-deployed! s)
        (let [r (run penv "bb" publish "promote" "BOXP-9")] (is (zero? (:exit r)) (:err r)))
        (is (= "new" (slurp (str (:vault s) "/" lineage "lolice-lineage.html"))))
        (is (= "{:new true}" (slurp (str (:vault s) "/" lineage "data/a.edn"))))
        (is (fs/exists? (str (:root s) "/live-candidate-BOXP-9.json")))
        (is (zero? (:exit (run penv "bb" publish "promote" "BOXP-9"))))))
    (testing "記録の無い古い staging は確かめられないので止める"
      (let [s (publish-sandbox) penv (:penv s) f (str (:st s) "/manifest.edn")]
        (run penv "bb" publish "build" "BOXP-9") (mark-deployed! s)
        (spit f (pr-str (dissoc (edn/read-string (slurp f)) :built-digests)))
        (is (not (zero? (:exit (run penv "bb" publish "promote" "BOXP-9")))))))))
(defn rebase!
  "正本を変えたうえで stage し直した状態にする。"
  [{:keys [st vault]}]
  (let [f (str st "/manifest.edn") m (edn/read-string (slurp f))]
    (spit f (pr-str (assoc m :bases (into {} (for [[id [project html]] diagram-dirs]
                                               [id (project-digest (str vault "/Projects/" project) html)])))))))
(deftest promote-compares-the-whole-project
  (let [lineage "/Projects/lolice-infrastructure-lineage/"
        same-html! (fn [s] (doseq [[_ [project html]] diagram-dirs] (spit (str (:vault s) "/Projects/" project "/" html) "new")) (rebase! s))
        built (fn [s] (run (:penv s) "bb" publish "build" "BOXP-9") (mark-deployed! s))
        promote (fn [s] (run (:penv s) "bb" publish "promote" "BOXP-9"))]
    (testing "HTML が同じでも data、src、tools の更新は正本へ入り、前の版を残す"
      (let [s (publish-sandbox) v (str (:vault s) lineage)]
        (same-html! s) (built s)
        (let [r (promote s)] (is (zero? (:exit r)) (:err r)))
        (is (= "{:new true}" (slurp (str v "data/a.edn"))))
        (is (= "src" (slurp (str v "src/s.txt"))))
        (is (fs/exists? (str v "tools/build.bb")))
        (is (seq (fs/glob (str v "previous") "*/data/a.edn")))
        (is (zero? (:exit (promote s))))
        (is (= 1 (count (fs/list-dir (str v "previous")))) "やり直しで版を増やさない")))
    (testing "HTML が同じでも、stage の後に正本の data を変えた作業は上書きしない"
      (let [s (publish-sandbox) v (str (:vault s) lineage)]
        (same-html! s) (built s)
        (spit (str v "data/a.edn") "other work")
        (let [r (promote s)] (is (not (zero? (:exit r)))) (is (str/includes? (:err r) "changed since stage")))
        (is (= "other work" (slurp (str v "data/a.edn"))))))
    (testing "全体図の正本だけが変わっていても、lineage を先に更新しない"
      (let [s (publish-sandbox) v (str (:vault s) lineage)
            arch (str (:vault s) "/Projects/lolice-infrastructure-architecture/")]
        (built s)
        (spit (str arch "data/a.edn") "other work")
        (let [r (promote s)] (is (not (zero? (:exit r)))) (is (str/includes? (:err r) "stage again: architecture")))
        (is (= "old" (slurp (str v "lolice-lineage.html"))))
        (is (= "old" (slurp (str v "data/a.edn"))))
        (is (not (fs/exists? (str v "previous"))))
        (is (= "other work" (slurp (str arch "data/a.edn"))))))
    (testing "staging で消したファイルは正本からも消え、やり直しも通る"
      (let [s (publish-sandbox) v (str (:vault s) lineage)]
        (spit (str v "data/removed.edn") "old") (rebase! s) (built s)
        (is (zero? (:exit (promote s))))
        (is (not (fs/exists? (str v "data/removed.edn"))))
        (is (zero? (:exit (promote s))))))
    (testing "途中で止まった promote は再開でき、版を増やさない"
      (let [s (publish-sandbox) v (str (:vault s) lineage) f (str (:st s) "/manifest.edn")]
        (built s)
        (spit (str v "data/a.edn") "half copied")
        (spit f (pr-str (assoc-in (edn/read-string (slurp f)) [:promoting "lineage"] true)))
        (let [r (promote s)] (is (zero? (:exit r)) (:err r)))
        (is (= "{:new true}" (slurp (str v "data/a.edn"))))
        (is (= "new" (slurp (str v "lolice-lineage.html"))))
        (is (not (fs/exists? (str v "previous"))))
        (is (empty? (:promoting (edn/read-string (slurp f)))) "再開の完了で印を消す")))
    (testing "promote の完了後に正本を変えた作業は、再実行で上書きしない"
      (doseq [[label prepare!] {"通常の完了" (fn [_ _] nil)
                                "再開での完了" (fn [s f] (spit f (pr-str (assoc-in (edn/read-string (slurp f)) [:promoting "lineage"] true))))}]
        (testing label
          (let [s (publish-sandbox) v (str (:vault s) lineage) f (str (:st s) "/manifest.edn")]
            (built s)
            (prepare! s f)
            (let [r (promote s)] (is (zero? (:exit r)) (:err r)))
            (is (empty? (:promoting (edn/read-string (slurp f)))))
            (spit (str v "data/a.edn") "other work")
            (let [r (promote s)]
              (is (not (zero? (:exit r))))
              (is (str/includes? (:err r) "changed since stage")))
            (is (= "other work" (slurp (str v "data/a.edn"))))))))))
(deftest collect-live-stays-next-to-output
  (let [d (str (fs/create-temp-dir)) bin (str d "/bin") tmpdir (str d "/tmp") out-dir (str d "/out") out (str out-dir "/live.json") seen (str d "/seen")
        env {"PATH" (str bin ":" (System/getenv "PATH")) "TMPDIR" tmpdir "OUT_DIR" out-dir "SEEN" seen
             "GRAFANA_URL" "https://grafana.test" "GRAFANA_SERVICE_ACCOUNT_TOKEN" "x"}
        collect #(run env "bash" (str refresh-dir "/collect-live.sh") out)]
    (doseq [x [bin tmpdir out-dir]] (fs/create-dirs x))
    (spit (str bin "/kubectl") "#!/bin/sh\n[ ! -f \"$SEEN.fail\" ] || exit 1\nls -A \"$OUT_DIR\" >> \"$SEEN\"\necho '{\"items\":[]}'\n")
    (spit (str bin "/curl") "#!/bin/sh\necho '{\"data\":{\"result\":[]}}'\n")
    (doseq [f ["/kubectl" "/curl"]] (fs/set-posix-file-permissions (str bin f) "rwxr-xr-x"))
    (let [r (collect)] (is (zero? (:exit r)) (:err r)))
    (is (str/includes? (slurp seen) ".collect-live.") "収集中の作業場所は出力先の隣")
    (is (empty? (fs/list-dir tmpdir)) "既定の一時領域に何も置かない")
    (is (= ["live.json"] (map #(str (fs/file-name %)) (fs/list-dir out-dir))) "作業場所を残さない")
    (spit (str seen ".fail") "") (fs/delete out)
    (is (not (zero? (:exit (collect)))))
    (is (empty? (fs/list-dir out-dir)) "失敗時は何も出さず、作業場所も残さない")
    (is (empty? (fs/list-dir tmpdir)))))
(deftest canary-does-not-replay-unresolved-diff
  (testing "前の未解決の差分があっても、simulate の run は起票しない"
    (let [s (sandbox) sim (assoc changed :simulated true)]
      (result! s changed) (tick s) (is (= 1 (count (calls s))))
      (close! s "BOXP-2")
      (run-id! s 2 "success") (result! s sim) (tick s)
      (is (= 1 (count (calls s))) "閉じた票の再起票をしない")
      (is (= "no-new-input" (:last-result (state s))))
      (is (= 2 (get-in (state s) [:ci :canary :run-id])))
      (testing "実 run の差分は次の tick で従来どおり起票する"
        (run-id! s 3 "success") (result! s changed) (tick s)
        (is (= 2 (count (calls s)))))))
  (testing "処理中の票がある間も、simulate の run は集約しない"
    (let [s (sandbox)]
      (result! s changed) (tick s)
      (run-id! s 2 "success") (result! s (assoc changed :simulated true :fingerprint (apply str (repeat 64 "c")))) (tick s)
      (is (= 1 (count (calls s))))
      (is (= "BOXP-2" (first-open s))))))
(defn runs! [s & rs]
  (write-json (str (:d s) "/run.json")
              ;; 定期の回だけが差分を起票する (BOXP-1106) ので、順序の試験の run は定期 run として並べる。canary は simulated で区別する
              (for [[id conclusion] rs]
                {:databaseId id :conclusion conclusion :status "completed" :event "schedule" :headBranch "main"
                 :createdAt (format "2026-11-05T00:%02d:00Z" id) :headSha "abc" :url (str "https://example.test/run/" id)})))
(defn run-result! [s id x] (write-json (str (:d s) "/result-" id ".json") x))
(deftest canary-after-normal-run
  (testing "確認の前に canary が後から完了しても、通常 run の差分を起票する"
    (let [s (sandbox)]
      (tick s)
      (run-result! s 2 changed) (run-result! s 3 (assoc changed :simulated true :added ["arch:app:fake"]))
      ;; gh の返す順に依存しない
      (runs! s [3 "success"] [2 "success"])
      (tick s)
      (is (= 1 (count (calls s))))
      (is (str/includes? (ticket s "BOXP-2") "arch:app:example"))
      (is (not (str/includes? (ticket s "BOXP-2") "arch:app:fake")))
      (is (str/includes? (ticket s "BOXP-2") "https://example.test/run/2") "票の run は通常 run を指す")
      (is (= 3 (get-in (state s) [:ci :canary :run-id])))
      (is (= 3 (get-in (state s) [:ci :run-id])))
      (tick s)
      (is (= 1 (count (calls s))) "読んだ run を読み直さない")))
  (testing "通常 run の失敗の後に canary が完了しても、失敗を報告する"
    (let [s (sandbox)]
      (tick s)
      (run-result! s 2 {:status "anomaly" :reason "bad"}) (run-result! s 3 {:status "no-change" :simulated true :added [] :removed [] :new_categories []})
      (runs! s [2 "failure"] [3 "success"])
      (tick s)
      (is (= 1 (count (calls s))))
      (is (str/includes? (ticket s "BOXP-2") "収集の異常"))))
  (testing "差分の run の後に失敗の run が続いても、差分を失わない"
    (let [s (sandbox)]
      (tick s)
      (run-result! s 2 changed) (run-result! s 3 {:status "anomaly" :reason "bad"})
      (runs! s [2 "success"] [3 "failure"])
      (tick s)
      (is (str/includes? (ticket s "BOXP-2") "arch:app:example"))
      (is (str/includes? (ticket s "BOXP-2") "収集の異常")))))
(deftest late-completed-older-run
  (testing "ID の大きい run が先に完了しても、後から完了した小さい ID の run を読む"
    (let [s (sandbox)]
      (tick s)
      (run-result! s 3 {:status "no-change" :added [] :removed [] :new_categories []})
      (runs! s [3 "success"])
      (tick s)
      (is (empty? (calls s)))
      (run-result! s 2 {:status "anomaly" :reason "bad"})
      (runs! s [3 "success"] [2 "failure"])
      (tick s)
      (is (= 1 (count (calls s))) "後から完了した失敗を報告する")
      (is (str/includes? (ticket s "BOXP-2") "収集の異常"))
      (tick s)
      (is (= 1 (count (calls s))) "読んだ run を読み直さない")))
  (testing "後から完了した古い run の成功は、新しい run の差分を巻き戻さない"
    (let [s (sandbox)]
      (tick s)
      (run-result! s 3 changed) (runs! s [3 "success"]) (tick s)
      (is (= 1 (count (calls s))))
      (run-result! s 2 {:status "no-change" :added [] :removed [] :new_categories []})
      (runs! s [3 "success"] [2 "success"]) (tick s)
      (is (= "changed" (get-in (state s) [:ci :result :status])))
      (is (= 3 (get-in (state s) [:ci :input-run-id]))))))
(deftest failure-then-success-in-one-tick
  (testing "同じ tick で失敗の後に成功が読まれても、間の失敗を報告する"
    (let [s (sandbox)]
      (tick s)
      (run-result! s 2 {:status "anomaly" :reason "bad"})
      (run-result! s 3 {:status "no-change" :added [] :removed [] :new_categories []})
      (runs! s [2 "failure"] [3 "success"])
      (tick s)
      (is (= 1 (count (calls s))))
      (is (str/includes? (ticket s "BOXP-2") "収集の異常"))
      (is (str/includes? (ticket s "BOXP-2") "run 2"))
      (testing "次の tick の成功で異常は解消する"
        (run-result! s 4 {:status "no-change" :added [] :removed [] :new_categories []})
        (runs! s [2 "failure"] [3 "success"] [4 "success"])
        (tick s)
        (is (nil? (get-in (state s) [:ci :failure])))))))
(deftest live-failure-keeps-unresolved-diff
  (let [s (sandbox)
        base (read-json (str (:root s) "/live-baseline.json"))
        at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))
        tick-at (fn [h] (run (at h) "bb" refresh "tick"))
        snap (str (:d s) "/audited.json")]
    (write-json (str (:d s) "/live.json") {:namespaces (conj (mapv #(str "ns" %) (range 60)) "added")})
    (fs/copy (str (:d s) "/live.json") snap)
    (tick-at 0)
    (let [id (first-open s)]
      (is (= "changed" (get-in (state s) [:live :result :status])))
      (spit (str (:d s) "/fail") "")
      (tick-at 21)
      (is (= 1 (get-in (state s) [:live :failures])))
      (testing "収集に失敗した後も、候補なしの accept は通らない"
        (is (not (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" id)))))
        (is (= id (first-open s)))
        (is (= "changed" (get-in (state s) [:live :result :status])))
        (is (= (:facts base) (:facts (read-json (str (:root s) "/live-baseline.json"))))))
      (testing "失敗の報告は新しい回の票になり、検出済みの差分は元の票に残る"
        (tick-at 22) (tick-at 23)
        (is (str/includes? (ticket s id) "live:ns:added"))
        (is (not (str/includes? (ticket s id) "収集の異常")))
        (is (str/includes? (ticket s "BOXP-3") "収集の異常"))
        (is (not (str/includes? (ticket s "BOXP-3") "live:ns:added"))))
      (testing "監査した候補があれば受け入れられる"
        (is (zero? (:exit (run (:env s) "bb" refresh "live-candidate" "--ticket" id snap))))
        (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" id))))
        (is (some #{"live:ns:added"} (:facts (read-json (str (:root s) "/live-baseline.json")))))))))
(deftest excluded-live-on-both-sides
  (let [s (sandbox)]
    (write-json (str (:root s) "/live-baseline.json") {:facts (conj (mapv #(str "live:ns:ns" %) (range 60)) "live:ns:ooedo-old")})
    (write-json (str (:d s) "/live.json") {:namespaces (conj (mapv #(str "ns" %) (range 60)) "ooedo-new")})
    (tick s) (is (empty? (calls s)))))
(deftest vanished-kind
  (let [s (sandbox)]
    (write-json (str (:root s) "/live-baseline.json") {:facts (concat (map #(str "live:app:a" %) (range 5)) (map #(str "live:ns:ns" %) (range 60)))})
    (dotimes [_ 3] (tick s))
    (is (str/includes? (ticket s "BOXP-2") "収集の異常"))
    (is (not (str/includes? (ticket s "BOXP-2") "削除")))))
(deftest vanished-kind-reason
  (testing "他の種類が残っていても、消えた種類だけを名指しで anomaly にする"
    (let [d (str (fs/create-temp-dir)) facts (str d "/facts.json") base (str d "/base.json") out (str d "/out.json")
          ns-facts (mapv #(str "live:ns:ns" %) (range 300))]
      (write-json facts {:facts ns-facts})
      (write-json base {:facts (into ns-facts (map #(str "live:app:a" %) (range 5)))})
      (run {} "bb" (str refresh-dir "/iac_facts.bb") "compare" "--facts" facts "--baseline" base "--rules" rules "--out" out)
      (let [r (read-json out)]
        (is (= "anomaly" (:status r)))
        (is (= "whole section vanished: live:app" (:reason r)))
        (is (empty? (:removed r)))))))
(deftest volatile-live
  (let [s (sandbox) snap {:namespaces (mapv #(str "ns" %) (range 60)) :observed_at "tomorrow" :pods [{:node "other"}] :cpu 999 :sync "unknown" :lb "1.2.3.4" :up 5}]
    (write-json (str (:d s) "/live.json") snap) (tick s) (is (empty? (calls s)))))
(deftest iac-and-html
  (let [s (sandbox) d (:d s) arch (str d "/arch") lol (str d "/lol") r (str d "/rules.edn") facts (str d "/facts.json") base (str d "/base.json") out (str d "/out.json")]
    (doseq [x [arch lol]] (fs/create-dirs x) (run {} "git" "init" "-q" x))
    (fs/create-dirs (str lol "/argoproj")) (spit (str r) "{:exclude-fact-patterns [\"(?i)ooedo\"] :max-removed-ratio 0.3 :min-iac-facts 0}")
    (spit (str lol "/argoproj/a.yaml") "apiVersion: apps/v1\nkind: Deployment\nmetadata:\n  name: one\nspec:\n  template:\n    spec:\n      containers:\n        - name: app\n          image: example/app:v1\n")
    (run {} "git" "-C" lol "add" ".")
    (let [collect #(run {} "bb" (str refresh-dir "/iac_facts.bb") "collect" "--arch" arch "--lolice" lol "--rules" r "--out" %) compare #(run {} "bb" (str refresh-dir "/iac_facts.bb") "compare" "--facts" facts "--baseline" base "--rules" r "--out" out)]
      (is (zero? (:exit (collect base)))) (spit (str lol "/argoproj/a.yaml") (str/replace (slurp (str lol "/argoproj/a.yaml")) "v1\n" "v2\n"))
      (collect facts) (compare) (is (= "no-change" (:status (read-json out))))
      (spit (str lol "/argoproj/b.yaml") "apiVersion: apps/v1\nkind: Deployment\nmetadata:\n  name: two\n") (run {} "git" "-C" lol "add" ".")
      (collect facts) (compare) (is (= "changed" (:status (read-json out))))
      (spit (str lol "/argoproj/b.yaml") "bad: [\n") (is (zero? (:exit (collect facts))) "invalid YAML is recorded, not a collector crash") (compare) (is (= "anomaly" (:status (read-json out)))))
    (let [f (str d "/page.html") check #(run {} "bb" (str refresh-dir "/publish.bb") "check-html" f "lineage")]
      (spit f "kohako.exe ゲーム参加者 openai-codex Kohako の家 kohako-home.b0xp.io") (is (zero? (:exit (check))))
      (spit f "kohako.exe ゲーム参加者 openai-codex kohako-home.b0xp.io") (is (not (zero? (:exit (check)))) "家の要素を消した図は配備しない")
      (spit f "kohako.exe ゲーム参加者 openai-codex Kohako の家 kohako-home.b0xp.io ooedo") (is (not (zero? (:exit (check)))))
      (spit f "kohako.exe ゲーム参加者") (is (not (zero? (:exit (check))))))))
(deftest connection-only-changes
  (let [d (str (fs/create-temp-dir)) arch (str d "/arch") lol (str d "/lol") r (str d "/rules.edn")
        facts (str d "/facts.json") base (str d "/base.json") out (str d "/out.json") tool (str refresh-dir "/iac_facts.bb")
        manifest (str lol "/argoproj/a.yaml")
        svc (fn [selector] (str "apiVersion: v1\nkind: Service\nmetadata:\n  name: web\n  namespace: n\nspec:\n  selector:\n    app.kubernetes.io/name: " selector "\n  ports:\n    - port: 80\n"))
        ingress (fn [host svc-name port] (str "apiVersion: networking.k8s.io/v1\nkind: Ingress\nmetadata:\n  name: web\n  namespace: n\nspec:\n  rules:\n    - host: " host "\n      http:\n        paths:\n          - path: /\n            backend:\n              service:\n                name: " svc-name "\n                port:\n                  " port "\n"))
        collect! (fn [path] (is (zero? (:exit (run {} "bb" tool "collect" "--arch" arch "--lolice" lol "--rules" r "--out" path)))))
        compared (fn [] (collect! facts)
                   (run {} "bb" tool "compare" "--facts" facts "--baseline" base "--rules" r "--out" out)
                   (read-json out))]
    (doseq [x [arch lol]] (fs/create-dirs x) (run {} "git" "init" "-q" x))
    (fs/create-dirs (str lol "/argoproj"))
    (spit r "{:exclude-fact-patterns [] :max-removed-ratio 1 :min-iac-facts 0}")
    (spit manifest (str (svc "one") "---\n" (ingress "a.b0xp.io" "web" "number: 80")))
    (run {} "git" "-C" lol "add" ".")
    (collect! base)
    (is (some #{"lolice:svc-selector:n/web:app.kubernetes.io/name=one"} (:facts (read-json base))) "key の接頭辞を落とさない")
    (is (some #{"lolice:ingress-backend:n/web:a.b0xp.io:/->web:80"} (:facts (read-json base))))
    (testing "同じ入力は無差分" (is (= "no-change" (:status (compared)))))
    (testing "Service の selector だけの変更を検出する"
      (spit manifest (str (svc "two") "---\n" (ingress "a.b0xp.io" "web" "number: 80")))
      (let [c (compared)]
        (is (= "changed" (:status c)))
        (is (= ["lolice:svc-selector:n/web:app.kubernetes.io/name=two"] (:added c)))))
    (testing "Ingress の backend の service だけの変更を検出する"
      (spit manifest (str (svc "one") "---\n" (ingress "a.b0xp.io" "other" "number: 80")))
      (let [c (compared)]
        (is (= "changed" (:status c)))
        (is (= ["lolice:ingress-backend:n/web:a.b0xp.io:/->other:80"] (:added c)))))
    (testing "Ingress の backend の port だけの変更を検出する"
      (spit manifest (str (svc "one") "---\n" (ingress "a.b0xp.io" "web" "name: http")))
      (let [c (compared)]
        (is (= "changed" (:status c)))
        (is (= ["lolice:ingress-backend:n/web:a.b0xp.io:/->web:http"] (:added c)))))))
(deftest connections-inside-existing-resources
  ;; BOXP-617: 既存の NetworkPolicy への許可先の追加や、env の接続先 URL の追加は資源の増減を伴わないので、通信先を事実にして検出する
  (let [d (str (fs/create-temp-dir)) arch (str d "/arch") lol (str d "/lol") r (str d "/rules.edn")
        facts (str d "/facts.json") base (str d "/base.json") out (str d "/out.json") tool (str refresh-dir "/iac_facts.bb")
        np (str lol "/argoproj/np.yaml") dep (str lol "/argoproj/dep.yaml")
        calico (fn [extra] (str "apiVersion: projectcalico.org/v3\nkind: NetworkPolicy\nmetadata:\n  name: bff\n  namespace: studio\nspec:\n  selector: app == 'studio'\n  egress:\n    - action: Allow\n      protocol: TCP\n      destination:\n        selector: app == 'hermes'\n        namespaceSelector: kubernetes.io/metadata.name == 'hermes'\n        ports: [8642]\n" extra))
        k8s "apiVersion: networking.k8s.io/v1\nkind: NetworkPolicy\nmetadata:\n  name: allow\n  namespace: board\nspec:\n  podSelector: {}\n  ingress:\n    - from:\n        - namespaceSelector:\n            matchLabels:\n              kubernetes.io/metadata.name: studio\n      ports:\n        - port: 8090\n"
        deploy (fn [env] (str "apiVersion: apps/v1\nkind: Deployment\nmetadata:\n  name: bff\n  namespace: studio\nspec:\n  template:\n    spec:\n      containers:\n        - name: bff\n          image: example/bff:v1\n          env:\n" env))
        collect! (fn [path] (is (zero? (:exit (run {} "bb" tool "collect" "--arch" arch "--lolice" lol "--rules" r "--out" path)))))
        compared (fn [] (collect! facts) (run {} "bb" tool "compare" "--facts" facts "--baseline" base "--rules" r "--out" out) (read-json out))]
    (doseq [x [arch lol]] (fs/create-dirs x) (run {} "git" "init" "-q" x))
    (fs/create-dirs (str lol "/argoproj"))
    (spit r "{:exclude-fact-patterns [] :max-removed-ratio 1 :min-iac-facts 0}")
    (spit np (str (calico "") "---\n" k8s))
    (spit dep (deploy "            - name: HERMES_URL\n              value: http://hermes-api.hermes.svc.cluster.local:8642\n"))
    (run {} "git" "-C" lol "add" ".")
    (collect! base)
    (let [fs* (set (:facts (read-json base)))]
      (is (fs* "lolice:netpol:studio/bff[sel:app=='studio']:egress:ns:kubernetes.io/metadata.name=='hermes';sel:app=='hermes':8642"))
      (is (fs* "lolice:netpol:board/allow[*]:ingress:ns:kubernetes.io/metadata.name=studio:8090"))
      (is (fs* "lolice:svc-ref:Deployment/studio/bff->hermes-api.hermes:8642")))
    (testing "同じ入力は無差分" (is (= "no-change" (:status (compared)))))
    (testing "既存の policy に許可先を足すと差分になる"
      (spit np (str (calico "    - action: Allow\n      protocol: TCP\n      destination:\n        selector: app == 'board'\n        ports: [8090, 9464]\n") "---\n" k8s))
      (let [c (compared)]
        (is (= "changed" (:status c)))
        (is (= ["lolice:netpol:studio/bff[sel:app=='studio']:egress:sel:app=='board':8090,9464"] (:added c)))))
    (testing "policy の対象 Pod を変えると差分になる"
      (spit np (str (str/replace (calico "") "selector: app == 'studio'" "selector: app == 'other'") "---\n" k8s))
      (let [c (compared)]
        (is (= "changed" (:status c)))
        (is (= ["lolice:netpol:studio/bff[sel:app=='other']:egress:ns:kubernetes.io/metadata.name=='hermes';sel:app=='hermes':8642"] (:added c)))
        (is (= ["lolice:netpol:studio/bff[sel:app=='studio']:egress:ns:kubernetes.io/metadata.name=='hermes';sel:app=='hermes':8642"] (:removed c)))))
    (testing "matchExpressions の selector の追加や変更も差分になる"
      (let [expr (fn [op] (str/replace k8s "            matchLabels:\n              kubernetes.io/metadata.name: studio\n"
                                       (str "            matchExpressions:\n              - key: team\n                operator: " op "\n                values: [b, a]\n")))]
        (spit np (str (calico "") "---\n" (expr "In")))
        (collect! base)
        (is ((set (:facts (read-json base))) "lolice:netpol:board/allow[*]:ingress:ns:team in (a,b):8090"))
        (spit np (str (calico "") "---\n" (expr "NotIn")))
        (let [c (compared)]
          (is (= "changed" (:status c)))
          (is (= ["lolice:netpol:board/allow[*]:ingress:ns:team notin (a,b):8090"] (:added c))))
        (spit np (str (calico "") "---\n" k8s))
        (collect! base)))
    (testing "env に接続先 URL を足すと差分になる。値の変更でない image tag は差分にしない"
      (spit np (str (calico "") "---\n" k8s))
      (spit dep (str/replace (deploy "            - name: HERMES_URL\n              value: http://hermes-api.hermes.svc.cluster.local:8642\n            - name: STT_URL\n              value: http://stt.voice.svc:8080\n") "v1" "v2"))
      (let [c (compared)]
        (is (= "changed" (:status c)))
        (is (= ["lolice:svc-ref:Deployment/studio/bff->stt.voice:8080"] (:added c)))))))
(deftest command-runner
  (let [s (sandbox) d (:d s) cron (str d "/cron") selector (str repo "/docker/codex-workspace/cron/select-codex-cron-job.bb") script (str repo "/docker/codex-workspace/cron/run-codex-cron.sh") env (merge (:env s) {"CODEX_CRON_ROOT" cron "CODEX_CRON_SELECTOR" selector "CODEX_CRON_RUN_ID" "test"})]
    (fs/create-dirs cron)
    (fs/create-dirs (str d "/cron-bin"))
    (doseq [x ["bb" "bash" "mkdir" "stat" "date" "tr" "cp" "cat" "rmdir" "rm"]]
      (fs/create-sym-link (str d "/cron-bin/" x) (str/trim (:out (run {} "which" x)))))
    (doseq [[command expected] [["/bin/true" :ok] ["/bin/false" :error]]]
      (spit (str cron "/jobs.edn") (pr-str {:jobs [{:id "test" :enabled true :runner "command" :command command :workdir d}]}))
      (let [r (run (assoc env "PATH" (str d "/cron-bin")) "bash" script "test") summary (str cron "/runs/test/test/summary.edn")]
        (is (= (= expected :ok) (zero? (:exit r))) (:err r))
        (is (= expected (:status (edn/read-string (slurp summary)))))))))
(defn paged-gh!
  "gh run list の --limit を守り、新しい順に limit 件だけ返す偽の gh。"
  [s]
  (let [gh (str (:d s) "/bin/gh")]
    (spit gh (str/replace (slurp gh) "list) cat \"$FAKE/run.json\";;"
                          "list) n=30; while [ $# -gt 0 ]; do [ \"$1\" != --limit ] || n=\"$2\"; shift; done; echo \"$n\" >> \"$FAKE/limits\"; jq \"sort_by(-.databaseId) | .[:$n]\" \"$FAKE/run.json\";;"))))
(defn many-runs! [s rs]
  (write-json (str (:d s) "/run.json")
              (for [[id conclusion status] rs]
                {:databaseId id :conclusion conclusion :status (or status "completed") :event "schedule" :headBranch "main"
                 :createdAt (str (.plusSeconds (java.time.Instant/parse "2026-11-05T00:00:00Z") id)) :headSha "abc" :url (str "https://example.test/run/" id)})))
(def no-change {:status "no-change" :added [] :removed [] :new_categories []})
(deftest run-backlog-beyond-first-page
  (testing "停止中に 31 件以上完了しても、古い未読の失敗を読む"
    (let [s (sandbox)]
      (paged-gh! s)
      (tick s)
      (run-result! s 2 {:status "anomaly" :reason "bad"})
      (doseq [id (range 3 45)] (run-result! s id no-change))
      (many-runs! s (cons [2 "failure"] (for [id (range 3 45)] [id "success"])))
      (tick s)
      (is (= 1 (count (calls s))))
      (is (str/includes? (ticket s "BOXP-2") "run 2"))
      (is (some #{"60"} (str/split-lines (slurp (str (:d s) "/limits")))) "取得件数を増やして遡る")
      (is (= 45 (get-in (state s) [:ci :scan-floor])))))
  (testing "未完了の run が 30 件より古くなっても、完了後に読む"
    (let [s (sandbox)]
      (paged-gh! s)
      (tick s)
      (doseq [id (range 3 45)] (run-result! s id no-change))
      (many-runs! s [[2 nil "in_progress"]])
      (tick s)
      (is (= 2 (get-in (state s) [:ci :scan-floor])))
      (many-runs! s (cons [2 nil "in_progress"] (for [id (range 3 45)] [id "success"])))
      (tick s)
      (is (= 2 (get-in (state s) [:ci :scan-floor])) "未完了の run の位置を保つ")
      (is (empty? (calls s)))
      (run-result! s 2 changed)
      (many-runs! s (cons [2 "success"] (for [id (range 3 45)] [id "success"])))
      (tick s)
      (is (some #{2} (get-in (state s) [:ci :seen-run-ids])) "後から完了した古い run を読む")
      (is (= 45 (get-in (state s) [:ci :scan-floor])))))
  (testing "上限まで遡れなければ、黙って捨てずに異常として起票する"
    (let [s (update (sandbox) :env assoc "INFRA_DIAGRAM_REFRESH_RUN_LIST_MAX" "30")]
      (paged-gh! s)
      (tick s)
      (doseq [id (range 2 45)] (run-result! s id no-change))
      (many-runs! s (for [id (range 2 45)] [id "success"]))
      (tick s)
      (is (= 1 (count (calls s))))
      (is (= "ci:run-backlog" (get-in (state s) [:ci :failure :key])))
      (is (str/includes? (ticket s "BOXP-2") "遡れず")))))
;; ── BOXP-948: 1 回 1 票 (仕様: vault Projects/infra-diagram-refresh/spec.md)
;; 期待値は仕様の決まりと例の表から書く。担当は票の Markdown の key と claims/<key>.edn から読む。
(defn sha [x] (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (pr-str x) "UTF-8")))))
(defn iac! [s id added & [removed]]
  (write-json (str (:d s) "/run.json") [{:databaseId id :conclusion "success" :status "completed" :event "schedule" :headBranch "main"
                                         :createdAt (format "2026-11-%02dT00:00:00Z" (+ 5 id)) :headSha "abc" :url (str "https://example.test/run/" id)}])
  (result! s {:status (if (or (seq added) (seq removed)) "changed" "no-change") :added (vec added) :removed (vec (or removed []))
              :new_categories [] :fingerprint (sha [added removed])}))
(defn ticket-keys [s id] (distinct (map second (re-seq #"infra-diagram-refresh-key: ([0-9a-f]{64})" (ticket s id)))))
(defn read-edn-file [p] (when (fs/exists? p) (edn/read-string (slurp (str p)))))
(defn open-claims [s id]
  (set (concat (mapcat #(:claims (read-edn-file (str (:root s) "/claims/" % ".edn"))) (ticket-keys s id))
               (:claims (read-edn-file (str (:root s) "/claims/legacy-" id ".edn"))))))
(defn creates [s] (filter #(str/starts-with? % "create Ready") (calls s)))
(defn notices [s] (filter #(str/starts-with? % "create Backlog") (calls s)))
(defn loose-rules
  "件数の少ない fixture で iac-baseline を試すため、収集異常の閾値だけを緩めた rules を使う。"
  [s]
  (let [f (str (:d s) "/rules-loose.edn")]
    (spit f (pr-str (assoc (edn/read-string (slurp rules)) :min-iac-facts 1 :max-removed-ratio 1.0)))
    (assoc (:env s) "INFRA_DIAGRAM_REFRESH_RULES" f)))
(defn residual-of [s id] (:residual (last (filter #(= id (:ticket %)) (:accepted (status-json s))))))
(defn accept [s id] (run (:env s) "bb" refresh "accept" "--ticket" id))
(deftest one-round-one-ticket
  (testing "仕様の表: 回ごとに未割当の差分だけを新しい票にする"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (= ["BOXP-2"] (open-ids s)))
      (is (= #{"+arch:app:a"} (open-claims s "BOXP-2")))
      (iac! s 3 ["arch:app:a" "arch:app:b"]) (tick s)
      (is (= ["BOXP-2" "BOXP-3"] (open-ids s)))
      (is (= #{"+arch:app:b"} (open-claims s "BOXP-3")))
      (is (= "filed" (:last-result (state s))))
      (is (not-any? #(str/starts-with? % "append-note") (calls s)) "古い票へ追記しない")
      (testing "同じ差分の次の回は already-queued"
        (iac! s 4 ["arch:app:a" "arch:app:b"]) (tick s)
        (is (= 2 (count (creates s)))) (is (= "already-queued" (:last-result (state s)))))
      (testing "起票の後に state を失った再試行は、票の key から担当を引いて二重に起票しない"
        (fs/delete (str (:root s) "/state.edn"))
        (tick s)
        (is (= 2 (count (creates s))))
        (is (= ["BOXP-2" "BOXP-3"] (open-ids s))))
      (testing "閉じた票の担当は手放し、残った差分は次の回の票になる"
        (close! s "BOXP-2")
        (iac! s 5 ["arch:app:a" "arch:app:b"]) (tick s)
        (is (= 3 (count (creates s))))
        (is (= ["BOXP-3" "BOXP-4"] (open-ids s)))
        (is (= #{"+arch:app:a"} (open-claims s "BOXP-4")))))))
(deftest claims-are-written-before-the-ticket
  (testing "起票の後、state 保存の前に止まり、再開までに差分が増えても、起票済みの差分を二重に起票しない (決まり 3)"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"])
      (is (not (zero? (:exit (run (assoc (:env s) "INFRA_DIAGRAM_REFRESH_TEST_STOP_AFTER" "create") "bb" refresh "tick")))))
      (is (= 1 (count (creates s))))
      (iac! s 3 ["arch:app:a" "arch:app:b"]) (tick s)
      (is (= 2 (count (creates s))))
      (is (= #{"+arch:app:b"} (open-claims s "BOXP-3")))))
  (testing "担当ファイルを書いた後、起票の前に止まれば、その担当は誰のものでもなく、再試行で起票する"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"])
      (is (not (zero? (:exit (run (assoc (:env s) "INFRA_DIAGRAM_REFRESH_TEST_STOP_AFTER" "claims") "bb" refresh "tick")))))
      (is (empty? (creates s)))
      (tick s)
      (is (= 1 (count (creates s))))
      (is (= #{"+arch:app:a"} (open-claims s "BOXP-2"))))))
(deftest accept-moves-only-own-claims
  (testing "IaC の基準は票の担当分だけ進める"
    (let [s (sandbox) facts (str (:d s) "/facts.json") base (str (:d s) "/base.json") out (str (:d s) "/out.json")]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (iac! s 3 ["arch:app:a" "arch:app:b"] ["arch:app:gone"]) (tick s)
      (is (= #{"+arch:app:b" "-arch:app:gone"} (open-claims s "BOXP-3")))
      ;; 公開と基準更新は一度に 1 票 (CD-02)。先行票 BOXP-2 を閉じてから BOXP-3 の番になる
      (close! s "BOXP-2")
      (write-json facts {:schema 1 :facts ["arch:app:a" "arch:app:b" "arch:app:keep" "arch:app:late"]})
      (write-json base {:schema 1 :facts ["arch:app:gone" "arch:app:keep"]})
      (let [r (run (loose-rules s) "bb" refresh "iac-baseline" "--ticket" "BOXP-3" "--facts" facts "--baseline" base "--out" out)]
        (is (zero? (:exit r)) (:err r)))
      (is (= ["arch:app:b" "arch:app:keep"] (:facts (read-json out))) "他の票の a と監査外の late は入れない")
      (is (not (zero? (:exit (run (:env s) "bb" refresh "iac-baseline" "--ticket" "BOXP-99" "--facts" facts "--baseline" base "--out" out)))))))
  (testing "live の基準は票の担当分だけ進める"
    (let [s (sandbox)
          at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))
          live! (fn [xs] (write-json (str (:d s) "/live.json") {:namespaces (into (mapv #(str "ns" %) (range 60)) xs)}))]
      (live! ["a"]) (run (at 0) "bb" refresh "tick")
      (live! ["a" "b"]) (run (at 21) "bb" refresh "tick")
      (is (= ["BOXP-2" "BOXP-3"] (open-ids s)))
      (is (= #{"+live:ns:b"} (open-claims s "BOXP-3")))
      (close! s "BOXP-2")
      (testing "担当があるのに候補が無ければ accept しない"
        (is (not (zero? (:exit (run (at 21) "bb" refresh "accept" "--ticket" "BOXP-3"))))))
      (run (at 21) "bb" refresh "live-candidate" "--ticket" "BOXP-3" (str (:d s) "/live.json"))
      (let [r (run (at 21) "bb" refresh "accept" "--ticket" "BOXP-3")] (is (zero? (:exit r)) (:err r)))
      (let [b (set (:facts (read-json (str (:root s) "/live-baseline.json"))))]
        (is (b "live:ns:b")) (is (not (b "live:ns:a")) "他の票の未反映の差分で基準を進めない"))
      (testing "受入後の次の tick で間隔を待たずに live を比べ直し、確認を記録する。受け入れずに閉じた BOXP-2 の残りは強制比較では起票しない (BOXP-1106)"
        (run (at 22) "bb" refresh "tick")
        (is (= #{"live:ns:a"} (set (get-in (state s) [:live :result :added]))))
        (is (= [] (residual-of s "BOXP-3")))
        (is (= 2 (count (creates s)))))
      (testing "次の定期の回で、残りが新しい票になる"
        (iac! s 9 [])
        (run (at 23) "bb" refresh "tick")
        (is (= 3 (count (creates s))))
        (is (= #{"+live:ns:a"} (open-claims s "BOXP-4")))))))
(deftest accepted-residual-is-visible
  (let [s (sandbox)]
    (tick s)
    (iac! s 2 ["arch:app:a"]) (tick s)
    (is (zero? (:exit (accept s "BOXP-2"))))
    (is (= "unchecked" (residual-of s "BOXP-2")))
    (testing "受入後の比較に担当が残れば residual に出る。票が done になるまでは担当を持つので起票しない"
      (iac! s 3 ["arch:app:a"]) (tick s)
      (is (= ["+arch:app:a"] (residual-of s "BOXP-2")))
      (is (= 1 (count (creates s)))))
    (testing "後の比較で解消すれば residual は空になる (受入後の最新の比較で決まる)"
      (iac! s 4 []) (tick s)
      (is (= [] (residual-of s "BOXP-2"))))
    (testing "done にした後、残った差分は新しい票になる"
      (close! s "BOXP-2")
      (iac! s 5 ["arch:app:a"]) (tick s)
      (is (= 2 (count (creates s))))
      (is (= ["BOXP-3"] (open-ids s)))))
  (testing "残らなければ residual は空"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (accept s "BOXP-2")
      (iac! s 3 []) (tick s)
      (is (= [] (residual-of s "BOXP-2"))))))
(deftest legacy-active-ticket-is-preserved
  (testing "旧 state の処理中票 (BOXP-745 の形) は今の差分すべてを担当に持ち、新しい回は別票になる"
    (let [s (sandbox)]
      (spit (str (:vault s) "/Tickets/BOXP-7.md") "---\nstatus: waiting\n---\nold notes\n")
      (spit (str (:root s) "/state.edn")
            (pr-str {:schema 1 :started-at "2026-11-05T00:00:00Z" :active {:ticket "BOXP-7" :key "legacy"} :filed {"legacy" 1}
                     :live {:attempted-at "2026-11-05T00:30:00Z" :last-success-at "2026-11-05T00:30:00Z" :failures 0}
                     :ci {:seen-run-ids [1] :scan-floor 2 :run-id 1 :input-run-id 1 :last-success-at "2026-11-05T00:00:00Z"
                          :result {:status "changed" :added ["arch:app:x"] :removed [] :new_categories [] :fingerprint (sha 1)}}}))
      (iac! s 2 ["arch:app:x" "arch:app:y"]) (tick s)
      (is (= ["BOXP-3" "BOXP-7"] (open-ids s)))
      (is (= #{"+arch:app:x"} (open-claims s "BOXP-7")))
      (is (= #{"+arch:app:y"} (open-claims s "BOXP-3")))
      (is (= "---\nstatus: waiting\n---\nold notes\n" (ticket s "BOXP-7")) "旧票の記録を変えない")
      (is (nil? (:active (state s))))
      (is (nil? (:filed (state s)))))))
(deftest legacy-candidate-of-another-open-ticket-is-kept
  (let [s (sandbox)]
    (tick s)
    (iac! s 2 ["arch:app:a"]) (tick s)
    (iac! s 3 ["arch:app:a" "arch:app:b"]) (tick s)
    (write-json (str (:root s) "/live-candidate.json") {:schema 1 :ticket "BOXP-2" :facts ["live:ns:x"]})
    (is (not (zero? (:exit (accept s "BOXP-3")))) "先行票 BOXP-2 が開いている間は受け入れない (CD-02)")
    (is (fs/exists? (str (:root s) "/live-candidate.json")) "開いている別の票の旧候補は消さない")))
(deftest netpol-artifact-format-boundary
  (let [s (sandbox)
        a "lolice:netpol:boxp926-compare/boxp926-compare-job[sel:app=='boxp926-compare']:egress:net:10.96.0.1/32,192.168.10.99/32:443,6443"
        b "lolice:netpol:boxp926-compare/boxp926-compare-job[sel:app=='boxp926-compare']:egress:ns:kubernetes.io/metadata.name=='kube-system';sel:k8s-app=='kube-dns':53"
        c "lolice:netpol:ns/p[sel:app=='bff' && role=='api']:egress:ns:name=='board':8091"
        bad ["arch:app:bad'quote" "arch:app:a&&b" "lolice:netpol:x[sel:x]:egress:a:53\nunsafe" "lolice:netpol:x[sel:x]:egress:<script>:53" "lolice:netpol:x[sel:x]:egress:`bad`:53" (str "lolice:netpol:" (apply str (repeat 301 "a")))]]
    (tick s)
    (iac! s 2 (into [a b c] bad)) (tick s)
    (is (str/includes? (ticket s "BOXP-2") a))
    (is (str/includes? (ticket s "BOXP-2") b))
    (is (str/includes? (ticket s "BOXP-2") c))
    (is (str/includes? (ticket s "BOXP-2") "形式が合わず省いた差分 6 件"))
    (doseq [x bad] (is (not (str/includes? (ticket s "BOXP-2") x))))))
(deftest rejected-only-diff-is-filed
  (testing "形式検査で差分がすべて省かれても、件数と artifact の確認を票にする"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["bad fact with spaces"]) (tick s)
      (is (= 1 (count (creates s))))
      (is (str/includes? (ticket s "BOXP-2") "形式が合わず省いた差分 1 件"))
      (testing "同じ中身の次の回は同じ項目なので起票しない"
        (iac! s 3 ["bad fact with spaces"]) (tick s)
        (is (= 1 (count (creates s))))))))
(deftest live-anomaly-is-verified-by-live
  (testing "live 収集異常だけを担当した票は、受入後の live の成功した比較で確認済みになる"
    (let [s (sandbox)
          at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))]
      (run (at 0) "bb" refresh "tick")
      (spit (str (:d s) "/fail") "")
      (doseq [h [21 22 23]] (run (at h) "bb" refresh "tick"))
      (is (= ["BOXP-2"] (open-ids s)))
      (is (= #{"!live"} (open-claims s "BOXP-2")))
      (let [r (run (at 23) "bb" refresh "accept" "--ticket" "BOXP-2")] (is (zero? (:exit r)) (:err r)))
      (fs/delete (str (:d s) "/fail"))
      (run (at 24) "bb" refresh "tick")
      (is (= [] (residual-of s "BOXP-2"))))))
(deftest failed-ci-after-accept-is-not-verified
  (testing "受入後の最初の CI が失敗しても、比較が無いので residual は unchecked"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (accept s "BOXP-2"))))
      (write-json (str (:d s) "/run.json") [{:databaseId 3 :conclusion "failure" :status "completed" :event "schedule" :headBranch "main"
                                             :createdAt "2026-11-08T00:00:00Z" :headSha "abc" :url "https://example.test/run/3"}])
      (tick s)
      (is (= "unchecked" (residual-of s "BOXP-2")))
      (testing "後の成功した比較で確認済みになる"
        (iac! s 4 []) (tick s)
        (is (= [] (residual-of s "BOXP-2")))))))
(deftest done-ticket-cannot-accept
  (testing "Done にした票は受け入れず、基準も受入の記録も動かさない"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (close! s "BOXP-2")
      (is (not (zero? (:exit (accept s "BOXP-2")))))
      (is (not (fs/exists? (str (:root s) "/tick.lock"))))
      (is (not (accepted? s "BOXP-2"))))))
(deftest residual-survives-another-accept
  (testing "票 A の受入後の比較で残った差分は、票 B の accept で消えない"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (iac! s 3 ["arch:app:a" "arch:app:b"]) (tick s)
      (is (zero? (:exit (accept s "BOXP-2"))))
      (iac! s 4 ["arch:app:a" "arch:app:b"]) (tick s)
      (is (= ["+arch:app:a"] (residual-of s "BOXP-2")))
      (testing "先行票 A が done になるまで B は受け入れられない (CD-02)"
        (let [r (accept s "BOXP-3")] (is (not (zero? (:exit r)))) (is (str/includes? (:err r) "waiting for BOXP-2"))))
      (close! s "BOXP-2")
      (is (zero? (:exit (accept s "BOXP-3"))))
      (is (= ["+arch:app:a"] (:residual (edn/read-string (slurp (str (:root s) "/verified/BOXP-2-ci.edn")))))))))
(deftest iac-baseline-refuses-collect-anomaly
  (let [s (sandbox) facts (str (:d s) "/facts.json") base (str (:d s) "/base.json") out (str (:d s) "/out.json")]
    (tick s)
    (iac! s 2 [] ["arch:app:gone"]) (tick s)
    (write-json base {:schema 1 :facts ["arch:app:gone" "arch:app:keep"]})
    (testing "解析できない manifest があれば基準を書かない"
      (write-json facts {:schema 1 :facts ["arch:app:keep"] :unparsed ["lolice/x.yaml"]})
      (is (not (zero? (:exit (run (loose-rules s) "bb" refresh "iac-baseline" "--ticket" "BOXP-2" "--facts" facts "--baseline" base "--out" out)))))
      (is (not (fs/exists? out))))
    (testing "CI と同じ収集異常 (件数不足) でも基準を書かない"
      (write-json facts {:schema 1 :facts ["arch:app:keep"] :unparsed []})
      (is (not (zero? (:exit (run (:env s) "bb" refresh "iac-baseline" "--ticket" "BOXP-2" "--facts" facts "--baseline" base "--out" out)))))
      (is (not (fs/exists? out))))
    (testing "異常が無ければ所管の削除を反映する"
      (let [r (run (loose-rules s) "bb" refresh "iac-baseline" "--ticket" "BOXP-2" "--facts" facts "--baseline" base "--out" out)]
        (is (zero? (:exit r)) (:err r)))
      (is (= ["arch:app:keep"] (:facts (read-json out)))))))
(deftest failed-refile-does-not-consume-the-round
  (testing "同じ差分の再起票が一度失敗しても、CI run の読取を進めず、再試行で 2 枚目を作る"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (close! s "BOXP-2")
      (iac! s 3 ["arch:app:a"])
      (spit (str (:d s) "/helper-fail") "")
      (is (not (zero? (:exit (tick s)))))
      (fs/delete (str (:d s) "/helper-fail"))
      (tick s)
      (is (= 2 (count (creates s))))
      (is (= "filed" (:last-result (state s))))
      (is (nil? (:suppressed (state s)))))))
(deftest deleted-ticket-releases-claims
  (testing "票の Markdown が消えたら担当を手放し、同じ差分は次の回で新しい票になる"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (fs/delete (str (:vault s) "/Tickets/BOXP-2.md"))
      (iac! s 3 ["arch:app:a"]) (tick s)
      (is (= 2 (count (creates s))))
      (is (= "filed" (:last-result (state s))))
      (is (fs/exists? (str (:vault s) "/Tickets/" (first-open s) ".md"))))))
(deftest filing-cap-counts-only-unresolved-tickets
  (testing "同じ差分が受入後の比較で解消して done になるたびに数え直す。3 回目の同じ差分も新しい票になる (決まり 6)"
    (let [s (sandbox)]
      (tick s)
      (doseq [[n rid] [[1 2] [2 4] [3 6]]]
        (iac! s rid ["arch:app:a"]) (tick s)
        (is (= n (count (creates s))) (str n " 回目の差分は新しい票"))
        (is (nil? (:suppressed (state s))))
        (let [id (first-open s)]
          (is (zero? (:exit (accept s id))))
          (iac! s (inc rid) []) (tick s)
          (is (= [] (residual-of s id)))
          (close! s id)))))
  (testing "一度解消した差分が再発したら、そこから未解消の 2 票が閉じたら止め、通知は 1 枚だけ"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (accept s "BOXP-2"))))
      (iac! s 3 []) (tick s)
      (is (= [] (residual-of s "BOXP-2")))
      (close! s "BOXP-2")
      (doseq [[n rid] [[2 4] [3 5]]]
        (iac! s rid ["arch:app:a"]) (tick s)
        (is (= n (count (creates s))) (str "再発後の " (dec n) " 枚目"))
        (close! s (first-open s)))
      (iac! s 6 ["arch:app:a"]) (tick s)
      (is (= 3 (count (creates s))) "再発後の 3 枚目を作らない")
      (is (= "suppressed" (:last-result (state s))))
      (is (= 1 (count (notices s))))
      (testing "停止通知の後、state を保存する前に止まっても、再試行で通知を重ねない"
        (fs/delete (str (:root s) "/state.edn"))
        (tick s)
        (is (= 1 (count (notices s))))))))
(deftest pre-accept-run-does-not-refile
  (testing "受入前に作られた CI run を受入後に読んでも確認にならず、done にしても確認までは担当を持つ"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (accept s "BOXP-2"))))
      (close! s "BOXP-2")
      (write-json (str (:d s) "/run.json") [{:databaseId 3 :conclusion "success" :status "completed" :event "schedule" :headBranch "main"
                                             :createdAt "2026-11-05T00:30:00Z" :headSha "abc" :url "https://example.test/run/3"}])
      (tick s)
      (is (= 1 (count (creates s))))
      (is (= "unchecked" (residual-of s "BOXP-2")))
      (testing "受入後に作られた run に残れば確認を記録し、done の票は担当を手放して新しい票にする"
        (iac! s 4 ["arch:app:a"]) (tick s)
        (is (= 2 (count (creates s))))
        (is (= ["BOXP-3"] (open-ids s)))))))
(deftest legacy-migration-waits-for-tickets-dir
  (testing "Tickets が見えない tick は旧 :active を消さず、復旧後に旧票の担当として移す"
    (let [s (sandbox) tickets (str (:vault s) "/Tickets") hidden (str (:d s) "/Tickets-hidden")]
      (spit (str tickets "/BOXP-7.md") "---\nstatus: waiting\n---\nold notes\n")
      (spit (str (:root s) "/state.edn")
            (pr-str {:schema 1 :started-at "2026-11-05T00:00:00Z" :active {:ticket "BOXP-7" :key "legacy"}
                     :live {:attempted-at "2026-11-05T00:30:00Z" :last-success-at "2026-11-05T00:30:00Z" :failures 0}
                     :ci {:seen-run-ids [1] :scan-floor 2 :run-id 1 :input-run-id 1 :last-success-at "2026-11-05T00:00:00Z"
                          :result {:status "changed" :added ["arch:app:x"] :removed [] :new_categories [] :fingerprint (sha 1)}}}))
      (fs/move tickets hidden)
      (is (not (zero? (:exit (tick s)))))
      (is (= {:ticket "BOXP-7" :key "legacy"} (:active (state s))))
      (fs/move hidden tickets)
      (iac! s 2 ["arch:app:x" "arch:app:y"]) (tick s)
      (is (= #{"+arch:app:x"} (open-claims s "BOXP-7")))
      (is (= #{"+arch:app:y"} (open-claims s (first (remove #{"BOXP-7"} (open-ids s)))))))))
;; ── main にあった挙動 (停滞レビュー BOXP-953 の PR-A 相当)
(deftest accept-fails-while-locked
  (testing "tick が lock を持つ間の accept は、受け入れずに終了コード 1 で失敗する。tick は次の定期実行に任せて 0"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (spit (str (:root s) "/tick.lock") "")
      (let [r (accept s "BOXP-2")]
        (is (= 1 (:exit r)))
        (is (str/includes? (:err r) "retry later")))
      (is (not (accepted? s "BOXP-2")))
      (is (zero? (:exit (tick s))))
      (fs/delete (str (:root s) "/tick.lock"))
      (is (zero? (:exit (accept s "BOXP-2")))))))
(deftest accept-keeps-live-failure-count
  (testing "IaC だけの票の受入は live の連続失敗数を戻さず、3 回目の失敗で異常を起票する"
    (let [s (sandbox)
          at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))]
      (run (at 0) "bb" refresh "tick")
      (iac! s 2 ["arch:app:a"]) (run (at 21) "bb" refresh "tick")
      (is (= #{"+arch:app:a"} (open-claims s "BOXP-2")))
      ;; 予備の間隔 (日次の上書き 20 時間) の回で live が失敗し、回は決着まで保留する (BOXP-1106)
      (spit (str (:d s) "/fail") "")
      (run (at 42) "bb" refresh "tick")
      (run (at 43) "bb" refresh "tick")
      (is (= 2 (get-in (state s) [:live :failures])))
      (is (zero? (:exit (run (at 43) "bb" refresh "accept" "--ticket" "BOXP-2"))))
      (is (= 2 (get-in (state s) [:live :failures])))
      (run (at 44) "bb" refresh "tick")
      (is (= 2 (count (creates s))))
      (is (str/includes? (ticket s "BOXP-3") "収集の異常")))))
;; ── 停止点の全列挙 (停滞レビュー BOXP-953 の次の最小試験、不変条件 I1-I4)
(def stop-points {:tick ["claims" "create" "notice" "state"] :accept ["baseline" "record"]})
(def scenario
  "仕様の例の表を、live と IaC の両方で 1 本にした列。h は時刻 (時間)、期待値は仕様から書く。"
  [[:tick 0 nil]
   [:tick 21 {:run 2 :iac ["arch:app:a"] :live ["x"]}]   ; 票 T1 (+a +live:ns:x)
   [:tick 22 {:run 3 :iac ["arch:app:a" "arch:app:b"]}]  ; 票 T2 (+b)。T1 へ追記しない
   [:candidate 22 :t1]
   [:accept 22 :t1]                                      ; 基準に x だけ入る
   [:tick 23 {:run 4 :iac ["arch:app:a" "arch:app:b"]}]  ; T1 の確認: ci 残り +a、live 残り無し
   [:close nil :t1] [:close nil :t2]
   [:tick 24 {:run 5 :iac ["arch:app:a" "arch:app:b"]}]  ; 票 T3 (+a +b)
   [:close nil :t3]
   [:tick 25 {:run 6 :iac ["arch:app:a" "arch:app:b"]}]  ; 票 T4 (同じ key の 2 枚目)
   [:close nil :t4]
   [:tick 26 {:run 7 :iac ["arch:app:a" "arch:app:b"]}]  ; 停止通知
   [:tick 27 {:run 8 :iac ["arch:app:a" "arch:app:b"]}]]) ; 通知を重ねない
(def scenario-expect
  {:ready 4 :backlog 1
   :claims [#{"+arch:app:a" "+live:ns:x"} #{"+arch:app:b"} #{"+arch:app:a" "+arch:app:b"} #{"+arch:app:a" "+arch:app:b"}]
   :baseline (conj (set (map #(str "live:ns:ns" %) (range 60))) "live:ns:x")
   :t1-residual ["+arch:app:a"]})
(defn created-ids [s] (vec (sort-by #(parse-long (subs % 5)) (keep #(when (str/includes? (ticket s %) "infra-diagram-refresh-key:") %)
                                                                       (map #(str/replace (str (fs/file-name %)) #"\.md$" "") (fs/glob (str (:vault s) "/Tickets") "BOXP-*.md"))))))
(defn step-env [s h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* (or h 0) 3600)))))
(defn run-step!
  "1 手を実行する。stop を渡すとその停止点で止め、止まったら止めずにやり直す。止まったかどうかを返す。"
  [s [op h arg] stop]
  (let [env (cond-> (step-env s h) stop (assoc "INFRA_DIAGRAM_REFRESH_TEST_STOP_AFTER" stop))
        tid (fn [k] (get (created-ids s) ({:t1 0 :t2 1 :t3 2 :t4 3} k)))]
    (case op
      :tick (do (when arg
                  (iac! s (:run arg) (:iac arg))
                  (when (:live arg) (write-json (str (:d s) "/live.json") {:namespaces (into (mapv #(str "ns" %) (range 60)) (:live arg))})))
                (let [r (run env "bb" refresh "tick")]
                  (if (zero? (:exit r)) false (do (is (str/includes? (:err r) (str "stopped after " stop)) (:err r))
                                                  (is (zero? (:exit (run (step-env s h) "bb" refresh "tick")))) true))))
      :candidate (do (run env "bb" refresh "live-candidate" "--ticket" (tid arg) (str (:d s) "/live.json")) false)
      :accept (let [r (run env "bb" refresh "accept" "--ticket" (tid arg))]
                (if (zero? (:exit r)) false (do (is (str/includes? (:err r) (str "stopped after " stop)) (:err r))
                                                (is (zero? (:exit (run (step-env s h) "bb" refresh "accept" "--ticket" (tid arg))))) true)))
      :close (do (close! s (tid arg)) false))))
(defn check-invariants [s label]
  (let [st (status-json s)
        holding (map :ticket (:open st))
        claims (map #(open-claims s %) holding)]
    (is (= (count (apply concat claims)) (count (apply clojure.set/union #{} claims))) (str label " I1 担当が重ならない"))
    (when-not (= "suppressed" (:last_result st))
      (is (zero? (:unclaimed st)) (str label " I4 未割当が残らない")))))
(defn copy-sandbox [s]
  (let [d (str (fs/create-temp-dir))]
    (fs/copy-tree (:d s) d)
    (sandbox-at d)))
(defn finish! [s steps label]
  (doseq [step steps] (run-step! s step nil))
  (check-invariants s label)
  (let [ids (created-ids s)]
    (is (= (:ready scenario-expect) (count (creates s))) (str label " I2 回ごとに 1 枚"))
    (is (= (:backlog scenario-expect) (count (notices s))) (str label " I2 停止通知は 1 枚"))
    (is (= (:claims scenario-expect) (mapv #(open-claims s %) ids)) (str label " 票ごとの担当"))
    (is (= (:baseline scenario-expect) (set (:facts (read-json (str (:root s) "/live-baseline.json"))))) (str label " I3 基準は受入した担当分だけ"))
    (is (= (:t1-residual scenario-expect) (:residual (edn/read-string (slurp (str (:root s) "/verified/" (first ids) "-ci.edn"))))) (str label " T1 の確認"))))
(deftest every-stop-point-converges
  (testing "各手 × 各停止点で止めてから止めずにやり直しても、止めずに進めた結果 (仕様の期待値) と同じになる"
    (let [base (sandbox)
          hits (atom 0)]
      ;; 止めない列。途中の状態を手ごとに複製しておき、そこから停止点を試す。
      (doseq [[i step] (map-indexed vector scenario)]
        (let [snap (copy-sandbox base)]
          (doseq [stop (get stop-points (first step))]
            (let [s (copy-sandbox snap)]
              (when (run-step! s step stop)
                (swap! hits inc)
                (check-invariants s (str "step " i " " stop " の直後"))
                (finish! s (drop (inc i) scenario) (str "step " i " " stop)))
              (fs/delete-tree (:d s))))
          (fs/delete-tree (:d snap)))
        (run-step! base step nil)
        ;; I4 は tick で落ち着いた後に確かめる (close の直後は次の回まで未割当が残ってよい)
        (when (= :tick (first step)) (check-invariants base (str "step " i))))
      (finish! base [] "止めない列")
      (testing "停止点は少なくとも tick の 4 種と accept の 2 種で実際に止まった"
        (is (<= 15 @hits) (str "hits=" @hits))))))
(deftest deploy-checks-vault-before-deploying
  (testing "stage の後に正本が変わっていたら、配備の前に止めて本番を巻き戻さない"
    (let [s (publish-sandbox) lineage "/Projects/lolice-infrastructure-lineage/"]
      (run (:penv s) "bb" publish "build" "BOXP-9")
      (spit (str (:vault s) lineage "data/a.edn") "published by another ticket")
      (let [r (run (:penv s) "bb" publish "deploy" "BOXP-9")]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "changed since stage"))))))
;; ── codex review 6 回目の P1 (BOXP-948)。期待値は仕様 (spec.md の決まり) から書く。
(defn runs-days!
  "受入 (2026-11-05T01:00) より後に作られた run を並べる。"
  [s & rs]
  (write-json (str (:d s) "/run.json")
              (for [[id conclusion] rs]
                {:databaseId id :conclusion conclusion :status "completed" :event "schedule" :headBranch "main"
                 :createdAt (format "2026-11-%02dT00:00:00Z" (+ 5 id)) :headSha "abc" :url (str "https://example.test/run/" id)})))
(deftest latest-success-after-accept-decides-residual
  (testing "受入後の成功した run 2 件を同じ tick で読んだら、新しい run の比較で residual を決め、先の残りは履歴に残す"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (accept s "BOXP-2"))))
      (run-result! s 3 {:status "changed" :added ["arch:app:a"] :removed [] :new_categories [] :fingerprint (sha 3)})
      (run-result! s 4 {:status "no-change" :added [] :removed [] :new_categories []})
      (runs-days! s [3 "success"] [4 "success"])
      (tick s)
      (is (= [] (residual-of s "BOXP-2")))
      (is (= [["+arch:app:a"]] (mapv :residual (:history (edn/read-string (slurp (str (:root s) "/verified/BOXP-2-ci.edn"))))))))))
(deftest failure-before-recovery-is-not-residual
  (testing "CI 失敗の票の受入後、同じ失敗と復旧した成功を同じ tick で読んでも、成功した比較に失敗を混ぜない"
    (let [s (sandbox)]
      (tick s)
      (run-result! s 2 {:status "anomaly" :reason "bad"})
      (runs-days! s [2 "failure"]) (tick s)
      (is (= #{"!ci:failure:anomaly"} (open-claims s "BOXP-2")))
      (is (zero? (:exit (accept s "BOXP-2"))))
      (run-result! s 3 {:status "anomaly" :reason "bad"})
      (run-result! s 4 {:status "no-change" :added [] :removed [] :new_categories []})
      (runs-days! s [3 "failure"] [4 "success"])
      (tick s)
      (is (= [] (residual-of s "BOXP-2"))))))
(deftest cap-restarts-after-the-diff-clears
  (testing "受入せずに 2 票を閉じて止まった後、差分の無い比較を挟めば、再発した回は新しい票になる (README の復旧)"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s) (close! s "BOXP-2")
      (iac! s 3 ["arch:app:a"]) (tick s) (close! s "BOXP-3")
      (iac! s 4 ["arch:app:a"]) (tick s)
      (is (= "suppressed" (:last-result (state s))))
      (is (= 2 (count (creates s))))
      (iac! s 5 []) (tick s)
      (iac! s 6 ["arch:app:a"]) (tick s)
      (is (= "filed" (:last-result (state s))))
      (is (= 3 (count (creates s))))
      (testing "再発後も未解消の 2 票が閉じれば止まる"
        (close! s (first-open s))
        (iac! s 7 ["arch:app:a"]) (tick s)
        (is (= 4 (count (creates s))))
        (close! s (first-open s))
        (iac! s 8 ["arch:app:a"]) (tick s)
        (is (= 4 (count (creates s))))
        (is (= "suppressed" (:last-result (state s))))))))
(deftest legacy-migration-judges-ci-stale-at-the-last-tick
  (testing "前回の tick では欠測の閾値内で、移行の tick で初めて超えた欠測は旧票の担当に入れず、新しい票にする"
    (let [s (sandbox)]
      (spit (str (:vault s) "/Tickets/BOXP-7.md") "---\nstatus: waiting\n---\nold notes\n")
      (spit (str (:root s) "/state.edn")
            (pr-str {:schema 1 :started-at "2026-11-01T00:00:00Z" :last-tick-at "2026-11-04T23:00:00Z"
                     :active {:ticket "BOXP-7" :key "legacy"}
                     :live {:attempted-at "2026-11-05T00:30:00Z" :last-success-at "2026-11-05T00:30:00Z" :failures 0}
                     :ci {:seen-run-ids [1] :scan-floor 2 :run-id 1 :input-run-id 1 :last-success-at "2026-11-03T12:00:00Z"
                          :result {:status "changed" :added ["arch:app:x"] :removed [] :new_categories [] :fingerprint (sha 1)}}}))
      (tick s)
      (is (= #{"+arch:app:x"} (open-claims s "BOXP-7")))
      (is (= 1 (count (creates s))))
      (is (= #{"!ci-stale"} (open-claims s (first (remove #{"BOXP-7"} (open-ids s)))))))))
(deftest promote-refuses-when-another-ticket-deployed
  (testing "A deploy → B deploy → A promote: 配信中が B の版なら A は正本を書かずに止まる"
    (let [s (publish-sandbox) lineage "/Projects/lolice-infrastructure-lineage/"]
      (run (:penv s) "bb" publish "build" "BOXP-9") (mark-deployed! s)
      (spit (str (:d s) "/served-switch-after") "0")
      (let [r (run (:penv s) "bb" publish "promote" "BOXP-9")]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "no longer serves this build before promote")))
      (is (= "old" (slurp (str (:vault s) lineage "lolice-lineage.html"))))))
  (testing "サムネイルだけが別の票の版でも止まる"
    (let [s (publish-sandbox) lineage "/Projects/lolice-infrastructure-lineage/"]
      (run (:penv s) "bb" publish "build" "BOXP-9") (mark-deployed! s)
      (fs/copy (str (:d s) "/served-thumb-other") (str (:d s) "/served-thumb") {:replace-existing true})
      (let [r (run (:penv s) "bb" publish "promote" "BOXP-9")]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "thumbnail")))
      (is (= "old" (slurp (str (:vault s) lineage "lolice-lineage.html"))))))
  (testing "正本を書いている間に別の票が配備したら、配信済みの記録と候補へ進まない"
    (let [s (publish-sandbox)]
      (run (:penv s) "bb" publish "build" "BOXP-9") (mark-deployed! s)
      (spit (str (:d s) "/served-switch-after") "3")
      (let [r (run (:penv s) "bb" publish "promote" "BOXP-9")]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "after writing the vault")))
      (is (not (fs/exists? (str (:root s) "/live-candidate-BOXP-9.json")))))))
;; ── codex review 7 回目の P1 (BOXP-948)。期待値は仕様 (spec.md の決まり) から書く。
(deftest accept-retry-does-not-rewind-baseline
  (testing "票 A が +x を基準に書いて止まっても、次の回の票 B は A の完了まで -x を受け入れられず、A の再試行は B の結果を巻き戻さない"
    (let [s (sandbox)
          at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))
          live! (fn [xs] (write-json (str (:d s) "/live.json") {:namespaces (into (mapv #(str "ns" %) (range 60)) xs)}))
          base (fn [] (set (:facts (read-json (str (:root s) "/live-baseline.json")))))]
      (run (at 0) "bb" refresh "tick")
      (live! ["x"]) (run (at 21) "bb" refresh "tick")
      (is (= #{"+live:ns:x"} (open-claims s "BOXP-2")))
      (run (at 21) "bb" refresh "live-candidate" "--ticket" "BOXP-2" (str (:d s) "/live.json"))
      (is (not (zero? (:exit (run (assoc (at 21) "INFRA_DIAGRAM_REFRESH_TEST_STOP_AFTER" "baseline") "bb" refresh "accept" "--ticket" "BOXP-2")))))
      (is ((base) "live:ns:x"))
      (live! []) (run (at 42) "bb" refresh "tick")
      (is ((open-claims s "BOXP-3") "-live:ns:x") "42 時間後なので ci-stale も同じ票に入る")
      (let [r (run (at 42) "bb" refresh "live-candidate" "--ticket" "BOXP-3" (str (:d s) "/live.json"))]
        (is (not (zero? (:exit r)))) (is (str/includes? (:err r) "waiting for BOXP-2")))
      (let [r (run (at 42) "bb" refresh "accept" "--ticket" "BOXP-3")]
        (is (not (zero? (:exit r)))) (is (str/includes? (:err r) "waiting for BOXP-2")))
      (is ((base) "live:ns:x") "B は基準を変えていない")
      (let [r (run (at 43) "bb" refresh "accept" "--ticket" "BOXP-2")] (is (zero? (:exit r)) (:err r)))
      (is (accepted? s "BOXP-2"))
      (is ((base) "live:ns:x") "A の再試行は A の候補のとおり")
      (testing "A を閉じて確認が済めば B の番になり、B の -x が基準に入る"
        (close! s "BOXP-2")
        (run (at 44) "bb" refresh "tick")
        (is (= "BOXP-3" (:turn (status-json s))))
        (let [r (run (at 44) "bb" refresh "live-candidate" "--ticket" "BOXP-3" (str (:d s) "/live.json"))] (is (zero? (:exit r)) (:err r)))
        (let [r (run (at 44) "bb" refresh "accept" "--ticket" "BOXP-3")] (is (zero? (:exit r)) (:err r)))
        (is (not ((base) "live:ns:x")))))))
(deftest older-success-read-after-newer-failure-verifies
  (testing "受入後に作られた run 3 の成功を、先に完了した run 4 の失敗の後で読んでも、run 3 の比較で確認する"
    (let [s (sandbox)
          run! (fn [id st concl] {:databaseId id :conclusion concl :status st :event "schedule" :headBranch "main"
                                  :createdAt (format "2026-11-%02dT00:00:00Z" (+ 5 id)) :headSha "abc" :url (str "https://example.test/run/" id)})]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (accept s "BOXP-2"))))
      (run-result! s 4 {:status "anomaly" :reason "bad"})
      (write-json (str (:d s) "/run.json") [(run! 4 "completed" "failure") (run! 3 "in_progress" "")])
      (tick s)
      (is (= "unchecked" (residual-of s "BOXP-2")))
      (run-result! s 3 {:status "no-change" :added [] :removed [] :new_categories []})
      (write-json (str (:d s) "/run.json") [(run! 4 "completed" "failure") (run! 3 "completed" "success")])
      (tick s)
      (is (= [] (residual-of s "BOXP-2"))))))
(deftest cleared-and-recurred-in-one-tick
  (testing "起票停止の後、差分の無い run と再発した run を同じ tick で読んでも、再発した回は新しい票になる"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s) (close! s "BOXP-2")
      (iac! s 3 ["arch:app:a"]) (tick s) (close! s "BOXP-3")
      (iac! s 4 ["arch:app:a"]) (tick s)
      (is (= "suppressed" (:last-result (state s))))
      (run-result! s 5 {:status "no-change" :added [] :removed [] :new_categories []})
      (run-result! s 6 {:status "changed" :added ["arch:app:a"] :removed [] :new_categories [] :fingerprint (sha 6)})
      (runs-days! s [5 "success"] [6 "success"])
      (tick s)
      (is (= "filed" (:last-result (state s))))
      (is (= 3 (count (creates s)))))))
(deftest deploy-ignores-promoting-mark-of-old-stage
  (testing "promote が印を書いて止まった後、別の票が正本を更新したら、deploy は印があっても古い staging で配備しない"
    (let [s (publish-sandbox) lineage "/Projects/lolice-infrastructure-lineage/" f (str (:st s) "/manifest.edn")]
      (run (:penv s) "bb" publish "build" "BOXP-9") (mark-deployed! s)
      (spit f (pr-str (assoc-in (edn/read-string (slurp f)) [:promoting "lineage"] true)))
      (spit (str (:vault s) lineage "data/a.edn") "published by another ticket")
      (let [r (run (:penv s) "bb" publish "deploy" "BOXP-9")]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "changed since stage")))
      (is (= "published by another ticket" (slurp (str (:vault s) lineage "data/a.edn")))))))
(deftest unchanged-diagram-does-not-break-vault-check
  (testing "片方の図が stage 時と同じ (base と build のダイジェストが同じ) でも、正本の確認は通る"
    (let [s (publish-sandbox) [project html] (diagram-dirs "lineage")
          v (str (:vault s) "/Projects/" project) src (str (:st s) "/Projects/" project)]
      (run (:penv s) "bb" publish "build" "BOXP-9") (mark-deployed! s)
      (doseq [sub ["data" "src" "tools"]] (fs/delete-tree (str v "/" sub)) (fs/copy-tree (str src "/" sub) (str v "/" sub)))
      (fs/copy (str src "/" html) (str v "/" html) {:replace-existing true})
      (rebase! s)
      (let [r (run (:penv s) "bb" publish "promote" "BOXP-9")]
        (is (zero? (:exit r)) (:err r))
        (is (not (str/includes? (:err r) "Duplicate key")))))))
;; ── codex review 8 回目の P1 (BOXP-948)。期待値は仕様 (spec.md の決まり) から書く。
(deftest retry-after-done-does-not-refile-the-same-round
  (testing "起票直後に tick が止まり、再試行の前に票が未受入のまま done になっても、同じ回の票をもう一枚作らない"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"])
      (is (not (zero? (:exit (run (assoc (:env s) "INFRA_DIAGRAM_REFRESH_TEST_STOP_AFTER" "create") "bb" refresh "tick")))))
      (is (= 1 (count (creates s))))
      (close! s "BOXP-2")
      (tick s)
      (is (= 1 (count (creates s))) "同じ回の再試行")
      (testing "保存できた次の回で同じ差分が残っていれば、新しい票になる"
        (iac! s 3 ["arch:app:a"]) (tick s)
        (is (= 2 (count (creates s))))
        (is (= #{"+arch:app:a"} (open-claims s (first-open s))))))))
(deftest residual-follows-the-latest-comparison
  (testing "受入後の最初の比較で残っても、反映をやり直した後の比較が無差分なら residual は空になる"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (accept s "BOXP-2"))))
      (run-result! s 3 {:status "changed" :added ["arch:app:a"] :removed [] :new_categories [] :fingerprint (sha 3)})
      (runs-days! s [3 "success"]) (tick s)
      (is (= ["+arch:app:a"] (residual-of s "BOXP-2")))
      (run-result! s 4 {:status "no-change" :added [] :removed [] :new_categories []})
      (runs-days! s [4 "success"]) (tick s)
      (is (= [] (residual-of s "BOXP-2")))
      (is (= [["+arch:app:a"]] (mapv :residual (:history (edn/read-string (slurp (str (:root s) "/verified/BOXP-2-ci.edn"))))))
          "前の比較の残りは履歴に残す")))
  (testing "後から完了した古い run の比較で、新しい run の確認を戻さない"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (accept s "BOXP-2"))))
      (run-result! s 4 {:status "no-change" :added [] :removed [] :new_categories []})
      (runs-days! s [4 "success"]) (tick s)
      (is (= [] (residual-of s "BOXP-2")))
      (run-result! s 3 {:status "changed" :added ["arch:app:a"] :removed [] :new_categories [] :fingerprint (sha 3)})
      (runs-days! s [3 "success"] [4 "success"]) (tick s)
      (is (= [] (residual-of s "BOXP-2"))))))
(deftest done-ticket-cannot-write-baselines
  (testing "未受入で done にした票 A の担当が票 B に移った後、A の iac-baseline と live-candidate を拒否する"
    (let [s (sandbox) facts (str (:d s) "/facts.json") base (str (:d s) "/base.json") out (str (:d s) "/out.json")]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (close! s "BOXP-2")
      (iac! s 3 ["arch:app:a"]) (tick s)
      (is (= #{"+arch:app:a"} (open-claims s "BOXP-3")))
      (write-json facts {:schema 1 :facts ["arch:app:a" "arch:app:keep"]})
      (write-json base {:schema 1 :facts ["arch:app:keep"]})
      (let [r (run (loose-rules s) "bb" refresh "iac-baseline" "--ticket" "BOXP-2" "--facts" facts "--baseline" base "--out" out)]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "done or missing")))
      (is (not (fs/exists? out)))
      (is (not (zero? (:exit (run (:env s) "bb" refresh "live-candidate" "--ticket" "BOXP-2" (str (:d s) "/live.json"))))))
      (is (not (fs/exists? (str (:root s) "/live-candidate-BOXP-2.json"))))
      (testing "今の担当の票 B は作れる"
        (let [r (run (loose-rules s) "bb" refresh "iac-baseline" "--ticket" "BOXP-3" "--facts" facts "--baseline" base "--out" out)]
          (is (zero? (:exit r)) (:err r)))
        (is (= ["arch:app:a" "arch:app:keep"] (:facts (read-json out))))))))
(deftest publish-lock-serializes-tickets
  (testing "別の票が publish.lock を持っている間は、deploy も promote も照合の前に止まり、正本を書かない"
    (let [s (publish-sandbox) lineage "/Projects/lolice-infrastructure-lineage/"
          lock (str (:d s) "/cache/publish.lock") ready (str (:d s) "/locked")]
      (run (:penv s) "bb" publish "build" "BOXP-9") (mark-deployed! s)
      (let [holder (p/process ["bb" "-e" (str "(let [ch (java.nio.channels.FileChannel/open (babashka.fs/path " (pr-str lock) ") (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))] (.tryLock ch) (spit " (pr-str ready) " \"\") (Thread/sleep 60000))")])]
        (try
          (loop [n 0] (when (and (< n 200) (not (fs/exists? ready))) (Thread/sleep 100) (recur (inc n))))
          (doseq [cmd ["deploy" "promote"]]
            (let [r (run (:penv s) "bb" publish cmd "BOXP-9")]
              (is (not (zero? (:exit r))) cmd)
              (is (str/includes? (:err r) "publish.lock is held") cmd)))
          (is (= "old" (slurp (str (:vault s) lineage "lolice-lineage.html"))))
          (finally (p/destroy-tree holder) @holder)))
      (testing "持ち主のプロセスが終わればロックは外れ、残ったファイルは配備を止めない"
        (is (fs/exists? lock))
        (let [r (run (:penv s) "bb" publish "promote" "BOXP-9")] (is (zero? (:exit r)) (:err r)))
        (is (= "new" (slurp (str (:vault s) lineage "lolice-lineage.html"))))))))
;; ── 公開と基準更新の直列化 (BOXP-948 CD-02 本人選択①)。期待値は仕様 (spec.md の決まり 14〜17) から書く。
(defn infra-ticket!
  "担当を持つ定期更新の票を vault に置く (publish-sandbox 用)。"
  [s id items]
  (let [k (sha items)]
    (fs/create-dirs (str (:root s) "/claims"))
    (spit (str (:root s) "/claims/" k ".edn") (pr-str {:key k :claims items}))
    (spit (str (:vault s) "/Tickets/" id ".md") (str "---\nstatus: ready\n---\ninfra-diagram-refresh-key: " k "\n"))))
(deftest one-ticket-publishes-at-a-time
  (testing "担当を持つ票のうち番号が最も小さい票だけが live-candidate、iac-baseline、accept を行い、後の票は待つ"
    (let [s (sandbox) facts (str (:d s) "/facts.json") base (str (:d s) "/base.json") out (str (:d s) "/out.json")]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (iac! s 3 ["arch:app:a" "arch:app:b"]) (tick s)
      (is (= "BOXP-2" (:turn (status-json s))))
      (write-json facts {:schema 1 :facts ["arch:app:a" "arch:app:b" "arch:app:keep"]})
      (write-json base {:schema 1 :facts ["arch:app:keep"]})
      (doseq [r [(run (loose-rules s) "bb" refresh "iac-baseline" "--ticket" "BOXP-3" "--facts" facts "--baseline" base "--out" out)
                 (run (:env s) "bb" refresh "live-candidate" "--ticket" "BOXP-3" (str (:d s) "/live.json"))
                 (accept s "BOXP-3")
                 (run (:env s) "bb" refresh "require-turn" "--ticket" "BOXP-3")]]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "waiting for BOXP-2")))
      (is (not (fs/exists? out)))
      (is (not (accepted? s "BOXP-3")))
      (testing "先行票が受け入れて done になっても、受入後の確認が済むまでは番を持つ"
        (is (zero? (:exit (accept s "BOXP-2"))))
        (close! s "BOXP-2")
        (is (= "BOXP-2" (:turn (status-json s))))
        (is (not (zero? (:exit (accept s "BOXP-3")))))
        (iac! s 4 ["arch:app:b"]) (tick s)
        (is (= [] (:residual (edn/read-string (slurp (str (:root s) "/verified/BOXP-2-ci.edn"))))))
        (is (nil? (residual-of s "BOXP-2")) "確認が済んだ done の票は担当を手放す")
        (is (= "BOXP-3" (:turn (status-json s))))
        (is (zero? (:exit (run (:env s) "bb" refresh "require-turn" "--ticket" "BOXP-3"))))
        (is (zero? (:exit (accept s "BOXP-3")))))
      (testing "新しい回は順番を待たずに別 ID の票として起票される"
        (is (= 2 (count (creates s))))))))
(deftest later-ticket-cannot-overwrite-published-content
  (testing "先行票が担当を持つ間、後の票は stage も deploy も promote もできず、公開済みの正本を古い staging で上書きしない"
    (let [s (publish-sandbox) lineage "/Projects/lolice-infrastructure-lineage/"]
      (run (:penv s) "bb" publish "build" "BOXP-9") (mark-deployed! s)
      (infra-ticket! s "BOXP-8" ["+arch:app:a"])
      (doseq [cmd ["stage" "deploy" "promote"]]
        (let [r (run (:penv s) "bb" publish cmd "BOXP-9")]
          (is (not (zero? (:exit r))) cmd)
          (is (str/includes? (:err r) "waiting for BOXP-8") cmd)))
      (is (= "old" (slurp (str (:vault s) lineage "lolice-lineage.html"))))
      (is (fs/exists? (str (:st s) "/manifest.edn")) "待たされた stage は staging を消さない")
      (testing "先行票が正本を更新して done になった後、古い staging の deploy は正本の照合で止まる"
        (spit (str (:vault s) lineage "data/a.edn") "published by BOXP-8")
        (close! s "BOXP-8")
        (let [r (run (:penv s) "bb" publish "deploy" "BOXP-9")]
          (is (not (zero? (:exit r))))
          (is (str/includes? (:err r) "changed since stage")))
        (is (= "published by BOXP-8" (slurp (str (:vault s) lineage "data/a.edn")))))
      (testing "done の票は promote を再開できない (途中の印が残っていても)"
        (let [f (str (:st s) "/manifest.edn")]
          (spit (str (:vault s) "/Tickets/BOXP-9.md") "---\nstatus: done\n---\n")
          (spit f (pr-str (assoc-in (edn/read-string (slurp f)) [:promoting "lineage"] true)))
          (let [r (run (:penv s) "bb" publish "promote" "BOXP-9")]
            (is (not (zero? (:exit r))))
            (is (str/includes? (:err r) "done or missing"))))
        (is (= "published by BOXP-8" (slurp (str (:vault s) lineage "data/a.edn"))))))))
(deftest publish-lock-does-not-depend-on-the-cache
  (testing "作業領域 (INFRA_DIAGRAM_REFRESH_CACHE) が違っても、同じ vault なら同じロックを使う"
    (let [lock (fn [env] (str/trim (:out (run env "bb" "-e" (str "(load-file " (pr-str publish) ") (println (publish-lock-path))")))))
          a (lock {"CODEX_TASK_BOARD_VAULT" "/tmp/v1" "INFRA_DIAGRAM_REFRESH_CACHE" "/tmp/c1"})]
      (is (= a (lock {"CODEX_TASK_BOARD_VAULT" "/tmp/v1" "INFRA_DIAGRAM_REFRESH_CACHE" "/tmp/c2"})))
      (is (not (str/includes? a "/tmp/c1")))
      (is (not= a (lock {"CODEX_TASK_BOARD_VAULT" "/tmp/v2" "INFRA_DIAGRAM_REFRESH_CACHE" "/tmp/c1"}))))))
(deftest accept-again-with-a-corrected-candidate
  (testing "最初の候補に担当の追加が無くても、done の前なら正しい候補で受け入れ直し、基準と確認を作り直せる"
    (let [s (sandbox)
          at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))
          live! (fn [xs] (write-json (str (:d s) "/live.json") {:namespaces (into (mapv #(str "ns" %) (range 60)) xs)}))
          base (fn [] (set (:facts (read-json (str (:root s) "/live-baseline.json")))))]
      (run (at 0) "bb" refresh "tick")
      (live! ["x"]) (run (at 21) "bb" refresh "tick")
      (is (= #{"+live:ns:x"} (open-claims s "BOXP-2")))
      (live! [])
      (run (at 21) "bb" refresh "live-candidate" "--ticket" "BOXP-2" (str (:d s) "/live.json"))
      (is (zero? (:exit (run (at 21) "bb" refresh "accept" "--ticket" "BOXP-2"))))
      (is (not ((base) "live:ns:x")))
      (live! ["x"])
      (run (at 22) "bb" refresh "tick")
      (is (= ["+live:ns:x"] (residual-of s "BOXP-2")))
      (testing "候補を作り直さずに受け入れ直すと、理由を示して止まる"
        (let [r (run (at 22) "bb" refresh "accept" "--ticket" "BOXP-2")]
          (is (not (zero? (:exit r)))) (is (str/includes? (:err r) "make a new candidate"))))
      (run (at 22) "bb" refresh "live-candidate" "--ticket" "BOXP-2" (str (:d s) "/live.json"))
      (let [r (run (at 22) "bb" refresh "accept" "--ticket" "BOXP-2")] (is (zero? (:exit r)) (:err r)))
      (is ((base) "live:ns:x"))
      (is (= "unchecked" (residual-of s "BOXP-2")) "前の確認は受け入れ直しで無効")
      (run (at 23) "bb" refresh "tick")
      (is (= [] (residual-of s "BOXP-2"))))))
(deftest live-candidate-refuses-collect-anomaly
  (testing "live 候補にも定期比較と同じ収集異常の検査をし、欠けた収集結果で担当を基準から削除しない"
    (let [s (sandbox)
          at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))
          empty-snap (str (:d s) "/empty.json")]
      (run (at 0) "bb" refresh "tick")
      (write-json (str (:d s) "/live.json") {:namespaces (mapv #(str "ns" %) (range 59))})
      (run (at 21) "bb" refresh "tick")
      (is (= #{"-live:ns:ns59"} (open-claims s "BOXP-2")))
      (write-json empty-snap {})
      (let [r (run (at 21) "bb" refresh "live-candidate" "--ticket" "BOXP-2" empty-snap)]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "anomaly")))
      (is (not (fs/exists? (str (:root s) "/live-candidate-BOXP-2.json"))))
      (is (not (zero? (:exit (run (at 21) "bb" refresh "accept" "--ticket" "BOXP-2")))))
      (is (= 60 (count (:facts (read-json (str (:root s) "/live-baseline.json")))))))))
(deftest older-success-after-newer-failure-updates-the-comparison
  (testing "失敗した run 4 の後に完了した run 3 が無差分なら、比較結果は run 3 になり、解消済みの差分を再起票しない"
    (let [s (sandbox)
          run! (fn [id st concl] {:databaseId id :conclusion concl :status st :event "schedule" :headBranch "main"
                                  :createdAt (format "2026-11-%02dT00:00:00Z" (+ 5 id)) :headSha "abc" :url (str "https://example.test/run/" id)})]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (accept s "BOXP-2"))))
      (run-result! s 4 {:status "anomaly" :reason "bad"})
      (write-json (str (:d s) "/run.json") [(run! 4 "completed" "failure") (run! 3 "in_progress" "")])
      (tick s)
      (run-result! s 3 {:status "no-change" :added [] :removed [] :new_categories []})
      (write-json (str (:d s) "/run.json") [(run! 4 "completed" "failure") (run! 3 "completed" "success")])
      (tick s)
      (is (= [] (residual-of s "BOXP-2")))
      (is (= "no-change" (get-in (state s) [:ci :result :status])))
      (is (= 3 (get-in (state s) [:ci :result-run-id])))
      (close! s "BOXP-2")
      (let [n (count (creates s))]
        (write-json (str (:d s) "/live.json") {:namespaces (conj (mapv #(str "ns" %) (range 60)) "new")})
        (run (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" "2026-11-30T00:00:00Z") "bb" refresh "tick")
        (let [new-id (last (open-ids s))]
          (is (= (inc n) (count (creates s))))
          (is (not (contains? (open-claims s new-id) "+arch:app:a")) "解消済みの IaC 差分を再起票しない"))))))
;; ── BOXP-1106: 週 1 回 (仕様: vault Projects/infra-diagram-refresh/spec.md の「頻度」)
;; 期待値は仕様の例の表から書く。既定値を試すため、日次の上書きを外した sandbox を使う。
(defn weekly-sandbox []
  (let [s (sandbox)] (update s :env dissoc "INFRA_DIAGRAM_REFRESH_LIVE_FALLBACK_HOURS" "INFRA_DIAGRAM_REFRESH_CI_STALE_HOURS")))
(defn dispatch-run! [s id]
  (write-json (str (:d s) "/run.json") [{:databaseId id :conclusion "success" :status "completed" :event "workflow_dispatch" :headBranch "main"
                                         :createdAt (format "2026-11-%02dT00:00:00Z" (+ 5 id)) :headSha "abc" :url (str "https://example.test/run/" id)}])
  (result! s {:status "no-change" :added [] :removed [] :new_categories [] :fingerprint (sha [[] []])}))
(deftest weekly-schedule-in-workflow
  (let [y (slurp (str repo "/.github/workflows/schedule-infra-diagram-refresh.yml"))]
    (is (re-find #"(?m)^\s*- cron: '17 18 \* \* 0'" y) "月曜 03:17 JST (UTC 日曜 18:17) の週 1 回")
    (is (not (re-find #"(?m)^\s*- cron: '17 18 \* \* \*'" y)) "日次の起点が残っていない")))
(deftest weekly-live-follows-scheduled-run
  (let [s (weekly-sandbox)
        at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))
        live! (fn [xs] (write-json (str (:d s) "/live.json") {:namespaces (into (mapv #(str "ns" %) (range 60)) xs)}))
        attempted #(get-in (state s) [:live :attempted-at])]
    (run (at 0) "bb" refresh "tick")
    (is (empty? (creates s)))
    (testing "定期 run を読んだ tick で live も集め、IaC と live の差分を 1 票にする"
      (live! ["x"]) (iac! s 2 ["arch:app:a"])
      (run (at 1) "bb" refresh "tick")
      (is (= 1 (count (creates s))))
      (is (= #{"+arch:app:a" "+live:ns:x"} (open-claims s (first (open-ids s))))))
    (testing "21 時間後の tick は live を集めず、票を増やさない"
      (live! ["x" "y"])
      (let [before (attempted)]
        (run (at 22) "bb" refresh "tick")
        (is (= before (attempted)))
        (is (= 1 (count (creates s))))))
    (testing "手動 run (dispatch) を読んだだけでは live を集めない"
      (dispatch-run! s 3)
      (let [before (attempted)]
        (run (at 30) "bb" refresh "tick")
        (is (= before (attempted)))
        (is (= 1 (count (creates s))))))
    (testing "定期 run が来ず前回の live から 192 時間たてば live を集める。CI 欠測にはまだしない"
      (run (at 193) "bb" refresh "tick")
      (is (= 2 (count (creates s))))
      (is (= #{"+live:ns:y"} (open-claims s (last (open-ids s))))))
    (testing "最後の CI 成功 (run 3、2026-11-08T00:00Z) から 199 時間では欠測にせず、209 時間で欠測の票を作る"
      (run (at 270) "bb" refresh "tick")
      (is (= 2 (count (creates s))))
      (run (at 280) "bb" refresh "tick")
      (is (= 3 (count (creates s))))
      (is (= #{"!ci-stale"} (open-claims s (last (open-ids s))))))))
(deftest weekly-ci-stale-not-at-42-hours
  (let [s (weekly-sandbox)
        at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))]
    (run (at 0) "bb" refresh "tick")
    (run (at 42) "bb" refresh "tick")
    (is (empty? (creates s)) "最後の CI 成功から 43 時間は週次では欠測ではない")))
(deftest weekly-api-error-does-not-carry-scheduled-read
  (let [s (weekly-sandbox)
        at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))
        live! (fn [xs] (write-json (str (:d s) "/live.json") {:namespaces (into (mapv #(str "ns" %) (range 60)) xs)}))]
    (run (at 0) "bb" refresh "tick")
    (iac! s 2 []) (run (at 1) "bb" refresh "tick")
    (let [before (get-in (state s) [:live :attempted-at])]
      (testing "前の tick で定期 run を読んでいても、run 一覧の取得に失敗した tick では live を集めない"
        (spit (str (:d s) "/run.json") "not json") (live! ["x"])
        (run (at 2) "bb" refresh "tick")
        (is (= before (get-in (state s) [:live :attempted-at])))
        (is (empty? (creates s)))))))
;; ── BOXP-1106 TD-03: 定期の回だけが差分を起票する (仕様: vault Projects/infra-diagram-refresh/spec.md の「頻度」5-8 と例の表)
(defn weekly-at [s h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))
(defn weekly-live! [s xs] (write-json (str (:d s) "/live.json") {:namespaces (into (mapv #(str "ns" %) (range 60)) xs)}))
(defn manual-iac! [s id added]
  (write-json (str (:d s) "/run.json") [{:databaseId id :conclusion "success" :status "completed" :event "workflow_dispatch" :headBranch "main"
                                         :createdAt (format "2026-11-%02dT00:00:00Z" (+ 5 id)) :headSha "abc" :url (str "https://example.test/run/" id)}])
  (result! s {:status (if (seq added) "changed" "no-change") :added (vec added) :removed [] :new_categories [] :fingerprint (sha [added []])}))
(deftest weekly-forced-live-after-accept-does-not-file
  (let [s (weekly-sandbox) at (partial weekly-at s)]
    (run (at 0) "bb" refresh "tick")
    (weekly-live! s ["x"]) (iac! s 2 [])
    (run (at 1) "bb" refresh "tick")
    (is (= #{"+live:ns:x"} (open-claims s "BOXP-2")))
    (run (at 2) "bb" refresh "live-candidate" "--ticket" "BOXP-2" (str (:d s) "/live.json"))
    (let [r (run (at 2) "bb" refresh "accept" "--ticket" "BOXP-2")] (is (zero? (:exit r)) (:err r)))
    (testing "受入後の強制比較で確認を記録し、別の live 差分は起票しない"
      (weekly-live! s ["x" "z"])
      (run (at 3) "bb" refresh "tick")
      (is (= [] (residual-of s "BOXP-2")))
      (is (= 1 (count (creates s)))))
    (testing "次の定期 run を読んだ tick で IaC と live の差分を 1 票にする"
      (iac! s 9 ["arch:app:b"])
      (run (at 168) "bb" refresh "tick")
      (is (= 2 (count (creates s))))
      (is (= #{"+arch:app:b" "+live:ns:z"} (open-claims s (last (open-ids s))))))))
(deftest weekly-manual-run-diff-waits-for-round
  (let [s (weekly-sandbox) at (partial weekly-at s)]
    (run (at 0) "bb" refresh "tick")
    (testing "週の途中の手動 run の IaC 差分は起票しない"
      (manual-iac! s 3 ["arch:app:c"])
      (run (at 30) "bb" refresh "tick")
      (is (empty? (creates s))))
    (testing "回の外の CI の失敗は異常の項目だけで起票し、手動 run の差分は入れない"
      (write-json (str (:d s) "/run.json") [{:databaseId 4 :conclusion "failure" :status "completed" :event "workflow_dispatch" :headBranch "main"
                                             :createdAt "2026-11-09T00:00:00Z" :headSha "abc" :url "https://example.test/run/4"}])
      (run (at 40) "bb" refresh "tick")
      (is (= 1 (count (creates s))))
      (let [c (open-claims s (last (open-ids s)))]
        (is (seq c))
        (is (every? #(str/starts-with? % "!") c))
        (is (not (contains? c "+arch:app:c")))))
    (testing "次の定期の回で、その回の live 差分と一緒に 1 票"
      (weekly-live! s ["v"]) (iac! s 9 ["arch:app:c"])
      (run (at 168) "bb" refresh "tick")
      (is (= 2 (count (creates s))))
      (is (= #{"+arch:app:c" "+live:ns:v"} (open-claims s (last (open-ids s))))))))
(deftest weekly-round-waits-for-live-retry
  (testing "定期 run を読んだ tick で live が 1 回失敗し、次の tick で成功すれば 1 票"
    (let [s (weekly-sandbox) at (partial weekly-at s)]
      (run (at 0) "bb" refresh "tick")
      (iac! s 2 ["arch:app:d"]) (weekly-live! s ["w"]) (spit (str (:d s) "/fail") "")
      (run (at 1) "bb" refresh "tick")
      (is (empty? (creates s)))
      (fs/delete (str (:d s) "/fail"))
      (run (at 2) "bb" refresh "tick")
      (is (= 1 (count (creates s))))
      (is (= #{"+arch:app:d" "+live:ns:w"} (open-claims s (first (open-ids s)))))))
  (testing "3 回続けて失敗すれば、3 回目の tick で IaC と live の異常を 1 票"
    (let [s (weekly-sandbox) at (partial weekly-at s)]
      (run (at 0) "bb" refresh "tick")
      (iac! s 2 ["arch:app:d"]) (spit (str (:d s) "/fail") "")
      (run (at 1) "bb" refresh "tick")
      (run (at 2) "bb" refresh "tick")
      (is (empty? (creates s)))
      (run (at 3) "bb" refresh "tick")
      (is (= 1 (count (creates s))))
      (is (= #{"+arch:app:d" "!live"} (open-claims s (first (open-ids s))))))))
(deftest weekly-fallback-waits-for-pending-scheduled-run
  (let [pending (fn [s status]
                  (write-json (str (:d s) "/run.json")
                              [{:databaseId 1 :conclusion "success" :status "completed" :event "schedule" :headBranch "main" :createdAt "2026-11-05T00:00:00Z" :headSha "abc" :url "https://example.test/run/1"}
                               {:databaseId 2 :conclusion (if (= status "completed") "success" "") :status status :event "schedule" :headBranch "main" :createdAt "2026-11-13T00:00:00Z" :headSha "abc" :url "https://example.test/run/2"}]))]
    (testing "193 時間で定期 run が in_progress なら待ち、完了した tick で live も集めて 1 票"
      (let [s (weekly-sandbox) at (partial weekly-at s)]
        (run (at 0) "bb" refresh "tick")
        (let [before (get-in (state s) [:live :attempted-at])]
          (weekly-live! s ["x"]) (pending s "in_progress")
          (run (at 193) "bb" refresh "tick")
          (is (= before (get-in (state s) [:live :attempted-at])))
          (is (empty? (creates s))))
        (pending s "completed") (result! s {:status "changed" :added ["arch:app:e"] :removed [] :new_categories [] :fingerprint (sha [["arch:app:e"] []])})
        (run (at 194) "bb" refresh "tick")
        (is (= 1 (count (creates s))))
        (is (= #{"+arch:app:e" "+live:ns:x"} (open-claims s (first (open-ids s)))))))
    (testing "217 時間でまだ in_progress なら待たずに live を集める"
      (let [s (weekly-sandbox) at (partial weekly-at s)]
        (run (at 0) "bb" refresh "tick")
        (weekly-live! s ["x"]) (pending s "in_progress")
        (run (at 217) "bb" refresh "tick")
        (is (= 1 (count (creates s))))
        ;; 217 時間は CI 欠測 (204 時間) も超えるので、同じ回の票に入る
        (is (contains? (open-claims s (first (open-ids s))) "+live:ns:x"))))))
(deftest weekly-invalid-threshold-stops-tick
  (let [s (weekly-sandbox) at (partial weekly-at s)]
    (run (at 0) "bb" refresh "tick")
    (let [before (slurp (str (:root s) "/state.edn"))]
      (doseq [k ["INFRA_DIAGRAM_REFRESH_LIVE_FALLBACK_HOURS" "INFRA_DIAGRAM_REFRESH_CI_STALE_HOURS"]
              v ["" "abc" "NaN" "Infinity" "0" "-1" "1d"]]
        (let [r (run (assoc (at 300) k v) "bb" refresh "tick")]
          (is (= 1 (:exit r)) (str k "=" (pr-str v)))
          (is (str/includes? (:err r) k) (str k "=" (pr-str v)))
          (is (= before (slurp (str (:root s) "/state.edn"))) (str k "=" (pr-str v)))))
      (is (empty? (creates s)))
      (testing "有限の正の 10 進数は受け付ける"
        (is (zero? (:exit (run (assoc (at 1) "INFRA_DIAGRAM_REFRESH_LIVE_FALLBACK_HOURS" "20.5") "bb" refresh "tick"))))))))
(deftest weekly-test-env-does-not-inherit-parent-thresholds
  (testing "親の環境に日次の値があっても、weekly-sandbox の子は既定値で動く"
    (let [s (weekly-sandbox)
          env (child-env (:env s) {"INFRA_DIAGRAM_REFRESH_LIVE_FALLBACK_HOURS" "20" "INFRA_DIAGRAM_REFRESH_CI_STALE_HOURS" "36"})]
      (is (not (contains? env "INFRA_DIAGRAM_REFRESH_LIVE_FALLBACK_HOURS")))
      (is (not (contains? env "INFRA_DIAGRAM_REFRESH_CI_STALE_HOURS"))))))
(let [{:keys [pass fail error]} (run-tests)]
 (println "Pass assertions:" pass) (when (pos? (+ fail error)) (System/exit 1)))
