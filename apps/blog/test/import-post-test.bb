#!/usr/bin/env bb
;; BOXP-1297: scripts/import-post.bb の検査。期待値は Obsidian の仕様
;; Projects/blog-b0xp-io/spec.md 3 章（受け付ける条件・書き出す物・例）から取る。
;; 実行: bb test/import-post-test.bb（apps/blog で）
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def here (fs/parent (fs/absolutize *file*)))
(def importer (str (fs/path here ".." "scripts" "import-post.bb")))

(def failures (atom []))
(defn check [label ok?]
  (if ok?
    (println "ok  " label)
    (do (println "FAIL" label) (swap! failures conj label))))

;; ---- 画像の bytes ----
(defn ->bytes [& parts]
  (byte-array (mapcat (fn [x] (if (string? x) (.getBytes ^String x "ISO-8859-1") (map unchecked-byte x))) parts)))

(defn be32 [n] [(bit-and (bit-shift-right n 24) 255) (bit-and (bit-shift-right n 16) 255)
                (bit-and (bit-shift-right n 8) 255) (bit-and n 255)])
(defn png-chunk [type data] (concat (be32 (count data)) (map int type) (map int data) [0 0 0 0]))
(defn png [& extra-chunks]
  (byte-array (map unchecked-byte
                   (concat [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A]
                           (png-chunk "IHDR" [0 0 0 1 0 0 0 1 8 2 0 0 0])
                           (apply concat extra-chunks)
                           (png-chunk "IDAT" [0 0 0])
                           (png-chunk "IEND" [])))))
(def plain-png (png))
(def text-png (png (png-chunk "tEXt" (map int "Comment\u0000secret"))))
(def plain-jpg (->bytes [0xFF 0xD8 0xFF 0xE0 0 16] "JFIF" [0 1 1 0 0 1 0 1 0 0] [0xFF 0xD9]))
(def exif-jpg (->bytes [0xFF 0xD8 0xFF 0xE1 0 16] "Exif" [0 0 0 0 0 0 0 0 0 0] [0xFF 0xD9]))
(defn riff-webp [& chunks]
  (let [body (apply concat (map int "WEBP") chunks)]
    (byte-array (map unchecked-byte (concat (map int "RIFF") (reverse (be32 (count body))) body)))))
(defn webp-chunk [type data] (concat (map int type) (reverse (be32 (count data))) data (when (odd? (count data)) [0])))
(def plain-webp (riff-webp (webp-chunk "VP8L" [0x2f 0 0 0 0])))
(def exif-webp (riff-webp (webp-chunk "VP8X" [0 0 0 0 0 0 0 0 0 0]) (webp-chunk "EXIF" [1 2 3 4])))

;; ---- 小さな vault ----
(defn write! [path content]
  (fs/create-dirs (fs/parent path))
  (if (bytes? content)
    (fs/write-bytes path content)
    (spit (str path) content)))

(defn note [front body]
  (str "---\n" front "\n---\n" body))

(def good-front
  (str/join "\n" ["title: コハコの年末"
                  "description: ダミーの説明"
                  "pubDate: 2026-12-18"
                  "tags: [kohako, homelab]"
                  "aliases: [ひみつの別名]"
                  "private_memo: 出さないキー"
                  "blog_publish: true"]))

(def good-body
  (str/join "\n" ["# 見出し"
                  ""
                  "本文です。"
                  "![[a.png|構成図]]"
                  "![写真](b.webp)"
                  "![外部](https://example.org/x.png)"
                  "```clojure"
                  "(let [[x y] [1 2]] (+ x y))"
                  "[[not a link in code]]"
                  "```"
                  ""]))

(defn fresh []
  (let [root (fs/create-temp-dir {:prefix "blog-import-test"})
        vault (fs/path root "vault")
        out (fs/path root "posts")]
    (fs/create-dirs out)
    (write! (fs/path vault "Blog" "a.png") plain-png)
    (write! (fs/path vault "Blog" "unused.png") plain-png)
    (write! (fs/path vault "attachments" "b.webp") plain-webp)
    {:root root :vault vault :out out}))

(defn run [{:keys [vault out]} note-rel & extra]
  (let [args (concat ["bb" importer "--vault" (str vault) "--note" (str (fs/path vault note-rel))
                      "--out" (str out)]
                     (if (some #{"--slug"} extra) extra (concat ["--slug" "kohako-nenmatsu"] extra)))
        r (apply p/shell {:out :string :err :string :continue true} args)]
    (assoc r :all (str (:out r) (:err r)))))

(defn empty-out? [{:keys [out]}] (empty? (fs/list-dir out)))

;; 1. 通る原稿
(let [env (fresh)
      _ (write! (fs/path (:vault env) "Blog" "post.md") (note good-front good-body))
      r (run env "Blog/post.md")
      dir (fs/path (:out env) "kohako-nenmatsu")
      idx (fs/path dir "index.md")
      text (when (fs/exists? idx) (slurp (str idx)))]
  (check "accept: exit 0" (zero? (:exit r)))
  (when-not (zero? (:exit r)) (println (:all r)))
  (check "accept: index.md written" (some? text))
  (check "accept: referenced images copied" (and (fs/exists? (fs/path dir "a.png")) (fs/exists? (fs/path dir "b.webp"))))
  (check "accept: unreferenced image not copied" (not (fs/exists? (fs/path dir "unused.png"))))
  (check "accept: only whitelisted keys" (and text (not (str/includes? text "aliases")) (not (str/includes? text "private_memo"))
                                              (not (str/includes? text "blog_publish")) (not (str/includes? text "ひみつ"))))
  (check "accept: draft defaults to true" (and text (re-find #"(?m)^draft: true$" text)))
  (check "accept: title kept" (and text (str/includes? text "title: \"コハコの年末\"")))
  (check "accept: pubDate kept" (and text (re-find #"(?m)^pubDate: 2026-12-18$" text)))
  (check "accept: embed rewritten" (and text (str/includes? text "![構成図](./a.png)")))
  (check "accept: markdown image rewritten" (and text (str/includes? text "![写真](./b.webp)")))
  (check "accept: external image untouched" (and text (str/includes? text "![外部](https://example.org/x.png)")))
  (check "accept: code block untouched" (and text (str/includes? text "[[not a link in code]]")))
  ;; 8. 既存の出力先
  (let [r2 (run env "Blog/post.md")]
    (check "existing slug without --force: exit 1" (= 1 (:exit r2))))
  (let [r3 (run env "Blog/post.md" "--force")]
    (check "existing slug with --force: exit 0" (zero? (:exit r3)))))

(defn reject-case [label front body & {:keys [setup expect extra]}]
  (let [env (fresh)]
    (when setup (setup env))
    (write! (fs/path (:vault env) "Blog" "post.md") (note front body))
    (let [r (apply run env "Blog/post.md" (or extra []))]
      (check (str "reject " label ": exit 1") (= 1 (:exit r)))
      (check (str "reject " label ": nothing written") (empty-out? env))
      (when expect
        (check (str "reject " label ": message") (re-find expect (:all r)))))))

(reject-case "no blog_publish" (str/replace good-front "blog_publish: true" "blog_publish: false") good-body
             :expect #"blog_publish: true")
(reject-case "missing title" (str/replace good-front #"title: .*\n" "") good-body :expect #"title")
(reject-case "bad pubDate" (str/replace good-front "2026-12-18" "18 Dec") good-body :expect #"pubDate")
(reject-case "note wikilink" good-front (str good-body "\n参照 [[日記/2026-12-01]]\n") :expect #"line \d+")
(reject-case "non-image embed" good-front (str good-body "\n![[別ノート]]\n") :expect #"line \d+")
(reject-case "obsidian comment" good-front (str good-body "\n%% 自分用メモ %%\n") :expect #"%%")
(reject-case "email" good-front (str good-body "\n連絡は tiyo@example.com まで\n") :expect #"line \d+")
(reject-case "home path" good-front (str good-body "\n/home/someone/secret.txt\n") :expect #"line \d+")
(reject-case "obsidian uri" good-front (str good-body "\nobsidian://open?vault=BOXP\n"))
(reject-case "github token" good-front (str good-body "\nghp_abcdefghijklmnopqrstuvwxyz0123456789\n"))
(reject-case "aws key" good-front (str good-body "\nAKIAABCDEFGHIJKLMNOP\n"))
(reject-case "private key" good-front (str good-body "\n-----BEGIN OPENSSH PRIVATE KEY-----\n"))
(reject-case "token in code block" good-front (str good-body "\n```\nsk-abcdefghijklmnopqrstuvwxyz\n```\n"))
(reject-case "missing image" good-front (str good-body "\n![[nothing.png]]\n") :expect #"nothing.png")
(reject-case "dotdot image" good-front (str good-body "\n![x](../../etc/passwd.png)\n") :expect #"\.\.")
(reject-case "bad extension" good-front (str good-body "\n![[doc.pdf]]\n")
             :setup (fn [env] (write! (fs/path (:vault env) "Blog" "doc.pdf") "pdf")))
(reject-case "exif jpeg" good-front (str good-body "\n![[photo.jpg]]\n")
             :setup (fn [env] (write! (fs/path (:vault env) "Blog" "photo.jpg") exif-jpg)) :expect #"(?i)exif")
(reject-case "png text chunk" good-front (str good-body "\n![[t.png]]\n")
             :setup (fn [env] (write! (fs/path (:vault env) "Blog" "t.png") text-png)) :expect #"tEXt")
(reject-case "webp exif" good-front (str good-body "\n![[e.webp]]\n")
             :setup (fn [env] (write! (fs/path (:vault env) "Blog" "e.webp") exif-webp)) :expect #"EXIF")
(reject-case "svg script" good-front (str good-body "\n![[d.svg]]\n")
             :setup (fn [env] (write! (fs/path (:vault env) "Blog" "d.svg")
                                      "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>")))
(reject-case "svg external href" good-front (str good-body "\n![[d.svg]]\n")
             :setup (fn [env] (write! (fs/path (:vault env) "Blog" "d.svg")
                                      "<svg xmlns=\"http://www.w3.org/2000/svg\"><image href=\"https://tracker.example/x.png\"/></svg>")))
(reject-case "symlink image" good-front (str good-body "\n![[s.png]]\n")
             :setup (fn [env] (fs/create-sym-link (fs/path (:vault env) "Blog" "s.png") (fs/path (:vault env) "Blog" "a.png"))))
(reject-case "big image" good-front (str good-body "\n![[big.png]]\n")
             :setup (fn [env] (write! (fs/path (:vault env) "Blog" "big.png")
                                      (byte-array (concat (seq plain-png) (repeat (* 5 1024 1024) (byte 0)))))))
(reject-case "bad slug" good-front good-body :extra ["--slug" "Bad_Slug"])

;; 通る画像の形: Exif 無し JPEG・安全な SVG
(let [env (fresh)]
  (write! (fs/path (:vault env) "Blog" "ok.jpg") plain-jpg)
  (write! (fs/path (:vault env) "Blog" "ok.svg") "<svg xmlns=\"http://www.w3.org/2000/svg\"><rect width=\"1\" height=\"1\"/></svg>")
  (write! (fs/path (:vault env) "Blog" "post.md") (note good-front (str good-body "\n![[ok.jpg]]\n![[ok.svg]]\n")))
  (let [r (run env "Blog/post.md")]
    (check "accept plain jpeg + safe svg" (zero? (:exit r)))
    (when-not (zero? (:exit r)) (println (:all r)))))

;; 原稿が vault の外
(let [env (fresh)
      outside (fs/path (:root env) "outside.md")]
  (write! outside (note good-front "本文\n"))
  (let [r (p/shell {:out :string :err :string :continue true}
                   "bb" importer "--vault" (str (:vault env)) "--note" (str outside) "--out" (str (:out env)) "--slug" "x")]
    (check "reject note outside vault" (= 1 (:exit r)))))

;; draft: false は保たれる
(let [env (fresh)]
  (write! (fs/path (:vault env) "Blog" "post.md") (note (str good-front "\ndraft: false") "本文\n"))
  (let [r (run env "Blog/post.md")
        idx (fs/path (:out env) "kohako-nenmatsu" "index.md")
        text (if (fs/exists? idx) (slurp (str idx)) "")]
    (check "draft false kept" (and (zero? (:exit r)) (re-find #"(?m)^draft: false$" text)))))

;; --dry-run は書かない
(let [env (fresh)]
  (write! (fs/path (:vault env) "Blog" "post.md") (note good-front good-body))
  (let [r (run env "Blog/post.md" "--dry-run")]
    (check "dry-run exit 0" (zero? (:exit r)))
    (check "dry-run lists files" (str/includes? (:all r) "a.png"))
    (check "dry-run writes nothing" (empty-out? env))))

;; 画像名に空白や括弧（仕様 3 章: 安全な名前に変えて本文も書き換える）
(let [env (fresh)]
  (write! (fs/path (:vault env) "Blog" "my photo (1).png") plain-png)
  (write! (fs/path (:vault env) "Blog" "post.md") (note good-front "![[my photo (1).png|図]]\n"))
  (let [r (run env "Blog/post.md")
        dir (fs/path (:out env) "kohako-nenmatsu")
        text (if (fs/exists? (fs/path dir "index.md")) (slurp (str (fs/path dir "index.md"))) "")]
    (check "unsafe image name: exit 0" (zero? (:exit r)))
    (when-not (zero? (:exit r)) (println (:all r)))
    (check "unsafe image name: copied as safe name" (fs/exists? (fs/path dir "my-photo-1-.png")))
    (check "unsafe image name: link rewritten" (str/includes? text "![図](./my-photo-1-.png)"))))

;; 安全な名前にすると別の画像と同じになる
(let [env (fresh)]
  (write! (fs/path (:vault env) "Blog" "a b.png") plain-png)
  (write! (fs/path (:vault env) "Blog" "a-b.png") plain-png)
  (write! (fs/path (:vault env) "Blog" "post.md") (note good-front "![[a b.png]]\n![[a-b.png]]\n"))
  (let [r (run env "Blog/post.md")]
    (check "reject safe-name collision" (and (= 1 (:exit r)) (empty-out? env)))))

;; --force の上書きが途中で失敗しても既存の記事は残る（出力先の親に書けない状態で失敗させる）
(let [env (fresh)]
  (write! (fs/path (:vault env) "Blog" "post.md") (note good-front good-body))
  (run env "Blog/post.md")
  (let [idx (fs/path (:out env) "kohako-nenmatsu" "index.md")
        before (slurp (str idx))]
    (fs/set-posix-file-permissions (:out env) "r-xr-xr-x")
    (let [r (try (run env "Blog/post.md" "--force")
                 (finally (fs/set-posix-file-permissions (:out env) "rwxr-xr-x")))]
      (check "force failure: exit non-zero" (not (zero? (:exit r))))
      (check "force failure: existing post kept" (and (fs/exists? idx) (= before (slurp (str idx)))
                                                     (fs/exists? (fs/path (:out env) "kohako-nenmatsu" "a.png"))))
      (check "force failure: no leftovers" (= ["kohako-nenmatsu"] (map (comp str fs/file-name) (fs/list-dir (:out env))))))))

(if (seq @failures)
  (do (println (count @failures) "failure(s)") (System/exit 1))
  (println "all passed"))
