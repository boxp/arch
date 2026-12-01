(ns crystal701.main
  "BOXP-888: golyat-4 で動かす入口。取得 → 重ね絵 → 書き出し → 差し替え（crystal701.update）。
  使い方: bb -cp src -m crystal701.main <prepare-wait|run|preview> [--seconds] [--no-device]"
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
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

;; ---------- 取得 ----------

(defn fetch [url]
  (let [r (http/get url {:timeout 5000 :throw false})]
    (when-not (= 200 (:status r)) (throw (ex-info (str "HTTP " (:status r)) {})))
    (when (> (count (:body r)) 1048576) (throw (ex-info "too large" {})))
    (:body r)))

(defn status-now [c t]
  (let [q (try (v/parse-quota (fetch (:quota-url c)) (* 1000 t)) (catch Exception e (log "quota unavailable:" (or (ex-message e) (str e))) nil))
        b (try (v/parse-board (json/parse-string (fetch (:board-url c)))) (catch Exception e (log "board unavailable:" (or (ex-message e) (str e))) nil))]
    (v/status-view q b (long t))))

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

(defn build-clock!
  "T0 から clock-sec 秒の時計区間を書き出し、更新待ち区間をつなぐ。戻り値 {:file :sha}。"
  [c t0 status seconds?]
  (let [dir (fs/file home "work") _ (fs/delete-tree dir) _ (fs/create-dirs dir)
        sched (if seconds?
                (vec (for [s (range (:clock-sec c))] {:at (+ t0 s) :dur 1}))
                (v/clock-schedule t0 (:clock-sec c)))
        pngs (vec (pmap (fn [[i {:keys [at]}]]
                          (let [f (fs/file dir (format "m%04d.png" i))]
                            (render-png (merge status {:date (v/date-label at) :clock (v/hhmm at)
                                                       :seconds (when seconds? (v/hhmmss at))}) f)
                            f))
                        (map-indexed vector sched)))
        lst (fs/file dir "list.txt")
        body (fs/file dir "body.mp4") out (fs/file dir "clock.mp4") cat (fs/file dir "cat.txt")]
    (spit lst (str "ffconcat version 1.0\n"
                   (apply str (map (fn [f {:keys [dur]}] (str "file '" f "'\nduration " dur "\n")) pngs sched))
                   "file '" (last pngs) "'\n"))
    (ffmpeg "-stream_loop" "-1" "-i" (str (fs/file home "base" u/idle-name)) "-f" "concat" "-safe" "0" "-i" (str lst)
            "-filter_complex" "[1:v]format=rgba[o];[0:v][o]overlay=eof_action=repeat,format=yuv420p"
            "-t" (str (:clock-sec c))
            (concat x264 ["-preset" "veryfast" "-crf" "23" "-maxrate" "1200k" "-bufsize" "2400k" "-g" "60" (str body)]))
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

(defn run! [{:keys [seconds no-device]}]
  (let [c (cfg) start (now)
        t0 (v/next-t0 (long start) (:gen-margin c))
        base (fs/file home "base" u/idle-name)
        wait (fs/file home "wait" "wait.mp4")]
    (when-not (= (:idle-sha c) (sha256 base)) (throw (ex-info "base video sha256 mismatch" {})))
    (log "T0" t0 (v/hhmm t0))
    (let [status (status-now c start)
          _ (log "status" (pr-str (dissoc status :stale)))
          {:keys [file sha]} (build-clock! c t0 status seconds)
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
          rec (merge result {:t0 t0 :start start :built built :end (now) :lead lead :file name :sha sha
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
      "preview" (let [t (long (now))]
                  (render-png (merge (status-now (cfg) t) {:date (v/date-label t) :clock (v/hhmm t)}) (fs/file (second args))))
      (do (println "usage: <prepare-wait|run|preview OUT.png> [--seconds] [--no-device]") (System/exit 64)))))
