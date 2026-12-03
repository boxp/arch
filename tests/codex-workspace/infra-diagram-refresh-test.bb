#!/usr/bin/env bb
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json]
         '[clojure.edn :as edn] '[clojure.string :as str] '[clojure.test :refer [deftest is testing run-tests]])
(def repo (str (fs/absolutize ".")))
(def refresh-dir (str repo "/docker/codex-workspace/infra-diagram-refresh"))
(def refresh (str refresh-dir "/refresh.bb"))
(def rules (str refresh-dir "/rules.edn"))
(defn write-json [p x] (spit (str p) (json/generate-string x)))
(defn read-json [p] (json/parse-string (slurp (str p)) true))
(defn run [env & args] @(p/process (vec args) {:out :string :err :string :extra-env env}))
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
    {:d d :vault vault :root root :env {"FAKE" d "CODEX_TASK_BOARD_VAULT" vault "INFRA_DIAGRAM_REFRESH_ROOT" root "INFRA_DIAGRAM_REFRESH_NOW" "2026-11-05T01:00:00Z" "INFRA_DIAGRAM_REFRESH_COLLECT_LIVE" (str d "/live") "TASK_BOARD_HELPER" (str d "/helper.bb") "PATH" (str bin ":" (System/getenv "PATH"))}}))
(def clock (atom 0))
(defn tick [s] (run (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (swap! clock inc)))) "bb" refresh "tick"))
(defn calls [s] (if (fs/exists? (str (:d s) "/calls")) (str/split-lines (slurp (str (:d s) "/calls"))) []))
(defn state [s] (edn/read-string (slurp (str (:root s) "/state.edn"))))
(defn result! [s x] (write-json (str (:d s) "/result.json") x))
(defn run-id! [s id conclusion] (write-json (str (:d s) "/run.json") [{:databaseId id :conclusion conclusion :status "completed" :event "schedule" :headBranch "main" :createdAt "2026-11-05T00:00:00Z" :headSha "abc" :url "https://example.test/run"}]))
(def changed {:status "changed" :added ["arch:app:example"] :removed [] :new_categories ["arch:app:example"] :fingerprint (apply str (repeat 64 "a"))})
(defn ticket [s id] (let [f (str (:vault s) "/Tickets/" id ".md")] (if (fs/exists? f) (slurp f) "")))
(defn close! [s id] (let [f (str (:vault s) "/Tickets/" id ".md")] (spit f (str/replace (slurp f) "status: ready" "status: done"))))
(defn open-ids [s] (vec (sort (map #(str/replace (str (fs/file-name %)) #"\.edn$" "") (fs/glob (str (:root s) "/open") "BOXP-*.edn")))))
(defn first-open [s] (first (open-ids s)))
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
    (is (= ["BOXP-3"] (open-ids s)))))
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
        (testing "この票の候補なら受け入れ、基準にどの票かを残す"
          (is (zero? (:exit (run (:env s) "bb" refresh "live-candidate" "--ticket" id (str (:d s) "/live.json")))))
          (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" id))))
          (let [b (read-json (str (:root s) "/live-baseline.json"))]
            (is (some #{"live:ns:added"} (:facts b)))
            (is (= id (:ticket b))))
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
        env (merge (:env s) {"INFRA_DIAGRAM_REFRESH_CACHE" cache "INFRA_DIAGRAM_REFRESH_RULES" r})]
    (spit r "{:exclude-fact-patterns [\"(?i)ooedo\"]}")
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
      (assoc s :st st :penv env))))
(defn mark-deployed!
  "実配備は gh が要るので、配備の確認が済んだ状態を manifest へ書く。"
  [{:keys [st]}]
  (let [f (str st "/manifest.edn") m (edn/read-string (slurp f))]
    (spit f (pr-str (assoc m :deployed (:built m) :verified true)))))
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
              (for [[id conclusion] rs]
                {:databaseId id :conclusion conclusion :status "completed" :event "workflow_dispatch" :headBranch "main"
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
(defn sha [x] (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (pr-str x) "UTF-8")))))
(defn iac! [s id added & [removed]]
  (write-json (str (:d s) "/run.json") [{:databaseId id :conclusion "success" :status "completed" :event "schedule" :headBranch "main"
                                         :createdAt (format "2026-11-%02dT00:00:00Z" (+ 5 id)) :headSha "abc" :url (str "https://example.test/run/" id)}])
  (result! s {:status (if (or (seq added) (seq removed)) "changed" "no-change") :added (vec added) :removed (vec (or removed []))
              :new_categories [] :fingerprint (sha [added removed])}))
(defn open-claims [s id] (:claims (edn/read-string (slurp (str (:root s) "/open/" id ".edn")))))
(defn creates [s] (filter #(str/starts-with? % "create Ready") (calls s)))
(defn accepted-claims [s id] (:claims (first (filter #(= id (:ticket %)) (:accepted (state s))))))
(defn loose-rules
  "件数の少ない fixture で iac-baseline を試すため、収集異常の閾値だけを緩めた rules を使う。"
  [s]
  (let [f (str (:d s) "/rules-loose.edn")]
    (spit f (pr-str (assoc (edn/read-string (slurp rules)) :min-iac-facts 1 :max-removed-ratio 1.0)))
    (assoc (:env s) "INFRA_DIAGRAM_REFRESH_RULES" f)))
(defn status-json [s] (json/parse-string (:out (run (:env s) "bb" refresh "status")) true))
(defn residual-of [s id] (:residual (last (filter #(= id (:ticket %)) (:accepted (status-json s))))))
(deftest one-round-one-ticket
  (testing "仕様の表: 回ごとに未割当の差分だけを新しい票にする"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (= ["BOXP-2"] (open-ids s)))
      (is (= #{"+arch:app:a"} (set (open-claims s "BOXP-2"))))
      (iac! s 3 ["arch:app:a" "arch:app:b"]) (tick s)
      (is (= ["BOXP-2" "BOXP-3"] (open-ids s)))
      (is (= #{"+arch:app:b"} (set (open-claims s "BOXP-3"))))
      (is (= "filed" (:last-result (state s))))
      (is (not-any? #(str/starts-with? % "append-note") (calls s)) "古い票へ追記しない")
      (testing "同じ差分の次の回は already-queued"
        (iac! s 4 ["arch:app:a" "arch:app:b"]) (tick s)
        (is (= 2 (count (creates s)))) (is (= "already-queued" (:last-result (state s)))))
      (testing "起票の直後に止まった再試行は、key で票を見つけて採用する"
        (fs/delete (str (:root s) "/open/BOXP-3.edn")) (fs/delete (str (:root s) "/state.edn"))
        (tick s)
        (is (= 2 (count (creates s))))
        (is (= ["BOXP-2" "BOXP-3"] (open-ids s)))
        (is (= #{"+arch:app:b"} (set (open-claims s "BOXP-3")))))
      (testing "閉じた票の担当は手放し、残った差分は次の回の票になる"
        (close! s "BOXP-2")
        (iac! s 5 ["arch:app:a" "arch:app:b"]) (tick s)
        (is (= 3 (count (creates s))))
        (is (= ["BOXP-3" "BOXP-4"] (open-ids s)))
        (is (= #{"+arch:app:a"} (set (open-claims s "BOXP-4"))))))))
(deftest accept-moves-only-own-claims
  (testing "IaC の基準は票の担当分だけ進める"
    (let [s (sandbox) facts (str (:d s) "/facts.json") base (str (:d s) "/base.json") out (str (:d s) "/out.json")]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (iac! s 3 ["arch:app:a" "arch:app:b"] ["arch:app:gone"]) (tick s)
      (is (= #{"+arch:app:b" "-arch:app:gone"} (set (open-claims s "BOXP-3"))))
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
      (is (= #{"+live:ns:b"} (set (open-claims s "BOXP-3"))))
      (testing "担当があるのに候補が無ければ accept しない"
        (is (not (zero? (:exit (run (at 21) "bb" refresh "accept" "--ticket" "BOXP-3"))))))
      (run (at 21) "bb" refresh "live-candidate" "--ticket" "BOXP-3" (str (:d s) "/live.json"))
      (let [r (run (at 21) "bb" refresh "accept" "--ticket" "BOXP-3")] (is (zero? (:exit r)) (:err r)))
      (let [b (set (:facts (read-json (str (:root s) "/live-baseline.json"))))]
        (is (b "live:ns:b")) (is (not (b "live:ns:a")) "他の票の未反映の差分で基準を進めない"))
      (is (= ["BOXP-2"] (open-ids s)))
      (testing "次の tick で live を比べ直し、残りは開いている票の担当なので起票しない"
        (run (at 22) "bb" refresh "tick")
        (is (= #{"live:ns:a"} (set (get-in (state s) [:live :result :added]))))
        (is (= 2 (count (creates s))))))))
(deftest accepted-residual-is-visible
  (let [s (sandbox)]
    (tick s)
    (iac! s 2 ["arch:app:a"]) (tick s)
    (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-2")
    (let [st (json/parse-string (:out (run (:env s) "bb" refresh "status")) true)]
      (is (= "unchecked" (:residual (first (:accepted st))))))
    (testing "受入後の比較に担当が残れば residual に出て、受入済みの票へ戻さず新しい票にする"
      (let [before (slurp (str (:root s) "/state.edn"))]
        (iac! s 3 ["arch:app:a"]) (tick s)
        (testing "その回の再試行 (新しい票の担当と state を失った) は新しい票を採用し、受入済みの票へ戻さない"
          (fs/delete (str (:root s) "/open/BOXP-3.edn"))
          (spit (str (:root s) "/state.edn") before)
          (tick s)
          (is (= ["BOXP-3"] (open-ids s)))))
      (let [st (json/parse-string (:out (run (:env s) "bb" refresh "status")) true)]
        (is (= ["+arch:app:a"] (:residual (first (:accepted st))))))
      (is (= 2 (count (creates s))))
      (is (= ["BOXP-3"] (open-ids s))))
    (testing "残らなければ residual は空"
      (iac! s 4 []) (tick s)
      (let [st (json/parse-string (:out (run (:env s) "bb" refresh "status")) true)]
        (is (= [] (:residual (first (:accepted st)))))))))
(deftest legacy-active-ticket-is-preserved
  (testing "旧 state の処理中票 (BOXP-745 の形) は今の差分すべてを担当に持ち、新しい回は別票になる"
    (let [s (sandbox)]
      (spit (str (:vault s) "/Tickets/BOXP-7.md") "---\nstatus: waiting\n---\nold notes\n")
      (spit (str (:root s) "/state.edn")
            (pr-str {:schema 1 :started-at "2026-11-05T00:00:00Z" :active {:ticket "BOXP-7" :key "legacy"}
                     :live {:attempted-at "2026-11-05T00:30:00Z" :last-success-at "2026-11-05T00:30:00Z" :failures 0}
                     :ci {:seen-run-ids [1] :scan-floor 2 :run-id 1 :input-run-id 1 :last-success-at "2026-11-05T00:00:00Z"
                          :result {:status "changed" :added ["arch:app:x"] :removed [] :new_categories [] :fingerprint (sha 1)}}}))
      (iac! s 2 ["arch:app:x" "arch:app:y"]) (tick s)
      (is (= ["BOXP-3" "BOXP-7"] (open-ids s)))
      (is (= #{"+arch:app:x"} (set (open-claims s "BOXP-7"))))
      (is (= #{"+arch:app:y"} (set (open-claims s "BOXP-3"))))
      (is (= "---\nstatus: waiting\n---\nold notes\n" (ticket s "BOXP-7")) "旧票の記録を変えない")
      (is (nil? (:active (state s)))))))
(deftest enumerated-round-sequences
  (testing "回・閉じる・受入を長さ 3 まで並べても、追記せず、担当は重ならず、差分は必ずどこかの票が持ち、再試行で二重起票しない"
    (doseq [tail (for [a [:new :close :accept] b [:new :close :accept]] [a b])
            :let [steps (into [:new] tail)]]
      (let [s (sandbox) introduced (atom []) accepted (atom #{}) run-id (atom 1)]
        (tick s)
        (doseq [step steps]
          (case step
            :new (let [f (str "arch:app:f" (count @introduced))
                       _ (swap! introduced conj f)
                       diff (vec (remove @accepted @introduced))
                       before-state (slurp (str (:root s) "/state.edn"))
                       before-open (set (open-ids s))]
                   (iac! s (swap! run-id inc) diff) (tick s)
                   (let [n (count (calls s)) after-open (set (open-ids s))]
                     ;; 起票の直後に止まった再試行: 新しい担当の記録と state を失った状態からやり直す
                     (doseq [id (remove before-open after-open)] (fs/delete (str (:root s) "/open/" id ".edn")))
                     (spit (str (:root s) "/state.edn") before-state)
                     (tick s)
                     (is (= n (count (calls s))) (str steps " 再試行で起票しない"))
                     (is (= after-open (set (open-ids s))) (str steps " 再試行で担当を戻す")))
                   (let [st (state s)
                         live-open (remove #(= "done" (second (re-find #"(?m)^status:\s*(\S+)" (ticket s %)))) (open-ids s))
                         claims (map #(set (open-claims s %)) live-open)]
                     (is (= (count (apply concat claims)) (count (apply clojure.set/union #{} claims))) (str steps " 担当が重ならない"))
                     (when-not (:suppressed st)
                       (is (every? (apply clojure.set/union #{} claims) (map #(str "+" %) diff)) (str steps " 差分は開いている票が持つ")))))
            :close (when-let [id (first (open-ids s))] (close! s id))
            :accept (when-let [id (last (open-ids s))]
                      (when (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" id)))
                        (swap! accepted into (map #(subs % 1) (filter #(str/starts-with? % "+") (accepted-claims s id))))))))
        (is (not-any? #(str/starts-with? % "append-note") (calls s)) (str steps " 追記しない"))))))
(deftest legacy-candidate-of-another-open-ticket-is-kept
  (let [s (sandbox)]
    (tick s)
    (iac! s 2 ["arch:app:a"]) (tick s)
    (iac! s 3 ["arch:app:a" "arch:app:b"]) (tick s)
    (write-json (str (:root s) "/live-candidate.json") {:schema 1 :ticket "BOXP-2" :facts ["live:ns:x"]})
    (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-3"))))
    (is (fs/exists? (str (:root s) "/live-candidate.json")) "開いている別の票の旧候補は消さない")))
;; ── BOXP-948 review: codex review P1 の再現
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
(deftest pending-claims-are-restored-before-unclaimed
  (testing "起票後に担当を書く前に止まり、再開までに差分が増えても、起票済みの差分を二重に起票しない"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (= ["BOXP-2"] (open-ids s)))
      ;; 起票直後 (担当ファイルを書く前) に止まった状態を作る
      (let [o (edn/read-string (slurp (str (:root s) "/open/BOXP-2.edn")))]
        (fs/delete (str (:root s) "/open/BOXP-2.edn"))
        (spit (str (:root s) "/open/pending.edn") (pr-str {:key (:key o) :claims (:claims o)})))
      (iac! s 3 ["arch:app:a" "arch:app:b"]) (tick s)
      (is (= 2 (count (creates s))))
      (is (= #{"+arch:app:a"} (set (open-claims s "BOXP-2"))))
      (is (= #{"+arch:app:b"} (set (open-claims s "BOXP-3"))))
      (is (not (fs/exists? (str (:root s) "/open/pending.edn")))))))
(deftest live-anomaly-is-verified-by-live
  (testing "live 収集異常だけを担当した票は、受入後の live の成功した比較で確認済みになる"
    (let [s (sandbox)
          at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))]
      (run (at 0) "bb" refresh "tick")
      (spit (str (:d s) "/fail") "")
      (doseq [h [21 22 23]] (run (at h) "bb" refresh "tick"))
      (is (= ["BOXP-2"] (open-ids s)))
      (is (= ["!live"] (open-claims s "BOXP-2")))
      (let [r (run (at 23) "bb" refresh "accept" "--ticket" "BOXP-2")] (is (zero? (:exit r)) (:err r)))
      (fs/delete (str (:d s) "/fail"))
      (run (at 24) "bb" refresh "tick")
      (is (= [] (residual-of s "BOXP-2"))))))
(deftest failed-ci-after-accept-is-not-verified
  (testing "受入後の最初の CI が失敗しても、比較が無いので residual は unchecked"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-2"))))
      (write-json (str (:d s) "/run.json") [{:databaseId 3 :conclusion "failure" :status "completed" :event "schedule" :headBranch "main"
                                             :createdAt "2026-11-08T00:00:00Z" :headSha "abc" :url "https://example.test/run/3"}])
      (tick s)
      (is (= "unchecked" (residual-of s "BOXP-2")))
      (testing "後の成功した比較で確認済みになる"
        (iac! s 4 []) (tick s)
        (is (= [] (residual-of s "BOXP-2")))))))
(deftest done-ticket-cannot-accept
  (testing "Done にした票は、担当ファイルが残っていても受け入れず、基準を動かさない"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (close! s "BOXP-2")
      (is (not (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-2")))))
      (is (not (fs/exists? (str (:root s) "/tick.lock"))))
      (is (empty? (:accepted (state s)))))))
(deftest residual-survives-another-accept
  (testing "票 A の受入後の比較で残った差分は、票 B の accept で消えない"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (iac! s 3 ["arch:app:a" "arch:app:b"]) (tick s)
      (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-2"))))
      (iac! s 4 ["arch:app:a" "arch:app:b"]) (tick s)
      (is (= ["+arch:app:a"] (residual-of s "BOXP-2")))
      (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-3"))))
      (is (= ["+arch:app:a"] (residual-of s "BOXP-2"))))))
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
;; ── BOXP-948 review 2: codex review P1 の再現
(deftest failed-refile-does-not-consume-the-round
  (testing "同じ差分の再起票が一度失敗しても、起票回数と CI run の読取を進めず、再試行で 2 枚目を作る"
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
      (is (nil? (:suppressed (state s))))
      (is (= [2] (vals (:filed (state s))))))))
(deftest pending-is-written-atomically
  (testing "担当の一時ファイルの書きかけが残っていても、次の tick は止まらない"
    (let [s (sandbox)]
      (tick s)
      (fs/create-dirs (str (:root s) "/open"))
      (spit (str (:root s) "/open/pending.edn.tmp") "{:key \"abc\" :claims [\"+arch")
      (iac! s 2 ["arch:app:a"])
      (let [r (tick s)] (is (zero? (:exit r)) (:err r)))
      (is (= ["BOXP-2"] (open-ids s))))))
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
;; ── BOXP-948 review 3: codex review P1 の再現
(deftest filing-cap-counts-only-unresolved-rounds
  (testing "同じ差分が受入後の比較で解消するたびに、起票回数を戻す。3 回目の同じ差分も新しい票になる"
    (let [s (sandbox)]
      (tick s)
      (doseq [[n rid] [[1 2] [2 4] [3 6]]]
        (iac! s rid ["arch:app:a"]) (tick s)
        (is (= n (count (creates s))) (str n " 回目の差分は新しい票"))
        (is (nil? (:suppressed (state s))))
        (let [r (run (:env s) "bb" refresh "accept" "--ticket" (first-open s))] (is (zero? (:exit r)) (:err r)))
        (iac! s (inc rid) []) (tick s)
        (is (= [] (:residual (last (:accepted (status-json s))))))))))
(deftest pending-filed-count-survives-stop-before-state
  (testing "2 枚目の担当を書いた直後、state を保存する前に止まっても、起票回数は 2 に戻り、3 枚目を作らず停止通知にする"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (close! s "BOXP-2")
      (iac! s 3 ["arch:app:a"])
      (let [before (slurp (str (:root s) "/state.edn"))]
        (tick s)
        (is (= 2 (count (creates s))))
        (let [o (edn/read-string (slurp (str (:root s) "/open/" (first-open s) ".edn")))]
          ;; state を保存する前に止まった状態: 起票前の state と、起票時の pending が残る
          (spit (str (:root s) "/state.edn") before)
          (spit (str (:root s) "/open/pending.edn") (pr-str {:key (:key o) :claims (:claims o) :filed 2 :before ["BOXP-2"]}))
          (close! s (:ticket o))))
      (iac! s 4 ["arch:app:a"]) (tick s)
      (is (= 2 (count (creates s))) "3 枚目を作らない")
      (is (= "suppressed" (:last-result (state s)))))))
(deftest accept-can-be-retried-after-stop
  (testing "accept がどの段階で止まっても、再試行で受入を完了し、受入の記録は 1 件だけ"
    (doseq [step ["state" "baseline" "drop-open"]]
      (let [s (sandbox)
            at (fn [h] (assoc (:env s) "INFRA_DIAGRAM_REFRESH_NOW" (str (.plusSeconds (java.time.Instant/parse "2026-11-05T01:00:00Z") (* h 3600)))))]
        (run (at 0) "bb" refresh "tick")
        (write-json (str (:d s) "/live.json") {:namespaces (into (mapv #(str "ns" %) (range 60)) ["b"])})
        (run (at 21) "bb" refresh "tick")
        (is (= ["BOXP-2"] (open-ids s)))
        (run (at 21) "bb" refresh "live-candidate" "--ticket" "BOXP-2" (str (:d s) "/live.json"))
        (is (not (zero? (:exit (run (assoc (at 21) "INFRA_DIAGRAM_REFRESH_TEST_STOP_AFTER" step) "bb" refresh "accept" "--ticket" "BOXP-2")))) step)
        (is (not (fs/exists? (str (:root s) "/tick.lock"))))
        (is (= ["BOXP-2"] (map :ticket (:accepted (state s)))) (str step " 基準より先に受入を記録する"))
        (let [r (run (at 21) "bb" refresh "accept" "--ticket" "BOXP-2")] (is (zero? (:exit r)) (str step (:err r))))
        (is (= ["BOXP-2"] (map :ticket (:accepted (state s)))))
        (is (empty? (open-ids s)))
        (is ((set (:facts (read-json (str (:root s) "/live-baseline.json")))) "live:ns:b"))
        (run (at 22) "bb" refresh "tick")
        (is (= [] (residual-of s "BOXP-2")) step)))))
(deftest pre-accept-run-does-not-refile
  (testing "受入前に作られた CI run を受入後に読んでも、確認前の担当で別票を作らない"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-2"))))
      (write-json (str (:d s) "/run.json") [{:databaseId 3 :conclusion "success" :status "completed" :event "schedule" :headBranch "main"
                                             :createdAt "2026-11-05T00:30:00Z" :headSha "abc" :url "https://example.test/run/3"}])
      (tick s)
      (is (= 1 (count (creates s))))
      (is (= "unchecked" (residual-of s "BOXP-2")))
      (testing "受入後に作られた run に残れば新しい票にする"
        (iac! s 4 ["arch:app:a"]) (tick s)
        (is (= 2 (count (creates s))))
        (is (= ["+arch:app:a"] (residual-of s "BOXP-2")))))))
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
      (tick s)
      (is (= {:ticket "BOXP-7" :key "legacy"} (:active (state s))))
      (fs/move hidden tickets)
      (iac! s 2 ["arch:app:x" "arch:app:y"]) (tick s)
      (is (= #{"+arch:app:x"} (set (open-claims s "BOXP-7"))))
      (is (= #{"+arch:app:y"} (set (open-claims s (first (remove #{"BOXP-7"} (open-ids s))))))))))
;; ── BOXP-948 review 4: codex review P1 の再現
(deftest recurred-diff-is-capped-again
  (testing "一度解消した差分が再発したら、起票回数は解消した時点から数え直し、未解消の 2 票が閉じたら止める"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (is (zero? (:exit (run (:env s) "bb" refresh "accept" "--ticket" "BOXP-2"))))
      (iac! s 3 []) (tick s)
      (is (= [] (residual-of s "BOXP-2")))
      (doseq [[n rid] [[2 4] [3 5]]]
        (iac! s rid ["arch:app:a"]) (tick s)
        (is (= n (count (creates s))) (str "再発後の " (dec n) " 枚目"))
        (tick s)
        (close! s (first-open s)))
      (iac! s 6 ["arch:app:a"]) (tick s)
      (is (= 3 (count (creates s))) "再発後の 3 枚目を作らない")
      (is (= "suppressed" (:last-result (state s)))))))
(deftest restored-filed-count-survives-later-failure
  (testing "停止後に戻した起票回数は、同じ tick で別の差分の起票に失敗しても失わない"
    (let [s (sandbox)]
      (tick s)
      (iac! s 2 ["arch:app:a"]) (tick s)
      (close! s "BOXP-2")
      (iac! s 3 ["arch:app:a"])
      (let [before (slurp (str (:root s) "/state.edn"))]
        (tick s)
        (is (= 2 (count (creates s))))
        (let [o (edn/read-string (slurp (str (:root s) "/open/" (first-open s) ".edn")))]
          (spit (str (:root s) "/state.edn") before)
          (spit (str (:root s) "/open/pending.edn") (pr-str {:key (:key o) :claims (:claims o) :filed 2 :before ["BOXP-2"]}))))
      (iac! s 4 ["arch:app:a" "arch:app:b"])
      (spit (str (:d s) "/helper-fail") "")
      (is (not (zero? (:exit (tick s)))))
      (fs/delete (str (:d s) "/helper-fail"))
      (close! s "BOXP-3")
      (iac! s 5 ["arch:app:a"]) (tick s)
      (is (= 2 (count (creates s))) "A の 3 枚目を作らない")
      (is (= "suppressed" (:last-result (state s)))))))
(deftest deploy-is-serialized-across-tickets
  (let [lineage "/Projects/lolice-infrastructure-lineage/"
        lock (fn [s] (str (:d s) "/cache/publish.lock"))]
    (testing "stage の後に正本が変わっていたら、配備の前に止めて本番を巻き戻さない"
      (let [s (publish-sandbox)]
        (run (:penv s) "bb" publish "build" "BOXP-9")
        (spit (str (:vault s) lineage "data/a.edn") "published by another ticket")
        (let [r (run (:penv s) "bb" publish "deploy" "BOXP-9")]
          (is (not (zero? (:exit r))))
          (is (str/includes? (:err r) "changed since stage")))))
    (testing "別の票が配備から promote までの間なら、配備を始めない"
      (let [s (publish-sandbox)]
        (spit (str (:vault s) "/Tickets/BOXP-8.md") "---\nstatus: in-progress\n---\n")
        (spit (lock s) "BOXP-8")
        (run (:penv s) "bb" publish "build" "BOXP-9")
        (let [r (run (:penv s) "bb" publish "deploy" "BOXP-9")]
          (is (not (zero? (:exit r))))
          (is (str/includes? (:err r) "another ticket is publishing: BOXP-8")))
        (mark-deployed! s)
        (is (not (zero? (:exit (run (:penv s) "bb" publish "promote" "BOXP-9")))))
        (testing "保持している票が done なら引き継ぎ、promote の完了で手放す"
          (close! s "BOXP-8")
          (spit (str (:vault s) "/Tickets/BOXP-8.md") "---\nstatus: done\n---\n")
          (let [r (run (:penv s) "bb" publish "promote" "BOXP-9")] (is (zero? (:exit r)) (:err r)))
          (is (not (fs/exists? (lock s)))))))))
(let [{:keys [pass fail error]} (run-tests)] (println "Pass assertions:" pass) (when (pos? (+ fail error)) (System/exit 1)))
