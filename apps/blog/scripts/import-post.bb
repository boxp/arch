#!/usr/bin/env bb
;; BOXP-1297: Obsidian の公開用原稿を 1 本だけ apps/blog の記事として取り込む。
;; 仕様: Obsidian Projects/blog-b0xp-io/spec.md 3 章。vault 全体とは連携しない。
;;
;;   bb scripts/import-post.bb --vault <vault ルート> --note <vault 内の原稿.md> --slug <slug>
;;                            [--out <posts ディレクトリ>] [--force] [--dry-run]
;;
;; 原稿の frontmatter に blog_publish: true があり、私的情報らしい文字列・ノートへのリンク・
;; Obsidian コメント・メタデータ付き画像が無いときだけ、src/content/posts/<slug>/ に
;; index.md と参照された画像だけを書き出す。検査をすべて通してから書くので、失敗時は何も書かない。
(require '[babashka.fs :as fs]
         '[clj-yaml.core :as yaml]
         '[clojure.string :as str])

(def max-image-bytes (* 5 1024 1024))
(def image-exts #{"png" "jpg" "jpeg" "webp" "gif" "svg" "avif"})
(def slug-re #"^[a-z0-9]+(-[a-z0-9]+)*$")
(def date-re #"^\d{4}-\d{2}-\d{2}$")

(defn die [& msgs]
  (binding [*out* *err*]
    (doseq [m msgs] (println m)))
  (System/exit 1))

;; ---------- 引数 ----------
(defn parse-args [args]
  (loop [[a & more] args opts {}]
    (case a
      nil opts
      "--vault" (recur (rest more) (assoc opts :vault (first more)))
      "--note" (recur (rest more) (assoc opts :note (first more)))
      "--slug" (recur (rest more) (assoc opts :slug (first more)))
      "--out" (recur (rest more) (assoc opts :out (first more)))
      "--force" (recur more (assoc opts :force true))
      "--dry-run" (recur more (assoc opts :dry-run true))
      ("-h" "--help") (do (println "usage: bb scripts/import-post.bb --vault DIR --note FILE --slug SLUG [--out DIR] [--force] [--dry-run]")
                          (System/exit 0))
      (die (str "unknown argument: " a)))))

;; ---------- 原稿 ----------
(defn split-front [text]
  (let [m (re-matches #"(?s)---\r?\n(.*?)\r?\n---\r?\n?(.*)" text)]
    (when-not m (die "原稿の先頭に frontmatter（--- で囲んだ YAML）がありません"))
    [(nth m 1) (nth m 2) (count (str/split-lines (nth m 1)))]))

(defn ->date-string [v]
  (cond
    (nil? v) nil
    (instance? java.util.Date v)
    (.format (doto (java.text.SimpleDateFormat. "yyyy-MM-dd") (.setTimeZone (java.util.TimeZone/getTimeZone "UTC"))) v)
    :else (str v)))

;; 本文の行を、fenced code の内側かどうかの印付きで返す（行番号は原稿全体での番号）。
(defn body-lines [body offset]
  (loop [[l & more] (str/split-lines body) n (inc offset) fence nil acc []]
    (if (nil? l)
      acc
      (let [m (re-find #"^\s*(```+|~~~+)" l)
            marker (when m (subs (second m) 0 3))]
        (cond
          (and marker (nil? fence)) (recur more (inc n) marker (conj acc {:n n :line l :code true}))
          (and marker (= marker fence)) (recur more (inc n) nil (conj acc {:n n :line l :code true}))
          :else (recur more (inc n) fence (conj acc {:n n :line l :code (some? fence)})))))))

(def private-patterns
  [[#"[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}" "メールアドレス"]
   [#"/home/" "ホームディレクトリのパス"]
   [#"(?i)[A-Z]:\\Users\\" "Windows のユーザーディレクトリのパス"]
   [#"obsidian://" "Obsidian の URI"]
   [#"\bghp_[A-Za-z0-9]{20,}|\bgithub_pat_[A-Za-z0-9_]{20,}|\bgh[ousr]_[A-Za-z0-9]{20,}" "GitHub トークン"]
   [#"\bsk-[A-Za-z0-9_-]{16,}" "API キー（sk-）"]
   [#"\bAKIA[0-9A-Z]{16}\b" "AWS アクセスキー"]
   [#"\bxox[abprs]-[A-Za-z0-9-]{10,}" "Slack トークン"]
   [#"-----BEGIN [A-Z ]*PRIVATE KEY-----" "秘密鍵"]])

(def embed-re #"!\[\[([^\]|#]+)(?:#[^\]|]*)?(?:\|([^\]]*))?\]\]")
(def md-image-re #"!\[([^\]]*)\]\(([^)\s]+)(?:\s+\"[^\"]*\")?\)")

(defn ext [name] (some-> (re-find #"\.([A-Za-z0-9]+)$" name) second str/lower-case))
(defn image-name? [name] (contains? image-exts (ext name)))
(defn external? [target] (re-find #"^(?i)(https?:)?//|^data:" target))

(defn scan-lines [lines vault-abs]
  (let [errors (atom [])]
    (doseq [{:keys [n line code]} lines]
      (doseq [[re label] private-patterns]
        (when (re-find re line)
          (swap! errors conj (str "line " n ": " label "らしい文字列があります"))))
      (when (and vault-abs (str/includes? line vault-abs))
        (swap! errors conj (str "line " n ": vault の絶対パスがあります")))
      (when-not code
        (when (str/includes? line "%%")
          (swap! errors conj (str "line " n ": Obsidian コメント（%% ... %%）があります。原稿から消してください")))
        (doseq [[_ target] (re-seq embed-re line)]
          (when-not (image-name? (str/trim target))
            (swap! errors conj (str "line " n ": 画像以外の埋め込み ![[" target "]] があります"))))
        (let [without-embeds (str/replace line embed-re "")]
          (when (re-find #"\[\[[^\]]*\]\]" without-embeds)
            (swap! errors conj (str "line " n ": ノートへのリンク [[...]] があります（私的なノート名を出さないため拒否）"))))))
    @errors))

;; ---------- 画像 ----------
(defn u8 [^bytes bs i] (bit-and (aget bs i) 0xff))
(defn be32 [bs i] (bit-or (bit-shift-left (u8 bs i) 24) (bit-shift-left (u8 bs (+ i 1)) 16)
                          (bit-shift-left (u8 bs (+ i 2)) 8) (u8 bs (+ i 3))))
(defn le32 [bs i] (bit-or (u8 bs i) (bit-shift-left (u8 bs (+ i 1)) 8)
                          (bit-shift-left (u8 bs (+ i 2)) 16) (bit-shift-left (u8 bs (+ i 3)) 24)))
(defn ascii [^bytes bs i len] (String. bs (int i) (int len) "ISO-8859-1"))

(defn png-problems [^bytes bs]
  (loop [i 8 found []]
    (if (> (+ i 8) (alength bs))
      found
      (let [len (be32 bs i) type (ascii bs (+ i 4) 4)]
        (recur (+ i 12 len)
               (if (#{"eXIf" "tEXt" "iTXt" "zTXt"} type) (conj found (str "PNG の " type " チャンク")) found))))))

(defn jpeg-problems [^bytes bs]
  (loop [i 2 found []]
    (if (or (> (+ i 4) (alength bs)) (not= 0xff (u8 bs i)))
      found
      (let [marker (u8 bs (inc i))]
        (if (or (= marker 0xda) (= marker 0xd9))
          found
          (let [len (bit-or (bit-shift-left (u8 bs (+ i 2)) 8) (u8 bs (+ i 3)))
                seg (ascii bs (+ i 4) (min (max 0 (- len 2)) 29 (max 0 (- (alength bs) i 4))))]
            (recur (+ i 2 len)
                   (cond-> found
                     (and (= marker 0xe1) (str/starts-with? seg "Exif")) (conj "JPEG の Exif")
                     (and (= marker 0xe1) (str/starts-with? seg "http://ns.adobe.com/xap")) (conj "JPEG の XMP")))))))))

(defn webp-problems [^bytes bs]
  (loop [i 12 found []]
    (if (> (+ i 8) (alength bs))
      found
      (let [type (ascii bs i 4) len (le32 bs (+ i 4))]
        (recur (+ i 8 len (if (odd? len) 1 0))
               (if (#{"EXIF" "XMP "} type) (conj found (str "WebP の " (str/trim type) " チャンク")) found))))))

(defn svg-problems [^bytes bs]
  (let [s (String. bs "UTF-8")]
    (cond-> []
      (re-find #"(?i)<script" s) (conj "SVG の <script>")
      (re-find #"(?i)\son[a-z]+\s*=" s) (conj "SVG のイベント属性 on*=")
      (re-find #"(?i)href\s*=\s*[\"'](https?:)?//" s) (conj "SVG の外部参照 href")
      (re-find #"(?i)<foreignObject" s) (conj "SVG の <foreignObject>"))))

(defn image-problems [path]
  (let [bs (fs/read-all-bytes path)]
    (case (ext (str path))
      "png" (png-problems bs)
      ("jpg" "jpeg") (jpeg-problems bs)
      "webp" (webp-problems bs)
      "svg" (svg-problems bs)
      [])))

(defn inside? [base path]
  (let [b (str (fs/canonicalize base)) p (str (fs/canonicalize path))]
    (str/starts-with? p (str b fs/file-separator))))

;; 書き出す画像名。Markdown のリンクとして壊れないよう A-Za-z0-9._- 以外を - にする（仕様 3 章）。
(defn safe-name [name]
  (-> name (str/replace #"[^A-Za-z0-9._-]" "-") (str/replace #"-{2,}" "-")))

(defn resolve-image [vault note-dir target]
  (let [target (str/trim target)]
    (cond
      (or (str/includes? target "..") (fs/absolute? target) (str/includes? target "\\"))
      {:error (str "画像の指定 " target " に .. や絶対パスは使えません")}
      (not (image-name? target))
      {:error (str "画像 " target " の拡張子は使えません（" (str/join "/" (sort image-exts)) "）")}
      :else
      (let [decoded (java.net.URLDecoder/decode (str/replace target "+" "%2B") "UTF-8")
            candidates [(fs/path note-dir decoded) (fs/path vault "attachments" decoded)]
            found (first (filter #(fs/exists? % {:nofollow-links true}) candidates))]
        (cond
          (nil? found) {:error (str "画像 " target " が原稿と同じフォルダにも attachments/ にもありません")}
          (fs/sym-link? found) {:error (str "画像 " target " は symlink です")}
          (not (fs/regular-file? found {:nofollow-links true})) {:error (str "画像 " target " は通常のファイルではありません")}
          (not (inside? vault found)) {:error (str "画像 " target " が vault の外にあります")}
          (> (fs/size found) max-image-bytes) {:error (str "画像 " target " が 5 MiB を超えています")}
          :else
          (let [probs (image-problems found)]
            (if (seq probs)
              {:error (str "画像 " target " にメタデータがあります（" (str/join "、" probs) "）。"
                           "exiftool -all= <file> などで外してから取り込んでください")}
              {:source found :name (safe-name (fs/file-name found))})))))))

;; ---------- 書き出し ----------
(defn yaml-str [s] (str "\"" (-> s (str/replace "\\" "\\\\") (str/replace "\"" "\\\"") (str/replace "\n" "\\n")) "\""))

(defn render-front [{:keys [title description pubDate updatedDate tags draft]}]
  (str/join "\n"
            (concat ["---"
                     (str "title: " (yaml-str title))
                     (str "description: " (yaml-str description))
                     (str "pubDate: " pubDate)]
                    (when updatedDate [(str "updatedDate: " updatedDate)])
                    (when (seq tags) [(str "tags: [" (str/join ", " (map yaml-str tags)) "]")])
                    [(str "draft: " draft) "---" ""])))

(defn rewrite-line [line images]
  (-> line
      (str/replace embed-re (fn [[_ target alt]]
                              (let [{:keys [name]} (get images (str/trim target))]
                                (str "![" (str/trim (or alt "")) "](./" name ")"))))
      (str/replace md-image-re (fn [[whole alt target]]
                                 (if (or (external? target) (nil? (get images target)))
                                   whole
                                   (str "![" alt "](./" (:name (get images target)) ")"))))))

(defn -main [args]
  (let [{:keys [vault note slug out force dry-run]} (parse-args args)
        _ (when-not (and vault note slug) (die "--vault・--note・--slug は必須です"))
        _ (when-not (re-matches slug-re slug) (die (str "slug " slug " は ^[a-z0-9]+(-[a-z0-9]+)*$ に合いません")))
        vault (fs/canonicalize vault)
        _ (when-not (fs/regular-file? note) (die (str "原稿 " note " がありません")))
        _ (when-not (inside? vault note) (die "原稿が vault の外にあります"))
        _ (when (fs/sym-link? note) (die "原稿が symlink です"))
        out (or out (str (fs/path (fs/parent (fs/parent (fs/absolutize *file*))) "src" "content" "posts")))
        dest (fs/path out slug)
        [front-text body offset] (split-front (slurp (str note)))
        front (try (yaml/parse-string front-text :keywords true)
                   (catch Exception e (die (str "frontmatter の YAML を読めません: " (ex-message e)))))
        _ (when-not (map? front) (die "frontmatter が YAML の map ではありません"))
        _ (when-not (true? (:blog_publish front))
            (die "frontmatter に blog_publish: true がありません（公開してよい原稿だけを明示して取り込みます）"))
        meta {:title (some-> (:title front) str str/trim)
              :description (some-> (:description front) str str/trim)
              :pubDate (->date-string (:pubDate front))
              :updatedDate (->date-string (:updatedDate front))
              :tags (let [t (:tags front)] (cond (nil? t) [] (sequential? t) (mapv str t) :else [(str t)]))
              :draft (if (false? (:draft front)) false true)}
        front-errors (cond-> []
                       (str/blank? (:title meta)) (conj "title がありません")
                       (str/blank? (:description meta)) (conj "description がありません")
                       (not (some->> (:pubDate meta) (re-matches date-re))) (conj "pubDate は YYYY-MM-DD で書いてください")
                       (and (:updatedDate meta) (not (re-matches date-re (:updatedDate meta))))
                       (conj "updatedDate は YYYY-MM-DD で書いてください"))
        ;; 書き出す frontmatter も同じ検査にかける（title などに私的情報が無いこと）。
        front-scan (scan-lines [{:n 0 :line (str/join " " (concat [(:title meta) (:description meta)] (:tags meta))) :code true}]
                               (str vault))
        lines (body-lines body (+ 2 offset))
        line-errors (scan-lines lines (str vault))
        targets (distinct
                 (concat (for [{:keys [line code]} lines :when (not code)
                               [_ t] (re-seq embed-re line) :when (image-name? (str/trim t))]
                           (str/trim t))
                         (for [{:keys [line code]} lines :when (not code)
                               [_ _ t] (re-seq md-image-re line) :when (not (external? t))]
                           t)))
        resolved (into {} (map (fn [t] [t (resolve-image vault (fs/parent note) t)]) targets))
        image-errors (keep :error (vals resolved))
        names (group-by :name (remove :error (vals resolved)))
        dup-errors (for [[n vs] names :when (> (count (distinct (map (comp str :source) vs))) 1)]
                     (str "別の場所にある同じ名前の画像 " n " を両方は取り込めません"))
        exists-error (when (and (fs/exists? dest) (not force))
                       (str "出力先 " dest " が既にあります（上書きするなら --force）"))
        errors (concat front-errors (map #(str/replace % #"^line 0: " "frontmatter: ") front-scan)
                       line-errors image-errors dup-errors (when exists-error [exists-error]))]
    (when (seq errors)
      (apply die "取り込みを中止しました（何も書いていません）:" (map #(str "  - " %) errors)))
    (let [new-body (str/join "\n" (for [{:keys [line code]} lines] (if code line (rewrite-line line resolved))))
          text (str (render-front meta) new-body (when-not (str/ends-with? new-body "\n") "\n"))
          files (into [[(str (fs/path dest "index.md")) nil]]
                      (for [{:keys [source name]} (distinct (remove :error (vals resolved)))]
                        [(str (fs/path dest name)) source]))]
      (if dry-run
        (do (println "dry-run: 次のファイルを書き出します")
            (doseq [[f] files] (println " " f)))
        ;; 出力先と同じフォルダの一時フォルダに全部書いてから入れ替える。途中で失敗しても既存の記事は残す。
        (let [_ (fs/create-dirs out)
              tmp (try (fs/create-temp-dir {:dir out :prefix (str "." slug ".tmp-")})
                       (catch Exception e (die (str "一時フォルダを作れません（何も書いていません）: " (ex-message e)))))
              backup (fs/path out (str "." slug ".old-" (System/nanoTime)))]
          (try
            (spit (str (fs/path tmp "index.md")) text)
            (doseq [[f source] (rest files)] (fs/copy source (fs/path tmp (fs/file-name f))))
            (when (fs/exists? dest) (fs/move dest backup {:atomic-move true}))
            (try
              (fs/move tmp dest {:atomic-move true})
              (catch Exception e
                (when (fs/exists? backup) (fs/move backup dest {:atomic-move true}))
                (throw e)))
            (when (fs/exists? backup) (fs/delete-tree backup))
            (catch Exception e
              (when (fs/exists? tmp) (fs/delete-tree tmp))
              (die (str "書き出しに失敗しました（既存の記事はそのままです）: " (ex-message e)))))
          (println (str "書き出しました: " dest))
            (doseq [[f] files] (println " " f)))))))

(-main *command-line-args*)
