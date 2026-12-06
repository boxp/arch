(ns crystal701.main
  "BOXP-888: golyat-4 で動かす入口。重ね絵（時計だけ／時計と札、spec §7.10）→ 書き出し → 差し替え（crystal701.update）。
  使い方: bb -cp src -m crystal701.main <prepare-wait|run|preview> [--seconds] [--no-device]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [crystal701.telop :as tl]
            [crystal701.update :as u]
            [crystal701.view :as v]))

(def home (or (System/getenv "CRYSTAL701_HOME") "/home/boxp/crystal701"))
(def defaults
  {:clock-sec 760 :wait-hours 6 :delta 0 :lead-default 45 :lead-max 90 :gen-margin 90
   :idle-sha "f8247d389c492d093bfae643bd59d5efb99b9bf02ea25bd05bebfd8c9f6608a9"
   :port "/sys/bus/usb/devices/3-0:1.0/usb3-port5" :usb "/sys/bus/usb/devices/3-5"})
(defn cfg [] (merge defaults (let [f (fs/file home "config.edn")] (when (fs/exists? f) (edn/read-string (slurp f))))))

(defn now [] (/ (System/currentTimeMillis) 1000.0))
(defn log [& xs] (println (str (java.time.Instant/now)) (str/join " " xs)) (flush))
(defn sleep-until [t] (let [ms (long (* 1000 (- t (now))))] (when (pos? ms) (Thread/sleep ms))))
(defn sh [& args] (let [r (apply p/shell {:out :string :err :string :continue true} args)]
                    (when-not (zero? (:exit r)) (throw (ex-info (str "failed: " (str/join " " args) " " (:err r)) {})))
                    (str/trim (:out r))))
(defn sha256 [f] (first (str/split (sh "sha256sum" (str f)) #"\s+")))
(def bin #(str (fs/file home "bin" %)))

(defn pmap-all
  "pmap と同じく並列に f を当てて順に返す。ただし 1 つが失敗しても全部が終わるまで待ってから最初の例外を投げる
  （途中で戻ると、残りが work/ に書いている間に現行の書き出しへ戻って work/ の削除が落ちる。BOXP-944）。"
  [f coll]
  (let [width (+ 2 (.availableProcessors (Runtime/getRuntime)))]
    ;; 同時に動かすのは pmap と同じ CPU 数 + 2 まで。失敗した組を待ち終えたら次の組は始めない。
    (loop [chunks (partition-all width coll) acc []]
      (if-let [ch (first chunks)]
        (let [rs (mapv deref (mapv #(future (try {:v (f %)} (catch Throwable e {:e e}))) ch))]
          (if-let [e (some :e rs)] (throw e) (recur (rest chunks) (into acc (map :v) rs))))
        acc))))

;; ---------- 取得 ----------

;; ---------- 書き出し ----------

(def x264 ["-c:v" "libx264" "-profile:v" "baseline" "-level" "3.1" "-pix_fmt" "yuv420p" "-r" "30" "-an"])

(defn- render-svg! [svg-str out]
  (let [svg (str out ".svg")]
    (spit svg svg-str)
    (sh (bin "resvg") "--skip-system-fonts" "--use-fonts-dir" (str (fs/file home "fonts")) svg (str out))
    (fs/delete svg)))

(defn ffmpeg [& args] (apply sh (bin "ffmpeg") "-hide_banner" "-v" "error" "-y" (flatten args)))

(defn duration-of [f]
  (let [err (:err (p/shell {:out :string :err :string :continue true} (bin "ffmpeg") "-hide_banner" "-i" (str f)))
        [_ h m s] (re-find #"Duration: (\d+):(\d+):([\d.]+)" err)]
    (+ (* 3600 (parse-long h)) (* 60 (parse-long m)) (parse-double s))))

(defn- sha256-text [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (apply str (map #(format "%02x" %) d))))

(defn wait-mark
  "更新待ちの面の絵の印（spec §7.10.3）: 重ね絵の SVG の sha256。"
  []
  (sha256-text (v/wait-svg)))

(defn wait-stale?
  "作った時の印 mark（wait/overlay.sha256 の中身、無ければ nil）が今の絵と違えば真（作り直す）。"
  [mark]
  (not= (some-> mark str/trim) (wait-mark)))

(defn prepare-wait!
  "更新待ち区間（時計なし・静止・キーフレーム間隔 300 秒）を作る。10 分を書き出し、再エンコードなしで wait-hours 時間ぶんつなぐ。
  終わりに動画の sha256 と絵の印（wait-mark）を書く。"
  [c]
  (let [dir (fs/create-dirs (fs/file home "wait")) png (fs/file dir "ov.png") seg (fs/file dir "seg10m.mp4")
        lst (fs/file dir "seg.txt") out (fs/file dir "wait.mp4") tmp (fs/file dir "wait.new.mp4")]
    (render-svg! (v/wait-svg) png)
    (ffmpeg "-i" (str (fs/file home "base" u/idle-name)) "-i" (str png)
            "-filter_complex" "[0:v][1:v]overlay" "-frames:v" "1" (str (fs/file dir "still.png")))
    (ffmpeg "-loop" "1" "-framerate" "30" "-i" (str (fs/file dir "still.png"))
            "-t" "600" x264 "-preset" "veryfast" "-crf" "23" "-g" "9000" "-keyint_min" "9000" "-sc_threshold" "0" (str seg))
    (spit lst (str "ffconcat version 1.0\n" (apply str (repeat (* 6 (:wait-hours c)) (str "file '" seg "'\n")))))
    (ffmpeg "-f" "concat" "-safe" "0" "-i" (str lst) "-c" "copy" "-movflags" "+faststart" (str tmp))
    (fs/delete seg)
    (fs/move tmp out {:replace-existing true})
    (spit (fs/file dir "wait.sha256") (sha256 out))
    (spit (fs/file dir "overlay.sha256") (wait-mark))
    (log "wait video" (str out) (fs/size out) "bytes" (duration-of out) "sec")))

(defn ensure-wait!
  "spec §7.10.3: 更新待ちの動画が今の絵で作られていなければ、動画を作る前に 1 度だけ作り直す。"
  [c]
  (let [f (fs/file home "wait" "overlay.sha256")]
    (when (wait-stale? (when (fs/exists? f) (slurp f)))
      (log "wait video picture changed; rebuilding")
      (prepare-wait! c))))

(defn- encode-body!
  "下地（繰り返し）に、ffconcat の並び lst の重ね絵を重ねて clock-sec 秒の時計区間 body を書き出す。"
  [c lst body]
  (ffmpeg "-stream_loop" "-1" "-i" (str (fs/file home "base" u/idle-name)) "-f" "concat" "-safe" "0" "-i" (str lst)
          "-filter_complex" "[1:v]format=rgba[o];[0:v][o]overlay=eof_action=repeat,format=yuv420p"
          "-t" (str (:clock-sec c))
          (concat x264 ["-preset" "veryfast" "-crf" "23" "-maxrate" "1200k" "-bufsize" "2400k" "-g" "60" (str body)])))

(defn overlays
  "spec §7.10.1: 時計区間の重ね絵の割り付け [{:at 秒（時刻）:dur 秒 :kind :card|:clock}]。
  tel（札）があれば最初から最後まで札、無ければ時計だけ。替わるのは分の変わり目（--seconds は 1 秒ごと）の時計だけ。副作用なし。"
  [t0 clock-sec tel seconds?]
  (mapv #(assoc % :kind (if tel :card :clock))
        (if seconds?
          (for [s (range clock-sec)] {:at (+ t0 s) :dur 1})
          (v/clock-schedule t0 clock-sec))))

(defn build-clock!
  "T0 から clock-sec 秒の時計区間を書き出し、更新待ち区間をつなぐ。戻り値 {:file :sha}。
  tel（{:line1 :grey :card}、§7.9.3）があれば時計と札、nil なら時計だけ（§7.10.1）。どちらも静止で、分の変わり目に時計だけ替わる。"
  [c t0 seconds? & [tel]]
  (let [dir (fs/file home "work") _ (fs/delete-tree dir) _ (fs/create-dirs dir)
        sched (overlays t0 (:clock-sec c) tel seconds?)
        pngs (vec (pmap-all (fn [[i {:keys [at kind]}]]
                              (let [f (fs/file dir (format "m%04d.png" i))
                                    d {:date (v/date-label at) :clock (v/hhmm at) :seconds (when seconds? (v/hhmmss at))}]
                                (render-svg! (if (= :card kind)
                                               (tl/card-svg (merge d (select-keys tel [:line1 :grey :card])))
                                               (v/clock-svg d))
                                             f)
                                f))
                            (map-indexed vector sched)))
        lst (fs/file dir "list.txt")
        body (fs/file dir "body.mp4") out (fs/file dir "clock.mp4") cat (fs/file dir "cat.txt")]
    (spit lst (str "ffconcat version 1.0\n"
                   (apply str (map (fn [f {:keys [dur]}] (str "file '" f "'\nduration " dur "\n")) pngs sched))
                   "file '" (last pngs) "'\n"))
    (encode-body! c lst body)
    (spit cat (str "ffconcat version 1.0\nfile '" body "'\nfile '" (fs/file home "wait" "wait.mp4") "'\n"))
    (ffmpeg "-f" "concat" "-safe" "0" "-i" (str cat) "-c" "copy" "-movflags" "+faststart" (str out))
    ;; 検査（R4）: 長さと、時計区間の全コマが読めること
    (let [want (+ (:clock-sec c) (* 3600 (:wait-hours c))) got (duration-of out)]
      (when (> (abs (- want got)) 1) (throw (ex-info (str "duration " got " != " want) {}))))
    (ffmpeg "-t" (str (inc (:clock-sec c))) "-i" (str out) "-f" "null" "-")
    {:file (str out) :sha (sha256 out)}))

;; ---------- 本物の端末 ----------

(defn real-device [c]
  (let [mnt (str (fs/create-dirs (fs/file home "mnt")))
        shas (atom {})
        port (:port c) usb (:usb c)
        rd #(let [f (fs/file %)] (when (fs/exists? f) (str/trim (slurp f))))
        id #(when-let [vv (rd (str usb "/idVendor"))] (str vv ":" (rd (str usb "/idProduct"))))
        path #(str mnt "/" %)]
    {:port-state (fn [] {:state (rd (str port "/state")) :id (id)})
     :toggle-port! (fn []
                     (log "toggle usb3-port5")
                     (sh "sudo" "-n" "sh" "-c" (str "echo 1 > " port "/disable"))
                     (Thread/sleep 5000)
                     (sh "sudo" "-n" "sh" "-c" (str "echo 0 > " port "/disable")))
     :wait-device (fn []
                    (loop [i 0]
                      ;; 3-5 は symlink。fs/glob は symlink の根をたどらないので実体のパスから探す
                      (let [blk (when (fs/exists? usb) (first (fs/glob (fs/real-path usb) "*/host*/target*/*/block/*")))]
                        (cond
                          (and (= u/device-id (id)) blk)
                          (let [dev (str "/dev/" (fs/file-name blk))
                                _ (Thread/sleep 500)
                                kv (into {} (for [l (str/split-lines (sh "sudo" "-n" "blkid" "-p" "-o" "export" dev))
                                                  :let [[k vv] (str/split l #"=" 2)]] [k vv]))]
                            {:dev dev :id (id) :label (kv "LABEL") :uuid (kv "UUID")})
                          (>= i 40) nil
                          :else (do (Thread/sleep 500) (recur (inc i)))))))
     :mount! (fn [dev]
               ;; 前回アンマウントに失敗して残ったマウントは、先に外してから付け直す（外せなければ mount-failed）
               (when (zero? (:exit (p/shell {:continue true :out :string :err :string} "mountpoint" "-q" mnt)))
                 (sh "sudo" "-n" "umount" mnt))
               (sh "sudo" "-n" "mount" "-t" "vfat" "-o" "uid=1000,gid=1000,umask=077,iocharset=utf8,noexec,nosuid,nodev" dev mnt))
     :umount! (fn [] (sh "sudo" "-n" "umount" mnt))
     :list (fn [] (vec (sort (map fs/file-name (fs/list-dir mnt)))))
     :sha (fn [n] (or (@shas n)
                      ;; O_DIRECT で端末から読み戻す（ページキャッシュを読まない）
                      (let [s (first (str/split (sh "sh" "-c" (str "dd if='" (path n) "' iflag=direct bs=4M status=none | sha256sum")) #"\s+"))]
                        (swap! shas assoc n s) s)))
     :base-copy-sha (fn [] (let [f (fs/file home "base" u/idle-name)] (when (fs/exists? f) (sha256 f))))
     :copy! (fn [src n] (swap! shas dissoc n) (sh "cp" src (path n)))
     :delete! (fn [n] (swap! shas dissoc n) (fs/delete (path n)))
     :rename! (fn [a b] (swap! shas #(-> % (assoc b (% a)) (dissoc a))) (fs/move (path a) (path b)))
     :sync! (fn [] (sh "sync" "-f" (str mnt "/.")))
     :eject! (fn [dev] (sh "sudo" "-n" "eject" dev))}))

;; ---------- 入口 ----------

(defn with-lock
  "R8: 手動の run と timer の run を重ねない。state/lock の排他ロック（fcntl）を取れなければ何もせず終える。
  ロックはプロセス終了（System/exit を含む）で OS が外す。"
  [f]
  (let [lf (fs/file home "state" "lock")]
    (fs/create-dirs (fs/parent lf))
    (with-open [ch (java.nio.channels.FileChannel/open
                    (.toPath lf) (into-array java.nio.file.OpenOption
                                             [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))]
      (if (.tryLock ch)
        (f)
        (do (log "another run holds" (str lf) "; exiting without touching 701") (System/exit 75))))))

(defn state-file [] (fs/file home "state" "last.edn"))
(defn read-state [] (let [f (state-file)] (when (fs/exists? f) (edn/read-string (slurp f)))))

;; ---------- 便り（BOXP-944, spec §7） ----------

(defn telop-file [n] (fs/file home "telop" n))

(defn read-edn* [f]
  (try (when (fs/exists? f) (edn/read-string (slurp f)))
       (catch Exception e (log "unreadable" (str f) (ex-message e)) nil)))

(defn write-atomic!
  "書き終えてから rename する（読みかけを作らない）。"
  [f value]
  (fs/create-dirs (fs/parent f))
  (let [tmp (fs/file (fs/parent f) (str (fs/file-name f) ".tmp"))]
    (spit tmp (pr-str value))
    (fs/move tmp f {:replace-existing true :atomic-move true})))

(defn telop-log! [m]
  (fs/create-dirs (fs/file home "telop"))
  (spit (telop-file "log.edn") (str (pr-str m) "\n") :append true))

(defn read-news
  "中継が標準入力に渡す記事（§7.8.1、{:news [...]}）。読めなければ nil（候補なし）。"
  [text]
  (try (let [x (edn/read-string {:readers {} :default (fn [_ _] nil)} (str text))] (when (map? x) x))
       (catch Exception _ nil)))

(defn plan-output
  "telop-plan の標準出力（§7.8.1）。:write の時は紙（:slot・:news・:recent）も載せる。"
  [p]
  (merge (select-keys p [:action]) (tl/paper p)))

(defn telop-plan!
  "codex-workspace の中継から毎時 50 分に呼ばれる。標準出力は EDN 1 つだけ（plan-output）。
  news? の時は標準入力の記事（§7.8.1）を読む。Task Board の投影は紙に使わない（BOXP-1023）。"
  [news?]
  (let [t (long (now))
        news (when news? (read-news (slurp *in*)))
        p (tl/plan {:now t :news news :current (read-edn* (telop-file "current.edn"))})]
    (when (:store p) (write-atomic! (telop-file "current.edn") (:store p)))
    (when (:pending p) (write-atomic! (telop-file "pending.edn") (:pending p)))
    (telop-log! {:at t :cmd :plan :action (:action p) :slot (tl/slot-of t) :in (count (:news news))
                 :news (mapv #(select-keys % [:n :feed :title :link :at]) (get-in p [:pending :news]))})
    (println (pr-str (plan-output p)))))

(defn telop-accept!
  "標準入力 = Sol の返事。検査して current を差し替える（§7.8.3）。"
  []
  (let [t (long (now)) text (slurp *in*)
        pending (read-edn* (telop-file "pending.edn"))
        store (tl/accept {:pending pending :text text :now t :current (read-edn* (telop-file "current.edn"))})]
    (write-atomic! (telop-file "current.edn") store)
    (fs/delete-if-exists (telop-file "pending.edn"))
    (telop-log! {:at t :cmd :accept :raw (subs text 0 (min 4000 (count text))) :pick (tl/parse-pick text)
                 :result (select-keys store [:status :reason :card :feed :item-at :note-dropped])})
    (println (pr-str (select-keys store [:status :reason :card :feed :note-dropped])))))

(defn telop-fail! [reason]
  (let [t (long (now))
        pending (read-edn* (telop-file "pending.edn"))
        current (read-edn* (telop-file "current.edn"))
        store {:status :failed :reason (keyword (or reason "unknown")) :at t
               ;; 書かせられなかった候補は覚えない（次の回で残っていれば選び直せる）。前の組は引き継ぐ。
               :seen (or (:seen-before pending) (:seen current) #{})
               :recent (or (:recent-before pending) (:recent current) [])}]
    (write-atomic! (telop-file "current.edn") store)
    (fs/delete-if-exists (telop-file "pending.edn"))
    (telop-log! {:at t :cmd :fail :reason (:reason store)})
    (println (pr-str store))))

(defn telop-for
  "T0 の動画に出す札（{:line1 :grey :card}）か nil（時計だけ）。読めない・失敗しても nil。spec §7.10.2。"
  [t0]
  (try
    (tl/mode {:current (read-edn* (telop-file "current.edn")) :t0 t0})
    (catch Exception e (log "telop skipped:" (or (ex-message e) (str e))) nil)))

(defn run! [{:keys [seconds no-device]}]
  (let [c (cfg) start (now)
        t0 (v/next-t0 (long start) (:gen-margin c))
        base (fs/file home "base" u/idle-name)
        wait (fs/file home "wait" "wait.mp4")]
    (when-not (= (:idle-sha c) (sha256 base)) (throw (ex-info "base video sha256 mismatch" {})))
    (log "T0" t0 (v/hhmm t0))
    (ensure-wait! c)
    (let [tel (when-not seconds (telop-for t0))
          used (volatile! tel)
          _ (log "telop" (pr-str (select-keys tel [:line1 :grey :card])))
          {:keys [file sha]} (if tel
                               (try (build-clock! c t0 seconds tel)
                                    (catch Exception e
                                      (log "telop build failed, falling back:" (or (ex-message e) (str e)))
                                      (vreset! used nil)
                                      (build-clock! c t0 seconds)))
                               (build-clock! c t0 seconds))
          built (now)
          prev (read-state)
          lead (-> (if-let [r (:ready-sec prev)] (+ r 8) (:lead-default c)) (max 15) (min (:lead-max c)))
          _ (log "built in" (format "%.1f" (- built start)) "s; lead" (format "%.1f" (double lead)))
          name (str "kohako-clock-" (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmm")
                                             (.atZone (java.time.Instant/ofEpochSecond t0) (java.time.ZoneId/of "Asia/Tokyo"))) ".mp4")
          result (if no-device
                   {:result :no-device-mode}
                   (do (sleep-until (- t0 lead))
                       (u/run! {:t0 t0 :delta (:delta c) :now now :sleep-until sleep-until :log log
                                :clock-file file :clock-sha sha :clock-name name
                                :wait-file (str wait) :wait-sha (str/trim (slurp (fs/file home "wait" "wait.sha256")))
                                :idle-sha (:idle-sha c) :dev (real-device c)})))
          rec (merge result {:telop (when-let [x @used] {:label (:line1 x) :grey (:grey x)})
                             :t0 t0 :start start :built built :end (now) :lead lead :file name :sha sha
                             :ready-sec (or (:ready-sec result) (:ready-sec prev))})]
      (fs/create-dirs (fs/parent (state-file)))
      (spit (state-file) (pr-str rec))
      (spit (fs/file home "state" "history.edn") (str (pr-str rec) "\n") :append true)
      (log "result" (pr-str rec))
      (when-not (#{:ok :no-device-mode} (:result result)) (System/exit 2)))))

(defn -main [& args]
  (let [flags {:seconds (some #{"--seconds"} args) :no-device (some #{"--no-device"} args)}]
    (case (first args)
      "prepare-wait" (with-lock #(prepare-wait! (cfg)))
      "run" (with-lock #(run! flags))
      "telop-plan" (telop-plan! (some #{"--news"} args))
      "telop-accept" (telop-accept!)
      "telop-fail" (telop-fail! (second args))
      "preview" (let [t (long (now)) d {:date (v/date-label t) :clock (v/hhmm t)}
                      tel (telop-for t)]
                  (render-svg! (if tel (tl/card-svg (merge d tel)) (v/clock-svg d)) (fs/file (second args))))
      (do (println "usage: <prepare-wait|run|preview OUT.png|telop-plan|telop-accept|telop-fail REASON> [--seconds] [--no-device]") (System/exit 64)))))
