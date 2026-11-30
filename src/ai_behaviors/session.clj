(ns ai-behaviors.session
  "Sticky behaviors for a harness that has no hook of its own to keep state.

  One call per user prompt. The caller says where session state lives; this
  namespace knows nothing about any particular harness.

    echo '{\"prompt\":\"fix it #Frame\",\"session_id\":\"s1\",\"cwd\":\"/repo\"}' \\
      | bb -cp src -m ai-behaviors.session ~/.local/state/my-harness/behaviors

  Contract of `-main`:
    stdin   JSON {prompt, session_id, cwd}; each a string, or absent
    exit 0  stdout is the marked text to inject before the prompt; empty means none
    exit 1  the prompt must not be sent; stderr holds a one-line reason

  Semantics follow the Claude Code hook: a prompt with hashtags replaces the
  session's active set, one without them gets a reminder of it, #CLEAR drops
  it and #EXPLAIN explains a set without activating it.

  The injected text is wrapped in <ai-behaviors>…</ai-behaviors>, and such
  blocks are skipped when the prompt is parsed. A harness that shows the
  injection to the user can hand it back — after an undo, or from a second
  copy of its plugin — and the hashtags quoted inside it must not count."
  (:require [ai-behaviors.api :as api]
            [ai-behaviors.core :as core]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def clear-conflict "Conflict: #CLEAR cannot be combined with other behaviors.")
(def nothing-to-explain "No active behaviors to explain.")

(def ^:private closing-tag "</ai-behaviors>")

(def ^:private injection-block
  "One marked injection, LF or CRLF, with the line breaks that separate it from
  the prompt. Spaces after it are the user's (indentation), and stay."
  #"(?s)<ai-behaviors>\r?\n.*?\r?\n</ai-behaviors>(?:\r?\n)*")

(defn mark-injection
  "`text` as an injection block, or nil when there is no text.

  Invariant: the block's content never holds the closing tag, so
  `strip-injections` removes exactly the block. A behavior text quoting the tag
  gets a space before its `>`."
  [text]
  (when-not (str/blank? text)
    (str "<ai-behaviors>\n" (str/replace text closing-tag "</ai-behaviors >") "\n" closing-tag)))

(defn strip-injections
  "`prompt` without any injection block `mark-injection` made."
  [prompt]
  (str/replace (or prompt "") injection-block ""))

(defn- respond-unmarked
  "`respond`, before marking: the injection is plain text, and a broken
  behavior set throws."
  [ctx active prompt]
  (let [tags (core/parse-hashtags prompt)
        keep-active {:inject (core/reminder-context ctx active) :active active}]
    (cond
      (empty? tags)
      keep-active

      (some #{"#CLEAR"} tags)
      (if (next tags)
        {:refuse clear-conflict}
        {:inject nil :active []})

      (some #{"#EXPLAIN"} tags)
      (let [explained (or (seq (remove #{"#EXPLAIN"} tags)) (seq active))]
        (if explained
          {:inject (core/explain-context ctx (vec explained)) :active active}
          {:refuse nothing-to-explain}))

      :else
      (let [expansion (core/expand-tags ctx tags)]
        (if (empty? (:leaves expansion))
          ;; Every hashtag unknown: keep the set rather than wipe it.
          keep-active
          {:inject (core/injection-context ctx expansion) :active (:leaves expansion)})))))

(defn respond
  "What to do with `prompt` while `active` (a vector of leaf tags, possibly
  empty) is the session's set. Pure apart from reading behavior files.
  Injection blocks already in `prompt` are ignored.

  Returns {:inject text-or-nil :active tags} — inject `text`, already marked,
  and store `tags` — or {:refuse reason} when the prompt must not be sent,
  including when the behavior set is broken (a composite cycle, say)."
  [ctx active prompt]
  (try
    (let [{:keys [inject] :as result} (respond-unmarked ctx active (strip-injections prompt))]
      (cond-> result inject (assoc :inject (mark-injection inject))))
    (catch clojure.lang.ExceptionInfo e
      {:refuse (ex-message e)})))

;; --- State --------------------------------------------------------------------

(defn- state-file
  "File holding `session-id`'s active tags, or nil when there is no session to
  remember. Refuses an id that could name a path outside `state-dir`."
  [state-dir session-id]
  (when-not (str/blank? session-id)
    (when-not (re-matches #"[A-Za-z0-9._-]+" session-id)
      (throw (ex-info (str "Invalid session id: " (pr-str session-id)) {:session-id session-id})))
    (when (#{"." ".."} session-id)
      (throw (ex-info (str "Invalid session id: " (pr-str session-id)) {:session-id session-id})))
    (fs/path state-dir session-id)))

(defn read-active
  "Stored leaf tags, space-separated as the hooks write them; [] when none."
  [file]
  (if (and file (fs/regular-file? file))
    (core/split-tags (slurp (fs/file file)))
    []))

(defn write-active!
  "Store `active`; an empty set removes the file."
  [file active]
  (when file
    (if (seq active)
      (do (fs/create-dirs (fs/parent file))
          (spit (fs/file file) (str (str/join " " active) "\n")))
      (fs/delete-if-exists file))))

(defn turn!
  "One prompt of a session: read its state, `respond`, store the new set.
  Returns what `respond` returned."
  [ctx state-dir {:keys [prompt session_id]}]
  (let [file (state-file state-dir session_id)
        result (respond ctx (read-active file) prompt)]
    (when (contains? result :active)
      (write-active! file (:active result)))
    result))

;; --- Command line -------------------------------------------------------------

(defn- refuse! [reason]
  (binding [*out* *err*] (println reason))
  (System/exit 1))

(defn request-error
  "Why `request` (parsed JSON) breaks the `-main` contract, or nil."
  [request]
  (if-not (map? request)
    "Invalid request JSON: expected an object"
    (some (fn [field]
            (let [v (get request field)]
              (when-not (or (nil? v) (string? v))
                (str "Invalid request: " (name field) " must be a string"))))
          [:prompt :session_id :cwd])))

(defn- one-line-reason
  "An unexpected exception as a one-line refusal reason."
  [^Throwable e]
  (str (.getSimpleName (class e))
       (when-let [line (some-> (ex-message e) str/split-lines first)]
         (str ": " line))))

(defn -main
  "See the namespace docstring for the contract."
  [& [state-dir]]
  (when (str/blank? state-dir)
    (refuse! "usage: ai-behaviors.session <state-dir>  (request JSON on stdin)"))
  (let [request (try (json/parse-string (slurp *in*) true)
                     (catch Exception e (refuse! (str "Invalid request JSON: " (ex-message e)))))
        _ (some-> (request-error request) refuse!)
        result (try (turn! (api/context (cond-> {} (:cwd request) (assoc :cwd (:cwd request))))
                           state-dir request)
                    (catch clojure.lang.ExceptionInfo e {:refuse (ex-message e)})
                    ;; Disk full, an unwritable state dir, a session id too long
                    ;; for a file name: refuse with one line, as promised.
                    (catch Exception e {:refuse (one-line-reason e)}))]
    (if-let [reason (:refuse result)]
      (refuse! reason)
      (when-let [text (:inject result)]
        (print text)
        (flush)))))
