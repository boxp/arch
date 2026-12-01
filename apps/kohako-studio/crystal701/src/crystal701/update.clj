(ns crystal701.update
  "BOXP-888: 1 回の差し替え手順（接続 → 書込 → 入替 → 取り出し）。
  端末の操作は ctx の :dev に渡す関数だけで行う（本物は crystal701.main、テストは偽の端末）。
  決まり R1〜R3・R6・R7 は crystal701-clock-spec（vault）の §3。"
  (:require [clojure.string :as str]))

(def device-id "10d6:1101")
(def device-label "ActDisk")
(def device-uuid "30B3-0FEA")
(def idle-name "kohako-idle-home.mp4")
(def wait-name "kohako-wait.mp4")

(defn video? [name] (str/ends-with? (str/lower-case name) ".mp4"))
(defn ours? [name]
  (or (re-matches #"kohako-clock-[^/]+\.(mp4|new)" name) (= name wait-name) (= name "kohako-wait.new")))

(defn- log [ctx & xs] ((:log ctx) (str/join " " xs)))
(defn- dev [ctx k & args] (apply (get-in ctx [:dev k]) args))

(defn- remove-idle!
  "R6: base の写しと端末の両方が既知の sha256 の時だけ kohako-idle-home.mp4 を外す。"
  [ctx]
  (when (some #{idle-name} (dev ctx :list))
    (let [want (:idle-sha ctx)]
      (when-not (and want (= want (dev ctx :base-copy-sha)) (= want (dev ctx :sha idle-name)))
        (throw (ex-info "idle video has no verified copy on host" {:step :idle})))
      (dev ctx :delete! idle-name)
      (log ctx "removed" idle-name "(verified copy kept on host)"))))

(defn- put-verified!
  "src を tmp 名で書き、読み戻しで照合してから final 名にする。書きかけは .mp4 にしない。"
  [ctx src sha tmp final]
  (dev ctx :copy! src tmp)
  (dev ctx :sync!)
  (when-not (= sha (dev ctx :sha tmp))
    (dev ctx :delete! tmp)
    (throw (ex-info "readback sha256 mismatch" {:step :verify :file tmp})))
  (doseq [f (dev ctx :list) :when (and (ours? f) (video? f) (not= f final))]
    (dev ctx :delete! f))
  (dev ctx :rename! tmp final)
  (dev ctx :sync!))

(defn- write-clock! [ctx]
  (doseq [f (dev ctx :list) :when (and (ours? f) (not (video? f)))] (dev ctx :delete! f))
  (remove-idle! ctx)
  (put-verified! ctx (:clock-file ctx) (:clock-sha ctx) (str/replace (:clock-name ctx) #"\.mp4$" ".new") (:clock-name ctx)))

(defn- fallback!
  "更新待ち動画だけにする。"
  [ctx]
  (doseq [f (dev ctx :list) :when (and (ours? f) (not= f wait-name))] (dev ctx :delete! f))
  (remove-idle! ctx)
  (when-not (and (some #{wait-name} (dev ctx :list)) (= (:wait-sha ctx) (dev ctx :sha wait-name)))
    (put-verified! ctx (:wait-file ctx) (:wait-sha ctx) "kohako-wait.new" wait-name))
  (dev ctx :sync!))

(defn ejectable
  "R3: 根の動画が 1 本だけで、検査済みの時計動画か更新待ち動画なら その種類、さもなくば nil。"
  [ctx mode]
  (let [vids (filter video? (dev ctx :list))]
    (when (= 1 (count vids))
      (let [v (first vids)]
        (cond
          (and (= mode :clock) (= v (:clock-name ctx)) (= (:clock-sha ctx) (dev ctx :sha v))) :clock
          (and (= v wait-name) (= (:wait-sha ctx) (dev ctx :sha v))) :wait)))))

(defn- umount-ok?
  "R5: アンマウントに失敗したら false。マウント中の端末は取り出さない。"
  [ctx]
  (try (dev ctx :umount!) true
       (catch Exception e (log ctx "umount failed; not ejecting" (ex-message e)) false)))

(defn- prepare
  "mode の動画だけにして R3 を確かめ、eject してよい種類を返す（だめなら nil）。"
  [ctx mode]
  (let [fb (when (= mode :wait)
             (try (fallback! ctx) true
                  (catch Exception e (log ctx "fallback failed:" (ex-message e)) false)))]
    (or (try (ejectable ctx mode) (catch Exception _ nil))
        (do (log ctx "R3 not satisfied (screen stays on 接続中)" (pr-str fb)) nil))))

(defn run!
  "1 回の差し替え。戻り値 {:result kw :shown :clock|:wait|nil :ready-sec n}。例外は投げない。"
  [ctx]
  (let [{:keys [t0 delta now sleep-until]} ctx
        late? #(> (now) (+ (- t0 delta) 5))
        {:keys [state id]} (dev ctx :port-state)]
    (cond
      (not (or (= state "not attached") (= id device-id)))
      (do (log ctx "port5 is neither empty nor 701:" state id) {:result :port-busy})

      :else
      (let [start (now)
            d (try (when (= state "not attached") (dev ctx :toggle-port!))
                   (dev ctx :wait-device)
                   (catch Exception e (log ctx "port5 toggle / wait failed" (ex-message e)) nil))
            mount! #(try (dev ctx :mount! (:dev d)) true
                         (catch Exception e (log ctx "mount failed" (ex-message e)) false))]
        (cond
          (nil? d) (do (log ctx "701 did not appear") {:result :no-device})
          (not (and (= device-id (:id d)) (= device-label (:label d)) (= device-uuid (:uuid d))))
          (do (log ctx "unexpected device" (pr-str d)) {:result :wrong-device})
          (not (mount!)) {:result :mount-failed}
          :else
          (let [wrote (try (write-clock! ctx) true
                           (catch Exception e (log ctx "write failed:" (ex-message e)) false))
                mode (if (and wrote (not (late?))) :clock :wait)
                _ (when (and wrote (= mode :wait)) (log ctx "late; showing wait video"))
                shown (prepare ctx mode)
                ready (now)
                ;; [見せる種類 アンマウント済みか]
                [shown unmounted]
                (if-not (umount-ok? ctx)
                  [shown false]
                  (do (when (= shown :clock) (sleep-until (- t0 delta)))
                      ;; R3: アンマウントや待ちで T0+5 秒を過ぎたら時計動画は出さず、更新待ち動画に替える
                      (if (and (= shown :clock) (late?))
                        (do (log ctx "late before eject; switching to wait video")
                            (if (mount!)
                              (let [s (prepare ctx :wait)] [s (umount-ok? ctx)])
                              [nil true]))
                        [shown true])))]
            (cond
              (not unmounted) {:result :umount-failed :ready-sec (- ready start)}
              (not shown) {:result :not-ejected :ready-sec (- ready start)}
              :else
              (try (dev ctx :eject! (:dev d))
                   (log ctx "ejected showing" (name shown))
                   {:result (if (= shown :clock) :ok :wait) :shown shown :ready-sec (- ready start)}
                   (catch Exception e
                     (log ctx "eject failed" (ex-message e))
                     {:result :eject-failed :ready-sec (- ready start)})))))))))
