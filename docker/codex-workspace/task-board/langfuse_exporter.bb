#!/usr/bin/env bb
;; BOXP-428: exports Task Board runs to self-hosted Langfuse over OTLP/HTTP JSON: finished ones once, and
;; (BOXP-1510, `watch`) the progress of running ones, replaced by the final export when they end.
;; Stand-alone sidecar: reads run artifacts and session logs, writes only under
;; <root>/langfuse-exporter, shares no locks with the runner, and never affects a run.
;; Secrets are removed before anything reaches the spool or the network (fail closed).
;; Started by the `task-board-langfuse-exporter` sidecar in boxp/lolice
;; argoproj/codex-workspace/deployment.yaml (boxp/lolice#1071), not by the runner or the
;; image entrypoint: the sidecar starts it again every LANGFUSE_POLL_SECONDS and re-reads the
;; ingest key from its Secret volume each time. `once` is one tick; `watch` repeats ticks for
;; LANGFUSE_WATCH_SECONDS with the logs and scan results kept in memory, then exits.
(ns langfuse-exporter
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(def exporter-version "1")

;; ---------------------------------------------------------------- redaction

(def secret-name-pattern
  #"(?i)(password|passwd|passphrase|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|client[_-]?secret|credential|session[_-]?id|cookie|auth(?!ors?(?![a-z]))|(?<![a-z])pass(?![a-z]))")

(def quote-pattern "(?:\\\\*[\"']|\\\\+u00(?:22|27)|&quot;|&apos;|&#0*(?:34|39);|&#x0*(?:22|27);)")
(def gap-pattern "(?:\\s|\\\\+[nrt])*")
(def secret-key-pattern (str "[\\w.-]{0,64}(?:password|passwd|passphrase|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|client[_-]?secret|credential|session[_-]?id|cookie|authorization|(?<![a-z])pass(?![a-z])|(?<![a-z])auth(?![a-z]))[\\w.-]{0,64}"))
(defn value-pattern [limit bare]
  (str "(?:(?<quote>" quote-pattern ")(?:[^\\n]" (or limit "*?") "(?<!\\\\)\\k<quote>" (when-not limit "|[^\\n]*") ")|" bare ")"))
;; One unquoted shell word, whose spaces may be escaped (apple\ orchard, apple\\ orchard in JSON). A backslash run
;; is tried as an escape only from its start, so a long run stays linear.
(def shell-word-pattern "(?:(?<!\\\\)\\\\++[ \\t]|\\S)++")
(def key-start "(?:(?<![\\w-])|(?<=\\\\u00(?:22|27)))") ; a key may follow a \u0022 quote escape
(defn entry-key [name] (str key-start name "(?:" quote-pattern ")?" gap-pattern "[:=]" gap-pattern))
(def entry-gap "(?:\\s|\\\\+[nrt]|,)*")

(def patterns
  [[:private-key #"(?s)-----BEGIN (?:[A-Z ]+ )?PRIVATE KEY-----.*?(?:-----END (?:[A-Z ]+ )?PRIVATE KEY-----|\z)"]
   [:header #"(?im)\b(?:proxy-authorization|authorization|set-cookie|cookie)\s*:\s*[^\r\n]+"]
   [:url-credentials #"(?i)\b[a-z][a-z0-9+.-]*://[^\s/@:]+:[^\s/@]+@"]
   [:jwt #"\beyJ[A-Za-z0-9_-]+\.eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b"]
   [:provider-key #"\b(?:sk-lf-|pk-lf-|sk-|ghp_|gho_|ghs_|ghu_|github_pat_|xox[baprs]-|npm_|glpat-)[A-Za-z0-9_-]+"]
   [:aws-key #"\b(?:AKIA|ASIA)[A-Z0-9]{16}\b"]
   [:google-key #"\bAIza[A-Za-z0-9_-]{30,}\b"]
   [:telegram #"\b[0-9]{8,12}:[A-Za-z0-9_-]{30,}\b"]
   [:bearer #"(?i)\bbearer\s+[A-Za-z0-9._~+/-]+=*"]
   [:env-entry (re-pattern (str "(?i)" (entry-key "name") "(?:" quote-pattern ")?" secret-key-pattern "(?:" quote-pattern ")?" entry-gap "(?:" quote-pattern ")?" (entry-key "value") (value-pattern nil "[^\\s,;}\\]]+")))]
   [:env-entry (re-pattern (str "(?i)" (entry-key "value") (value-pattern "{0,4096}?" "[^\\s,;}\\]]+") entry-gap "(?:" quote-pattern ")?" (entry-key "name") "(?:" quote-pattern ")?" secret-key-pattern))]
   [:flag (re-pattern (str "(?i)(?<![\\w-])--?" secret-key-pattern "[ \\t]+(?!-)" (value-pattern nil shell-word-pattern)))]
   ;; A CLI password is one shell word: a quoted value runs to its matching quote (value-pattern), so
   ;; sshpass -p 'apple orchard' masks and pins the whole value, not just the part before the space. A quote that never
   ;; closes (-u 'admin:apple orchard) runs to the end of the line, like value-pattern.
   [:cli-password (re-pattern (str "(?i)(?<![\\w-])(?:-u|--user)[ \\t=]*(?<uq>" quote-pattern ")(?!\\d+:\\d+\\b)[^\\s:]*:(?:[^\\n]*?(?<!\\\\)\\k<uq>|[^\\n]*)"))]
   [:cli-password (re-pattern (str "(?i)(?<![\\w-])(?:-u|--user)[ \\t=]*(?!" quote-pattern ")(?!\\d+:\\d+\\b)[^\\s:]+:" (value-pattern nil shell-word-pattern)))]
   [:cli-password (re-pattern (str "(?i)\\b(?:mysql\\w*|mariadb\\w*)\\b[^\\n|;&]{0,512}?\\s-p" (value-pattern nil shell-word-pattern)))]
   [:cli-password (re-pattern (str "(?i)\\bsshpass\\b[^\\n|;&]{0,512}?\\s-p[ \\t]*" (value-pattern nil shell-word-pattern)))]
   ;; A number after a name with token in it is a counter such as input_tokens: 12.
   [:assignment (re-pattern (str "(?i)[\"']?" secret-key-pattern "(?:" quote-pattern ")?" gap-pattern "(?:[:=]|\\\\+u00(?:3[aA]|3[dD]))" gap-pattern "(?!(?<=token[\\w.-]{0,16}[\"'\\\\]{0,8}\\s{0,4}[:=]\\s{0,4})\\d+(?:[\\s,;}\\\\\"']|$))(?:[|>][-+]?\\d?(?:(?:\\n|\\\\+n)[ \\t]+(?:(?!\\\\+n)[^\\n])*)+|" (value-pattern nil "[^\\s,;}\\]]+") ")"))]
   [:entropy #"\b[A-Za-z0-9_-]{40,}\b"]])

(def not-a-credential-name #"^(?:PWD|OLDPWD)$")
(def flag-value #"(?i)true|false|yes|no|on|off|none|null|nil|enabled|disabled|0|1")
;; Whole words of the name, at its ends: MINIO_ROOT_PASSWORD holds "min" and SUPPORT_SECRET holds "port".
(def toggle-last-word #"(?i)enabled?|disabled?|required?|parallelism|rotation")
(def toggle-first-word #"(?i)use|enable|disable|no|skip|require")
(def counter-last-word #"(?i)tokens|count|limit|max|min|ttl|timeout|expiry|expires|interval|seconds|minutes|hours|days|age|size|port|bytes")

(defn setting?
  "The value and the name have to agree: PASSWORD=disabled is a password, AUTH_ENABLED=disabled is a setting."
  [k v]
  (let [words (remove str/blank? (str/split k #"[^A-Za-z0-9]+"))]
    (cond
      (empty? words) false
      (re-matches flag-value v) (boolean (or (re-matches toggle-last-word (last words))
                                             (re-matches toggle-first-word (first words))))
      :else (boolean (and (re-matches #"\d+" v) (re-matches counter-last-word (last words)))))))

(defn secret-value?
  "Short values count too. Only a setting is left alone, since masking it would blank ordinary words and numbers."
  [k v]
  (and (string? v)
       (not (str/blank? v))
       (re-find secret-name-pattern k)
       (not (re-matches not-a-credential-name k))
       (not (setting? k v))))

(defn secret-values [env]
  (->> env
       (keep (fn [[k v]] (when (secret-value? (str k) v) v)))
       ;; A value read from a file keeps its newline; the text shows it without.
       (mapcat (fn [v] [v (str/trim v)]))
       distinct
       (sort-by count >)))

(def control-escapes {10 "n" 13 "r" 9 "t" 8 "b" 12 "f"})
(def html-names {38 "amp" 60 "lt" 62 "gt" 34 "quot" 39 "apos"})

(defn encoded-char
  "Every way serialized text can carry a character, letters and digits included. Escapes can repeat, since JSON can sit inside JSON
  (bounded at 255 backslashes, depth 8, to keep the scan linear) and a URL can be encoded again (%2561, same depth)."
  [code]
  (let [ch (String. (Character/toChars (int code)))
        literal (format "\\x{%x}" code)
        units (if (< code 0x10000)
                [code]
                [(+ 0xD800 (bit-shift-right (- code 0x10000) 10)) (+ 0xDC00 (bit-and (- code 0x10000) 0x3FF))])
        hex-forms (cond-> [(str/join (map #(format "\\\\{1,255}u%04x" %) units))
                           (str/join (map #(format "%%(?:25){0,8}%02x" (bit-and (int %) 0xFF)) (.getBytes ch "UTF-8")))
                           (format "&#0*%d;" code)
                           (format "&#x0*%x;" code)]
                    (< code 0x100) (conj (format "\\\\{1,255}x%02x" code))
                    (html-names code) (conj (str "&" (html-names code) ";")))]
    (str "(?:(?i:" (str/join "|" hex-forms) ")"
         (if (and (< code 128) (re-matches #"[A-Za-z0-9]" ch))
           ;; \n is a newline, not an n
           (str "|" literal)
           (str (when-let [letter (control-escapes code)] (str "|\\\\{1,255}" letter))
                (when (= code 32) "|\\+")
                "|\\\\{1,255}" literal "|" literal))
         ")")))

(defn code-points [s]
  (loop [i 0 out []]
    (if (< i (count s))
      (let [code (Character/codePointAt ^String s (int i))]
        (recur (+ i (Character/charCount (int code))) (conj out code)))
      out)))

(defn value-pattern
  "Every position can start a value, so its first character is only tried at the start of a run of backslashes: the scan stays linear."
  [value]
  (let [[first-char & others] (map encoded-char (code-points value))]
    (str/join (cons (str/replace first-char "\\\\{1,255}" "(?<!\\\\)\\\\+") others))))

;; A named value of 1-3 characters (password: q7z, "auth": 38) is pinned as a whole word: masking it inside longer
;; words would blank ordinary text (old, new, id), and withholding the lineage for it hid whole runs whose tool
;; output was a test log (PASS: old) or a config file (same_site_cookie_attribute = "lax") (BOXP-428 TD-12).
(defrecord WordValue [v])
(defn value-text [x] (if (instance? WordValue x) (:v x) x))
;; A word boundary is an ASCII letter, digit or _ on neither side; an escape (\n, \u0020, %20) before the value is a
;; boundary. Non-ASCII letters do not join the word: Japanese has no spaces, so 秘密はq7zです repeats the value q7z
;; (lolice#1157 review). A non-ASCII value is then also masked inside longer non-ASCII text (over-masking, not a leak).
(def ^:private word-before "(?:(?<![A-Za-z0-9_])|(?<=\\\\[nrtbf])|(?<=\\\\u[0-9a-fA-F]{4})|(?<=%[0-9a-fA-F]{2}))")
(def ^:private word-after "(?![A-Za-z0-9_])")

(def values-pattern
  "One alternation, longest first, so a later value cannot rewrite the mark of an earlier one.
  Any length matches inside a longer word: the value can be part of it, and a blanked word costs less than a leak.
  A WordValue matches only as a whole word."
  (memoize
   (fn [values]
     (when (seq values)
       (re-pattern
        (str/join "|" (map (fn [x] (if (instance? WordValue x)
                                       (str word-before "(?:" (value-pattern (:v x)) ")" word-after)
                                       (value-pattern x)))
                             (sort-by (comp count value-text) > values))))))))

(defn entropy-secret?
  "Ids such as run ids and UUIDs have only short hyphen-separated segments; a token has a
  long mixed-case alphanumeric one. Hex-only values (git SHAs, digests) have no uppercase."
  [s]
  (boolean
   (some (fn [segment]
           (and (<= 20 (count segment))
                (re-find #"[a-z]" segment) (re-find #"[A-Z]" segment) (re-find #"[0-9]" segment)))
         (str/split s #"[_-]"))))

(def structured-key
  (re-pattern (str "(?i)(?:" (entry-key "name") "(?:" quote-pattern ")?" secret-key-pattern "(?:" quote-pattern ")?" entry-gap "(?:" quote-pattern ")?" (entry-key "value")
                   "|(?<![\\w-])--?" secret-key-pattern "[ \\t]+"
                   "|[\\\"']?" secret-key-pattern "(?:" quote-pattern ")?" gap-pattern "(?:[:=]|\\\\+u00(?:3[aA]|3[dD]))" gap-pattern ")")))
(def entry-value (re-pattern (str "(?i)" (entry-key "value") "(?=[\\[{(])")))
(def entry-name-after (re-pattern (str "(?i)(?:" quote-pattern ")?" entry-gap "(?:" quote-pattern ")?" (entry-key "name") "(?:" quote-pattern ")?" secret-key-pattern)))
(def structure-token (re-pattern (str quote-pattern "|[\\[\\]{}()]")))
(def line-break #"\r?\n|\\+(?:r\\+)?n")
(def gap-at-end (re-pattern (str gap-pattern "\\z")))
(def closers {\[ \] \{ \} \( \)})
(def max-reversed-entries 1000)
(def max-reversed-value 4096)

(defn closes-quote? [token opening]
  (let [trim #(str/replace % #"^\\+" "")
        depth (- (count opening) (count (trim opening)))
        token-depth (- (count token) (count (trim token)))]
    (and (= (trim token) (trim opening))
         (zero? (mod (- token-depth depth) (* 2 (inc depth)))))))

(defn bracket-end [text start stop]
  (let [stop (min (count text) stop) opener (.charAt text start) closer (closers opener)
        matcher (.matcher structure-token text)]
    (.region matcher start stop)
    (loop [depth 0 quote nil]
      (if (.find matcher)
        (let [token (.group matcher) c (when (= 1 (count token)) (.charAt token 0))]
          (cond quote (recur depth (when-not (closes-quote? token quote) quote))
                (= c opener) (recur (inc depth) nil)
                (= c closer) (if (= depth 1) (.end matcher) (recur (dec depth) nil))
                (contains? #{\[ \] \{ \} \( \)} c) (recur depth nil)
                :else (recur depth token)))
        stop))))

(defn block-end [text key-end]
  (let [m (.matcher line-break text) start (max 0 (- key-end 256))
        line-start (loop [pos start last-start start]
                     (if (and (.find m pos) (< (.start m) key-end) (<= (.end m) key-end))
                       (recur (.end m) (.end m)) last-start))
        head (subs text line-start key-end)
        indent (- (count head) (count (str/replace head #"^[ \t]+" "")))]
    (loop [end key-end position key-end]
      (if (.find m position)
        (let [begin (.end m) has-next (.find m begin) next-start (if has-next (.start m) (count text))
              line (subs text begin next-start) body (str/replace line #"^[ \t]+" "") column (- (count line) (count body))]
          (cond (str/blank? body) (if has-next (recur end next-start) end)
                (or (< column indent) (and (= column indent) (not (re-find #"^-(?:\s|$)" body)))) end
                :else (recur next-start next-start)))
        end))))

(defn structured-end [text matcher]
  (let [start (.start matcher) end (.end matcher)]
    (when (< end (count text))
      (if (contains? closers (.charAt text end))
        (bracket-end text end (count text))
        (let [gap (.matcher gap-at-end text) _ (.region gap start end)
              key-end (if (.find gap) (.start gap) end)
              breaks (.matcher line-break text) _ (.region breaks key-end end)]
          (when (.find breaks)
            (let [block (block-end text key-end)] (when (> block key-end) block))))))))

(defn mask-reversed-entries [text mark]
  (let [matcher (.matcher entry-value text) out (StringBuilder.)]
    (loop [position 0 scanned 0]
      (if (.find matcher)
        (do
          (when (>= scanned max-reversed-entries) (throw (ex-info "too many entries" {})))
          (if (< (.start matcher) position)
            (recur position (inc scanned))
            (let [end (bracket-end text (.end matcher) (+ (.end matcher) max-reversed-value))
                  after (.matcher entry-name-after text) _ (.region after end (count text))]
              (if (.lookingAt after)
                (do (.append out (subs text position (.start matcher))) (.append out (mark :env-entry))
                    (recur end (inc scanned)))
                (recur position (inc scanned))))))
        (do (.append out (subs text position)) (str out))))))

(defn mask-structured [text mark]
  (let [matcher (.matcher structured-key text) out (StringBuilder.)]
    (loop [position 0]
      (if (.find matcher position)
        (let [end (structured-end text matcher)]
          (if end
            (do (.append out (subs text position (.start matcher))) (.append out (mark :assignment)) (recur end))
            (do (.append out (subs text position (.end matcher))) (recur (max (.end matcher) (inc position))))))
        (do (.append out (subs text position)) (mask-reversed-entries (str out) mark))))))

(def loose-word (re-pattern "(?i)(?:password|passwd|passphrase|pwd|secret|token(?!s(?![a-z])|_?count)|api[_-]?key|access[_-]?key|private[_-]?key|credential|cookie|authorization|(?<![a-z])pass(?![a-z])|(?<![a-z])auth(?![a-z])|パスワード|暗証番号|秘密鍵|認証情報|トークン|シークレット|合言葉)"))
(def placeholder #"\[REDACTED:[a-z_-]+\]")
(def segment-break #"\r?\n|\\+(?:r\\+)?n|[。！？]")
(def secret-element (re-pattern (str "(?is)(?:<|&lt;|&#0*60;|&#x0*3c;|\\\\+u003c)(?<tag>[\\w:.-]{0,64}" (.pattern loose-word) "[\\w:.-]{0,64})(?=[\\s/>&\\\\])(?!(?:(?!(?:>|&gt;|&#0*62;|&#x0*3e;|\\\\+u003e)).){0,512}?[/\\\\]\\s*(?:>|&gt;|&#0*62;|&#x0*3e;|\\\\+u003e)).*?(?:(?:<|&lt;|&#0*60;|&#x0*3c;|\\\\+u003c)\\\\*/\\k<tag>\\s*(?:>|&gt;|&#0*62;|&#x0*3e;|\\\\+u003e)|\\z)")))

(defn mask-secret-lines [text mark]
  (let [matcher (.matcher segment-break text)
        parts (loop [pos 0 out []]
                (if (.find matcher)
                  (recur (.end matcher) (conj out (subs text pos (.start matcher)) (.group matcher)))
                  (conj out (subs text pos))))
        filled (vec (filter #(not (str/blank? (nth parts %))) (range 0 (count parts) 2)))
        hits (set (keep-indexed (fn [i p] (when (or (str/includes? (nth parts p) "ZZMASKHITZZ") (re-find loose-word (str/replace (nth parts p) placeholder ""))) i)) filled))
        masked (set (mapcat (fn [i] (keep #(get filled %) [(dec i) i (inc i)])) hits))]
    (apply str (map-indexed (fn [i part] (if (contains? masked i) (mark :secret_line) part)) parts))))

(defn redact
  "Mask known secret forms and environment values. On any error, drop the field."
  [s values]
  (try
    (let [counts (atom {})
          mark (fn [kind] (swap! counts update kind (fnil inc 0)) (str "[REDACTED:" (name kind) "]"))
          with-values (if-let [pattern (values-pattern (vec values))]
                        (str/replace (str s) pattern (fn [_] (mark :env)))
                        (str s))
          masked (mask-secret-lines (reduce (fn [text [kind pattern]]
                           (str/replace text pattern
                                        (fn [match]
                                          (let [m (if (vector? match) (first match) match)]
                                            (if (and (= kind :entropy) (not (entropy-secret? m))) m (str (when (re-find loose-word m) "ZZMASKHITZZ") (mark kind)))))))
                         (mask-structured (str/replace with-values secret-element (fn [_] (mark :element))) (fn [kind] (str "ZZMASKHITZZ" (mark kind)))) patterns) mark)]
      {:value masked :redactions @counts})
    (catch Throwable _ {:value "[dropped: redaction error]" :redactions {:error 1}})))

(def sensitive-path
  #"(?i)(?:^|[/\\\s\"'=])(?:auth\.json|\.credentials[^/\s\"']*|\.env[^/\s\"']*|\.ssh(?:[/\\]|\b)|\.aws(?:[/\\]|\b)|kubeconfig|\.kube[/\\]config|\.git-credentials|\.netrc|id_rsa|id_ed25519(?:_sk)?|id_dsa|id_ecdsa(?:_sk)?|\.gnupg(?:[/\\]|\b)|secrets?(?:[/\\]|(?=$|[\s\"']))|[\w.-]{0,64}tokens?[\w.-]{0,64}\.[a-z0-9]{1,8}(?![\w.-])|[\w.-]{0,64}\.(?:key|pem|p8|p12|pfx|jks|keystore|ppk)(?![\w.-])|\.npmrc|\.pypirc|\.pgpass|\.my\.cnf|\.docker[/\\]config\.json|\.boto|\.s3cfg|\.vault-token|\.terraformrc|\.htpasswd|\.config[/\\]gh[/\\]hosts\.yml|\.config[/\\]gcloud(?:[/\\]|\b)|\.azure(?:[/\\]|\b)|\.cargo[/\\]credentials[^/\s\"']*|\.gem[/\\]credentials)|[/\\][\w.-]{0,64}tokens?[\w.-]{0,64}(?=[/\\\s\"']|$)")
;; A token file named without an extension or a directory (mytoken, access_token, refresh_tokens_backup) is
;; token-file-word, checked only in a reading position. A bare plural (input_tokens, max_output_tokens) is a counter word.
(def sensitive-command
  #"(?i)\baws\b[^|;&\n]{0,512}\b(?:ssm\s+get-parameter|secretsmanager\s+get-|configure\s+(?:get|export-credentials)|sts\s+(?:get-session-token|assume-role\S*|get-federation-token)|ecr\s+get-login-password|iam\s+create-access-key)|\bgcloud\b[^|;&\n]{0,512}\b(?:auth\s+(?:print-(?:access|identity)-token|application-default\s+print-access-token)|secrets\s+versions\s+access)|\baz\b[^|;&\n]{0,512}\b(?:account\s+get-access-token|keyvault\s+secret\s+show)|\bkubectl\b[^|;&\n]{0,512}\bcreate\s+token\b|\boc\s+whoami\s+-t\b|\bvault\s+(?:read|kv\s+get|token\s+(?:create|lookup)|login)\b|\bop\s+(?:read|item\s+get)\b|\bdocker-credential-\w+|\bhelm\s+get\b|\bgh\s+auth\s+token\b|\bgit\s+credential\b")
;; K0 is decided where a tool reads or runs something: path arguments and the shell text that executes. Text that is only
;; carried along (Edit/Write content, a description, a prompt, a heredoc fed to a program that is not an interpreter, an
;; option value or echo text with spaces, a grep pattern) names a source without reading it. In production such mentions
;; ("the ID token is checked by Langfuse", grep -viE 'token|secret', a delegation prompt) withheld whole runs (BOXP-428 TD-12).
(def token-file-word #"(?i)[\w.-]{0,64}token|[\w.-]{0,64}tokens[\w.-]{1,64}")
(def path-keys [:file_path :filePath :path :notebook_path :filename :file :target_file])
(def command-keys [:command :cmd :script :code])
(def shell-names #{"bash" "sh" "zsh" "dash" "ksh" "fish"})
(def interpreter-names (into shell-names #{"bb" "node" "deno" "bun" "ruby" "perl" "php"}))
(def mention-programs #{"echo" "printf" "grep" "egrep" "fgrep" "rg" "ag" "ack" "ls" "find" "fd" "rm" "mv" "cp" "mkdir" "rmdir"
                        "touch" "chmod" "chown" "test" "[" "stat" "file" "which" "type" "du" "tree" "basename" "dirname"
                        "realpath" "readlink" "cd" "pushd" "true" "false" ":" "wc" "ln"})
(def pattern-programs #{"grep" "egrep" "fgrep" "rg" "ag" "ack"})
(def prefix-programs #{"sudo" "command" "time" "nice" "nohup" "exec" "xargs" "doas" "!"})
(def reading-subcommands {"git" #{"show" "cat-file" "diff" "blame" "grep" "archive"} "gh" #{"api" "gist"}})
(def kubectl-secret #"(?i)\b(?:kubectl|oc)\b[^|;&\n]{0,512}?(?<![\w.-])secrets?(?![\w-])")
(def max-k0-scan (* 256 1024))

(defn- last-element [w] (last (str/split (str/replace (str w) #"[/\\]+$" "") #"[/\\]")))
(defn- interpreter? [w] (let [e (last-element w)] (boolean (or (interpreter-names e) (re-matches #"python[\d.]*" e)))))
(defn- shell-flag? [w] (boolean (re-matches #"-[A-Za-z]*[ce]" (str w))))

(defn- program-index
  "Index of the program a segment runs: assignments and prefix programs are skipped, and so is `env` with its options and
  assignments when a command follows it (env LANG=C printenv runs printenv; BOXP-428 TD-12 P1). A bare env, or env -S
  (its command is a split string), stays on env and is judged as the environment dump."
  [texts]
  (let [n (count texts)]
    (loop [i 0]
      (when (< i n)
        (let [t (texts i) e (last-element t)]
          (cond
            (re-matches #"[A-Za-z_]\w*=.*" t) (recur (inc i))
            (prefix-programs e) (recur (inc i))
            (= "env" e)
            (let [j (loop [j (inc i)]
                      (cond (>= j n) nil
                            (re-matches #"-[A-Za-z]*S.*|--split-string(?:=.*)?" (texts j)) nil
                            (#{"-u" "--unset" "-C" "--chdir"} (texts j)) (recur (+ j 2))
                            (or (str/starts-with? (texts j) "-") (re-matches #"[A-Za-z_]\w*=.*" (texts j))) (recur (inc j))
                            :else j))]
              ;; env A=1 2>&1: the last word is a file descriptor, not a command
              (if (and j (not (and (= j (dec n)) (re-matches #"\d+" (texts j))))) (recur j) i))
            :else i))))))

(defn- shell-words
  "Words of a shell text with offsets. :ws marks whitespace inside quotes; segment breaks are {:break true}.
  An unclosed quote runs to the end."
  [^String s]
  (let [n (count s) out (transient []) sb (StringBuilder.)]
    (loop [i 0 start nil q nil ws false]
      (let [flush (fn [end] (when start (conj! out {:start start :end end :text (str sb) :ws ws}) (.setLength sb 0)))]
        (if (>= i n)
          (do (flush n) (persistent! out))
          (let [c (.charAt s i)]
            (cond
              (= q \') (if (= c \') (recur (inc i) start nil ws) (do (.append sb c) (recur (inc i) start q (or ws (Character/isWhitespace c)))))
              (= q \") (cond (and (= c \\) (< (inc i) n) (#{\" \\ \$ \`} (.charAt s (inc i))))
                             (do (.append sb (.charAt s (inc i))) (recur (+ i 2) start q ws))
                             (= c \") (recur (inc i) start nil ws)
                             :else (do (.append sb c) (recur (inc i) start q (or ws (Character/isWhitespace c)))))
              (= c \\) (do (when (< (inc i) n) (.append sb (.charAt s (inc i)))) (recur (+ i 2) (or start i) q ws))
              (#{\' \"} c) (recur (inc i) (or start i) c ws)
              (#{\space \tab \return} c) (do (flush i) (recur (inc i) nil nil false))
              (#{\| \; \& \( \) \newline \< \>} c) (do (flush i) (conj! out {:break true :start i :end (inc i) :text (str c)}) (recur (inc i) nil nil false))
              (and (= c \#) (nil? start)) (let [j (or (str/index-of s "\n" i) n)] (recur j nil nil false))
              :else (do (.append sb c) (recur (inc i) (or start i) q ws)))))))))

(defn- segments [words] (remove empty? (partition-by :break words)))

(def ^:private heredoc-operator #"(?<!<)<<(-?)[ \t]*(['\"]?)([A-Za-z_][\w-]*)\2")

(defn- heredoc-operators
  "<<TAG operators of a command line outside quotes, comments and backslash escapes, and the quote state after the line.
  A quoted or commented <<EOF (echo '<<EOF', echo a # <<EOF, echo \\<<EOF) is not an operator, so the lines after it are
  still judged as commands (BOXP-428 TD-12 P0). The quote state carries over lines; a missed operator only makes its
  body judged as commands (fail closed)."
  [^String l q]
  (let [n (count l) m (re-matcher heredoc-operator l)]
    (loop [i 0 q q acc []]
      (if (>= i n)
        [acc q]
        (let [c (.charAt l i)]
          (cond
            q (cond (= c q) (recur (inc i) nil acc)
                    (and (= c \\) (= q \")) (recur (+ i 2) q acc)
                    :else (recur (inc i) q acc))
            (#{\' \"} c) (recur (inc i) c acc)
            (= c \\) (recur (+ i 2) q acc)
            (and (= c \#) (or (zero? i) (Character/isWhitespace (.charAt l (dec i))) (#{\| \; \& \( \) \< \>} (.charAt l (dec i)))))
            [acc q]
            (and (= c \<) (.region m i n) (.lookingAt m))
            (recur (.end m) q (conj acc {:start i :tag (.group m 3) :tabs (= "-" (.group m 1)) :expands (str/blank? (.group m 2))}))
            :else (recur (inc i) q acc)))))))

(defn- strip-heredocs
  "Blank the body of a heredoc unless an interpreter reads it as code (python3 -, ssh host bash, kubectl exec ... -- sh).
  With code? false, the body of a non-shell interpreter (python3 -, node -) is blanked too: it is not shell text."
  [s code?]
  (loop [lines (str/split s #"\n" -1) out [] pending [] q nil]
    (cond
      (empty? lines) (str/join "\n" out)
      (seq pending)
      (let [{:keys [tag tabs keep expands]} (first pending) l (first lines)
            done (= tag (if tabs (str/replace l #"^\t+" "") l))]
        ;; An unquoted delimiter (<<EOF) still runs $(...) and `...` in the body: cat <<EOF with $(cat .env) or
        ;; $(printenv) is judged as the commands it runs (BOXP-428 TD-12 P0). Quoted (<<'EOF') bodies are literal data.
        (recur (rest lines)
               (conj out (cond (or keep done) l
                               expands (str/join " ; " (map #(let [x (if (string? %) % (first %))]
                                                               (if (str/starts-with? x "$(") (subs x 2 (dec (count x))) (subs x 1 (dec (count x)))))
                                                            (re-seq #"\$\((?:[^()]|\([^()]*\))*\)|`[^`]*`" l)))
                               :else ""))
               (if done (subvec pending 1) pending) q))
      :else
      (let [l (first lines)
            [ops q'] (heredoc-operators l q)
            docs (for [{:keys [start] :as op} ops
                       :let [words (map :text (remove :break (last (segments (shell-words (subs l 0 start))))))
                             runner (some (fn [tail] (when (and (interpreter? (first tail)) (every? #(str/starts-with? % "-") (rest tail)))
                                                       (first tail)))
                                          (take-while seq (iterate rest words)))]]
                   (assoc (dissoc op :start) :keep (boolean (and runner (or code? (shell-names (last-element runner)))))))]
        (recur (rest lines) (conj out l) (vec docs) q')))))

(declare executed-text)

(defn- substitutions [raw] (str/join " " (map #(if (string? %) % (first %)) (re-seq #"\$\((?:[^()]|\([^()]*\))*\)|`[^`]*`" raw))))

(defn- prose-edits
  "Spans to replace: carried prose is blanked (its command substitutions stay); a -c/-e script is replaced by its own
  executed text."
  [s depth code?]
  (let [words (shell-words s)]
    (for [seg (segments words)
          :let [ws (vec seg)
                prog-idx (program-index (mapv :text ws))
                program (when prog-idx (last-element (:text (ws prog-idx))))
                pattern-idx (when (pattern-programs program)
                              (let [e (first (keep-indexed (fn [i w] (when (and (> i prog-idx) (re-matches #"-[A-Za-z]*e|--regexp" (:text (ws (dec i))))) i)) ws))]
                                (or e (first (keep-indexed (fn [i w] (when (and (> i prog-idx) (not (str/starts-with? (:text w) "-"))
                                                                                  (not (re-matches #"-[ABCmgt]|--(?:max-count|glob|type|include|exclude)" (:text (ws (dec i))))))
                                                                         i)) ws)))))
                quoted-src (fn [w] (subs s (:start w) (:end w)))]
          [i w] (map-indexed vector ws)
          :when (and prog-idx (> i prog-idx))
          :let [prev (:text (ws (dec i)))
                edit (cond
                       ;; bash -c 'printenv' / sh -lc env: a one-word script of an interpreter runs too (BOXP-428 TD-12 P1)
                       (and (shell-flag? prev) (< depth 2) (or (interpreter? program) (and (:ws w) (= "-c" prev))))
                       (str "( " (executed-text (:text w) (inc depth) code?) " )")
                       (or (#{"echo" "printf"} program) (= i pattern-idx)
                           (and (:ws w) (or (str/starts-with? prev "-") (re-matches #"--?[\w-]+=.*" (:text w)))))
                       (str " " (substitutions (quoted-src w)) " "))]
          :when edit]
      [(:start w) (:end w) edit])))

(defn executed-text
  "The part of a shell text that runs or names files (the first 256 KiB; command-source? withholds a longer one). code? keeps the code that a non-shell interpreter
  reads from a heredoc (for the regex checks); without it the text is shell only (for the word checks)."
  ([s] (executed-text s 0 true))
  ([s depth] (executed-text s depth true))
  ([s depth code?]
   (let [s (strip-heredocs (subs (str s) 0 (min (count (str s)) max-k0-scan)) code?)]
     (let [sb (StringBuilder.)
           pos (reduce (fn [pos [start end edit]] (.append sb (subs s pos start)) (.append sb edit) end)
                       0 (sort-by first (prose-edits s depth code?)))]
       (str (.append sb (subs s pos)))))))

(def env-accessor #"(?i)\b(?:os\.)?environ\b|\bprocess\.env\b|\bgetenv\b")
(def env-single #"^\s*(?:\.(?:get|setdefault|pop|fetch)\s*\(|\?\.|\.|\[|\()\s*['\"]?([A-Za-z_][A-Za-z0-9_]*)")
(def env-dump-methods #{"items" "keys" "values" "entries" "toJSON" "to_h" "to_a" "each"})
(def secret-env-name #"(?i)token|secret|passw|passphrase|api_?key|private_?key|credential|cookie|session|access_?key|auth")

(def print-call #"(?i)\b(?:print|println|printf|puts|pp|echo|console\.(?:log|error|info|warn)|(?:sys\.)?std(?:out|err)\.write|prn|pprint)\b")

(defn- env-access?
  "The whole environment (os.environ, process.env, getenv(), /proc/*/environ), or one variable with a secret name printed on
  the same line. os.environ.get('LAYOUT') reads an ordinary value; token=os.environ['MCP_TOKEN'] passes a secret to a
  client without printing it (printing it through another variable is the accepted residual)."
  [s]
  (let [m (re-matcher env-accessor s)]
    (loop []
      (if-not (.find m)
        false
        (let [after (subs s (.end m) (min (count s) (+ (.end m) 200)))]
          (if (re-find #"^\s*\.copy\s*\(\s*\)" after)
            ;; env = os.environ.copy() / run(cmd, env=os.environ.copy()) hands a copy to a child process without printing it;
            ;; print(os.environ.copy()) or any other use of the copy is a dump.
            (if (and (re-find #"^\s*\.copy\s*\(\s*\)\s*(?:[,)\n;#]|$)" after)
                     (let [line-start (inc (or (str/last-index-of s "\n" (.start m)) -1))
                           before (subs s line-start (.start m))]
                       (and (re-find #"(?:^|[^=!<>])=\s*$" before) (not (re-find print-call before)))))
              (recur)
              true)
            (if-let [[_ name] (re-find env-single after)]
              (if (or (env-dump-methods name)
                      (and (re-find secret-env-name name)
                           (let [line-start (inc (or (str/last-index-of s "\n" (.start m)) -1))]
                             (re-find print-call (subs s line-start (.start m))))))
                true
                (recur))
              true)))))))

(defn- segment-source?
  "env/printenv printing the environment, and a token-named file in a reading position (cat mytoken, < mytoken, f=mytoken)."
  [text]
  (let [words (shell-words text)]
    (boolean
     (some (fn [seg]
             (let [ws (vec seg)
                   texts (mapv :text ws)
                   prog-idx (program-index texts)
                   program (when prog-idx (last-element (texts prog-idx)))
                   operands (if prog-idx (subvec ws (inc prog-idx)) [])
                   token-file? (fn [t] (and (not (re-find #"\s" t)) (re-matches token-file-word (last-element t))))
                   subs-ok (if-let [allowed (reading-subcommands program)]
                             (let [names (set (map :text operands))]
                               (or (seq (set/intersection names allowed))
                                   (and (= program "git") (names "log") (seq (set/intersection names #{"-p" "--patch" "-u" "--cc"})))))
                             (not (mention-programs program)))]
               (or (some #(when-let [[_ v] (re-matches #"[A-Za-z_]\w*=(.*)" %)] (token-file? v)) (take (or prog-idx (count texts)) texts))
                   (= "printenv" program)
                   ;; kubectl exec pod -- printenv GITHUB_TOKEN / -- sh -c 'printenv': the remote command is judged like a
                   ;; local one (BOXP-428 TD-12 P0)
                   (and (#{"kubectl" "oc"} program)
                        (let [after (map :text operands)
                              remote (rest (drop-while #(not= "--" %) after))
                              quote-word (fn [t] (if (re-find #"[\s'\"$`\\;&|<>()]" t)
                                                   (str "'" (str/replace t "'" "'\\''") "'")
                                                   t))]
                          (and (seq remote)
                               (segment-source? (executed-text (str/join " " (map quote-word remote)))))))
                   ;; set / export / declare / typeset with nothing to set, or -p / -x, print the environment
                   (and (#{"set" "export" "declare" "typeset"} program)
                        (or (empty? operands) (some #(re-matches #"-[A-Za-z]*[px]" (:text %)) operands)))
                   (and (= "env" program)
                        (loop [[t & more] (map :text operands)]
                          (cond (nil? t) true
                                (and (empty? more) (re-matches #"\d+" t)) true ; env A=1 2>&1
                                (re-matches #"-[A-Za-z]*S.*|--split-string(?:=.*)?" t) true
                                (#{"-u" "--unset" "-C" "--chdir"} t) (recur (rest more))
                                (or (str/starts-with? t "-") (re-matches #"[A-Za-z_]\w*=.*" t)) (recur more)
                                :else false)))
                   (and subs-ok (some #(and (not (str/starts-with? (:text %) "-")) (token-file? (:text %))) operands)))))
           (segments words)))))

(defn- redirect-source? [text]
  ;; `< file` is read by any program, including a mention program.
  (boolean (some (fn [[a b]] (and (= "<" (:text a)) (not (:break b)) (re-matches token-file-word (last-element (:text b)))))
                 (partition 2 1 (shell-words text)))))

(defn- command-source? [text]
  (let [t (executed-text text) sh (executed-text text 0 false)]
    (boolean (or (> (count (str text)) max-k0-scan) ; not parsed beyond this: fail closed
                 (re-find sensitive-path t) (re-find sensitive-command t) (re-find kubectl-secret t)
                 (env-access? t) (segment-source? sh) (redirect-source? sh)))))

(defn- path-source? [v]
  (let [v (str v)]
    (boolean (or (re-find sensitive-path (str " " v)) (re-matches token-file-word (last-element v))))))

(defn- command-of [v]
  (if (sequential? v)
    (let [v (mapv str v) i (first (keep-indexed (fn [i w] (when (shell-flag? w) i)) v))]
      (if (and i (interpreter? (first v)) (< (inc i) (count v)))
        (v (inc i))
        (str/join " " (map #(if (re-find #"\s" %) (str "'" (str/replace % "'" "'\\''") "'") %) v))))
    (str v)))

(defn withhold-output?
  "K0 on a tool input: a map (or JSON object text) is judged by its path and command arguments only."
  [input]
  (try
    (let [m (cond (map? input) input
                  (and (string? input) (str/starts-with? (str/triml input) "{")) (json/parse-string input true))]
      (if (map? m)
        (boolean (or (some #(some-> (get m %) path-source?) path-keys)
                     (some #(some-> (get m %) command-of command-source?) command-keys)))
        (let [s (str input)]
          (or (command-source? s) (and (not (re-find #"\s" (str/trim s))) (path-source? (str/trim s)))))))
    (catch Throwable _ true)))

(defn env-dump? [output]
  (let [s (str output)] (boolean (and (re-find #"(?:^|[^A-Za-z0-9_])PATH=" s)
                                        (re-find #"(?:^|[^A-Za-z0-9_])HOME=" s)))))

(defn guard-safe?
  "Scan again instead of relying on the per-field pass."
  [text values]
  (let [result (redact (str/replace text placeholder "") values)]
    (and (not= "[dropped: redaction error]" (:value result))
         (empty? (:redactions result))
         (not (re-find loose-word (str/replace text placeholder ""))))))

;; A running run is read again every few seconds and almost all of it is unchanged. In `watch` the results
;; of the scans are kept in memory (never on disk: the keys are unmasked text) while they are still used.
(def ^:dynamic *memo* nil)

(defn- memo [k f]
  (if-not *memo*
    (f)
    (let [{:keys [new old]} @*memo*
          hit (or (find new k) (find old k))
          v (if hit (val hit) (f))]
      (swap! *memo* assoc-in [:new k] v)
      v)))

(defn- forget-unused! [] (when *memo* (swap! *memo* (fn [m] {:old (:new m) :new {}}))))

;; The pass that runs on every field. Rebound in tests to prove the final guard catches a miss.
(def ^:dynamic *redact-field* (fn [text values] (memo [:redact text values] #(redact text values))))

;; ------------------------------------------------------------------- config

(defn- env-long [env k default]
  (try (Long/parseLong (get env k "")) (catch Exception _ default)))

(defn config [env]
  (let [root (fs/path (get env "CODEX_TASK_BOARD_ROOT" (str (fs/home) "/.codex-task-board")))
        dir (fs/path root "langfuse-exporter")]
    {:root root
     :dir dir
     :spool (fs/path dir "spool")
     :state-file (fs/path dir "state.edn")
     :metrics-file (fs/path dir "metrics.prom")
     :claude-projects (fs/path (get env "CLAUDE_HOME" (str (fs/home) "/.claude")) "projects")
     :codex-sessions (fs/path (get env "CODEX_HOME" (str (fs/home) "/.codex")) "sessions")
     :url (str/replace (get env "LANGFUSE_URL" "http://langfuse-web.langfuse.svc.cluster.local:3000") #"/+$" "")
     :public-key (get env "LANGFUSE_PUBLIC_KEY")
     :secret-key (get env "LANGFUSE_SECRET_KEY")
     :secret-values (secret-values env)
     :max-field-bytes (env-long env "LANGFUSE_MAX_FIELD_BYTES" 32768)
     :max-spans (env-long env "LANGFUSE_MAX_SPANS_PER_RUN" 2000)
     :max-run-bytes (env-long env "LANGFUSE_MAX_RUN_BYTES" (* 16 1024 1024))
     :max-batch-bytes (* 2 1024 1024)
     :max-log-bytes (* 256 1024 1024)
     :spool-max-bytes (env-long env "LANGFUSE_SPOOL_MAX_BYTES" (* 256 1024 1024))
     :spool-ttl-ms (* 3 86400000)
     :max-attempts (env-long env "LANGFUSE_MAX_ATTEMPTS" 20)
     :max-runs-per-tick (env-long env "LANGFUSE_MAX_RUNS_PER_TICK" 5)
     :max-age-ms (* 7 86400000)
     :marker-keep-ms (* 30 86400000)
     :terminal-settle-ms 60000
     :connect-timeout-ms 3000
     :request-timeout-ms 15000
     :batch-pause-ms 200
     :interrupted-settle-ms 600000
     :live-interval-ms (* 1000 (env-long env "LANGFUSE_LIVE_SECONDS" 15))
     :watch-ms (* 1000 (env-long env "LANGFUSE_WATCH_SECONDS" 600))
     :live-lag-ms 5000
     :root-refresh-ms 300000
     :backoff-base-ms 5000
     :backoff-max-ms 300000}))

;; ---------------------------------------------------------------- utilities

(defn- sha256-hex [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn trace-id [ticket run] (subs (sha256-hex (str "task-board:" ticket ":" run)) 0 32))
(defn span-id [tid k] (subs (sha256-hex (str tid k)) 0 16))

(defn- ->millis [ts]
  (try (.toEpochMilli (java.time.Instant/parse (str ts))) (catch Exception _ nil)))

(defn run-started-ms
  "Run ids start with their UTC start time, which summary.edn does not always carry."
  [run]
  (try
    (let [fmt (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'")]
      (-> (java.time.LocalDateTime/parse (subs run 0 16) fmt)
          (.toInstant java.time.ZoneOffset/UTC)
          .toEpochMilli))
    (catch Exception _ nil)))

(defn- bytes-of [^String s] (alength (.getBytes s "UTF-8")))

(defn truncate-field [^String s max-bytes]
  (let [b (.getBytes s "UTF-8")]
    (if (<= (alength b) max-bytes)
      s
      (str (String. b 0 (int max-bytes) "UTF-8") "…[truncated " (- (alength b) max-bytes) " bytes]"))))

(defn read-jsonl
  "Malformed lines are skipped: a partial last line must not lose the whole log."
  [path]
  (with-open [r (java.io.BufferedReader. (java.io.FileReader. (str path)))]
    (doall (keep (fn [line] (try (json/parse-string line true) (catch Exception _ nil)))
                 (line-seq r)))))

;; Set while a running run is read: lines younger than this wait for the next pass. A parent and its children
;; write different files, so without a common cut a child could be judged before the parent's evidence is seen.
(def ^:dynamic *horizon-ms* nil)
;; In `watch`: path -> {:offset :carry :lines}, so that a growing log is parsed once.
(def ^:dynamic *files* nil)

(def ^:private image-types #{"image" "input_image" "image_url" "document" "audio" "input_audio"})

(defn- slim-block [block]
  (cond
    (not (map? block)) block
    (image-types (str (:type block))) (select-keys block [:type])
    (sequential? (:content block)) (update block :content #(mapv slim-block %))
    :else block))

(defn- slim-line
  "Only what the spans are built from. Pictures are most of a long log and never leave."
  [line]
  (let [blocks (fn [m k] (cond-> m (sequential? (get m k)) (update k #(mapv slim-block %))))]
    (case (:type line)
      ("assistant" "user") (update (select-keys line [:type :timestamp :message]) :message blocks :content)
      "attachment" (select-keys line [:type :timestamp :attachment])
      "api-request-blob" (when (= "system" (get-in line [:message :role])) (select-keys line [:type :timestamp :hash :message]))
      ("session_meta" "turn_context") line
      "event_msg" (when (= "token_count" (get-in line [:payload :type])) line)
      "response_item" (when-not (= "reasoning" (get-in line [:payload :type]))
                        (update line :payload #(-> % (blocks :content) (blocks :output))))
      "thread.started" line
      nil)))

(defn- parse-line [^String line] (try (slim-line (json/parse-string line true)) (catch Exception _ nil)))

(defn- join-bytes ^bytes [^bytes a ^bytes b from to]
  (let [out (byte-array (+ (alength a) (- to from)))]
    (System/arraycopy a 0 out 0 (alength a))
    (System/arraycopy b from out (alength a) (- to from))
    out))

(defn- tail-lines
  "The parsed complete lines of a growing file. An unfinished last line waits in :carry."
  [path]
  (let [known (get @*files* path)
        known (if (and known (>= (fs/size path) (:offset known))) known {:offset 0 :carry (byte-array 0) :lines []})
        chunk (byte-array (* 1024 1024))
        state (with-open [file (java.io.RandomAccessFile. (str path) "r")]
                (.seek file (:offset known))
                (loop [{:keys [offset ^bytes carry lines] :as state} known]
                  (let [n (.read file chunk)]
                    (if (neg? n)
                      state
                      (let [end (loop [i (dec n)] (cond (neg? i) nil (= 10 (aget chunk i)) i :else (recur (dec i))))]
                        (recur
                         (if end
                           {:offset (+ offset n)
                            :carry (java.util.Arrays/copyOfRange chunk (int (inc end)) (int n))
                            :lines (into lines (keep parse-line) (str/split (String. (join-bytes carry chunk 0 end) "UTF-8") #"\n"))}
                           {:offset (+ offset n) :carry (join-bytes carry chunk 0 n) :lines lines})))))))]
    (swap! *files* assoc path (assoc state :used true))
    (:lines state)))

(defn read-session [path]
  (let [path (str path)
        lines (if *files* (tail-lines path) (keep slim-line (read-jsonl path)))]
    (if *horizon-ms*
      (filterv #(<= (or (->millis (:timestamp %)) 0) *horizon-ms*) lines)
      (vec lines))))

(defn- close-unused-files! []
  (when *files* (swap! *files* (fn [files] (into {} (for [[path state] files :when (:used state)] [path (dissoc state :used)]))))))

(defn- safe-slurp [path] (when (fs/exists? path) (try (slurp (str path)) (catch Exception _ nil))))

(defn content-text
  "Images and binary blocks never leave as bytes. Thinking and reasoning are never included."
  [content]
  (cond
    (string? content) content
    (sequential? content)
    (str/join "\n"
              (keep (fn [block]
                      (if-not (map? block)
                        (str block)
                        (case (str (:type block))
                          ("text" "input_text" "output_text") (:text block)
                          ("image" "input_image" "image_url" "document" "audio" "input_audio") "[image omitted]"
                          "tool_result" (str "[tool_result " (:tool_use_id block) "]")
                          ("thinking" "redacted_thinking" "reasoning" "tool_use") nil
                          (str "[" (:type block) " omitted]"))))
                    content))
    (nil? content) ""
    :else (json/generate-string content)))

;; --------------------------------------------------------------- trace model

(defn- attr [k v]
  {:key k
   :value (cond
            (sequential? v) {:arrayValue {:values (mapv (fn [x] {:stringValue (str x)}) v)}}
            (boolean? v) {:boolValue v}
            (integer? v) {:intValue (str v)}
            :else {:stringValue (str v)})})

(defn- attrs [m] (mapv (fn [[k v]] (attr k v)) m))

(defn- nanos [ms] (str (* (long ms) 1000000)))

(defn- mk-span
  [{:keys [tid trace-attrs]} {:keys [key parent name start end attrs-map level]}]
  (let [start (or start 0)
        end (max start (or end start))]
    (cond-> {:traceId tid
             :spanId (span-id tid key)
             :name name
             :kind 1
             :startTimeUnixNano (nanos start)
             :endTimeUnixNano (nanos end)
             :attributes (into (attrs trace-attrs) (attrs attrs-map))}
      parent (assoc :parentSpanId (span-id tid parent))
      (= level "ERROR") (assoc :status {:code 2}))))

;; Values that a name-based known format named (password: x, --token x, -u user:x, env entries). Masking them only
;; in place leaves a bare restatement elsewhere in the run readable, so the exporter masks the same value in every
;; field of the run (exact text and its serialized escapes; other transforms are the accepted residual,
;; THREAT_MODEL 2). A value of 1-3 characters is pinned as a whole word (WordValue). A value too long or too many to
;; mask is unpinned: in a tool result it withholds the later bodies of the lineage.
(def pin-kinds #{:env-entry :flag :cli-password :assignment})
(def min-pinned-length 4)
(def max-pinned-length 256)
(def max-pinned-values 64)
(def name-separator #"(?s)^(.*?)(?:[:=]|\\+u00(?:3[aA]|3[dD]))")

(def ^:private opening-quote (re-pattern (str "(?i)^" quote-pattern)))
(def ^:private unquoted-chars
  (str #"[^\s,;}\]\"'\\&]|\\\\|\\(?![nrt\"']|u00(?:22|27))|&(?!quot|apos|#0*(?:34|39)(?!\d)|#x0*(?:22|27)(?![0-9a-fA-F]))"))
(def ^:private unquoted-value (re-pattern (str "(?i)^(?:" unquoted-chars ")++")))
;; A CLI password or flag value is a shell word: an escaped space (apple\ orchard) does not end it.
(def ^:private unquoted-shell-value (re-pattern (str "(?i)^(?:(?<!\\\\)\\\\++[ \\t]|" unquoted-chars ")++")))
(def ^:private escaped-space #"(?<!\\)\\++([ \t])")

;; A quote is escaped by the backslash run before it. A plain quote (n backslashes in q: 0 at the top level, 1 for \" inside
;; a JSON string, 3 a layer deeper) closes when that run is a multiple of 2*(n+1): each backslash of the value is written
;; as n+1 backslashes at that depth, and an escaped quote adds an odd count of them. Other quote forms (\u0022, &quot;)
;; close after an even run. The value keeps the escaped backslashes.
(defn- closing-quote
  "Index in body where the value opened by quote token q ends, or nil when it never closes."
  [body q]
  (let [plain (re-matches #"(\\*)[\"']" q)
        unit (if plain (* 2 (inc (count (second plain)))) 2)
        m (re-matcher (java.util.regex.Pattern/compile (str "(?<!\\\\)(\\\\*)" (java.util.regex.Pattern/quote q))
                                                       java.util.regex.Pattern/CASE_INSENSITIVE) body)]
    (loop []
      (when (.find m)
        (let [run (count (.group m 1))]
          (if (zero? (mod run unit)) (+ (.start m) run) (recur)))))))

(defn- first-value
  "The value at the start of s: up to the matching quote when quoted, else up to a delimiter."
  [s]
  (let [s (str/triml (str s))]
    ;; Quotes include their serialized forms (\", \u0022, &quot;, &#34;, &#x22;, &apos;), matched as the in-place
    ;; mask (quote-pattern) matches them: the value ends at the same quote token.
    (if-let [q (re-find opening-quote s)]
      (let [body (subs s (count q))
            ;; A quote token preceded by an escaping backslash run does not end the value (password: "a\"b" captures
            ;; a\"b and its decoded form a"b), while one preceded by escaped backslashes does (password: "hunterhorse\\"
            ;; captures hunterhorse\\ and its decoded form hunterhorse\).
            end (closing-quote body q)]
        (if end (subs body 0 end) body))
      ;; Unquoted: stop at a quote, an entity quote or a quote/line escape (\", \u0022, \n, \r, \t) too, so a value
      ;; inside serialized JSON or HTML does not take the closing quote or a \n escape with it. Any other backslash
      ;; (password: \mysecret123, its JSON form \\mysecret123, my\secret) is part of the value, not its end.
      (or (re-find unquoted-value s) ""))))

;; A redaction placeholder is never a value. A $VAR / ${VAR} form may be a variable reference or a real password
;; starting with $ (password: $hunterhorse): it is pinned like any value (masking a later ${VAR} is a harmless
;; over-mask), and when it is too short to pin it does not withhold, since it is most likely a reference.
(defn- reference? [v]
  ;; A value of symbols only (password: ==) can be a real password: it is pinned when long enough, and a short one
  ;; withholds the lineage (named-values), since a whole-word match cannot bound it. A printf directive (password: %d)
  ;; or digits with a colon (password: 1234:) are pinned like any value (a later %d is over-masked as a whole word).
  ;; A value that merely starts like a template ("{{hunter123") is pinned too (BOXP-428 TD-12); only a whole
  ;; template expression is skipped (template-expression?).
  (boolean (re-matches #"\[REDACTED:[a-z_-]+\]" v)))

(defn- template-expression?
  "Not a credential by shape (BOXP-428 TD-12): an unquoted template opener whose expression the value scan cut off at
  the space, closed later on the same line (password: ${{ secrets.X }}, {{ .Values.x }}, {% x %}). The opener must be
  the whole value, unquoted (the match ends with it), and followed by a space and a closer on the line; a quoted or
  unclosed opener (password: \"{{\", password: {{) is a value like any other (short symbols withhold the lineage).
  The match text carries no position, so every occurrence of it must be closed: an unclosed password: {{ followed
  later by password: {{ secrets.X }} is not a template (arch#14742 review), and the short value withholds. The closer
  must come before any other opener: in password: {{ note password: {{ secrets.X }} the closer belongs to the second
  template, so the first opener is unclosed (arch#14742 review)."
  [text m v]
  (boolean (and (re-matches #"\$?\{[{%]-?" v)
                (str/ends-with? (str m) v)
                (let [occurrence (.matcher (re-pattern (java.util.regex.Pattern/quote (str m))) text)
                      closed (.matcher #"[ \t]+(?:[^\r\n{]|\{(?![{%]))*?[}%]\}" text)]
                  (loop [seen? false]
                    (if (.find occurrence)
                      (do (.region closed (.end occurrence) (count text))
                          (when (.lookingAt closed) (recur true)))
                      seen?))))))

(defn- grep-location?
  "A grep -n location (runtime-authorization.yaml:4:): the name is a file name with an extension and the value is the
  line number with its colon. Only this shape is skipped; password: 1234: is pinned (BOXP-428 TD-12)."
  [match v]
  (boolean (and (re-matches #"\d+:" v)
                (re-find #"\.[A-Za-z0-9]{1,10}[\"']?$" (str/trim (str (second (re-find name-separator (str match)))))))))

(defn- variable-like? [v]
  (boolean (re-matches #"\$\{?[A-Za-z_][A-Za-z0-9_]*\}?" v)))

;; A list or object value (password: [a, b], token: {primary: a}) is masked in place as a whole (mask-structured);
;; each element is pinned too. Quoted elements keep their commas; a key followed by : or = names, not a value.
(def ^:private collection-gap #"^(?:[\s,;\[\]{}()]++|\\++[nrt](?![A-Za-z0-9]))++")

(defn- collection-values [s]
  (let [object? (str/starts-with? (str/triml s) "{")]
    (loop [s s acc [] n 0]
      (let [s (str/replace-first s collection-gap "")]
        ;; More than max-pinned-values elements already unpins the value; stop scanning there. Past 256 tokens
        ;; (mostly keys) the rest is returned as one value, which unpins it when long (fail closed).
        (cond
          (or (str/blank? s) (> (count acc) max-pinned-values)) acc
          (> n 256) (conj acc s)
          :else
          (let [q (re-find opening-quote s)
                v (first-value s)
                v (if q v (first (str/split v #"[\[\]{}()]" 2)))
                consumed (cond (not q) (count v)
                               (> (count s) (+ (count q) (count v))) (+ (count q) (count v) (count q))
                               :else (count s))
                consumed (max 1 (min consumed (count s)))
                after (subs s consumed)
                key? (or (re-find #"^\s*(?:[:=]|\\+u00(?:3[aA]|3[dD]))" after)
                         (and (not q) (re-find #"[:=]$" v)))
                after (if (and key? (not (re-find #"[:=]$" (str v)))) (str/replace-first after #"^\s*(?:[:=]|\\+u00(?:3[aA]|3[dD]))" "") after)
                ;; key:value with no space after the separator: inside an object only the value is a value; in a
                ;; list ([{primary:a}], [a:b]) the token may be a nested object or a literal, so pin both.
                pair (when (and (not q) (not key?)) (second (re-find #"^[\w.-]+[:=](.+)$" v)))
                acc (if (and pair (not object?) (not (str/blank? v))) (conj acc v) acc)
                v (or pair v)]
            (recur after (if (or key? (str/blank? v)) acc (conj acc v)) (inc n))))))))

(def ^:private env-value-key (re-pattern (str "(?i)" key-start "value(?:" quote-pattern ")?" gap-pattern "[:=]" gap-pattern)))

(def ^:private flag-head #"^\S+[ \t]+")

(defn- shell-values
  "A CLI password or flag value as written and, when it escapes spaces, as the shell decodes it (apple orchard)."
  [s]
  (let [s (str/triml (str s))]
    (if (or (re-find opening-quote s) (re-find #"^\[REDACTED:" s))
      [(first-value s)]
      (let [w (str/trim (or (re-find unquoted-shell-value s) ""))
            d (str/replace w escaped-space "$1")]
        (if (= d w) [w] [w d])))))

(defn- open-template?
  "An unquoted template opener ({{, {%) that no closer follows on its line (arch#14742 review): it is not an object
  or a template expression but the value itself (password: {{ is a short symbol password and withholds the lineage).
  A closed template ({{ .Values.x }}) is still scanned as a bracket; a closer after another opener on the line closes
  that opener, not this one ({{ note {{ x }} is open)."
  [s]
  (let [s (str/triml (str s))]
    (boolean (and (re-find #"^\{[{%]" s)
                  (not (re-find #"^\{[{%]-?[ \t]+(?:[^\r\n{]|\{(?![{%]))*?[}%]\}" (subs s 0 (min (count s) 4096))))))))

(defn- match-values [kind m]
  (case kind
    :assignment (let [[head key] (re-find name-separator m)
                      tail (subs m (count head))
                      key (str/replace (str key) #"[\"'\\\s]" "")]
                  (cond (re-find #"^\s*[|>]" tail) (map str/trim (rest (str/split tail #"\r?\n|\\+n")))
                        (and (re-find #"^\s*[\[{(]" tail) (not (open-template? tail))) (collection-values tail)
                        :else (let [v (first-value (str/triml tail))] (when-not (setting? key v) [v]))))
    :flag (let [tail (str/replace-first m flag-head "")]
            (if (and (re-find #"^[\[{(]" tail) (not (open-template? tail))) (collection-values tail) (shell-values tail)))
    :cli-password (if (re-find #"(?i)^(?:-u|--user)" m)
                    (let [rest (str/replace-first m #"(?i)^(?:-u|--user)[ \t=]*" "")]
                      (if (re-find opening-quote rest)
                        ;; -u 'user:pass word': the whole quoted word is user:password.
                        (let [w (first-value rest) i (str/index-of w ":")] (when i [(subs w (inc i))]))
                        (shell-values (str/replace-first rest #"^[^\s:]+:" ""))))
                    (shell-values (str/replace-first m #"(?is)^.*?\s-p[ \t]*" "")))
    ;; The value key takes every serialized quote form (&quot;value&quot;:, \u0022value\u0022:), as entry-key does.
    ;; A list or object value ("value": ["a", "b"]) is masked in place as a whole; each element is pinned.
    :env-entry (let [matcher (re-matcher env-value-key m)]
                 (when (.find matcher)
                   (let [tail (str/triml (subs m (.end matcher)))]
                     (if (and (re-find #"^[\[{(]" tail) (not (open-template? tail))) (collection-values tail) [(first-value tail)]))))
    nil))

(def ^:private tag-close #"(?i)>|&gt;|&#0*62;|&#x0*3e;|\\+u003e")
(def ^:private element-split
  #"(?i)(?:<|&lt;|&#0*60;|&#x0*3c;|\\+u003c)[^<>&\\]{0,256}?(?:>|&gt;|&#0*62;|&#x0*3e;|\\+u003e)|\r?\n|\\+[nrt]")

(defn- element-values
  "Text values inside an XML element whose tag names a secret (<password>x</password>, encoded forms too). The
  element is masked in place; its text is pinned like an assignment value so a bare restatement is masked too.
  Nested child tags and line breaks separate values. A self-closing tag names nothing: secret-element does not
  start a match at one (so <password/><password>x</password> yields the second element); an opening tag longer than
  that lookahead's 512 characters is treated as an element (fail closed)."
  [m]
  (let [closer (re-matcher tag-close m)]
    (when (.find closer)
      (let [open-tag (subs m 0 (.start closer))]
        (if (and (<= (count open-tag) 512) (re-find #"[/\\]\s*$" open-tag))
          nil
          (let [inner (subs m (.end closer))
                inner (if-let [c (re-find #"(?is)^(.*)(?:<|&lt;|&#0*60;|&#x0*3c;|\\+u003c)\\*/[\w:.-]+\s*(?:>|&gt;|&#0*62;|&#x0*3e;|\\+u003e)$" inner)]
                        (second c) inner)]
            (for [segment (str/split inner element-split)
                  :let [v (-> segment str/trim (str/replace #"^(?:\\*[\"'])+|(?:\\*[\"'])+$" "") str/trim)]
                  :when (not (str/blank? v))]
              v)))))))

;; A value captured from a serialized body keeps its escapes (password: &quot;a&amp;b&quot; captures a&amp;b), while
;; a later restatement can be the decoded text (a&b). Both are pinned: the decoded form is matched with its own
;; escapes by value-pattern, so pinning it covers the plain restatement and every serialization of it.
(def ^:private entity-escape #"&(?:#0*(\d{1,7})|#[xX]0*([0-9a-fA-F]{1,6})|(amp|lt|gt|quot|apos));")
(def ^:private json-escape #"\\(?:u([0-9a-fA-F]{4})|([\"'\\/bfnrt]))")

(defn- code-point-str [n]
  (when (and n (<= 1 n 0x10FFFF)) (String. (Character/toChars (int n)))))

(defn- decode-once [v]
  (-> v
      (str/replace entity-escape
                   (fn [[m dec hex named]]
                     (or (cond dec (code-point-str (parse-long dec))
                               hex (code-point-str (Long/parseLong hex 16))
                               :else ({"amp" "&" "lt" "<" "gt" ">" "quot" "\"" "apos" "'"} named))
                         m)))
      (str/replace json-escape
                   (fn [[m hex c]]
                     (or (if hex
                           (str (char (Integer/parseInt hex 16)))
                           ({"\"" "\"" "'" "'" "\\" "\\" "/" "/" "b" "\b" "f" "\f" "n" "\n" "r" "\r" "t" "\t"} c))
                         m)))))

(defn- decoded-forms
  "v and its decoded forms (HTML entities and JSON escapes, up to 3 nested layers)."
  [v]
  (loop [v v acc [v] n 0]
    (let [d (decode-once v)]
      (if (or (= d v) (>= n 3)) acc (recur d (conj acc d) (inc n))))))

(defn- bracket-matches
  "Assignment or flag matches in text; one whose value opens a bracket (password: [a, b], --password [a, b]) extends
  to the matching close (or the end of text, fail closed), as mask-structured masks it. head-of returns the text
  before the value (name and separator)."
  [pattern text head-of]
  (let [m (re-matcher pattern text) n (count text)]
    ;; A match inside an extended value is already covered by it (its elements are scanned there); skipping it
    ;; keeps unclosed brackets (password: [password: [ ...) linear.
    (loop [acc [] covered 0]
      (if (.find m)
        (if (< (.start m) covered)
          (recur acc covered)
        (let [s (.group m)
              head (head-of s)
              ;; ${NAME:-default} (also :=, :?, :+): the operator is not part of the value; the default after it is
              ;; (BOXP-428 TD-12: ${ANTHROPIC_API_KEY:-} names no value, ${API_TOKEN:-x} names x).
              s (if (and head (>= (.start m) 2) (= "${" (subs text (- (.start m) 2) (.start m)))
                         (str/ends-with? head ":") (< (count head) (count s)) (#{\- \= \? \+} (.charAt s (count head))))
                  (str head (subs s (inc (count head))))
                  s)
              pos (loop [p (+ (.start m) (count head))]
                    (if (and (< p n) (#{\space \tab} (.charAt text p))) (recur (inc p)) p))]
          ;; An unquoted template opener ({{, {%) with no closer on its line is not an object: it is the value
          ;; itself (password: {{ is a short symbol password and withholds; arch#14742 review). A closed template
          ;; expression ({{ .Values.x }}) is still scanned as a bracket.
          (if (and head (< pos n) (contains? closers (.charAt text pos))
                   (not (open-template? (subs text pos (min n (+ pos 4096))))))
            (let [end (max (.end m) (bracket-end text pos n))]
              (recur (conj acc (subs text (.start m) end)) end))
            (recur (conj acc s) covered))))
        acc))))

(defn- env-value-head
  "The text of an env entry match up to its value (name, value key and separator), or nil."
  [s]
  (let [m (re-matcher env-value-key s)] (when (.find m) (subs s 0 (.end m)))))

(defn- reversed-bracket-entries
  "Env entries whose list or object value comes before a secret name ({\"value\": [a, b], \"name\": \"API_SECRET\"}),
  as mask-reversed-entries masks them in place: each is the text from the value key to the bracket's close. The scan
  is bounded by the same limits; past them mask-reversed-entries fails and the field is withheld."
  [text]
  (let [matcher (.matcher entry-value text)]
    (loop [acc [] position 0 scanned 0]
      (if (and (< scanned max-reversed-entries) (.find matcher))
        (if (< (.start matcher) position)
          (recur acc position (inc scanned))
          (let [end (bracket-end text (.end matcher) (+ (.end matcher) max-reversed-value))
                after (.matcher entry-name-after text) _ (.region after end (count text))]
            (if (.lookingAt after)
              (recur (conj acc (subs text (.start matcher) end)) end (inc scanned))
              (recur acc position (inc scanned)))))
        acc))))

(defn named-values
  "{:values [...] :unpinned? bool} for the name-based known formats in text."
  [text]
  (let [text (str text)
        found (concat
               (for [[kind pattern] patterns :when (pin-kinds kind)
                     match (case kind
                             :assignment (bracket-matches pattern text #(first (re-find name-separator %)))
                             :flag (bracket-matches pattern text #(re-find flag-head %))
                             :env-entry (bracket-matches pattern text env-value-head)
                             (re-seq pattern text))
                     :let [m (if (vector? match) (first match) match)]
                     v (match-values kind m)
                     :let [v (str/trim (str v))]
                     :when (and (not (str/blank? v)) (not (reference? v)) (not (template-expression? text m v))
                                (not (and (= kind :assignment) (grep-location? m v))))]
                 v)
               (for [entry (reversed-bracket-entries text)
                     v (match-values :env-entry entry)
                     :let [v (str/trim (str v))]
                     :when (and (not (str/blank? v)) (not (reference? v)))]
                 v)
               (for [match (re-seq secret-element text)
                     v (element-values (if (vector? match) (first match) match))
                     :when (not (reference? v))]
                 v))
        found (distinct (mapcat decoded-forms found))
        short-symbols? (fn [v] (and (< (count v) min-pinned-length) (not (re-find #"[\p{L}\p{N}]" v))))
        unpinned? (boolean (or (some #(> (count %) max-pinned-length) found)
                               ;; A short value of symbols only (password: ==) has no word boundary to pin it by and
                               ;; masking it everywhere would blank operators (a == b): it withholds the lineage.
                               (some short-symbols? found)
                               (> (count found) max-pinned-values)))]
    {:values (vec (filter #(<= min-pinned-length (count %) max-pinned-length) found))
     ;; Shorter values are pinned as whole words; a short $X form is most likely a reference and is not pinned.
     :words (vec (filter #(and (< (count %) min-pinned-length) (not (variable-like? %)) (not (short-symbols? %))) found))
     :unpinned? unpinned?}))

(def withheld-model-output "[withheld: the session saw a known source or a known format]")
(def withheld-tool-output "[withheld: sensitive path or command]")
(def ^:dynamic *exposure-values* [])

;; Kinds whose value is a credential by its own shape. A hit of one of these in a tool result withholds the
;; later bodies of the lineage. Name-based kinds (assignment, env entry, flag, cli password, XML element) mask
;; the value in place and pin it for the run (named-values): they also match ordinary code and logs such as TOKEN_FILE=/work/x or
;; credentials: 'same-origin', and a transformed restatement elsewhere is the accepted residual (THREAT_MODEL 2).
(def lineage-kinds #{:private-key :header :url-credentials :jwt :provider-key :aws-key :google-key :telegram :bearer})

(def placeholder-credential
  #"(?i)[$<{%*\[].*|x+|\.+|pass(?:word|wd|phrase)?\d?|pwd|secret|(?:api[_-]?|access[_-]?|auth[_-]?)?(?:key|token)|changeme|your[\w-]*|my[\w-]*pass\w*|example\w*")

(defn- placeholder-credential? [v]
  ;; Surrounding punctuation is prose ("a bearer token."); a short lower-case word ("bearer tokens", "Bearer auth") is a word.
  (let [v (str/replace (str/trim (str v)) #"^[\"'`(\[{]+|[\"'`.,;:)\]}/]+$" "")]
    (boolean (or (str/blank? v) (re-matches placeholder-credential v) (re-matches #"[A-Z_]+" v) (re-matches #"[a-z]{1,12}" v)))))

(defn- credential-shaped?
  "A header, bearer or URL-credential hit is lineage evidence unless its value is a documentation placeholder:
  `Authorization: Bearer <token>`, `Bearer YOUR_API_TOKEN`, `Bearer $TOKEN`, `postgres://user:password@db` (BOXP-428 TD-12).
  Either way the hit is masked in place; only the withholding of what follows depends on this."
  [kind m]
  (case kind
    :bearer (not (placeholder-credential? (first (str/split (str/replace m #"(?i)^bearer\s+" "") #"\s+"))))
    :header (let [v (str/replace (str/trim (str (second (str/split m #":" 2)))) #"(?i)^(?:bearer|basic|token|digest)\s+" "")]
              (not (placeholder-credential? (first (str/split v #"\s+")))))
    :url-credentials (not (placeholder-credential? (second (re-find #":([^:@]*)@$" m))))
    ;; A prefix on an ordinary identifier (npm_config_cache: lower-case words joined by _ or -) or a short word (sk-inet)
    ;; is masked in place but does not withhold what follows (BOXP-428 TD-12); an issued key does.
    :provider-key (let [body (str/replace m #"^(?:sk-lf-|pk-lf-|sk-|ghp_|gho_|ghs_|ghu_|github_pat_|xox[baprs]-|npm_|glpat-)" "")]
                    (not (or (< (count body) 8) (re-matches #"[a-z]+(?:[_-][a-z]+)+" body))))
    true))

(defn- exposure? [output]
  (let [text (str output)]
    (or (some #(str/includes? text %) *exposure-values*)
        (some (fn [[kind pattern]]
                (when (contains? lineage-kinds kind)
                  (some #(credential-shaped? kind (if (string? %) % (first %))) (re-seq pattern text))))
              patterns)
        (:unpinned? (named-values text)))))

(defn- tool-reason* [tool result]
  (try
    (cond (withhold-output? (:input tool)) "known_source"
          (> (bytes-of (str (:output result))) (* 1024 1024)) "unscanned_output"
          (env-dump? (:output result)) "env_dump"
          (exposure? (:output result)) "known_format_in_tool_output")
    (catch Throwable _ "unscanned_output")))

(defn- tool-reason [tool result]
  (memo [:reason (:input tool) (:output result) *exposure-values*] #(tool-reason* tool result)))

;; A run that reads its own trace would send what it read as a new body, and read that again (BOXP-1510).
(def langfuse-read #"(?i)mcp_+langfuse_")
(def omitted-langfuse-output "[omitted: result of reading Langfuse]")

(defn- reads-langfuse? [{:keys [name input]}]
  (boolean (or (re-find langfuse-read (str name))
               ;; Codex calls MCP tools from the script of its exec tool.
               (and (= "exec" name) (string? input) (re-find langfuse-read input)))))

(defn- tool-span [ctx {:keys [key parent name start end input output error? status policy state repeat-count]}]
  (mk-span ctx {:key key :parent parent :name (str "tool:" name) :start start :end end
                :level (when error? "ERROR")
                :attrs-map (cond-> {"langfuse.observation.type" "tool"
                                    "langfuse.observation.input" (if (string? input) input (json/generate-string input))
                                    "langfuse.observation.output" (str (or output ""))
                                    "langfuse.observation.metadata.body_policy" (or policy "sent")
                                    "langfuse.observation.metadata.state" state
                                    "langfuse.observation.metadata.repeat_count" (str repeat-count)}
                             (= state "running") (assoc "langfuse.observation.status_message" "実行中")
                             status (assoc "langfuse.observation.metadata.status" status)
                             error? (assoc "langfuse.observation.level" "ERROR"))}))

(defn- generation-span [ctx {:keys [key parent model usage start end input output policy]}]
  (mk-span ctx {:key key :parent parent :name (str "generation:" (or model "unknown")) :start start :end end
                :attrs-map (cond-> {"langfuse.observation.type" "generation"
                                    "langfuse.observation.input" input
                                    "langfuse.observation.output" output
                                    "langfuse.observation.metadata.input_scope" "delta"
                                    "langfuse.observation.metadata.body_policy" (or policy "sent")}
                             model (assoc "langfuse.observation.model.name" model)
                             (seq usage) (assoc "langfuse.observation.usage_details" (json/generate-string usage)))}))

(defn system-prompt-span [ctx {:keys [parent hash text ts]}]
  (mk-span ctx {:key (str "system:" hash) :parent parent :name "cli-system-prompt" :start ts :end ts
                :attrs-map {"langfuse.observation.type" "span"
                            "langfuse.observation.input" text
                            "langfuse.observation.metadata.source" "cli_internal"}}))

;; Claude Code session lines. One API message spans several lines sharing message.id.

(defn claude-usage [{:keys [input_tokens output_tokens cache_read_input_tokens cache_creation_input_tokens]}]
  (cond-> {}
    input_tokens (assoc :input input_tokens)
    output_tokens (assoc :output output_tokens)
    cache_read_input_tokens (assoc :cache_read_input_tokens cache_read_input_tokens)
    cache_creation_input_tokens (assoc :cache_creation_input_tokens cache_creation_input_tokens)))

(defn- claude-results [lines]
  (into {}
        (for [line lines
              :when (= "user" (:type line))
              :let [content (get-in line [:message :content])]
              :when (sequential? content)
              block content
              :when (= "tool_result" (:type block))]
          [(:tool_use_id block) {:output (content-text (:content block))
                                 :error? (true? (:is_error block))
                                 :ts (->millis (:timestamp line))}])))

(defn- claude-pending-entry [line]
  (case (:type line)
    "user" (content-text (get-in line [:message :content]))
    "attachment" (json/generate-string (:attachment line))
    nil))

(defn- add-blocks
  "A resumed session may copy earlier lines into its own file, so a block that is already there is skipped."
  [blocks added ts]
  (let [known (set (map #(if (map? %) (dissoc % :ts) %) blocks))]
    (into (vec blocks) (comp (remove known) (map #(if (map? %) (assoc % :ts ts) %))) added)))

(defn claude-generations
  "Group assistant lines by message id. :input holds what arrived since the previous one."
  [lines]
  (let [{:keys [gens]}
        (reduce
         (fn [{:keys [pending gens seen] :as acc} line]
           (cond
             (and (= "assistant" (:type line)) (contains? seen (get-in line [:message :id]))
                  (not= (:id (peek gens)) (get-in line [:message :id])))
             acc
             (= "assistant" (:type line))
             (let [msg (:message line)
                   same? (and (seq gens) (= (:id (peek gens)) (:id msg)))
                   gen (if same?
                         (peek gens)
                         {:id (:id msg) :input (str/join "\n" pending) :ts (->millis (:timestamp line)) :blocks []})
                   gen (-> gen
                           (assoc :model (:model msg) :usage (:usage msg) :last-ts (->millis (:timestamp line)))
                           (update :blocks add-blocks (:content msg) (->millis (:timestamp line))))]
               {:pending [] :gens (conj (if same? (pop gens) gens) gen)
                :seen (cond-> seen (:id msg) (conj (:id msg)))})
             :else
             (if-let [entry (claude-pending-entry line)]
               (assoc acc :pending (conj pending entry))
               acc)))
         {:pending [] :gens [] :seen #{}}
         lines)]
    gens))

(declare codex-usage)
(defn- session-spans [ctx parent prefix gens results format end-of-log]
  (let [tools-of (fn [gen] (if (= format :claude) (filter #(= "tool_use" (:type %)) (:blocks gen)) (:tools gen)))
        tool-id (if (= format :claude) :id :call-id)
        reason-of (fn [tool] (tool-reason tool (get results (tool-id tool))))
        first-hit (first (keep-indexed (fn [i gen] (when-let [reason (some reason-of (tools-of gen))] [i reason])) gens))
        live? (some? *horizon-ms*)
        ;; The message id keeps the key of a generation when a resumed session adds a file; Codex appends to one file.
        gen-keys (map-indexed (fn [idx gen] (str prefix "gen:" (or (:id gen) idx))) gens)
        repeats (first (reduce (fn [[counts-by-id counts] tool]
                                 (let [call [(:name tool) (:input tool)] n (inc (get counts call 0))]
                                   [(assoc counts-by-id (tool-id tool) n) (assoc counts call n)]))
                               [{} {}] (mapcat tools-of gens)))]
    (mapcat
     (fn [gen next-gen idx gen-key]
       (let [tools (tools-of gen)
             ;; The last one of a running run ends where it has got to, not at the latest line of the log.
             end (or (:ts next-gen) (if live? (or (:last-ts gen) (some :ts (reverse tools))) end-of-log) (:ts gen))
             later? (and first-hit (> idx (first first-hit)))
             output (if (= format :claude) (content-text (:blocks gen)) (str/join "\n" (:text gen)))
             output (str/trim (str/join "\n" (cons output (map #(str "[tool_use " (:name %) "]") tools))))]
         (cons
          (generation-span ctx {:key gen-key :parent parent :model (:model gen)
                                :usage ((if (= format :claude) claude-usage codex-usage) (:usage gen))
                                :start (:ts gen) :end end :input (if later? withheld-model-output (:input gen))
                                :output (if later? withheld-model-output output)
                                :policy (when later? (str "withheld_after_" (second first-hit)))})
          (map-indexed (fn [tool-idx tool]
                 (let [result (get results (tool-id tool)) reason (reason-of tool)
                       prior (or (when later? (second first-hit)) (some reason-of (take tool-idx tools)))
                       policy (cond (and reason (not= reason "known_format_in_tool_output")) (str "withheld_" reason)
                                    prior (str "withheld_after_" prior)
                                    (= reason "known_format_in_tool_output") "masked_known_format"
                                    :else "sent")
                       withheld? (and reason (not= reason "known_format_in_tool_output"))
                       body (cond withheld? withheld-tool-output prior withheld-model-output)
                       langfuse? (and result (nil? body) (reads-langfuse? tool))
                       start (or (:ts tool) (:ts gen))
                       error? (or (:error? tool) (:error? result))
                       state (cond result (if error? "failed" "completed") live? "running" :else "no_result")]
                   (tool-span ctx {:key (str gen-key ":tool:" (tool-id tool)) :parent gen-key :name (:name tool)
                                   :start start :end (or (:ts result) (if live? start end))
                                   :input (or body (:input tool))
                                   :output (or body (when langfuse? omitted-langfuse-output) (:output result))
                                   :policy (if (and langfuse? (= policy "sent")) "omitted_langfuse_read" policy)
                                   :state state :repeat-count (get repeats (tool-id tool))
                                   :status (:status tool) :error? error?}))) tools))))
     gens (concat (rest gens) [nil]) (range) gen-keys)))

(defn claude-spans [ctx parent prefix lines]
  (session-spans ctx parent prefix (claude-generations lines) (claude-results lines) :claude
                 (some ->millis (reverse (map :timestamp lines)))))

(defn- claude-system-prompts [lines]
  (for [line lines
        :when (and (= "api-request-blob" (:type line))
                   (= "system" (get-in line [:message :role])))]
    {:hash (:hash line) :text (content-text (get-in line [:message :content])) :ts nil}))

;; Codex rollout lines.

(defn codex-usage
  "Codex reports cached tokens inside input and reasoning inside output. Split them so that
  Langfuse, which sums the buckets, does not double count."
  [{:keys [input_tokens cached_input_tokens cache_write_input_tokens output_tokens reasoning_output_tokens]}]
  (let [cached (or cached_input_tokens 0)
        write (or cache_write_input_tokens 0)
        reasoning (or reasoning_output_tokens 0)]
    (cond-> {}
      input_tokens (assoc :input (max 0 (- input_tokens cached write)))
      output_tokens (assoc :output (max 0 (- output_tokens reasoning)))
      (pos? cached) (assoc :input_cached_tokens cached)
      (pos? write) (assoc :input_cache_write_tokens write)
      (pos? reasoning) (assoc :output_reasoning_tokens reasoning))))

(defn- codex-tool-input [payload]
  (or (:arguments payload) (:input payload) ""))

(defn codex-generations [lines]
  (let [close (fn [{:keys [open gens] :as acc}]
                (if open (assoc acc :gens (conj gens open) :open nil) acc))
        ensure-open (fn [{:keys [open pending model] :as acc} ts]
                      (if open
                        acc
                        (assoc acc :open {:input (str/join "\n" pending) :ts ts :model model :text [] :tools []}
                               :pending [])))
        step
        (fn [acc line]
          (let [p (:payload line)
                ts (->millis (:timestamp line))]
            (case (:type line)
              "turn_context" (assoc acc :model (:model p))
              "event_msg"
              (if (= "token_count" (:type p))
                (let [usage (get-in p [:info :last_token_usage])
                      acc (close acc)]
                  (if (and usage (seq (:gens acc)) (nil? (:usage (peek (:gens acc)))))
                    (update acc :gens (fn [gens] (conj (pop gens) (assoc (peek gens) :usage usage))))
                    acc))
                acc)
              "response_item"
              (case (:type p)
                "message"
                (if (= "assistant" (:role p))
                  (update-in (ensure-open acc ts) [:open :text] conj (content-text (:content p)))
                  (update (close acc) :pending conj (str "[" (:role p) "]\n" (content-text (:content p)))))
                ("function_call" "custom_tool_call")
                (update-in (ensure-open acc ts) [:open :tools] conj
                           {:call-id (:call_id p) :name (:name p) :input (codex-tool-input p) :ts ts
                            :status (:status p) :error? (and (:status p) (not= "completed" (:status p)))})
                ("function_call_output" "custom_tool_call_output")
                (-> (close acc)
                    (assoc-in [:results (:call_id p)] {:output (content-text (:output p)) :ts ts})
                    (update :pending conj (str "[tool_result " (:call_id p) "]")))
                acc)
              acc)))
        result (close (reduce step {:pending [] :gens [] :results {} :open nil :model nil} lines))]
    (select-keys result [:gens :results])))

(defn codex-spans [ctx parent prefix lines]
  (let [{:keys [gens results]} (codex-generations lines)]
    (session-spans ctx parent prefix gens results :codex (some ->millis (reverse (map :timestamp lines))))))

(defn- codex-system-prompts [lines]
  (for [line lines
        :when (= "session_meta" (:type line))
        :let [text (get-in line [:payload :base_instructions])
              text (if (map? text) (:text text) text)]
        :when (string? text)]
    {:hash (sha256-hex text) :text text :ts (->millis (:timestamp line))}))

(defn- lines-span-range [lines]
  (let [ts (keep (comp ->millis :timestamp) lines)]
    (when (seq ts) [(apply min ts) (apply max ts)])))

;; Locating logs.

(defn claude-project-dir [cfg ticket run]
  (let [workspace (str (fs/path (:root cfg) "workspaces" ticket run))]
    (fs/path (:claude-projects cfg) (str/replace workspace #"[^A-Za-z0-9]" "-"))))

(defn- usable-log? [cfg path]
  (<= (fs/size path) (:max-log-bytes cfg)))

(defn find-codex-session
  "Rollouts sit under YYYY/MM/DD. Look at the run's day and the next, so that one lookup does
  not walk the whole session history."
  [cfg started-ms thread]
  (when (and (string? thread) (re-matches #"[0-9a-fA-F-]{8,64}" thread))
    (let [day (java.time.LocalDate/ofInstant (java.time.Instant/ofEpochMilli started-ms) java.time.ZoneOffset/UTC)
          fmt (java.time.format.DateTimeFormatter/ofPattern "yyyy/MM/dd")]
      (first
       (mapcat (fn [d]
                 (let [dir (fs/path (:codex-sessions cfg) (.format d fmt))]
                   (when (fs/directory? dir) (fs/glob dir (str "*" thread ".jsonl")))))
               [day (.plusDays day 1)])))))

(defn- codex-thread-spans
  "Returns {:spans :prompts :status} for an agent span wrapping one Codex thread."
  [ctx cfg started-ms {:keys [key name thread]}]
  (if-let [path (find-codex-session cfg started-ms thread)]
    (if (usable-log? cfg path)
      (let [lines (read-session path)
            [start end] (lines-span-range lines)]
        {:spans (cons (mk-span ctx {:key key :parent "root" :name name :start start :end end
                                    :attrs-map {"langfuse.observation.type" "agent"}})
                      (codex-spans ctx key (str key ":") lines))
         :prompts (codex-system-prompts lines)
         :status "observed"})
      {:status "missing:too_large"})
    {:status "missing:no_session"}))

(defn- review-files [run-dir] (when (fs/directory? run-dir) (sort (map str (fs/glob run-dir "codex-review-*-usage.jsonl")))))

(defn- review-records
  "In the order they were recorded, not by file name: a review added later must not renumber the earlier ones, whose
  span ids and shared system prompt would then change and be stored twice."
  [run-dir]
  (->> (review-files run-dir)
       (mapcat read-jsonl)
       (filter :thread_id)
       (sort-by #(or (->millis (:recorded_at %)) 0))))

(defn- review-threads [run-dir] (distinct (map :thread_id (review-records run-dir))))

(defn- merge-status [statuses]
  (cond
    (empty? statuses) "not_applicable"
    (every? #(= "observed" %) statuses) "observed"
    :else (first (remove #(= "observed" %) statuses))))

(defn- claude-sources [ctx cfg ticket run]
  (let [dir (claude-project-dir cfg ticket run)
        ;; In the order they were started: the names are random ids.
        sessions (when (fs/directory? dir)
                   (->> (fs/glob dir "*.jsonl") (map str) sort (filter #(usable-log? cfg %))
                        (mapv (fn [path] [path (read-session path)]))
                        (sort-by (fn [[_ lines]] (or (some (comp ->millis :timestamp) lines) Long/MAX_VALUE)))))
        files (map first sessions)
        subagents (when (fs/directory? dir)
                    (filter #(usable-log? cfg %) (sort (map str (fs/glob dir "*/subagents/*.jsonl")))))
        main-lines (mapcat second sessions)
        sub-parts (map-indexed
                   (fn [idx path]
                     (let [lines (read-session path)
                           key (str "subagent:" (fs/file-name path))
                           [start end] (lines-span-range lines)]
                       {:lines lines
                        :spans (cons (mk-span ctx {:key key :parent "root" :name (str "subagent:" idx)
                                                   :start start :end end
                                                   :attrs-map {"langfuse.observation.type" "agent"}})
                                     (claude-spans ctx key (str key ":") lines))}))
                   subagents)]
    {:spans (concat (claude-spans ctx "root" "claude:" main-lines) (mapcat :spans sub-parts))
     :prompts (concat (claude-system-prompts main-lines) (mapcat (comp claude-system-prompts :lines) sub-parts))
     :counts {:thinking (count (for [line main-lines
                                     :when (= "assistant" (:type line))
                                     block (get-in line [:message :content])
                                     :when (= "thinking" (:type block))] block))}
     :coverage {"coverage.claude_session" (if (seq files) "observed" "missing:no_session")
                "coverage.subagents" (if (seq subagents) "observed" "not_applicable")}}))

(defn- json-file [path]
  (when-let [text (safe-slurp path)]
    (try (json/parse-string text true) (catch Exception _ nil))))

(def max-run-pinned-values 256)

(defn pinned-values-of
  "Values named by a name-based known format anywhere in the bodies of the run, or :overflow."
  [spans]
  (let [values (->> spans
                    (mapcat :attributes)
                    (filter #(contains? #{"langfuse.observation.input" "langfuse.observation.output"} (:key %)))
                    (mapcat #(let [text (get-in % [:value :stringValue])
                                   {:keys [values words]} (memo [:named text] (fn [] (named-values text)))]
                               (concat values (map ->WordValue words))))
                    distinct vec)]
    (if (> (count values) max-run-pinned-values) :overflow values)))

;; ---------------------------------------------------------------- run state

(def owner-questions #{"tool:AskUserQuestion" "tool:request_user_input"})
(def long-tool-ms 300000)
(def quiet-ms 600000)

(defn- observation-meta [span k]
  (let [k (str "langfuse.observation.metadata." k)]
    (some #(when (= k (:key %)) (get-in % [:value :stringValue])) (:attributes span))))

(defn- start-ms [span] (quot (parse-long (:startTimeUnixNano span)) 1000000))
(defn- end-ms [span] (quot (parse-long (:endTimeUnixNano span)) 1000000))

(defn live-status
  "What the log of a running run shows. Silence is reported as silence: only a pending question is a wait."
  [spans started now-ms]
  (let [tools (sort-by start-ms (filter #(observation-meta % "state") spans))
        pending (filter #(= "running" (observation-meta % "state")) tools)
        question (first (filter #(owner-questions (:name %)) pending))
        oldest (first pending)
        last-ms (reduce max started (mapcat (juxt start-ms end-ms) spans))
        repeated (->> (take-last 20 tools)
                      (map (fn [span] [(parse-long (or (observation-meta span "repeat_count") "1")) (:name span)]))
                      (filter #(>= (first %) 3)) sort last)]
    {:last-ms last-ms
     :repeat (if repeated (str (second repeated) " x" (first repeated)) "none")
     :state (cond question "owner_wait"
                  (and oldest (>= (- now-ms (start-ms oldest)) long-tool-ms)) "long_tool"
                  (and (nil? oldest) (>= (- now-ms last-ms) quiet-ms)) "quiet"
                  :else "working")
     :tool (:name (or question oldest))
     :tool-ms (some-> (or question oldest) start-ms)}))

(defn- iso [ms] (str (java.time.Instant/ofEpochMilli ms)))

(defn- live-text [{:keys [state tool tool-ms last-ms repeat]}]
  (str "[実行中の途中経過] "
       (case state
         "owner_wait" (str "本人の回答待ち: " tool "（" (iso tool-ms) " から）")
         "long_tool" (str "長い処理の途中: " tool "（" (iso tool-ms) " から結果待ち）")
         "quiet" "無通信: 10分以上新しい記録がない。本人待ちか考え中かは、記録からは分からない"
         "作業中")
       "\n最後の記録: " (iso last-ms)
       "\n同じ呼び出しの反復: " (if (= repeat "none") "なし" repeat)))

(defn- ended-state [{:keys [status wait-reason]}]
  (cond (= :interrupted status) "interrupted"
        (and (= :blocked status) (contains? #{"owner-decision" "new-scope"} (some-> wait-reason name))) "owner_wait"
        :else "finished"))

(defn- state-attrs [summary live now-ms last-ms]
  (cond-> {"langfuse.observation.metadata.run_state" (if live (:state live) (ended-state summary))
           "langfuse.observation.metadata.last_activity_at" (iso last-ms)}
    live (assoc "langfuse.observation.metadata.repeat" (:repeat live)
                "langfuse.observation.metadata.observed_at" (iso now-ms)
                "langfuse.observation.output" (live-text live))
    (:result summary) (assoc "langfuse.observation.metadata.result" (name (:result summary)))
    (:wait-reason summary) (assoc "langfuse.observation.metadata.wait_reason" (name (:wait-reason summary)))))

(defn- build-run*
  "Returns {:spans raw-spans :root-key ...} for one run. Nothing here is redacted yet."
  [cfg ticket run]
  (let [run-dir (fs/path (:root cfg) "runs" ticket run)
        summary (edn/read-string (or (safe-slurp (fs/path run-dir "summary.edn")) "{}"))
        started (or (run-started-ms run) 0)
        finished (or (->millis (:finished-at summary)) (->millis (:updated-at summary)) started)
        tid (trace-id ticket run)
        agent-name (str (:agent summary "unknown"))
        action (some-> (:action summary) name)
        base-attrs {"langfuse.session.id" ticket
                    "langfuse.trace.name" (str "task-board-run " ticket)
                    "langfuse.trace.tags" (cond-> ["task-board" (str "ticket:" ticket) (str "agent:" agent-name)]
                                            action (conj (str "action:" action)))
                    "langfuse.trace.metadata.run_id" run
                    "langfuse.trace.metadata.lane" (str (:lane summary ""))
                    "langfuse.trace.metadata.status" (some-> (:status summary) name str)
                    "langfuse.trace.metadata.agent" agent-name
                    "langfuse.trace.metadata.action" (str action)
                    "langfuse.trace.metadata.exporter_version" exporter-version
                    "langfuse.trace.metadata.coverage.tool_bodies" "sent through the known-format mask; withheld after a known source, an environment dump or a known format in a tool result (body_policy on each observation)"
                    "langfuse.trace.metadata.coverage.reasoning" "not_collected"
                    "langfuse.trace.metadata.coverage.provider_payload"
                    "partial: Claude api-request-blob and Codex response_item only; the CLI may add content it does not log"}
        pre-ctx {:tid tid :trace-attrs base-attrs}
        claude? (str/starts-with? agent-name "claude")
        claude (when claude? (claude-sources pre-ctx cfg ticket run))
        events (when (fs/exists? (fs/path run-dir "events.jsonl")) (read-jsonl (fs/path run-dir "events.jsonl")))
        main-thread (:thread_id (first (filter #(= "thread.started" (:type %)) events)))
        delegation (json-file (fs/path run-dir "delegation.json"))
        delegate-thread (when (= "delegated" (:kind delegation)) (:thread delegation))
        threads (concat
                 (when main-thread [{:source "coverage.codex_session" :key "codex" :name "codex-session" :thread main-thread}])
                 (when delegate-thread [{:source "coverage.delegate" :key "delegate" :name "delegate:codex" :thread delegate-thread}])
                 (map-indexed (fn [i thread] {:source "coverage.review_gate" :key (str "review:" i) :name "review-gate" :thread thread})
                              (review-threads run-dir)))
        parts (mapv (fn [spec] (assoc (codex-thread-spans pre-ctx cfg started spec) :source (:source spec))) threads)
        coverage (merge {"coverage.claude_session" "not_applicable"
                         "coverage.subagents" "not_applicable"
                         "coverage.codex_session" "not_applicable"
                         "coverage.delegate" (if (= "exempt" (:kind delegation)) "not_applicable:exempt" "not_applicable")
                         "coverage.review_gate" "not_applicable"}
                        (:coverage claude)
                        (into {} (map (fn [[source ps]] [source (merge-status (map :status ps))])
                                      (group-by :source parts))))
        trace-attrs (into base-attrs (map (fn [[k v]] [(str "langfuse.trace.metadata." k) v]) coverage))
        ;; Spans built above carry base-attrs. Replace them so all spans show the same coverage.
        all-attrs (attrs trace-attrs)
        reattr (fn [span]
                 (let [fixed (set (map :key (attrs base-attrs)))]
                   (assoc span :attributes
                          (into all-attrs (remove #(fixed (:key %)) (:attributes span))))))
        ctx {:tid tid :trace-attrs trace-attrs}
        root (mk-span ctx {:key "root" :name (str "task-board-run " ticket) :start started :end finished
                           :attrs-map {"langfuse.observation.input" (or (safe-slurp (fs/path run-dir "prompt.md")) "")
                                       "langfuse.observation.output" (or (safe-slurp (fs/path run-dir "last-message.md")) "")
                                       "langfuse.observation.metadata.source" "runner_assembled"}})
        prompts (->> (concat (:prompts claude) (mapcat :prompts parts))
                     (reduce (fn [acc p] (if (contains? acc (:hash p)) acc (assoc acc (:hash p) p))) {})
                     vals
                     (map #(system-prompt-span ctx (assoc % :parent "root" :ts (or (:ts %) started)))))
        children0 (mapv reattr (concat (:spans claude) (mapcat :spans parts)))
        span-type (fn [span] (some #(when (= "langfuse.observation.type" (:key %)) (get-in % [:value :stringValue])) (:attributes span)))
        policy-of (fn [span] (some #(when (= "langfuse.observation.metadata.body_policy" (:key %)) (get-in % [:value :stringValue])) (:attributes span)))
        evidence (filter #(contains? #{"withheld_known_source" "withheld_env_dump" "withheld_unscanned_output" "masked_known_format"} (policy-of %)) children0)
        first-evidence (first (sort-by #(bigint (:endTimeUnixNano %)) evidence))
        reason (some-> (policy-of first-evidence) ({"withheld_known_source" "known_source" "withheld_env_dump" "env_dump" "withheld_unscanned_output" "unscanned_output" "masked_known_format" "known_format_in_tool_output"}))
        agent-ids (set (map :spanId (filter #(= "agent" (span-type %)) children0)))
        child-gen-ids (set (map :spanId (filter #(and (= "generation" (span-type %)) (agent-ids (:parentSpanId %))) children0)))
        child-span? (fn [span] (or (agent-ids (:parentSpanId span)) (child-gen-ids (:parentSpanId span))))
        main-evidence (first (sort-by #(bigint (:endTimeUnixNano %)) (remove child-span? evidence)))
        child-evidence (first (sort-by #(bigint (:endTimeUnixNano %)) (filter child-span? evidence)))
        after? (fn [span hit] (and hit (or (= "0" (:startTimeUnixNano span)) (= "0" (:endTimeUnixNano hit))
                                             (>= (bigint (:startTimeUnixNano span)) (bigint (:endTimeUnixNano hit))))))
        withhold (fn [span]
                   (update span :attributes (fn [items]
                     (mapv #(cond
                              (contains? #{"langfuse.observation.input" "langfuse.observation.output"} (:key %)) (assoc-in % [:value :stringValue] withheld-model-output)
                              (= "langfuse.observation.metadata.body_policy" (:key %)) (assoc-in % [:value :stringValue] (str "withheld_after_" reason))
                              :else %) items))))
        children (mapv (fn [span]
                         (if (and reason (contains? #{"generation" "tool"} (span-type span))
                                  ;; Evidence spans are not exempt: a child's masked known-format result after the parent read a
                                  ;; known source may carry the parent's plain value, so only already-withheld spans are skipped.
                                  (not (str/starts-with? (or (policy-of span) "") "withheld_"))
                                  (or (and (child-span? span) (after? span main-evidence))
                                      (and (not (child-span? span)) (after? span child-evidence))))
                           (withhold span) span)) children0)
        now-ms (when *horizon-ms* (+ *horizon-ms* (:live-lag-ms cfg)))
        live (when now-ms (live-status children0 started now-ms))
        last-ms (if live (:last-ms live) (reduce max started (map end-ms children0)))
        ended-root root
        root (cond-> root reason (update :attributes (fn [items] (conj (mapv #(if (= "langfuse.observation.output" (:key %)) (assoc-in % [:value :stringValue] withheld-model-output) %) items)
                                                                             (attr "langfuse.observation.metadata.body_policy" (str "withheld_after_" reason))))))
        add-reason (fn [span] (update span :attributes conj (attr "langfuse.trace.metadata.coverage.withheld_reason" (or reason "none"))))
        ;; The state is made from names, times and counts, so it is shown even when the last message is withheld.
        with-state (fn [span]
                     (let [state (state-attrs summary live now-ms last-ms)]
                       (cond-> (update span :attributes #(into (vec (remove (comp (set (keys state)) :key) %)) (attrs state)))
                         live (assoc :endTimeUnixNano (nanos last-ms)))))
        ;; Sent instead of everything else when the bodies cannot be masked.
        bare-root (fn [why]
                    (let [bodies #{"langfuse.observation.input" "langfuse.observation.output"}
                          text (str "[withheld: " why "]")]
                      (update (with-state ended-root) :attributes
                              #(into (vec (remove (comp bodies :key) %)) (attrs (zipmap bodies (repeat text)))))))
        root (with-state (add-reason root))
        children (mapv add-reason children)
        prompts (map add-reason prompts)]
    {:ticket ticket :run run :trace-id tid
     :root root
     :bare-root bare-root
     :live live
     :spans (concat prompts children)
     :pinned-values (pinned-values-of (concat [root] prompts children))
     :counts (:counts claude)}))

(defn build-run [cfg ticket run]
  (binding [*exposure-values* (:secret-values cfg)]
    (build-run* cfg ticket run)))

;; ---------------------------------------------------------------- sanitizing

;; BOXP-1500: a 1-3 character named value (password: 5) is masked as a word in every field, which also blanked the version
;; in the model name (claude-fable-[REDACTED:env]-2) and broke the usage JSON, so the tokens were counted under no model or
;; lost. Only these word pins skip an exact known model name and exporter-built counts; environment values, longer
;; named values and the known formats still apply there. A name that is not listed is masked as before.
(defn catalog-models [path]
  (try
    (->> (:roles (edn/read-string (slurp (str path)))) vals
         (mapcat (fn [{:keys [model previous history]}] (list* model previous (map :model history))))
         (filter string?) set)
    (catch Exception _ #{})))

;; Models that model-catalog.edn does not list: the Codex routes of the runner and Haiku.
(def uncatalogued-models
  #{"claude-haiku-5-5" "gpt-6.3-astra" "gpt-6.2-sol" "gpt-6.1-sol" "gpt-6.1-terra" "gpt-5.6-luna"})
(def ^:private catalog-path (str (fs/path (fs/parent (fs/parent (fs/absolutize *file*))) "model-catalog.edn")))
(def known-models (delay (into uncatalogued-models (catalog-models catalog-path))))

(def ^:private usage-counts
  (let [entry "\"(?:input|output|input_cached_tokens|input_cache_write_tokens|output_reasoning_tokens|cache_read_input_tokens|cache_creation_input_tokens)\":\\d{1,15}"]
    (re-pattern (str "\\{" entry "(?:," entry ")*\\}"))))

(defn- word-pin-exempt? [field s]
  (case field
    :name (and (str/starts-with? s "generation:") (contains? @known-models (subs s (count "generation:"))))
    "langfuse.observation.model.name" (contains? @known-models s)
    "langfuse.observation.usage_details" (boolean (re-matches usage-counts s))
    false))

(defn- field-values
  "The values to mask in one field (:name or an attribute key)."
  [cfg field s]
  (cond->> (:secret-values cfg)
    (word-pin-exempt? field s) (filterv #(not (instance? WordValue %)))))

(defn sanitize-span
  "Mask before truncating; all spool payloads pass this and the final guard."
  [cfg tally span]
  (let [clean (fn [field s]
                (let [{:keys [value redactions]} (*redact-field* s (field-values cfg field (str s)))]
                  (when (seq redactions) (swap! tally #(merge-with + % redactions)))
                  (truncate-field value (:max-field-bytes cfg))))
        span (-> span
                 (update :name #(clean :name %))
                 (update :attributes (fn [items] (mapv (fn [item] (update item :value #(walk/postwalk (fn [x] (if (string? x) (clean (:key item) x) x)) %))) items))))
        attrs (:attributes span)
        current (some #(when (= "langfuse.observation.metadata.body_policy" (:key %)) (get-in % [:value :stringValue])) attrs)
        bodies (keep #(when (contains? #{"langfuse.observation.input" "langfuse.observation.output"} (:key %)) (get-in % [:value :stringValue])) attrs)
        policy (cond (and current (not= current "sent")) current
                     (some #(str/includes? % "[REDACTED:") bodies) "masked_known_format"
                     (some #(str/includes? % "[truncated") bodies) "truncated"
                     :else "sent")]
    (assoc span :attributes (conj (vec (remove #(= "langfuse.observation.metadata.body_policy" (:key %)) attrs))
                                  (attr "langfuse.observation.metadata.body_policy" policy)))))

(defn span-safe?
  "The final guard. It covers every string in the span, whatever the per-field pass did."
  [cfg span]
  (let [strings (cons [:name (:name span)]
                      (for [{:keys [key value]} (:attributes span)
                            s (filter string? (tree-seq coll? seq value))]
                        [key s]))]
    (every? (fn [[field s]] (let [values (field-values cfg field (str s))] (memo [:guard s values] #(guard-safe? s values)))) strings)))

(declare prepare-spans*)
(defn prepare-spans
  "Returns {:spans :stats}: sanitized, capped and final-guarded spans (root first), or
  :failed when the root itself does not pass the guard."
  [cfg {:keys [root spans pinned-values]}]
  (if (= :overflow pinned-values)
    {:failed "pinned_values_over_limit" :stats {:redactions {} :dropped-secret-guard 0}}
    (prepare-spans* (update cfg :secret-values #(vec (distinct (concat % pinned-values)))) root spans)))

(defn- prepare-spans* [cfg root spans]
  (let [tally (atom {})
        limit (dec (:max-spans cfg))
        raw (take (inc limit) spans)
        over-count? (> (count raw) limit)
        cleaned (mapv #(sanitize-span cfg tally %) (take limit raw))
        guarded (filterv #(span-safe? cfg %) cleaned)
        guard-drops (- (count cleaned) (count guarded))
        {:keys [kept bytes]}
        (reduce (fn [{:keys [kept bytes] :as acc} span]
                  (let [size (bytes-of (json/generate-string span))
                        total (+ bytes size)]
                    (if (> total (:max-run-bytes cfg))
                      (reduced acc)
                      {:kept (conj kept span) :bytes total})))
                {:kept [] :bytes 0}
                guarded)
        truncated? (or over-count? (< (count kept) (count guarded)))
        ;; Masked together with the rest of the root: a count added after the mask ("1") can equal a short value that
        ;; the run names (password: 1), and the final guard would then withhold the whole run (BOXP-1513).
        clean-root (sanitize-span cfg tally
                                  (cond-> root
                                    truncated? (update :attributes (comp vec conj) (attr "langfuse.trace.metadata.coverage.truncated" "true"))
                                    (pos? guard-drops) (update :attributes (comp vec conj) (attr "langfuse.trace.metadata.coverage.dropped_guard" (str guard-drops)))))]
    (if (span-safe? cfg clean-root)
      {:spans (into [clean-root] kept)
       :stats {:redactions @tally :dropped-secret-guard guard-drops :bytes bytes :truncated truncated?}}
      {:failed "secret_guard_root"
       :stats {:redactions @tally :dropped-secret-guard (inc guard-drops)}})))

(defn- otlp-payload [spans]
  {:resourceSpans
   [{:resource {:attributes [(attr "service.name" "task-board")]}
     :scopeSpans [{:scope {:name "boxp-task-board-exporter" :version exporter-version}
                   :spans spans}]}]})

(defn batches
  "Split into payload strings below the batch limit. A span larger than the limit stands alone."
  [cfg spans]
  (let [{:keys [done current]}
        (reduce (fn [{:keys [done current size]} span]
                  (let [s (bytes-of (json/generate-string span))]
                    (if (and (seq current) (> (+ size s) (:max-batch-bytes cfg)))
                      {:done (conj done current) :current [span] :size s}
                      {:done done :current (conj current span) :size (+ size s)})))
                {:done [] :current [] :size 0}
                spans)]
    (mapv #(json/generate-string (otlp-payload %)) (cond-> done (seq current) (conj current)))))

;; --------------------------------------------------------------------- state

(defn- atomic-write [path content]
  (let [dir (fs/parent path)
        tmp (fs/create-temp-file {:dir dir :prefix ".tmp-"})]
    (fs/set-posix-file-permissions tmp "rw-------")
    (spit (str tmp) content)
    (fs/move tmp path {:replace-existing true :atomic-move true})))

(defn- ensure-dirs [cfg]
  (fs/create-dirs (:spool cfg))
  (fs/set-posix-file-permissions (:dir cfg) "rwx------")
  (fs/set-posix-file-permissions (:spool cfg) "rwx------"))

(defn load-state [cfg now-ms]
  (ensure-dirs cfg)
  (let [existing (when (fs/exists? (:state-file cfg))
                   (try (edn/read-string (slurp (str (:state-file cfg)))) (catch Exception _ nil)))]
    ;; A state file that cannot be read restarts the cutoff at now, so a bad file can never
    ;; turn into a backfill of older runs.
    (merge {:cutoff-ms now-ms :interrupted-cutoff-ms now-ms :markers {} :attempts {} :metrics {}} existing)))

(defn- prune-state [cfg state now-ms]
  (update state :markers
          (fn [markers]
            (into {} (filter (fn [[_ m]] (< (- now-ms (:at m 0)) (:marker-keep-ms cfg))) markers)))))

(defn save-state [cfg state] (atomic-write (:state-file cfg) (pr-str state)))

(defn- bump [state k n] (update-in state [:metrics k] (fnil + 0) n))

(defn- bump-labelled [state k label n]
  (update-in state [:metrics k (name label)] (fnil + 0) n))

(defn write-metrics [cfg state]
  (let [m (:metrics state)
        line (fn [k v] (str "langfuse_exporter_" k " " v))
        labelled (fn [k label-name values]
                   (map (fn [[label v]] (str "langfuse_exporter_" k "{" label-name "=\"" label "\"} " v)) (sort values)))
        spool-bytes (reduce + 0 (map fs/size (fs/list-dir (:spool cfg))))
        text (str/join "\n"
                       (concat
                        (map (fn [k] (line (name k) (get m k 0)))
                             [:runs_exported :runs_resent :runs_failed :spans_sent :batches_sent :batches_failed
                              :dropped_secret_guard :spool_evicted :last_success_timestamp
                              :live_passes :live_spans :live_failed :live_runs :live_last_pass_timestamp])
                        [(line "spool_bytes" spool-bytes)
                         (line "idle" (if (:idle-reason state) 1 0))]
                        (labelled "batches_dropped" "reason" (:batches_dropped m))
                        (labelled "redactions" "kind" (:redactions m))
                        [""]))]
    (atomic-write (:metrics-file cfg) text)))

;; --------------------------------------------------------------------- spool

(defn- spool-files [cfg]
  (->> (fs/list-dir (:spool cfg))
       (filter #(str/ends-with? (str %) ".json"))
       (sort-by (comp str fs/file-name))))

(defn- drop-spool-file [state path reason]
  (fs/delete-if-exists path)
  (-> state
      (update :attempts dissoc (str (fs/file-name path)))
      (bump-labelled :batches_dropped reason 1)))

(defn bound-spool
  "Enforce the TTL first, then remove the oldest files until the spool fits."
  [cfg state now-ms]
  (let [expired? (fn [f] (> (- now-ms (.toMillis (fs/last-modified-time f))) (:spool-ttl-ms cfg)))
        after-ttl (reduce (fn [st f] (if (expired? f) (drop-spool-file st f :ttl) st)) state (spool-files cfg))
        files (spool-files cfg)
        total (reduce + 0 (map fs/size files))]
    (first
     (reduce (fn [[st remaining] f]
               (if (> remaining (:spool-max-bytes cfg))
                 (let [size (fs/size f)]
                   [(-> (drop-spool-file st f :spool_full) (bump :spool_evicted 1)) (- remaining size)])
                 (reduced [st remaining])))
             [after-ttl total]
             files))))

(defn enqueue! [cfg tid payloads now-ms]
  (doseq [[i payload] (map-indexed vector payloads)]
    (atomic-write (fs/path (:spool cfg) (format "%013d-%s-%04d.json" now-ms tid i)) payload)))

(defn post-batch
  "Returns :ok, :retry or :drop. A rejected payload will not succeed on a later attempt."
  [cfg body]
  (try
    ;; HTTP/1.1: the default sends `Upgrade: h2c`, and Langfuse closes such a connection unanswered.
    (let [client (http/client {:connect-timeout (:connect-timeout-ms cfg) :version :http1.1})
          auth (.encodeToString (java.util.Base64/getEncoder)
                                (.getBytes (str (:public-key cfg) ":" (:secret-key cfg)) "UTF-8"))
          res (http/post (str (:url cfg) "/api/public/otel/v1/traces")
                         {:client client
                          :timeout (:request-timeout-ms cfg)
                          :throw false
                          :headers {"Authorization" (str "Basic " auth)
                                    "Content-Type" "application/json"
                                    "x-langfuse-ingestion-version" "4"}
                          :body body})
          status (:status res)]
      (cond
        (<= 200 status 299) :ok
        (or (= 429 status) (= 401 status) (= 403 status) (<= 500 status)) :retry
        :else :drop))
    (catch Throwable _ :retry)))

(defn- span-count [body]
  (count (get-in (json/parse-string body true) [:resourceSpans 0 :scopeSpans 0 :spans])))

(defn drain-spool
  "One attempt per tick when the service is failing, with exponential backoff between ticks."
  [cfg state now-ms]
  (if (< now-ms (:next-attempt-ms state 0))
    state
    (loop [st state files (spool-files cfg)]
      (if-let [f (first files)]
        (let [body (slurp (str f))
              fname (str (fs/file-name f))]
          (case (post-batch cfg body)
            :ok (do (fs/delete-if-exists f)
                    (Thread/sleep (long (:batch-pause-ms cfg)))
                    (recur (-> st
                               (update :attempts dissoc fname)
                               (dissoc :failures :next-attempt-ms)
                               (bump :batches_sent 1)
                               (bump :spans_sent (span-count body))
                               (assoc-in [:metrics :last_success_timestamp] (quot (System/currentTimeMillis) 1000)))
                           (rest files)))
            :drop (recur (drop-spool-file st f :rejected) (rest files))
            :retry (let [attempts (inc (get-in st [:attempts fname] 0))
                         failures (inc (:failures st 0))
                         delay-ms (min (:backoff-max-ms cfg)
                                       (* (:backoff-base-ms cfg) (bit-shift-left 1 (min 16 (dec failures)))))
                         st (-> st
                                (bump :batches_failed 1)
                                (assoc :failures failures :next-attempt-ms (+ now-ms delay-ms)))]
                     (if (>= attempts (:max-attempts cfg))
                       (drop-spool-file st f :max_attempts)
                       (assoc-in st [:attempts fname] attempts)))))
        st))))

;; ---------------------------------------------------------------- run export

(defn- candidate-runs [cfg state now-ms]
  (let [runs-root (fs/path (:root cfg) "runs")]
    (when (fs/directory? runs-root)
      (let [floor (max (:cutoff-ms state) (- now-ms (:max-age-ms cfg)))]
        (for [ticket-dir (sort (map str (fs/list-dir runs-root)))
              :let [ticket (str (fs/file-name ticket-dir))]
              :when (and (re-matches #"[A-Z]+-\d+" ticket) (fs/directory? ticket-dir))
              run-dir (sort (map str (fs/list-dir ticket-dir)))
              :let [run (str (fs/file-name run-dir))
                    started (run-started-ms run)]
              :when (and started (>= started floor)
                         (not (contains? (:markers state) (str ticket "/" run))))]
          {:ticket ticket :run run :dir run-dir})))))

(defn- run-summary [dir]
  (try (edn/read-string (or (safe-slurp (fs/path dir "summary.edn")) "{}"))
       (catch Exception _ {})))

(defn terminal?
  "An interrupted run has no finish time and gets no further run under its id. It waits longer, because the
  runner can still record a final result for it, and only runs from after BOXP-1510 count (no backfill)."
  [cfg state {:keys [dir run]} now-ms]
  (let [{:keys [status finished-at updated-at]} (run-summary dir)
        finished (->millis finished-at)
        stopped (when (and (= :interrupted status) (>= (run-started-ms run) (:interrupted-cutoff-ms state)))
                  (->millis updated-at))]
    (and (not= :running status)
         (cond finished (>= (- now-ms finished) (:terminal-settle-ms cfg))
               stopped (>= (- now-ms stopped) (:interrupted-settle-ms cfg))))))

(defn- late-review-runs
  "The runner writes the finish time when the agent ends and reviews the PR after that, so a run can get reviews after
  its final export (BOXP-1513). Runs whose marker has no review count were sent before this rule and stay as they are."
  [cfg state now-ms]
  (for [[run-key {:keys [status reviews]}] (:markers state)
        :when (and (= :spooled status) reviews)
        :let [[ticket run] (str/split run-key #"/")
              dir (str (fs/path (:root cfg) "runs" ticket run))
              candidate {:ticket ticket :run run :dir dir}]
        :when (>= (or (run-started-ms run) 0) (- now-ms (:max-age-ms cfg)))
        :let [files (review-files dir)]
        :when (and (seq files)
                   (every? #(>= (- now-ms (.toMillis (fs/last-modified-time %))) (:terminal-settle-ms cfg)) files)
                   (> (count (review-records dir)) reviews)
                   (terminal? cfg state candidate now-ms))]
    candidate))

(defn- apply-stats [state stats]
  (reduce (fn [st [kind n]] (bump-labelled st :redactions kind n))
          (bump state :dropped_secret_guard (:dropped-secret-guard stats 0))
          (:redactions stats)))

(defn- bare-spans
  "The root without bodies, still masked and guarded, or nothing."
  [cfg built why]
  (when-let [bare-root (:bare-root built)]
    (:spans (prepare-spans cfg {:root (bare-root why) :spans [] :pinned-values []}))))

(defn- discard-queued
  "Progress still in the spool is older than the final export and must not arrive after it."
  [cfg state tid]
  (reduce (fn [st f] (fs/delete-if-exists f) (update st :attempts dissoc (str (fs/file-name f))))
          state (filter #(str/includes? (str (fs/file-name %)) (str "-" tid "-")) (spool-files cfg))))

(defn- span-hash
  "Of the masked span. The trace attributes repeated on every span change during a run and are not a reason to
  send all of them again; the final export carries their last value."
  [span]
  (subs (sha256-hex (json/generate-string (update span :attributes (fn [items] (remove #(str/starts-with? (:key %) "langfuse.trace.metadata.") items))))) 0 16))

(defn export-live!
  "Spool what changed in a running run since the last pass. Never throws."
  [cfg state {:keys [ticket run]} now-ms]
  (let [run-key (str ticket "/" run)]
    (try
      (let [built (binding [*horizon-ms* (- now-ms (:live-lag-ms cfg))] (build-run cfg ticket run))
            {:keys [spans failed]} (prepare-spans cfg built)
            [root & children] (if failed (bare-spans cfg built failed) spans)
            {:keys [sent root-key root-ms]} (get-in state [:live run-key])
            ;; Not on every new line: each version of the root is a row until the store merges them.
            new-key (str (span-hash {:attributes (filter #(= "langfuse.observation.input" (:key %)) (:attributes root))})
                         (pr-str ((juxt :state :repeat) (:live built)))
                         (when (#{"long_tool" "owner_wait"} (:state (:live built))) (pr-str ((juxt :tool :tool-ms) (:live built)))))
            root? (and root (or (not= new-key root-key) (>= (- now-ms root-ms) (:root-refresh-ms cfg))))
            hashes (into {} (map (juxt :spanId span-hash)) children)
            changed (cond->> (filter #(not= (hashes (:spanId %)) (get sent (:spanId %))) children)
                      root? (cons root))]
        (when (seq changed) (enqueue! cfg (trace-id ticket run) (batches cfg changed) now-ms))
        (-> state
            (bump :live_spans (count changed))
            (assoc-in [:live run-key] {:sent (merge sent hashes)
                                       :root-key (if root? new-key root-key)
                                       :root-ms (if root? now-ms root-ms)})))
      (catch Throwable _ (bump state :live_failed 1)))))

(defn export-run!
  "Spool one run. Never throws: a failed run gets a marker with a reason and is not retried. A second export has the
  same span ids and start times, so it replaces the first one."
  [cfg state {:keys [ticket run]} now-ms]
  (let [marker-key (str ticket "/" run)]
    (try
      (let [;; Counted before the run is read: a review that arrives in between is sent again, never missed.
            reviews (count (review-records (fs/path (:root cfg) "runs" ticket run)))
            resent? (contains? (:markers state) marker-key)
            built (build-run cfg ticket run)
            {:keys [spans failed stats]} (prepare-spans cfg built)
            state (-> (discard-queued cfg state (trace-id ticket run))
                      (apply-stats stats)
                      (update :live dissoc marker-key))]
        (if failed
          (do
            (when-let [bare (seq (bare-spans cfg built failed))]
              (enqueue! cfg (trace-id ticket run) (batches cfg bare) now-ms))
            (-> state
                (bump :runs_failed 1)
                (assoc-in [:markers marker-key] {:status :failed :reason failed :at now-ms})))
          (do
            (enqueue! cfg (trace-id ticket run) (batches cfg spans) now-ms)
            (-> state
                (bump (if resent? :runs_resent :runs_exported) 1)
                (assoc-in [:markers marker-key] {:status :spooled :at now-ms :reviews reviews})))))
      (catch Throwable e
        (-> state
            (bump :runs_failed 1)
            ;; The class name only: exception messages can quote what was being parsed.
            (assoc-in [:markers marker-key] {:status :failed :reason (.getName (class e)) :at now-ms}))))))

(defn- export-running
  "While the service fails and a batch waits, nothing is added: what is missing is found again later."
  [cfg state runs now-ms]
  (if (and (:failures state) (seq (spool-files cfg)))
    state
    (let [state (reduce (fn [st r] (export-live! cfg st r now-ms)) state runs)]
      (-> state
          (update :live select-keys (map #(str (:ticket %) "/" (:run %)) runs))
          (bump :live_passes 1)
          (assoc-in [:metrics :live_runs] (count runs))
          (assoc-in [:metrics :live_last_pass_timestamp] (quot now-ms 1000))))))

(defn tick
  "One tick. Nothing escapes it. Without credentials it stays idle and consumes no run."
  [cfg {:keys [live? now-ms]}]
  (try
    (let [now-ms (or now-ms (System/currentTimeMillis))
          state (load-state cfg now-ms)
          state (prune-state cfg state now-ms)]
      (if-not (and (:public-key cfg) (:secret-key cfg))
        (let [state (assoc state :idle-reason "no_credentials")]
          (save-state cfg state)
          (write-metrics cfg state)
          state)
        (let [state (dissoc state :idle-reason)
              candidates (candidate-runs cfg state now-ms)
              state (if live?
                      (let [running (filter #(= :running (:status (run-summary (:dir %)))) candidates)
                            state (export-running cfg state running now-ms)
                            ;; Before the drain: an ended run is described by its final export alone.
                            ended? #(terminal? (assoc cfg :terminal-settle-ms 0 :interrupted-settle-ms 0) state % now-ms)
                            state (reduce #(discard-queued cfg %1 (trace-id (:ticket %2) (:run %2)))
                                          state (when (seq (spool-files cfg)) (filter ended? candidates)))]
                        (save-state cfg state)
                        (drain-spool cfg state now-ms))
                      state)
              runs (->> (concat (filter #(terminal? cfg state % now-ms) candidates)
                                (late-review-runs cfg state now-ms))
                        (take (:max-runs-per-tick cfg)))
              state (reduce (fn [st r]
                              (let [next-state (export-run! cfg st r now-ms)]
                                (save-state cfg next-state)
                                next-state))
                            state runs)
              state (bound-spool cfg state now-ms)
              state (drain-spool cfg state now-ms)]
          (save-state cfg state)
          (write-metrics cfg state)
          state)))
    (catch Throwable e
      (binding [*out* *err*] (println "langfuse-exporter tick failed:" (.getName (class e))))
      nil)
    (finally
      (forget-unused!)
      (close-unused-files!))))

(defn once [cfg] (tick cfg {}))

(defn watch
  "Ticks with progress until the time is over. The caller starts it again, which also reads a new key."
  [cfg]
  (binding [*memo* (atom {}) *files* (atom {})]
    (let [end (+ (System/currentTimeMillis) (:watch-ms cfg))]
      (loop []
        (tick cfg {:live? true})
        (when (< (+ (System/currentTimeMillis) (:live-interval-ms cfg)) end)
          (Thread/sleep (long (:live-interval-ms cfg)))
          (recur))))))

(defn delete-state! [cfg] (fs/delete-tree (:dir cfg)))

(defn dry-run-report [cfg ticket run]
  (let [{:keys [spans failed stats]} (prepare-spans cfg (build-run cfg ticket run))
        type-of (fn [span] (or (some (fn [a] (when (= "langfuse.observation.type" (:key a)) (get-in a [:value :stringValue])))
                                     (:attributes span))
                               "span"))]
    {:failed failed
     :observations (frequencies (map type-of spans))
     :batches (when spans (count (batches cfg spans)))
     :redactions (:redactions stats)
     :dropped_secret_guard (:dropped-secret-guard stats)
     :truncated (boolean (:truncated stats))}))

(defn status-report [cfg]
  (let [state (load-state cfg (System/currentTimeMillis))
        files (spool-files cfg)]
    {:cutoff (str (java.time.Instant/ofEpochMilli (:cutoff-ms state)))
     :configured (boolean (and (:public-key cfg) (:secret-key cfg)))
     :markers (frequencies (map :status (vals (:markers state))))
     :spool_files (count files)
     :spool_bytes (reduce + 0 (map fs/size files))
     :next_attempt_ms (:next-attempt-ms state)
     :metrics (:metrics state)}))

(defn -main [& args]
  (let [cfg (config (into {} (System/getenv)))
        [cmd a b flag] args]
    (case cmd
      "once" (do (once cfg) nil)
      "watch" (do (watch cfg) nil)
      "status" (prn (status-report cfg))
      "delete-state" (do (delete-state! cfg) (println "deleted exporter state and spool"))
      "export-run"
      (if (= "--dry-run" flag)
        (prn (dry-run-report cfg a b))
        (let [now-ms (System/currentTimeMillis)
              state (load-state cfg now-ms)
              started (run-started-ms b)]
          (if (and started (>= started (:cutoff-ms state)))
            (let [state (export-run! cfg state {:ticket a :run b} now-ms)
                  state (drain-spool cfg state now-ms)]
              (save-state cfg state)
              (write-metrics cfg state)
              (println (get-in state [:markers (str a "/" b) :status])))
            (do (binding [*out* *err*] (println "run is older than the cutoff; backfill is not allowed"))
                (System/exit 2)))))
      (do (binding [*out* *err*]
            (println "usage: langfuse_exporter.bb once|watch|status|delete-state|export-run <ticket> <run> [--dry-run]"))
          (System/exit 2)))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
