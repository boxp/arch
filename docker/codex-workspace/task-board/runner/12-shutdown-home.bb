
(defn drain-in-flight! []
  (doseq [[ticket-id f] @in-flight-futures]
    (try @f
         (catch Exception e
           (log! (str "error completing " ticket-id ": " (.getMessage e))))))
  (reset! in-flight-futures {}))

;; 段 2a: the home apply port (home_apply.bb). Writes go through the
;; runner's locks in the order of move-card!: ticket mutex, board mutex, vault
;; writer lock, ticket file lock. Closed unless both settings exist.
(def home-apply-module-path (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "home_apply.bb")))
(def home-apply-loaded?
  (delay (try (load-file home-apply-module-path) true
              (catch Throwable e (log! (str "home apply module unavailable: " (.getMessage e))) false))))

(defn- with-ticket-file-lock [ticket-id f]
  (if ticket-id
    (do @todo-module-loaded?
        ((or (resolve 'task-board-todos/with-lock) (fn [_ f] (f))) (ticket-path ticket-id) f))
    (f)))

(defn- review-no-links? [root path]
  (and (.startsWith path root)
       (loop [p root parts (seq (iterator-seq (.iterator (.relativize root path))))]
         (if-let [part (first parts)]
           (let [child (.resolve p part)]
             (and (not (java.nio.file.Files/isSymbolicLink child))
                  (recur child (next parts))))
           true))))

(defn- apply-review! [source adding? sha f]
  ;; Only the derived Reviews note is ever replaced. Stay within the notes reader's limit.
  (let [root (.toAbsolutePath (.normalize (fs/path (vault))))
        original (.normalize (.resolve root source))
        target (.normalize (.resolve root (str "Reviews/" source ".review.md")))
        limit (* 2 1024 1024)]
    (cond
      (not (and (review-no-links? root original) (review-no-links? root target)))
      {:result :rejected :reason "bad_path"}
      (not (fs/regular-file? original)) {:result :rejected :reason "no_source"}
      (and sha (not= sha (salvage-sha256 original))) {:result :conflict :reason "note_changed"}
      (and (not adding?) ((resolve 'home-apply/conflict-copy?) target))
      @(resolve 'home-apply/conflict-copy-held)
      (and (fs/exists? target) (or (not (fs/regular-file? target)) (> (fs/size target) limit)))
      {:result :held :reason "invalid_review"}
      :else
      (let [lines (when (fs/exists? target) (vec (read-lines target)))]
        (if (and lines (not= "# コメント（kohako-review/v1）" (first lines)))
          {:result :held :reason "invalid_review"}
          (let [out (f (or lines []))
                next-lines (:lines out)]
            (cond
              (not next-lines) out
              (> (alength (.getBytes (str (str/join "\n" next-lines) "\n") "UTF-8")) limit)
              {:result :held :reason "review_too_large"}
              :else (do (write-lines! target next-lines) (dissoc out :lines)))))))))

(defn home-apply-env [token ledger-path]
  {:token token
   :ledger-path ledger-path
   :review! (fn [source adding? sha f]
              (binding [*fail-throws?* true]
                (with-vault-writer-lock
                  (fn [] (apply-review! source adding? sha f)))))
   :reorder! (fn [ticket-id f]
               (binding [*fail-throws?* true]
               (locking (if ticket-id (ticket-mutex ticket-id) board-mutex)
                 (locking board-mutex
                   (with-vault-writer-lock
                    (fn []
                      (with-ticket-file-lock
                       ticket-id
                       (fn []
                         (let [path (board-path)
                               out (if ((resolve 'home-apply/conflict-copy?) path)
                                     @(resolve 'home-apply/conflict-copy-held)
                                     (f (vec (read-lines path))))]
                           (when (= :applied (:result out))
                             (write-lines! path (:lines out)))
                           (dissoc out :lines))))))))))
   ;; 段 2b-1: title / priority. The ticket is written before the board; a retry of
   ;; the same op id finds the op mark in Notes and writes only the board.
   :edit! (fn [ticket-id f]
            (binding [*fail-throws?* true]
              (locking (ticket-mutex ticket-id)
                (locking board-mutex
                  (with-vault-writer-lock
                   (fn []
                     (with-ticket-file-lock
                      ticket-id
                      (fn []
                        (let [bpath (board-path)
                              tpath (ticket-path ticket-id)
                              copy? (resolve 'home-apply/conflict-copy?)]
                          (cond
                            (or (copy? bpath) (copy? tpath)) @(resolve 'home-apply/conflict-copy-held)
                            (not (fs/exists? tpath)) {:result :rejected :reason "no_ticket"}
                            :else
                            (let [out (f {:board (vec (read-lines bpath))
                                          :ticket (vec (read-lines tpath))
                                          :date (today)})]
                              (when (= :applied (:result out))
                                (when (:ticket out) (write-lines! tpath (:ticket out)))
                                (when (:board out) (write-lines! bpath (:board out))))
                              (dissoc out :board :ticket))))))))))))
   ;; 段 2b-3a: move. The same locks and checks as edit; the function gets a new rev and
   ;; whether the ticket run lock exists. Ticket first, then board; a retry of the same op
   ;; id finds the op mark in Notes and writes only the board. The ticket guard (the one
   ;; acquire-lock! creates the run lock under, e.g. for the resume check) is held from the
   ;; run-lock read to the last write, outermost per the lock layers (guard -> mutexes ->
   ;; vault writer), so no run lock can appear between the read and the write.
   :move! (fn [ticket-id f]
            (binding [*fail-throws?* true]
             (with-ticket-lock-guard
              ticket-id
              (fn []
              (locking (ticket-mutex ticket-id)
                (locking board-mutex
                  (with-vault-writer-lock
                   (fn []
                     (with-ticket-file-lock
                      ticket-id
                      (fn []
                        (let [bpath (board-path)
                              tpath (ticket-path ticket-id)
                              copy? (resolve 'home-apply/conflict-copy?)]
                          (cond
                            (or (copy? bpath) (copy? tpath)) @(resolve 'home-apply/conflict-copy-held)
                            (not (fs/exists? tpath)) {:result :rejected :reason "no_ticket"}
                            :else
                            (let [out (f {:board (vec (read-lines bpath))
                                          :ticket (vec (read-lines tpath))
                                          :date (today) :rev (new-rev)
                                          :running? (fs/exists? (lock-path ticket-id))})]
                              (when (= :applied (:result out))
                                (when (:ticket out) (write-lines! tpath (:ticket out)))
                                (when (:board out) (write-lines! bpath (:board out))))
                              (dissoc out :board :ticket))))))))))))))
   ;; 段 2b-2b: create. Board mutex, vault writer lock, then the board file lock the helper's
   ;; with-board-lock takes (task_board_todos with-lock), so a helper `create` in this pod
   ;; numbers after us. The ticket file is created only when absent (never overwritten).
   :create! (fn [op-id f]
              (binding [*fail-throws?* true]
                (locking board-mutex
                  (with-vault-writer-lock
                   (fn []
                     @todo-module-loaded?
                     ((or (resolve 'task-board-todos/with-lock) (fn [_ f] (f)))
                      (board-path)
                      (fn []
                        (let [bpath (board-path)
                              tdir (fs/path (vault) "Tickets")]
                          (if ((resolve 'home-apply/conflict-copy?) bpath)
                            @(resolve 'home-apply/conflict-copy-held)
                            (let [files (when (fs/directory? tdir)
                                          (filter #(re-matches #"BOXP-\d+\.md" (str (fs/file-name %))) (fs/list-dir tdir)))
                                  mark (str ": " ((resolve 'home-apply/create-mark) op-id))
                                  marked (some (fn [p]
                                                 (let [ls (read-lines p)]
                                                   (when (some #(and (str/starts-with? % "- ") (str/ends-with? % mark)) ls)
                                                     {:id (str/replace (str (fs/file-name p)) #"\.md$" "")
                                                      :rev (some #(second (re-matches #"board_rev:\s*(\S+)\s*" %)) ls)})))
                                               files)
                                  out (f {:board (vec (read-lines bpath))
                                          :ticket-numbers (set (keep #(some-> (re-find #"\d+" (str (fs/file-name %))) parse-long) files))
                                          :marked marked :date (today) :rev (new-rev)})]
                              (if-not (= :applied (:result out))
                                (dissoc out :board :new-ticket)
                                (let [created? (or (nil? (:new-ticket out))
                                                   (let [target (fs/path tdir (str (:ticket out) ".md"))
                                                         tmp (fs/path tdir (str "." (:ticket out) ".md." (random-uuid) ".tmp"))]
                                                     (spit (str tmp) (str (str/join "\n" (:new-ticket out)) "\n"))
                                                     (try (java.nio.file.Files/createLink target tmp) true
                                                          (catch java.nio.file.FileAlreadyExistsException _ false)
                                                          (finally (fs/delete-if-exists tmp)))))]
                                  (if-not created?
                                    {:result :conflict :reason "id_taken"}
                                    (do (when (:board out) (write-lines! bpath (:board out)))
                                        (dissoc out :board :new-ticket)))))))))))))))
   :note! (fn [ticket-id text]
            (binding [*fail-throws?* true]
              ;; A note is never held by an Obsidian Sync conflict copy: held would leave the
              ;; text only in the browser. Appending one bullet does not touch the copy.
              (if-not (fs/exists? (ticket-path ticket-id))
                {:result :rejected :reason "no_ticket"}
                (do (append-note-once! ticket-id (str/join " " (take 2 (str/split text #" "))) text)
                    {:result :applied}))))})

(defn maybe-start-home-apply!
  ([] (maybe-start-home-apply! (into {} (System/getenv))))
  ([env-map]
  (when-let [cfg (and (get env-map "CODEX_TASK_BOARD_HOME_APPLY_PORT")
                      @home-apply-loaded?
                      ((resolve 'home-apply/settings) env-map))]
    ;; A bind failure (port in use etc.) only leaves the apply port closed;
    ;; the runner's poll loop must still start.
    (try
      ((resolve 'home-apply/start!) cfg (home-apply-env (:token cfg) (str (fs/path (root) "home-apply" "ops.jsonl"))))
      (log! (str "home apply port listening on " (:port cfg)))
      (catch Throwable e
        (log! (str "home apply port not started: " (.getMessage e))))))))
