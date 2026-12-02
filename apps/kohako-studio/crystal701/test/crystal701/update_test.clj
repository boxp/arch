(ns crystal701.update-test
  "偽の端末で、各段で失敗する全経路を列挙して決まり R1〜R3・R6・R7 を確かめる（spec §3 の例）。"
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [crystal701.update :as u]))

(def t0 1000)
(def good-dev {:dev "/dev/sdi" :id "10d6:1101" :label "ActDisk" :uuid "30B3-0FEA"})
(def src {"/h/clock.mp4" "CLOCK" "/h/wait.mp4" "WAIT"})
(def sha {"CLOCK" "c-sha" "WAIT" "w-sha" "IDLE" "i-sha" "OLD" "o-sha"})

(defn fake
  "opts: :port {:state :id} :appear dev|nil :fail #{op} :corrupt #{name} :clock-at 書込にかかる秒 :files 初期の端末
  :base-copy-sha :umount-sec アンマウントにかかる秒"
  [opts]
  (let [st (atom {:files (or (:files opts) {"kohako-idle-home.mp4" "IDLE" "PICTURES/a.jpg" "JPG"})
                  :clock (- t0 60) :ops [] :mounted false :ejected nil})
        op! (fn [k] (swap! st update :ops conj k)
              (when (contains? (:fail opts) k) (throw (ex-info (str "fail " k) {}))))
        root (fn [] (->> (keys (:files @st)) (remove #(str/includes? % "/")) sort vec))]
    {:st st
     :ctx {:t0 t0 :delta 0
           :now #(:clock @st)
           :sleep-until (fn [t] (swap! st update :clock max t))
           :log (fn [_])
           :clock-file "/h/clock.mp4" :clock-sha "c-sha" :clock-name "kohako-clock-20261201-2230.mp4"
           :wait-file "/h/wait.mp4" :wait-sha "w-sha" :idle-sha "i-sha"
           :dev {:port-state (fn [] (or (:port opts) {:state "not attached"}))
                 :toggle-port! (fn [] (op! :toggle))
                 :wait-device (fn [] (op! :wait) (if (contains? opts :appear) (:appear opts) good-dev))
                 :mount! (fn [_] (op! :mount) (swap! st assoc :mounted true))
                 :umount! (fn [] (op! :umount)
                            (swap! st #(-> % (assoc :mounted false) (update :clock + (get opts :umount-sec 0)))))
                 :list (fn [] (op! :list) (root))
                 :sha (fn [n] (op! :sha) (sha (get-in @st [:files n])))
                 :base-copy-sha (fn [] (get opts :base-copy-sha "i-sha"))
                 :copy! (fn [s n] (op! :copy)
                          (swap! st assoc-in [:files n] (if (contains? (:corrupt opts) n) "BAD" (src s)))
                          (when (= s "/h/clock.mp4") (swap! st update :clock + (get opts :clock-at 20))))
                 :delete! (fn [n] (op! :delete) (swap! st update :files dissoc n))
                 :rename! (fn [a b] (op! :rename) (swap! st update :files #(-> % (assoc b (% a)) (dissoc a))))
                 :sync! (fn [] (op! :sync))
                 :eject! (fn [d] (op! :eject) (swap! st assoc :ejected [d (:clock @st) (root)]))}}}))

(defn- run [opts] (let [{:keys [st ctx]} (fake opts) r (u/run! ctx)] [r @st]))

(defn- root-videos [st] (filter u/video? (remove #(str/includes? % "/") (keys (:files st)))))

(defn- r3-holds?
  "R3: eject したなら、その時の根の動画は 1 本で、時計動画（T0±5 秒）か更新待ち動画。eject しないなら接続のまま。"
  [[r st]]
  (if-let [[_ at files] (:ejected st)]
    (let [vids (filter u/video? files)]
      (and (= 1 (count vids))
           (or (and (= ["kohako-clock-20261201-2230.mp4"] vids) (= "CLOCK" (get-in st [:files (first vids)]))
                    (<= (abs (- at t0)) 5))
               (and (= ["kohako-wait.mp4"] vids) (= "WAIT" (get-in st [:files (first vids)]))))))
    (not= :ok (:result r))))

(deftest happy-path
  (let [[r st] (run {})]
    (is (= :ok (:result r)))
    (is (= ["kohako-clock-20261201-2230.mp4"] (root-videos st)) "時計動画 1 本だけ")
    (is (= "JPG" (get-in st [:files "PICTURES/a.jpg"])) "R7: PICTURES は触らない")
    (is (= t0 (second (:ejected st))) "T0 ちょうどに eject")
    (is (false? (:mounted st)))
    (is (r3-holds? [r st]))))

(deftest second-run-replaces-old-clock
  (let [[r st] (run {:port {:state "configured" :id "10d6:1101"}
                     :files {"kohako-clock-20261201-2220.mp4" "OLD" "kohako-clock-x.new" "OLD" "PICTURES/a.jpg" "JPG"}})]
    (is (= :ok (:result r)))
    (is (not (some #{:toggle} (:ops st))) "R2: 701 が既につながっていれば切り替えない")
    (is (= ["kohako-clock-20261201-2230.mp4"] (root-videos st)))
    (is (= #{"kohako-clock-20261201-2230.mp4" "PICTURES/a.jpg"} (set (keys (:files st)))))))

(deftest refuses-other-devices
  (testing "port5 に 701 以外 → 切り替えず書かない"
    (let [[r st] (run {:port {:state "configured" :id "05e3:0749"}})]
      (is (= :port-busy (:result r)))
      (is (empty? (:ops st)))))
  (testing "701 が現れない"
    (let [[r st] (run {:appear nil})]
      (is (= :no-device (:result r)))
      (is (not (some #{:mount :copy :eject} (:ops st))))))
  (doseq [k [:id :label :uuid]]
    (testing (str k " 違い → マウントしない")
      (let [[r st] (run {:appear (assoc good-dev k "x")})]
        (is (= :wrong-device (:result r)))
        (is (not (some #{:mount :eject} (:ops st))))))))

(deftest write-failures-fall-back
  (testing "照合不一致 → 更新待ち動画だけで eject"
    (let [[r st] (run {:corrupt #{"kohako-clock-20261201-2230.new"}})]
      (is (= :wait (:result r)))
      (is (= ["kohako-wait.mp4"] (root-videos st)))
      (is (r3-holds? [r st]))))
  (testing "入替完了が T0+6 秒 → 更新待ち動画"
    (let [[r st] (run {:clock-at 66})]
      (is (= :wait (:result r)))
      (is (= ["kohako-wait.mp4"] (root-videos st)))))
  (testing "退避も失敗 → eject しない"
    (let [[r st] (run {:corrupt #{"kohako-clock-20261201-2230.new" "kohako-wait.new"}})]
      (is (= :not-ejected (:result r)))
      (is (nil? (:ejected st)))
      (is (false? (:mounted st)) "R5: アンマウントして終える")
      (is (empty? (filter #(str/ends-with? % ".mp4") (filter #(str/starts-with? % "kohako-clock") (keys (:files st)))))
          "書きかけを .mp4 にしない"))))

(deftest idle-video-needs-verified-copy
  (testing "写しが無い → 外さない、R3 を満たせないので eject しない"
    (let [[r st] (run {:base-copy-sha nil})]
      (is (= :not-ejected (:result r)))
      (is (= "IDLE" (get-in st [:files "kohako-idle-home.mp4"])))))
  (testing "写しの sha256 が違う → 外さない"
    (let [[_ st] (run {:base-copy-sha "zzz"})]
      (is (= "IDLE" (get-in st [:files "kohako-idle-home.mp4"]))))))

(deftest every-failure-point-keeps-rules
  (doseq [k [:toggle :wait :mount :list :sha :copy :delete :rename :sync :umount :eject]
          files [nil {"PICTURES/a.jpg" "JPG"}]]
    (testing (str "失敗 " k)
      (let [res (try (run {:fail #{k} :files files}) (catch Exception e [{:result :threw :msg (ex-message e)} nil]))
            [r st] res]
        (is (not= :threw (:result r)) "例外を外へ出さない")
        (is (r3-holds? res) (pr-str r (:files st)))
        (is (= "JPG" (get-in st [:files "PICTURES/a.jpg"])) "R7")
        (if (= k :umount)
          (is (nil? (:ejected st)) "R5: アンマウントできなければ eject しない")
          (is (false? (:mounted st))))))))

(deftest umount-failure-never-ejects
  (let [[r st] (run {:fail #{:umount}})]
    (is (= :umount-failed (:result r)))
    (is (nil? (:ejected st)))
    (is (not (some #{:eject} (:ops st))))))

(deftest late-after-umount-switches-to-wait
  (testing "入替完了は T0+4 秒だが、アンマウントに 3 秒かかり T0+7 秒 → 時計動画を出さず更新待ち動画で eject"
    (let [[r st] (run {:clock-at 64 :umount-sec 3})]
      (is (= :wait (:result r)))
      (is (= ["kohako-wait.mp4"] (root-videos st)))
      (is (false? (:mounted st)))
      (is (r3-holds? [r st]))))
  (testing "その再マウントも失敗 → eject しない"
    (let [{:keys [st ctx]} (fake {:clock-at 64 :umount-sec 3})
          n (atom 0)
          ctx (update-in ctx [:dev :mount!] (fn [f] (fn [d] (when (= 2 (swap! n inc)) (throw (ex-info "x" {}))) (f d))))
          r (u/run! ctx)]
      (is (= :not-ejected (:result r)))
      (is (nil? (:ejected @st)))))
  (testing "アンマウントに 30 秒かかっても T0 前に終われば時計動画"
    (let [[r st] (run {:umount-sec 30})]
      (is (= :ok (:result r)))
      (is (= t0 (second (:ejected st)))))))
