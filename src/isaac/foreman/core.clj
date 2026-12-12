(ns isaac.foreman.core
  "Start / signal / status / list — I/O orchestration around the pure engine."
  (:require
    [clojure.string :as str]
    [isaac.foundation.config.loader :as loader]
    [isaac.foreman.action :as action]
    [isaac.foreman.machine :as machine]
    [isaac.foreman.observer :as observer]
    [isaac.foreman.store :as store]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.turn.submit :as turn-submit]
    [isaac.agent.turn.worker :as worker]))

(defn now-iso
  "ISO-8601 instant, truncated to seconds when no fractional part is needed."
  ([]
   (now-iso nil))
  ([now]
   (let [inst (or now memory/*now* (java.time.Instant/now))
         s    (str inst)]
     (if (str/ends-with? s "Z")
       (str/replace s #"\.\d+Z$" "Z")
       s))))

(defn load-cfg
  "Load the current Isaac root's config, sliced/validated the same way every
   Foreman CLI subcommand does."
  [{:keys [root fs]}]
  (loader/load-config! root fs "foreman"))

(defn machine-table
  "Look up a named machine in config. Returns nil when missing."
  [cfg machine-name]
  (get-in cfg [:machines (name machine-name)]))

(defn- classify-action [spec]
  (or (:type spec) :unknown))

(defn- pending-entry [action-name spec machine id envelope state valid-events]
  (cond-> {:name action-name :type (classify-action spec)}
    (= :turn (:type spec))
    (assoc :key (str (name machine) "/" (name id) "/" (:id envelope) "/" (name action-name))
           :frequencies (:frequencies spec)
           :resource-pools (:resource-pools spec)
           :prompt (:prompt spec)
           :valid-events valid-events
           :state state)))

(defn- submit-pending! [opts table shared entry]
  (let [spec (machine/resolve-action table (:name entry) shared)]
    (if (let [session (get-in entry [:frequencies :session])]
          (and (string? session) (str/blank? session)))
      (do (store/record-action-skipped! (assoc opts :action (:name entry)) "no target session")
          (assoc entry :skipped true))
    (try
      (let [request (turn-submit/submit!
                      (merge (select-keys opts [:fs :root :machine])
                             {:frequencies (:frequencies entry)
                              :resource-pools (:resource-pools entry)
                              :prompt (:prompt entry)
                              :preamble (str "This turn is part of Foreman machine " (name (:machine opts))
                                             ", instance " (name (:id opts)) " (state " (name (or (:state entry) (:state (store/get-instance opts)))) ")."
                                             (cond
                                               (= :event (:output spec))
                                               (str "\nEnd your reply with one line event: <name> (optional short reason). Valid events: "
                                                    (str/join ", " (map #(str "event: " (name %)) (:valid-events entry))) ".")
                                               (get-in spec [:output :data])
                                               (str "\nYour reply will be stored as the instance's "
                                                    (name (get-in spec [:output :data])) ". Reply with only that content.")))
                              :observers [(cond-> [:foreman (name (:machine opts)) (name (:id opts))]
                                            (= :event (:output spec))
                                            (conj {:mode :event :valid-events (:valid-events entry) :action (:name entry)})
                                            (get-in spec [:output :data]) (conj (get-in spec [:output :data])))]
                              :origin {:kind :foreman :machine (name (:machine opts))
                                       :instance (name (:id opts))}
                              :key (:key entry)}))]
        (assoc entry :request-id (:id request) :error nil))
      (catch Exception e
        (assoc entry :error (str/replace (ex-message e) #"^unknown resource pool: " "unknown resource pool ")))))))

(defn retry!
  "Resubmit persisted actions; Agent's idempotency key handles a lost acknowledgement."
  [{:keys [machine id] :as opts}]
  (let [cfg (load-cfg opts)
        table (machine-table cfg machine)
        shared (get-in cfg [:foreman :actions])
        entries (:pending-actions (store/get-instance opts))
        updated (mapv (fn [entry]
                        (if (and (= :turn (:type entry)) (nil? (:request-id entry)))
                          (submit-pending! opts table shared entry)
                          entry)) entries)]
    (store/set-pending! (assoc opts :pending (remove :skipped updated)))
    (let [submitted (into #{} (keep #(when (= :turn-submitted (:type %)) (:request-id %))) (store/history opts))]
      (doseq [{:keys [type request-id key]} updated
              :when (and (= :turn type) request-id (not (contains? submitted request-id)))]
        (store/record-turn-submitted! (assoc opts :request-id request-id :key key))))
    (when (some #(and (= :turn (:type %)) (:request-id %)) updated)
      (worker/wake!))
    (doseq [{:keys [name type request-id]} updated :when (and (= :turn type) request-id)]
      (println (str (clojure.core/name name) " (turn) submitted " request-id)))
    updated))

(defn- format-transition [id from to event]
  (str (name id) ": " (name from) " -> " (name to) " (" (subs (str event) 1) ")"))

(defn- unhandled-outcome
  "Find this event id's :unhandled history record, if that is how it resolved."
  [opts eid]
  (some #(when (and (= eid (:id %)) (= :unhandled (:type %))) %)
        (store/history opts)))

(defn start!
  "Birth an instance at the machine's :initial state."
  [{:keys [root fs machine id now] :as opts}]
  (let [cfg   (load-cfg opts)
        table (machine-table cfg machine)]
    (when-not table
      (throw (ex-info (str "unknown machine: " (name machine))
                      {:machine machine})))
    (let [inst (store/create-instance! {:fs      fs
                                        :root    root
                                        :machine machine
                                        :id      id
                                        :state   (:initial table)
                                        :now     (now-iso now)
                                        :data    (:data opts)})]
      (println (str (name id) ": " (name (:state inst))))
      inst)))

(defn- apply-actions! [opts table shared action-names envelope]
  (loop [[action-name & remaining] action-names
         pending []
         replies []]
    (if-not action-name
      {:pending pending :replies replies}
      (let [state (:state (store/get-instance opts))
            data (:data (store/get-instance opts))
            spec (machine/render-action (machine/resolve-action table action-name shared)
                                        (:machine opts) (:id opts) state (:event envelope) data)
            type (classify-action spec)
            ctx {:machine (:machine opts) :instance (:id opts)
                 :data data :event (:event envelope)
                 :action action-name}
            {:keys [data failed pending? reply]} (action/run! type ctx spec)]
        (when data (store/set-data! opts data))
        (cond
          failed {:pending pending :replies replies :failure failed}
          pending? (recur remaining (conj pending (pending-entry action-name spec (:machine opts) (:id opts)
                                                                envelope state
                                                                (machine/reply-events table (:state (store/get-instance opts))))) replies)
          :else (recur remaining pending (cond-> replies reply (conj {:reply reply :action action-name}))))))))

(declare signal!)

(defn- current-turn-outcome?
  "Only a turn submitted on the transition into this stay may resolve it."
  [opts inst request-id]
  (let [entry-id (->> (store/history opts)
                      (filter #(= :transition (:type %)))
                      last :id)
        prefix (str (name (:machine opts)) "/" (name (:id opts)) "/" entry-id "/")]
    (and request-id entry-id
         (some #(and (= request-id (:request-id %))
                     (= :turn (:type %))
                     (str/starts-with? (:key %) prefix))
               (:pending-actions inst)))))

(defn- consume! [opts table shared envelope]
  (let [{:keys [fs root machine id]} opts
        {:keys [event source data crew session request-id]} envelope
        ts   (:at envelope)
        inst (store/get-instance opts)
        outcome? (or (= :reply source)
                     (and (= :observer source)
                          (#{:foreman/turn-ended :foreman/turn-failed :foreman/turn-died} event)))
        stale? (and outcome? request-id
                    (some #(and (= :turn-submitted (:type %)) (= request-id (:request-id %)))
                          (store/history opts))
                    (not (current-turn-outcome? opts inst request-id)))
        result (if stale? {:status :unhandled} (machine/step table (:state inst) event))
        details (merge (select-keys opts [:fs :root :machine :id])
                       (select-keys envelope [:source :data :crew :session :request-id])
                       {:event event :event-id (:id envelope) :now ts})]
    (when (and request-id
               (or (= :reply source) (= :tool source)
                   (and (= :observer source)
                        (#{:foreman/turn-ended :foreman/turn-failed :foreman/turn-died} event))))
      (store/clear-pending-turn! (assoc opts :request-id request-id)))
    (if (= :unhandled (:status result))
      (if (and (= :foreman/turn-started event) (= :observer source))
        (let [action (some #(when (= request-id (:request-id %)) (:name %))
                           (:pending-actions inst))]
          (store/record-turn-started! (assoc details :action action))
          inst)
      (do (store/record-unhandled! (assoc details :state (:state inst)))
          (when (= :observer source)
            (binding [*out* *err*]
              (println (str "unhandled: " (subs (str event) 1) " (state " (name (:state inst)) ")"))))
          inst))
      (let [updated (store/record-transition! (assoc details :from (:state inst) :to (:state result)
                                                        :actions (:actions result)))
            {:keys [pending failure replies]} (apply-actions! opts table shared (:actions result) envelope)
            _ (when (seq pending) (store/set-pending! (assoc opts :pending pending)))]
        (when failure
          (signal! (assoc opts :event (keyword (str (name (:action failure)) "-failed"))
                               :data (if (:exit failure) {:exec failure} {:failed failure}) :source :observer)))
        (observer/notify! {:observers (:observers table) :machine machine :id id
                           :from (:state inst) :to (:state result) :event event})
        (println (format-transition id (:state inst) (:state result) event))
        (retry! opts)
        (doseq [reply replies]
          (let [{:keys [parsed valid? reason]} (machine/parse-reply-event (:reply reply)
                                                                           (machine/reply-events table (:state (store/get-instance opts))))]
            (log/info :foreman/reply-event :parsed parsed :valid? valid?
                      :machine machine :instance id :action (:action reply))
            (when valid?
              (signal! (assoc opts :event parsed :source :exec
                                   :data (when reason {:reason reason}))))))
        (store/get-instance opts)))))

(defn- drain! [opts table shared]
  (doseq [envelope (store/unconsumed opts)]
    (consume! opts table shared envelope)))

(defn signal!
  "Durably receive an event, then drain prior events in arrival order."
  [{:keys [root fs machine id event now event-id source data crew session request-id] :as opts}]
  (when (and (= "foreman" (namespace event)) (not= :observer source))
    (throw (ex-info "foreman namespace is reserved" {:event event})))
  (let [cfg    (load-cfg opts)
        table  (machine-table cfg machine)
        inst   (store/get-instance opts)
        shared (get-in cfg [:foreman :actions])]
    (when-not table
      (throw (ex-info (str "unknown machine: " (name machine)) {:machine machine})))
    (when-not inst
      (throw (ex-info (str "unknown instance: " (name id)) {:id id})))
    (let [eid (or event-id (str (java.util.UUID/randomUUID)))
          src (or source :cli)
          envelope (cond-> {:id eid :machine (name machine) :instance (name id)
                            :event event :source src :at (now-iso now)}
                     data (assoc :data data)
                     crew (assoc :crew crew)
                     session (assoc :session session)
                     request-id (assoc :request-id request-id))
          receipt (store/receive! (assoc opts :event-id eid) envelope)]
      (when-not (:duplicate receipt)
        (drain! opts table shared))
      (if-let [refused (and (not (#{:observer :reply} src)) (unhandled-outcome opts eid))]
        (throw (ex-info (machine/refusal-message (:event refused) (:state refused))
                        {:foreman/refused true :event (:event refused) :state (:state refused)}))
        receipt))))

(defn force!
  "Correct an instance's recorded state without signaling or running actions."
  [{:keys [machine id state now reason] :as opts}]
  (let [table (machine-table (load-cfg opts) machine)]
    (when-not table
      (throw (ex-info (str "unknown machine: " (name machine)) {:machine machine})))
    (let [inst (store/get-instance opts)]
      (when-not inst
        (throw (ex-info (str "unknown instance: " (name id)) {:id id})))
      (let [states (->> (concat [(:initial table)]
                                (mapcat (juxt :start :end) (:transitions table)))
                        (remove #{:* nil}) distinct vec)]
        (when-not (some #{state} states)
          (throw (ex-info (str "unknown state: " (name state) " (states: "
                               (str/join ", " (map name states)) ")") {:state state}))))
      (let [updated (store/force-state! (assoc opts :now (now-iso now)))]
        (println (str (format-transition id (:state inst) (:state updated) :forced)
                      (when reason (str " - " reason))))
        updated))))

(defn resume!
  "Sweep all persisted instances on server start, applying each unconsumed event."
  [{:keys [root fs] :as opts}]
  (doseq [instance (store/all-instance-keys opts)]
    (let [params (merge opts instance)
          cfg (load-cfg params)]
      (when-let [table (machine-table cfg (:machine instance))]
        (drain! params table (get-in cfg [:foreman :actions]))
        (retry! params)))))

(defn- history-line [rec]
  (let [suffix (when (:id rec) (str "  [" (:id rec) "] via " (name (:source rec))
                                  (when (:crew rec) (str " (crew " (:crew rec) ", session " (:session rec) ")"))))]

  (case (:type rec)
    :transition (str (if (:forced rec) "forced" (subs (str (:event rec)) 1)) ": "
                     (name (:from rec)) " -> " (name (:to rec))
                     (when-let [reason (:reason rec)] (str " - " reason)) suffix)
    :action-skipped (str (name (:action rec)) " skipped: " (:reason rec))
    :turn-started (str (when-let [action (:action rec)] (str (name action) " "))
                       "turn started " (:request-id rec))
    :unhandled  (str "unhandled: " (subs (str (:event rec)) 1) suffix)
    :duplicate (str "duplicate: " (subs (str (:event rec)) 1) suffix)
    :received nil
    (pr-str rec))))

(defn- pending-line [entry]
  (str (name (:name entry)) " (" (name (:type entry)) ")"
       (when-let [error (:error entry)] (str " failed: " error))
       (when-let [request-id (:request-id entry)] (str " submitted " request-id))))

(defn format-status
  "Render one instance for `foreman status`."
  [inst history]
  (let [header (str (name (:id inst)) "  " (name (:state inst))
                    "  since " (or (:since inst) ""))
        pending (when (seq (:pending-actions inst))
                  (str "pending: "
                       (->> (:pending-actions inst)
                            (map pending-line)
                            (str/join ", "))))
        hist    (keep history-line history)
        action-names (mapcat :actions (filter #(= :transition (:type %)) history))]
    (->> (concat [header (str "data: " (pr-str (:data inst)))]
                 (when pending [pending])
                 (map name action-names)
                 hist)
         (remove nil?)
         (str/join "\n"))))

(defn status
  [{:keys [root fs machine id] :as opts}]
  (let [inst (store/get-instance {:fs fs :root root :machine machine :id id})]
    (when-not inst
      (throw (ex-info (str "unknown instance: " (name id))
                      {:id id})))
    (let [hist (store/history {:fs fs :root root :machine machine :id id})]
      (println (format-status inst hist))
      inst)))

(defn data!
  "Read an instance's data or shallow-merge a map into it without a transition."
  [{:keys [set] :as opts}]
  (let [inst (if (some? set)
               (store/set-data! opts set)
               (or (store/get-instance opts)
                   (throw (ex-info (str "unknown instance: " (name (:id opts))) {:id (:id opts)}))))]
    (:data inst)))

(defn format-list-row [inst]
  (str (name (:id inst)) "  " (name (:state inst))
       "  since " (or (:since inst) "")))

(defn list-instances
  [{:keys [root fs machine state] :as opts}]
  (let [rows (store/list-instances {:fs fs :root root :machine machine :state state})]
    (doseq [row rows]
      (println (format-list-row row)))
    rows))
