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

;; ---------- 夜の区間（BOXP-1160, spec §7.12） ----------

(def night-grade
  "夜の下地の色調整（spec §7.12.2）。昼の下地にかけて、暗く・青寄せ・周辺減光にする。"
  "colorchannelmixer=rr=0.50:gg=0.52:bb=0.70:gb=0.04,eq=gamma=0.8:saturation=0.85,vignette=angle=0.75")

(def dawn-sec "夜明けの動画で夜の色から昼へ移す長さ（秒、spec §7.12.2）" 30)

(defn looks
  "spec §7.12.1: T0 だけから決める見た目。{:clock :day|:night|:dawn, :wait-in 動画の中の更新待ちの最初の 10 分（全体は wait-pieces）, :wait-alone 単独の更新待ちの最初の 10 分（全体は alone-pieces）}。"
  [t0]
  (let [lk #(if (v/night? %) :night :day)]
    {:clock (cond (v/night? t0) :night
                  (v/night? (- t0 600)) :dawn
                  :else :day)
     :wait-in (lk (+ t0 760))
     :wait-alone (lk t0)}))

(defn parse-at
  "--at YYYY-MM-DDTHH:MM（JST、10 分ちょうど）→ T0（秒）。"
  [s]
  (let [t (.toEpochSecond (.atZone (java.time.LocalDateTime/parse s) v/zone))]
    (when-not (zero? (mod t 600)) (throw (ex-info (str "--at must be on a 10-minute boundary: " s) {})))
    t))

;; ---------- 更新待ち ----------

(defn wait-dir "更新待ちの置き場（:day → wait、:night → wait-night）。" [look] (if (= :night look) "wait-night" "wait"))

(defn wait-pieces
  "spec §7.12.1: 動画の中の更新待ちを 10 分ずつ n 切れに分け、切れごとにその開始時刻（T0+760+600k）で選んだ見た目。"
  [t0 n]
  (mapv #(if (v/night? (+ t0 760 (* 600 %))) :night :day) (range n)))

(defn wait-files
  "spec §7.12.1: 動画の中の更新待ちとしてつなぐファイル（home からの相対パス）。
  全部同じ見た目ならその wait.mp4 を 1 本（従来どおり）、混ざる時は 10 分の切れ seg10m.mp4 を n 個。"
  [t0 n]
  (let [ps (wait-pieces t0 n)]
    (if (apply = ps)
      [(str (wait-dir (first ps)) "/wait.mp4")]
      (mapv #(str (wait-dir %) "/seg10m.mp4") ps))))

(defn alone-pieces
  "spec §7.12.1: 単独の更新待ち（T0 ごろから流れる）を 10 分ずつ n 切れに分け、切れごとにその開始時刻（T0+600k）で選んだ見た目。"
  [t0 n]
  (mapv #(if (v/night? (+ t0 (* 600 %))) :night :day) (range n)))

(defn alone-wait-file
  "spec §7.12.1: 単独の更新待ちに使うファイル（home からの相対パス）。全部同じならその wait.mp4、混ざる時は wait-mix/wait.mp4。"
  [t0 n]
  (let [ps (alone-pieces t0 n)]
    (if (apply = ps) (str (wait-dir (first ps)) "/wait.mp4") "wait-mix/wait.mp4")))

(declare wait-mark)

(defn alone-mix-key
  "spec §7.12.3: wait-mix/wait.mp4 を作った時の並びと両方の絵の印。同じなら作り直さない。"
  [t0 n]
  (str (str/join " " (map name (alone-pieces t0 n))) "\n" (wait-mark :day) "\n" (wait-mark :night)))

(defn wait-mark
  "更新待ちの面の絵の印（spec §7.10.3）: 重ね絵の SVG の sha256。夜は SVG と色調整の文字列の sha256（§7.12.3）。"
  ([] (wait-mark :day))
  ([look] (if (= :night look)
            (sha256-text (str (v/wait-svg true) "\n" night-grade))
            (sha256-text (v/wait-svg)))))

(defn wait-stale?
  "作った時の印 mark（overlay.sha256 の中身、無ければ nil）が今の絵と違えば真（作り直す）。"
  ([mark] (wait-stale? :day mark))
  ([look mark] (not= (some-> mark str/trim) (wait-mark look))))

(defn wait-rebuild?
  "spec §7.12.3: 印が今の絵と違う・無い、または 10 分の切れ seg10m.mp4 が無ければ真（作り直す）。"
  [look mark seg?]
  (boolean (or (wait-stale? look mark) (not seg?))))

(defn prepare-wait!
  "更新待ち区間（時計なし・静止・キーフレーム間隔 300 秒）を作る。10 分を書き出し、再エンコードなしで wait-hours 時間ぶんつなぐ。
  終わりに動画の sha256 と絵の印（wait-mark）を書く。look が :night なら夜の色（wait-night/、§7.12.3）。
  10 分の切れ seg10m.mp4 は、昼と夜が混ざる回の更新待ちに使うので残す（§7.12.1）。"
  [c & [look]]
  (let [look (or look :day)
        dir (fs/create-dirs (fs/file home (wait-dir look))) png (fs/file dir "ov.png") seg (fs/file dir "seg10m.mp4")
        lst (fs/file dir "seg.txt") out (fs/file dir "wait.mp4") tmp (fs/file dir "wait.new.mp4")]
    (render-svg! (v/wait-svg (= :night look)) png)
    (ffmpeg "-i" (str (fs/file home "base" u/idle-name)) "-i" (str png)
            "-filter_complex" (if (= :night look) (str "[0:v]" night-grade "[b];[b][1:v]overlay") "[0:v][1:v]overlay")
            "-frames:v" "1" (str (fs/file dir "still.png")))
    (ffmpeg "-loop" "1" "-framerate" "30" "-i" (str (fs/file dir "still.png"))
            "-t" "600" x264 "-preset" "veryfast" "-crf" "23" "-g" "9000" "-keyint_min" "9000" "-sc_threshold" "0" (str seg))
    (spit lst (str "ffconcat version 1.0\n" (apply str (repeat (* 6 (:wait-hours c)) (str "file '" seg "'\n")))))
    (ffmpeg "-f" "concat" "-safe" "0" "-i" (str lst) "-c" "copy" "-movflags" "+faststart" (str tmp))
    (fs/move tmp out {:replace-existing true})
    (spit (fs/file dir "wait.sha256") (sha256 out))
    (spit (fs/file dir "overlay.sha256") (wait-mark look))
    (log "wait video" (str out) (fs/size out) "bytes" (duration-of out) "sec")))

(defn ensure-alone-wait!
  "spec §7.12.1・§7.12.3: T0 の単独の更新待ちの動画と sha256（{:file :sha}）。
  混ざる時は wait-mix/ に昼・夜の切れを再エンコードなしで並べて作る（key が同じなら作らない）。"
  [c t0]
  (let [n (* 6 (:wait-hours c))
        rel (alone-wait-file t0 n)
        f (fs/file home rel)
        dir (fs/parent f)]
    (when (= "wait-mix/wait.mp4" rel)
      (let [kf (fs/file dir "key") k (alone-mix-key t0 n)]
        (when-not (and (fs/exists? f) (fs/exists? kf) (= k (slurp kf)))
          (fs/create-dirs dir)
          (let [lst (fs/file dir "seg.txt") tmp (fs/file dir "wait.new.mp4")]
            (spit lst (str "ffconcat version 1.0\n"
                           (apply str (map #(str "file '" (fs/file home (wait-dir %) "seg10m.mp4") "'\n") (alone-pieces t0 n)))))
            (ffmpeg "-f" "concat" "-safe" "0" "-i" (str lst) "-c" "copy" "-movflags" "+faststart" (str tmp))
            (fs/move tmp f {:replace-existing true})
            (spit (fs/file dir "wait.sha256") (sha256 f))
            (spit kf k)
            (log "mixed wait video" (str f) (pr-str (alone-pieces t0 n)))))))
    {:file (str f) :sha (str/trim (slurp (fs/file dir "wait.sha256")))}))

(defn ensure-wait!
  "spec §7.10.3・§7.12.3: 更新待ちの動画（look の）が今の絵で作られていなければ、動画を作る前に 1 度だけ作り直す。"
  [c & [look]]
  (let [look (or look :day)
        f (fs/file home (wait-dir look) "overlay.sha256")]
    (when (wait-rebuild? look (when (fs/exists? f) (slurp f)) (fs/exists? (fs/file home (wait-dir look) "seg10m.mp4")))
      (log "wait video picture changed; rebuilding" (name look))
      (prepare-wait! c look))))

(defn body-args
  "時計区間の書き出しの ffmpeg の指定（副作用なし）。look :day は改訂前と同じ（spec §7.12.3）。
  :night は下地に色調整をかけてから重ねる。:dawn は重ねた昼の絵を、先頭 dawn-sec 秒で色調整した絵から昼の絵へ線形に移す（§7.12.2）。"
  [c look base lst body]
  (let [k (str dawn-sec)]
    ["-stream_loop" "-1" "-i" (str base) "-f" "concat" "-safe" "0" "-i" (str lst)
     "-filter_complex"
     (case look
       :day "[1:v]format=rgba[o];[0:v][o]overlay=eof_action=repeat,format=yuv420p"
       :night (str "[0:v]" night-grade "[b];[1:v]format=rgba[o];[b][o]overlay=eof_action=repeat,format=yuv420p")
       ;; 色調整は先頭 dawn-sec 秒だけ（透明度を 1→0 に下げて重ねる）。その後は昼の絵そのもの
       :dawn (str "[1:v]format=rgba[o];[0:v][o]overlay=eof_action=repeat,format=yuv420p,split[y][x];"
                  "[x]trim=duration=" k "," night-grade ",format=yuva420p,fade=t=out:st=0:d=" k ":alpha=1[g];"
                  "[y][g]overlay=eof_action=pass,format=yuv420p"))
     "-t" (str (:clock-sec c))
     (concat x264 ["-preset" "veryfast" "-crf" "23" "-maxrate" "1200k" "-bufsize" "2400k" "-g" "60" (str body)])]))

(defn- encode-body!
  "下地（繰り返し）に、ffconcat の並び lst の重ね絵を重ねて clock-sec 秒の時計区間 body を書き出す。"
  [c look lst body]
  (ffmpeg (body-args c look (fs/file home "base" u/idle-name) lst body)))

(defn overlays
  "spec §7.11.8: 時計区間の重ね絵の割り付け [{:at 秒（時刻）:dur 秒 :kind :page|:clock :page 何枚目}]。
  めくる面 pages があれば 8 秒ずつめくり（分の変わり目でも切る）、無ければ時計だけ（--seconds は 1 秒ごと）。副作用なし。"
  [t0 clock-sec pages seconds?]
  (cond
    (seq pages) (mapv #(assoc % :kind :page) (tl/flip-schedule t0 clock-sec (count pages)))
    seconds? (vec (for [s (range clock-sec)] {:at (+ t0 s) :dur 1 :kind :clock}))
    :else (mapv #(assoc % :kind :clock) (v/clock-schedule t0 clock-sec))))

(defn build-clock!
  "T0 から clock-sec 秒の時計区間を書き出し、更新待ち区間をつなぐ。戻り値 {:file :sha}。
  pages（めくる面 [{:head :name :lines}]、§7.11.8）があれば時計とめくり、空なら時計だけ（§7.10.1）。"
  [c t0 seconds? & [pages]]
  (let [lk (looks t0) night (= :night (:clock lk))
        dir (fs/file home "work") _ (fs/delete-tree dir) _ (fs/create-dirs dir)
        sched (overlays t0 (:clock-sec c) pages seconds?)
        pngs (vec (pmap-all (fn [[i {:keys [at kind page]}]]
                              (let [f (fs/file dir (format "m%04d.png" i))
                                    d (cond-> {:date (v/date-label at) :clock (v/hhmm at) :seconds (when seconds? (v/hhmmss at))}
                                        night (assoc :night true))]
                                (render-svg! (if (= :page kind)
                                               (tl/page-svg (assoc d :page (nth pages page)))
                                               (v/clock-svg d))
                                             f)
                                f))
                            (map-indexed vector sched)))
        lst (fs/file dir "list.txt")
        body (fs/file dir "body.mp4") out (fs/file dir "clock.mp4") cat (fs/file dir "cat.txt")]
    (spit lst (str "ffconcat version 1.0\n"
                   (apply str (map (fn [f {:keys [dur]}] (str "file '" f "'\nduration " dur "\n")) pngs sched))
                   "file '" (last pngs) "'\n"))
    (encode-body! c (:clock lk) lst body)
    (spit cat (str "ffconcat version 1.0\nfile '" body "'\n"
                   (apply str (map #(str "file '" (fs/file home %) "'\n") (wait-files t0 (* 6 (:wait-hours c)))))))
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
  "telop-plan の標準出力（§7.11.1）。:write の時は S と本文を取りに行く URL（:fetch）を載せる。紙は telop-paper が出す。"
  [p]
  (cond-> (select-keys p [:action])
    (:pending p) (assoc :slot (get-in p [:pending :slot]) :fetch (tl/fetch-list p))))

(defn telop-plan!
  "codex-workspace の中継から毎時 50 分に呼ばれる。標準出力は EDN 1 つだけ（plan-output）。
  news? の時は標準入力の記事（§7.8.1）を読む。Task Board の投影は紙に使わない（BOXP-1023）。"
  [news?]
  (let [t (long (now))
        news (when news? (read-news (slurp *in*)))
        p (tl/plan {:now t :news news :current (read-edn* (telop-file "current.edn"))})]
    (when (:pending p) (write-atomic! (telop-file "pending.edn") (:pending p)))
    (telop-log! {:at t :cmd :plan :action (:action p) :slot (tl/slot-of t) :in (count (:news news))
                 :news (mapv #(select-keys % [:n :feed :title :link :at :score]) (get-in p [:pending :news]))})
    (println (pr-str (plan-output p)))))

(defn telop-fail-store! [t reason]
  (let [store (tl/fail-store {:pending (read-edn* (telop-file "pending.edn")) :current (read-edn* (telop-file "current.edn"))
                              :now t :reason reason})]
    (write-atomic! (telop-file "current.edn") store)
    (fs/delete-if-exists (telop-file "pending.edn"))
    store))

(defn telop-paper!
  "標準入力 = 中継が取った本文 {:slot :bodies [{:n :text}]}（§7.11.5）。材料を pending に足し、紙を標準出力に出す。
  S が合わなければ失敗にして {:action :fail} を出す。"
  []
  (let [t (long (now))
        r (tl/attach (read-edn* (telop-file "pending.edn")) (read-news (slurp *in*)))]
    (if-let [pd (:pending r)]
      (do (write-atomic! (telop-file "pending.edn") pd)
          (telop-log! {:at t :cmd :paper :slot (:slot pd) :basis (mapv (juxt :n :basis) (:news pd))})
          (println (pr-str (assoc (tl/paper pd) :action :write))))
      (let [store (telop-fail-store! t (:fail r))]
        (telop-log! {:at t :cmd :fail :reason (:reason store)})
        (println (pr-str {:action :fail :reason (:reason store)}))))))

(defn telop-accept!
  "標準入力 = Sol の返事。検査して current を差し替える（§7.8.3）。"
  []
  (let [t (long (now)) text (slurp *in*)
        pending (read-edn* (telop-file "pending.edn"))
        store (tl/accept {:pending pending :text text :now t :current (read-edn* (telop-file "current.edn"))})]
    (write-atomic! (telop-file "current.edn") store)
    (fs/delete-if-exists (telop-file "pending.edn"))
    (telop-log! {:at t :cmd :accept :raw (subs text 0 (min 4000 (count text))) :pick (tl/parse-pick text)
                 :result (merge (select-keys store [:status :reason :dropped]) (when (= :ok (:status store)) {:entry (first (:shelf store))}))
                 :material (some #(when (= (tl/parse-pick text) (:n %)) (select-keys % [:link :basis :material])) (:news pending))})
    (println (pr-str (merge (select-keys store [:status :reason :dropped]) {:shelf (count (:shelf store))})))))

(defn telop-fail!
  "書かせられなかった（§7.11.7: 棚は変えない。書かせられなかった候補は覚えない）。"
  [reason]
  (let [t (long (now))
        store (telop-fail-store! t (keyword (or reason "unknown")))]
    (telop-log! {:at t :cmd :fail :reason (:reason store)})
    (println (pr-str (select-keys store [:status :reason])))))

(defn telop-for
  "T0 の動画にめくる面（[{:head :name :lines}]、§7.11.8）。出す便りが無い・読めない・失敗したら空（時計だけ）。"
  [t0]
  (try
    (tl/pages (tl/mode {:current (read-edn* (telop-file "current.edn")) :t0 t0}))
    (catch Exception e (log "telop skipped:" (or (ex-message e) (str e))) [])))

(defn run!
  "at（--at、spec §7.12.4）は --no-device の時だけ。その時は記録 state/ を書かない。"
  [{:keys [seconds no-device at]}]
  (let [c (cfg) start (now)
        t0 (or at (v/next-t0 (long start) (:gen-margin c)))
        lk (looks t0)
        base (fs/file home "base" u/idle-name)
        n (* 6 (:wait-hours c))]
    (when-not (= (:idle-sha c) (sha256 base)) (throw (ex-info "base video sha256 mismatch" {})))
    (log "T0" t0 (v/hhmm t0) "looks" (pr-str lk))
    (doseq [l (distinct (concat (wait-pieces t0 n) (alone-pieces t0 n)))] (ensure-wait! c l))
    (let [alone (ensure-alone-wait! c t0)
          tel(when-not seconds (not-empty (telop-for t0)))
          used (volatile! tel)
          _ (log "telop" (pr-str (mapv :head tel)))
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
                                :wait-file (:file alone) :wait-sha (:sha alone)
                                :idle-sha (:idle-sha c) :dev (real-device c)})))
          rec (merge result {:telop (when-let [x @used] {:label (:head (first x)) :items (count (distinct (map :name x))) :pages (count x)})
                             :t0 t0 :look (:clock lk) :start start :built built :end (now) :lead lead :file name :sha sha
                             :ready-sec (or (:ready-sec result) (:ready-sec prev))})]
      (when-not at
        (fs/create-dirs (fs/parent (state-file)))
        (spit (state-file) (pr-str rec))
        (spit (fs/file home "state" "history.edn") (str (pr-str rec) "\n") :append true))
      (log "result" (pr-str rec))
      (when-not (#{:ok :no-device-mode} (:result result)) (System/exit 2)))))

(defn -main [& args]
  (let [at (some->> args (drop-while #(not= "--at" %)) second parse-at)
        flags {:seconds (some #{"--seconds"} args) :no-device (some #{"--no-device"} args) :at at}]
    (when (and at (not (:no-device flags)))
      (println "--at is only for --no-device (spec §7.12.4)") (System/exit 64))
    (case (first args)
      "prepare-wait" (with-lock #(prepare-wait! (cfg) (if (some #{"--night"} args) :night :day)))
      "run" (with-lock #(run! flags))
      "telop-plan" (telop-plan! (some #{"--news"} args))
      "telop-accept" (telop-accept!)
      "telop-paper" (telop-paper!)
      "telop-fail" (telop-fail! (second args))
      "preview" (let [t (long (now)) d (cond-> {:date (v/date-label t) :clock (v/hhmm t)} (v/night? t) (assoc :night true))
                      tel (telop-for t)]
                  (render-svg! (if (seq tel) (tl/page-svg (assoc d :page (first tel))) (v/clock-svg d)) (fs/file (second args))))
      (do (println "usage: <prepare-wait|run|preview OUT.png|telop-plan|telop-paper|telop-accept|telop-fail REASON> [--seconds] [--no-device] [--at YYYY-MM-DDTHH:MM] [--night]") (System/exit 64)))))
