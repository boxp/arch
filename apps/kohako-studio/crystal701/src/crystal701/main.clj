(ns crystal701.main
  "BOXP-888: golyat-4 で動かす入口。取得 → 重ね絵 → 書き出し → 差し替え（crystal701.update）。
  使い方: bb -cp src -m crystal701.main <prepare-wait|run|preview> [--seconds] [--no-device]"
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [crystal701.telop :as tl]
            [crystal701.update :as u]
            [crystal701.view :as v]))

(def home (or (System/getenv "CRYSTAL701_HOME") "/home/boxp/crystal701"))
(def defaults
  {:quota-url "http://10.103.105.71:9464/metrics"
   :board-url "http://10.111.75.214:8090/api/kohako/board"
   :clock-sec 760 :wait-hours 6 :delta 0 :lead-default 45 :gen-margin 90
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

(defn fetch [url]
  (let [r (http/get url {:timeout 5000 :throw false})]
    (when-not (= 200 (:status r)) (throw (ex-info (str "HTTP " (:status r)) {})))
    (when (> (count (:body r)) 1048576) (throw (ex-info "too large" {})))
    (:body r)))

(defn sources
  "計測と投影を読む。取れない方は nil。{:quota :board（件数）:board-raw}"
  [c t]
  (let [q (try (v/parse-quota (fetch (:quota-url c)) (* 1000 t)) (catch Exception e (log "quota unavailable:" (or (ex-message e) (str e))) nil))
        raw (try (json/parse-string (fetch (:board-url c))) (catch Exception e (log "board unavailable:" (or (ex-message e) (str e))) nil))
        b (when raw (try (v/parse-board raw) (catch Exception e (log "board invalid:" (or (ex-message e) (str e))) nil)))]
    {:quota q :board b :board-raw raw}))

(defn status-now [c t]
  (let [{:keys [quota board]} (sources c t)]
    (v/status-view quota board (long t))))

;; ---------- 書き出し ----------

(def x264 ["-c:v" "libx264" "-profile:v" "baseline" "-level" "3.1" "-pix_fmt" "yuv420p" "-r" "30" "-an"])

(defn render-png [d out]
  (let [svg (str out ".svg")]
    (spit svg (v/svg d))
    (sh (bin "resvg") "--skip-system-fonts" "--use-fonts-dir" (str (fs/file home "fonts")) svg (str out))
    (fs/delete svg)))

(defn ffmpeg [& args] (apply sh (bin "ffmpeg") "-hide_banner" "-v" "error" "-y" (flatten args)))

(defn duration-of [f]
  (let [err (:err (p/shell {:out :string :err :string :continue true} (bin "ffmpeg") "-hide_banner" "-i" (str f)))
        [_ h m s] (re-find #"Duration: (\d+):(\d+):([\d.]+)" err)]
    (+ (* 3600 (parse-long h)) (* 60 (parse-long m)) (parse-double s))))

(defn prepare-wait!
  "更新待ち区間（時計なし・静止・キーフレーム間隔 300 秒）を 1 度だけ作る。10 分を書き出し、再エンコードなしで wait-hours 時間ぶんつなぐ。"
  [c]
  (let [dir (fs/create-dirs (fs/file home "wait")) png (fs/file dir "ov.png") seg (fs/file dir "seg10m.mp4")
        lst (fs/file dir "seg.txt") out (fs/file dir "wait.mp4")]
    (render-png (v/wait-view) png)
    (ffmpeg "-i" (str (fs/file home "base" u/idle-name)) "-i" (str png)
            "-filter_complex" "[0:v][1:v]overlay" "-frames:v" "1" (str (fs/file dir "still.png")))
    (ffmpeg "-loop" "1" "-framerate" "30" "-i" (str (fs/file dir "still.png"))
            "-t" "600" x264 "-preset" "veryfast" "-crf" "23" "-g" "9000" "-keyint_min" "9000" "-sc_threshold" "0" (str seg))
    (spit lst (str "ffconcat version 1.0\n" (apply str (repeat (* 6 (:wait-hours c)) (str "file '" seg "'\n")))))
    (ffmpeg "-f" "concat" "-safe" "0" "-i" (str lst) "-c" "copy" "-movflags" "+faststart" (str out))
    (fs/delete seg)
    (spit (fs/file dir "wait.sha256") (sha256 out))
    (log "wait video" (str out) (fs/size out) "bytes" (duration-of out) "sec")))

(defn- telop-body!
  "BOXP-944 §7.5: 残り枠の面と便りの面を交互に焼き込んだ時計区間。tel = {:label :grey :head :items}。"
  [c t0 status tel dir body]
  (let [{:keys [win-x win-y win-w win-h px-per-frame lead]} tl/layout
        items (:items tel) n (count items)
        secs (mapv tl/face-sec items)
        clock-sec (:clock-sec c)
        faces (tl/schedule secs clock-sec)
        cuts (sort (distinct (concat (range 0 clock-sec 60) (map :at faces))))
        segs (map (fn [a b] {:a a :dur (- b a)}) cuts (concat (rest cuts) [clock-sec]))
        face-at (fn [a] (last (filter #(<= (:at %) a) faces)))
        key-of (fn [{:keys [a]}] (let [m (* 60 (quot a 60)) f (face-at a)] [m (:face f) (:idx f)]))
        keys* (distinct (map key-of segs))
        files (into {} (pmap-all (fn [[m face idx :as k]]
                               (let [at (+ t0 m)
                                     f (fs/file dir (format "f%04d-%s-%s.png" m (name face) (or idx "q")))
                                     d {:date (v/date-label at) :clock (v/hhmm at)}]
                                 (if (= face :quota)
                                   (render-png (merge status d) f)
                                   (let [svg (str f ".svg")]
                                     (spit svg (tl/face-svg (merge d (select-keys tel [:head :label :grey]) {:idx idx :n n})))
                                     (sh (bin "resvg") "--skip-system-fonts" "--use-fonts-dir" (str (fs/file home "fonts")) svg (str f))
                                     (fs/delete svg)))
                                 [k f]))
                             keys*))
        lst (fs/file dir "list.txt")
        strip (fs/file dir "strip.png") edge (fs/file dir "edge.png") win (fs/file dir "win.mov")
        cyc (reduce + (map #(+ (:quota-sec tl/layout) %) secs))
        starts (vec (reductions + (:quota-sec tl/layout) (map #(+ % (:quota-sec tl/layout)) (butlast secs))))
        u (str "mod(t," cyc ")")
        in (fn [i] (str "gte(" u "," (starts i) ")*lt(" u "," (+ (starts i) (secs i)) ")"))
        sum (fn [f] (str/join "+" (map f (range n))))
        en (sum in)
        fps 30]
    (log "telop faces" (count files) "pngs," (count segs) "segments")
    (spit lst (str "ffconcat version 1.0\n"
                   (apply str (map (fn [s] (str "file '" (files (key-of s)) "'\nduration " (:dur s) "\n")) segs))
                   "file '" (files (key-of (last segs))) "'\n"))
    (doseq [[svg-str f] [[(:svg (tl/strip-svg items)) strip] [(tl/edge-svg) edge]]]
      (let [svg (str f ".svg")]
        (spit svg svg-str)
        (sh (bin "resvg") "--skip-system-fonts" "--use-fonts-dir" (str (fs/file home "fonts")) svg (str f))
        (fs/delete svg)))
    ;; 1) 窓の中身（帯を流す＋端の溶け）を 1 周ぶん（cyc 秒）の小さな透過動画にする。
    ;;    本体に重ねる入力を 1 つに減らすと書き出しが約半分になる（golyat-4 実測 48 秒 → 22 秒程度）。
    (ffmpeg "-i" (str strip) "-i" (str edge)
            "-filter_complex"
            (str "[0:v]format=rgba,loop=loop=-1:size=1:start=0,setpts=N/" fps "/TB,"
                 "crop=" win-w ":" win-h ":x='clip(" px-per-frame "*floor(" fps "*(" u "-(" (sum #(str (starts %) "*" (in %))) ")-" lead ")),0,iw-" win-w ")'"
                 ":y='" win-h "*(" (sum #(str % "*" (in %))) ")'[s];"
                 "[1:v]format=rgba,loop=loop=-1:size=1:start=0,setpts=N/" fps "/TB[e];[s][e]overlay=0:0:format=rgb")
            "-frames:v" (str (* cyc fps)) "-r" (str fps) "-c:v" "qtrle" (str win))
    ;; 2) 本体: 下地 → 面の重ね絵 → 窓（便りの面の間だけ）
    (ffmpeg "-stream_loop" "-1" "-i" (str (fs/file home "base" u/idle-name)) "-f" "concat" "-safe" "0" "-i" (str lst)
            "-stream_loop" "-1" "-i" (str win)
            "-filter_complex"
            (str "[1:v]format=rgba[o];[0:v][o]overlay=eof_action=repeat[a];"
                 "[a][2:v]overlay=" win-x ":" win-y ":enable='" en "',format=yuv420p")
            "-t" (str clock-sec)
            (concat x264 ["-preset" "veryfast" "-crf" "23" "-maxrate" "1200k" "-bufsize" "2400k" "-g" "60" (str body)]))))

(defn build-clock!
  "T0 から clock-sec 秒の時計区間を書き出し、更新待ち区間をつなぐ。戻り値 {:file :sha}。
  tel（BOXP-944 の便り）が nil なら現行と同じ書き出し。"
  [c t0 status seconds? & [tel]]
  (let [dir (fs/file home "work") _ (fs/delete-tree dir) _ (fs/create-dirs dir)
        sched (if seconds?
                (vec (for [s (range (:clock-sec c))] {:at (+ t0 s) :dur 1}))
                (v/clock-schedule t0 (:clock-sec c)))
        pngs (when-not tel
               (vec (pmap-all (fn [[i {:keys [at]}]]
                          (let [f (fs/file dir (format "m%04d.png" i))]
                            (render-png (merge status {:date (v/date-label at) :clock (v/hhmm at)
                                                       :seconds (when seconds? (v/hhmmss at))}) f)
                            f))
                        (map-indexed vector sched))))
        lst (fs/file dir "list.txt")
        body (fs/file dir "body.mp4") out (fs/file dir "clock.mp4") cat (fs/file dir "cat.txt")]
    (if tel
      (telop-body! c t0 status tel dir body)
      (do
        (spit lst (str "ffconcat version 1.0\n"
                       (apply str (map (fn [f {:keys [dur]}] (str "file '" f "'\nduration " dur "\n")) pngs sched))
                       "file '" (last pngs) "'\n"))
        (ffmpeg "-stream_loop" "-1" "-i" (str (fs/file home "base" u/idle-name)) "-f" "concat" "-safe" "0" "-i" (str lst)
                "-filter_complex" "[1:v]format=rgba[o];[0:v][o]overlay=eof_action=repeat,format=yuv420p"
                "-t" (str (:clock-sec c))
                (concat x264 ["-preset" "veryfast" "-crf" "23" "-maxrate" "1200k" "-bufsize" "2400k" "-g" "60" (str body)]))))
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

(defn- gemini-used [quota]
  (into {} (for [k ["gemini_5h" "gemini_7d"]] [k (get-in quota [k :used])])))

(defn read-obs
  "中継が標準入力に渡す観測（§7.2a）。読めなければ nil（観測の行なし）。"
  [text]
  (try (let [x (edn/read-string {:readers {} :default (fn [_ _] nil)} (str text))] (when (map? x) x))
       (catch Exception _ nil)))

(defn plan-output
  "telop-plan の標準出力（§7.7.1）。:write の時は紙（:slot・:topics・:facts）も載せる。"
  [p]
  (merge (select-keys p [:action :prompt]) (select-keys (:pending p) [:slot :topics :facts])))

(defn telop-plan!
  "codex-workspace の中継から毎時 50 分に呼ばれる。標準出力は EDN 1 つだけ（plan-output）。
  obs? の時は標準入力の観測（§7.2a）を読む。writer が :sol なら Gemini の窓を見ない（§7.7.1）。"
  [obs? writer]
  (let [c (cfg) t (long (now))
        obs (when obs? (read-obs (slurp *in*)))
        {:keys [quota board-raw]} (binding [*out* *err*] (sources c t))
        p (tl/plan {:now t :board-raw board-raw :gemini (tl/gemini-state quota) :current (read-edn* (telop-file "current.edn")) :obs obs :writer writer})]
    (when (:store p) (write-atomic! (telop-file "current.edn") (:store p)))
    (when (:pending p) (write-atomic! (telop-file "pending.edn") (:pending p)))
    (telop-log! {:at t :cmd :plan :action (:action p) :slot (tl/slot-of t) :topics (get-in p [:pending :topics]) :facts (get-in p [:pending :facts]) :obs? (some? obs) :gemini-used (gemini-used quota)})
    (println (pr-str (plan-output p)))))

(defn telop-accept!
  "標準入力 = Hydrogen の出力。検査して current を差し替える。"
  []
  (let [c (cfg) t (long (now)) text (slurp *in*)
        store (tl/accept {:pending (read-edn* (telop-file "pending.edn")) :text text :now t
                           :current (read-edn* (telop-file "current.edn"))})
        {:keys [quota]} (binding [*out* *err*] (sources c t))]
    (write-atomic! (telop-file "current.edn") store)
    (fs/delete-if-exists (telop-file "pending.edn"))
    (telop-log! {:at t :cmd :accept :raw (subs text 0 (min 4000 (count text))) :gemini-used (gemini-used quota)
                 :result (select-keys store [:status :reason :head :items])})
    (println (pr-str (select-keys store [:status :reason :head :items])))))

(defn telop-fail! [reason]
  (let [t (long (now))
        store {:status :failed :reason (keyword (or reason "unknown")) :at t
               ;; 書かせられなかった話題は覚えない（次の回で残っていれば書き直せる）。前の組は引き継ぐ。
               :seen (or (:seen-before (read-edn* (telop-file "pending.edn")))
                         (:seen (read-edn* (telop-file "current.edn"))) #{})}]
    (write-atomic! (telop-file "current.edn") store)
    (fs/delete-if-exists (telop-file "pending.edn"))
    (telop-log! {:at t :cmd :fail :reason (:reason store)})
    (println (pr-str store))))

(defn telop-for
  "T0 の動画に焼く便り（{:label :grey :head :items}）か nil。失敗しても nil（現行の画面）。"
  [t0 {:keys [quota board board-raw]}]
  (try
    (when-let [m (tl/mode {:current (read-edn* (telop-file "current.edn"))
                           :blind (and (nil? quota) (nil? board))
                           :t0 t0})]
      (update m :items #(vec (concat % (keep identity [(tl/pending-sentence board-raw)])))))
    (catch Exception e (log "telop skipped:" (or (ex-message e) (str e))) nil)))

(defn run! [{:keys [seconds no-device]}]
  (let [c (cfg) start (now)
        t0 (v/next-t0 (long start) (:gen-margin c))
        base (fs/file home "base" u/idle-name)
        wait (fs/file home "wait" "wait.mp4")]
    (when-not (= (:idle-sha c) (sha256 base)) (throw (ex-info "base video sha256 mismatch" {})))
    (log "T0" t0 (v/hhmm t0))
    (let [srcs (sources c start)
          status (v/status-view (:quota srcs) (:board srcs) (long start))
          _ (log "status" (pr-str (dissoc status :stale)))
          tel (when-not seconds (telop-for t0 srcs))
          used (volatile! tel)
          _ (log "telop" (pr-str (select-keys tel [:label :items])))
          {:keys [file sha]} (if tel
                               (try (build-clock! c t0 status seconds tel)
                                    (catch Exception e
                                      (log "telop build failed, falling back:" (or (ex-message e) (str e)))
                                      (vreset! used nil)
                                      (build-clock! c t0 status seconds)))
                               (build-clock! c t0 status seconds))
          built (now)
          prev (read-state)
          lead (-> (if-let [r (:ready-sec prev)] (+ r 8) (:lead-default c)) (max 15) (min 90))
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
          rec (merge result {:telop (when-let [x @used] {:label (:label x) :n (count (:items x))})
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
      "telop-plan" (telop-plan! (some #{"--obs"} args) (when (some #{"sol"} (drop-while #(not= "--writer" %) args)) :sol))
      "telop-accept" (telop-accept!)
      "telop-fail" (telop-fail! (second args))
      "preview" (let [t (long (now))]
                  (render-png (merge (status-now (cfg) t) {:date (v/date-label t) :clock (v/hhmm t)}) (fs/file (second args))))
      (do (println "usage: <prepare-wait|run|preview OUT.png|telop-plan|telop-accept|telop-fail REASON> [--seconds] [--no-device]") (System/exit 64)))))
