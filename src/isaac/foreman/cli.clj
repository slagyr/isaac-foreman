(ns isaac.foreman.cli
  "isaac foreman — start, signal, status, watch and list machine instances."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.walk :as walk]
    [clojure.tools.cli :as tools-cli]
    [isaac.agent.config.runtime :as runtime]
    [isaac.foundation.cli.api :as cli-api]
    [isaac.foundation.cli.host :as host]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.config.root :as root]
    [isaac.foreman.bus :as bus]
    [isaac.foreman.core :as core]
    [isaac.foreman.store :as store]
    [isaac.foreman.stream :as stream]
    [isaac.foreman.test-runner :as test-runner]
    [isaac.foundation.fs :as fs]
    [isaac.agent.tool.memory :as memory])
  (:import (java.util.concurrent LinkedBlockingQueue)))

(def option-spec
  [["-h" "--help" "Show help"]
   [nil  "--id ID" "Caller-supplied event id"]
   [nil  "--data EDN" "Event data as an EDN map"]
   [nil  "--set EDN" "Merge instance data as an EDN map"]
   [nil  "--reason TEXT" "Explain a forced state correction"]
   [nil  "--state STATE" "Filter list to instances currently in this state"]
   [nil  "--event EVENT" "Fire an event immediately after start"]
   [nil  "--watch" "Follow the instance after start or signal"]
   [nil  "--json" "Print one JSON event per line"]
   [nil  "--until STATES" "Exit when the watched instance reaches a listed state"]])

(def ^:private help-text
  (str/join "\n"
            ["Usage: isaac foreman <subcommand> [options]"
             ""
             "Drive and inspect machine instances."
             ""
             "Subcommands:"
             "  start  <machine> <id>   Birth an instance; --event fires immediately"
             "  signal <machine> <id> <event>   Fire an event at an instance"
             "  force  <machine> <id> <state>  Set an instance's state when the record is wrong"
             "  data   <machine> <id>   Read or set instance data"
             "  retry  <machine> <id>   Resubmit pending turn actions"
             "  status <machine> <id>   Show one instance (state, since, pending, history)"
             "  watch <machine> [<id>]  Follow transitions live"
             "  list   <machine>        Survey a machine's instances"
             "  test   <file.feature>…  Run Gherkin machine tests (Foreman-provided steps)"
             ""
             "Options:"
             "  --data EDN     Seed on start or supply signal event data"
             "  --event EVENT  Fire an event after start (use --id for its caller id)"
             "  --watch        Follow transitions after start or signal"
             "  --set EDN      Merge instance data"
             "  --state STATE  Filter list to the given current state"
             "  --reason TEXT  Explain a forced state correction"
             "  --json         Print watch events as JSON lines"
             "  --until STATES Exit watch on a comma-separated set of states (requires id)"
             "  -h, --help     Show help"]))

(defn- print-err! [msg]
  (binding [*out* *err*]
    (println msg)))

(defn- keywordize [s]
  (when s
    (if (keyword? s)
      s
      (keyword (if (str/starts-with? (str s) ":")
                 (subs (str s) 1)
                 (str s))))))

(defn- clock-now [opts]
  (or (:now opts) memory/*now*))

(defn- env [opts]
  (let [root-dir (or (:root opts) (root/default-root opts))
        fs*      (or (:fs opts) (fs/instance) (fs/real-fs))]
    {:root root-dir :fs fs* :now (clock-now opts)}))

(defn- fail [e]
  (print-err! (or (ex-message e) (.getMessage e)))
  1)

(defn- parse-map [label text]
  (when text
    (with-open [reader (java.io.PushbackReader. (java.io.StringReader. text))]
      (let [value (edn/read {:eof ::end} reader)
            extra (edn/read {:eof ::end} reader)]
        (when (or (not (map? value)) (not= ::end extra))
          (throw (ex-info (str label " must be one EDN map") {})))
        (walk/postwalk #(if (symbol? %) (str %) %) value)))))

(defn- map-closed? [text]
  (let [{:keys [depth]} (reduce (fn [{:keys [depth quoted? escaped?] :as state} ch]
                                  (cond
                                    escaped?             (assoc state :escaped? false)
                                    (and quoted? (= ch \\)) (assoc state :escaped? true)
                                    (= ch \")          (assoc state :quoted? (not quoted?))
                                    quoted?              state
                                    (= ch \{)           (update state :depth inc)
                                    (= ch \})           (update state :depth dec)
                                    :else                state))
                                {:depth 0 :quoted? false :escaped? false} text)]
    (zero? depth)))

(defn- join-map-words [args]
  (loop [remaining args, result []]
    (if-let [word (first remaining)]
      (if (and (#{"--data" "--set"} word)
               (some-> (second remaining) (str/starts-with? "{")))
        (let [[words tail] (loop [words [(second remaining)]
                                  tail (nnext remaining)]
                             (if (or (map-closed? (str/join " " words))
                                     (empty? tail)
                                     (str/starts-with? (first tail) "--"))
                               [words tail]
                               (recur (conj words (first tail)) (rest tail))))]
          (recur tail (conj result word (str/join " " words))))
        (recur (rest remaining) (conj result word)))
      result)))

(defn- ensure-runtime! [opts]
  (host/ensure-runtime!
    {:install! (fn []
                 (let [{:keys [root fs]} (env opts)]
                   (runtime/install! {:config (loader/load-config! root fs "foreman")})))}))

(declare watch-line)

(defn- emit! [json? event]
  (println (if json? (json/generate-string event) (watch-line event)))
  (flush))

(defn- watch-context [opts machine id]
  (let [context (assoc (env opts) :machine machine :id id)
        table (core/machine-table (core/load-cfg context) machine)]
    (when-not table (throw (ex-info (str "unknown machine: " machine) {})))
    context))

(defn- subscribe-transitions! [context queue]
  (bus/subscribe!
    (fn [message]
      (when (and (= (:root context) (:root message))
                 (= (:machine context) (:machine message))
                 (= (:id context) (:instance message))
                 (= :transition (get-in message [:record :type])))
        (.put queue (stream/event (:machine context) (:instance message) (:record message)))))))

(defn- follow! [queue until json?]
  (let [states (set (map keywordize (str/split (or until "") #",")))]
    (loop []
      (let [event (.take queue)]
        (emit! json? event)
        (if (and until (contains? states (keyword (:to event)))) 0 (recur))))))

(defn- run-action [opts machine id event event-id data watch? until json? start?]
  (try
    (let [parsed  (parse-map "--data" data)
          _       (ensure-runtime! opts)
          context (if (or start? watch? until) (watch-context opts machine id)
                      (assoc (env opts) :machine machine :id id))
          queue   (when (or watch? until) (LinkedBlockingQueue.))
          prior   (when (and (not start?) queue) (store/get-instance context))
          _       (when (and (not start?) queue (nil? prior))
                    (throw (ex-info (str "unknown instance: " id) {})))
          stop    (when queue (subscribe-transitions! context queue))
          signal  #(core/signal! (assoc context :event (keywordize event)
                                         :event-id event-id :data (when-not start? parsed) :source :cli))]
      (try
        (let [birth (when start?
                      (if json?
                        (binding [*out* (java.io.StringWriter.)] (core/start! (assoc context :data parsed)))
                        (core/start! (assoc context :data parsed))))
              initial (or birth prior)]
          (if queue
            (do
              (when event (binding [*out* (java.io.StringWriter.)] (signal)))
              (when (or json? (not start?))
                (emit! json? {:type "state" :machine machine :instance id :state (name (:state initial))}))
              (cond
                (and until (nil? event) (contains? (set (map keywordize (str/split until #","))) (:state initial))) 0
                :else (follow! queue until json?)))
            (do (when event (signal)) 0)))
        (finally (when stop (stop)))))
    (catch InterruptedException _
      (.interrupt (Thread/currentThread)) 0)
    (catch Exception e (fail e))))

(defn- run-start [opts machine id data event event-id watch? until json?]
  (run-action opts machine id event event-id data watch? until json? true))

(defn- run-signal [opts machine id event event-id data watch? until json?]
  (run-action opts machine id event event-id data watch? until json? false))

(defn- run-force [opts machine id state reason]
  (try
    (core/force! (assoc (env opts) :machine machine :id id
                                  :state (keywordize state) :reason reason))
    0
    (catch Exception e (fail e))))

(defn- run-data [opts machine id changes]
  (try
    (println (pr-str (core/data! (assoc (env opts) :machine machine :id id
                                      :set (parse-map "--set" changes)))))
    0
    (catch Exception e (fail e))))

(defn- run-retry [opts machine id]
  (try
    (ensure-runtime! opts)
    (core/retry! (assoc (env opts) :machine machine :id id))
    0
    (catch Exception e (fail e))))

(defn- run-status [opts machine id]
  (try
    (core/status (assoc (env opts) :machine machine :id id))
    0
    (catch Exception e (fail e))))

(defn- run-list [opts machine state]
  (try
    (core/list-instances (assoc (env opts) :machine machine :state (keywordize state)))
    0
    (catch Exception e (fail e))))

(defn- watch-line [event]
  (let [{:keys [type instance state from to event reason]} event]
    (if (= "state" type)
      (str instance ": " state)
      (str instance ": " from " -> " to " (" event ")"
           (when reason (str " - " reason))))))

(defn- run-watch [opts machine id json? until]
  (try
    (let [context (assoc (env opts) :machine machine :id id)
          table   (core/machine-table (core/load-cfg context) machine)
          _       (when-not table (throw (ex-info (str "unknown machine: " machine) {})))
          _       (when (and id (nil? (store/get-instance context)))
                    (throw (ex-info (str "unknown instance: " id) {})))
          states  (set (map keywordize (str/split (or until "") #",")))
          queue   (LinkedBlockingQueue.)
          emit!   (fn [event]
                    (println (if json? (json/generate-string event) (watch-line event)))
                    (flush))
          stop    (bus/subscribe!
                    (fn [message]
                      (when (and (= (:root context) (:root message))
                                 (= machine (:machine message))
                                 (or (nil? id) (= id (:instance message)))
                                 (= :transition (get-in message [:record :type])))
                        (.put queue (stream/event machine (:instance message) (:record message))))))]
      (try
        (let [snapshot (if id [(store/get-instance context)] (store/list-instances context))]
          (doseq [inst snapshot]
            (emit! {:type "state" :machine machine :instance (:id inst) :state (name (:state inst))}))
          (if (and until (contains? states (:state (first snapshot))))
            0
            (loop []
              (let [event (.take queue)]
                (emit! event)
                (if (and until (contains? states (keyword (:to event)))) 0 (recur))))))
        (finally (stop))))
    (catch InterruptedException _
      (.interrupt (Thread/currentThread))
      0)
    (catch Exception e (fail e))))

(defn- run-test [opts files]
  (try
    (test-runner/run-files! (env opts) files)
    (catch Exception e (fail e))))

(defn run [opts]
  (let [raw      (or (:_raw-args opts) [])
        sub      (first raw)
        rest-args (rest raw)
        ;; Shells split unquoted EDN maps; rejoin only through the closing brace.
        rest-args (join-map-words rest-args)
        {:keys [options arguments errors]} (tools-cli/parse-opts rest-args option-spec)]
    (cond
      (seq errors)
      (do (doseq [e errors] (print-err! e)) 1)

      (or (:help options) (nil? sub) (= "help" sub))
      (do (println help-text) 0)

      (= "start" sub)
      (let [[machine id] arguments]
        (if (or (str/blank? machine) (str/blank? id))
          (do (print-err! "Usage: isaac foreman start <machine> <id>") 1)
          (run-start opts machine id (:data options) (:event options) (:id options) (:watch options) (:until options) (:json options))))

      (= "signal" sub)
      (let [[machine id event] arguments]
        (if (or (str/blank? machine) (str/blank? id) (str/blank? event))
          (do (print-err! "Usage: isaac foreman signal <machine> <id> <event>") 1)
          (run-signal opts machine id event (:id options) (:data options) (:watch options) (:until options) (:json options))))

      (= "force" sub)
      (let [[machine id state] arguments]
        (if (or (str/blank? machine) (str/blank? id) (str/blank? state))
          (do (print-err! "Usage: isaac foreman force <machine> <id> <state>") 1)
          (run-force opts machine id state (:reason options))))

      (= "data" sub)
      (let [[machine id] arguments]
        (if (or (str/blank? machine) (str/blank? id))
          (do (print-err! "Usage: isaac foreman data <machine> <id> [--set EDN]") 1)
          (run-data opts machine id (:set options))))

      (= "retry" sub)
      (let [[machine id] arguments]
        (if (or (str/blank? machine) (str/blank? id))
          (do (print-err! "Usage: isaac foreman retry <machine> <id>") 1)
          (run-retry opts machine id)))

      (= "status" sub)
      (let [[machine id] arguments]
        (if (or (str/blank? machine) (str/blank? id))
          (do (print-err! "Usage: isaac foreman status <machine> <id>") 1)
          (run-status opts machine id)))

      (= "watch" sub)
      (let [[machine id] arguments]
        (if (or (str/blank? machine) (and (:until options) (str/blank? id)))
          (do (print-err! "Usage: isaac foreman watch <machine> <id> --until <states>") 1)
          (run-watch opts machine id (:json options) (:until options))))

      (= "list" sub)
      (let [[machine] arguments]
        (if (str/blank? machine)
          (do (print-err! "Usage: isaac foreman list <machine>") 1)
          (run-list opts machine (:state options))))

      (= "test" sub)
      (if (empty? arguments)
        (do (print-err! "Usage: isaac foreman test <file.feature>...") 1)
        (run-test opts arguments))

      :else
      (do
        (print-err! (str "Unknown foreman subcommand: " sub))
        (println help-text)
        1))))

(defmethod cli-api/run :foreman [_id opts]
  (run opts))

(defmethod cli-api/option-spec :foreman [_id]
  option-spec)

(defmethod cli-api/help :foreman [_id]
  help-text)

(defmethod cli-api/subcommands :foreman [_id]
  [{:name "start" :summary "Birth an instance at the machine's :initial state"}
   {:name "signal" :summary "Fire an event at an instance"}
   {:name "force" :summary "Set an instance's state when the record is wrong"}
   {:name "data" :summary "Read or merge instance data"}
   {:name "retry" :summary "Resubmit pending turn actions"}
   {:name "status" :summary "Show one instance (state, since, pending, history)"}
   {:name "watch" :summary "Follow transitions live"}
   {:name "list" :summary "Survey a machine's instances"}
   {:name "test" :summary "Run Gherkin machine tests (Foreman-provided steps)"}])
