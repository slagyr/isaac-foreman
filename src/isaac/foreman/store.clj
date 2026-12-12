(ns isaac.foreman.store
  "File-backed machine-instance store.
   foreman/<machine>/<id>.edn holds {:state :data :pending-actions :since}
   and foreman/<machine>/<id>.events.ednl is the append-only history."
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [isaac.foundation.fs :as fs]
    [isaac.foreman.bus :as bus]))

(defn- machine-dir [{:keys [root machine]}]
  (str root "/foreman/" (name machine)))

(defn- instance-edn-path [opts]
  (str (machine-dir opts) "/" (name (:id opts)) ".edn"))

(defn- instance-events-path [opts]
  (str (machine-dir opts) "/" (name (:id opts)) ".events.ednl"))

(defn- read-edn [fs* path]
  (when (fs/exists? fs* path)
    (edn/read-string (fs/slurp fs* path))))

(defn- write-edn! [fs* path data]
  (fs/mkdirs fs* (fs/parent path))
  (fs/spit fs* path (pr-str data)))

(defn- append-event! [{:keys [fs root machine id] :as opts} rec]
  (let [fs* fs
        path (instance-events-path opts)]
  (fs/mkdirs fs* (fs/parent path))
  (let [prefix (when (and (fs/exists? fs* path)
                          (let [text (fs/slurp fs* path)]
                            (and (seq text) (not (str/ends-with? text "\n")))))
                 "\n")]
    (fs/spit fs* path (str prefix (pr-str rec) "\n") :append true)
    (bus/publish! {:root root :machine (name machine) :instance (name id) :record rec}))))

(defn- read-events [fs* path]
  (when (fs/exists? fs* path)
    (->> (str/split-lines (fs/slurp fs* path))
         (remove str/blank?)
         (mapv edn/read-string))))

(defn- with-id [id rec]
  (assoc rec :id (name id)))

(defn create-instance!
  [{:keys [fs root machine id state now data] :as opts}]
  (let [edn-path (instance-edn-path opts)]
    (when (fs/exists? fs edn-path)
      (throw (ex-info (str "already exists: " (name id))
                      {:machine machine :id id})))
    (let [rec {:state            state
               :data             (or data {})
               :pending-actions  []
               :since            now}]
      (write-edn! fs edn-path rec)
      (fs/mkdirs fs (fs/parent (instance-events-path opts)))
      (when-not (fs/exists? fs (instance-events-path opts))
        (fs/spit fs (instance-events-path opts) ""))
      (with-id id rec))))

(defn get-instance
  [{:keys [fs] :as opts}]
  (when-let [rec (read-edn fs (instance-edn-path opts))]
    (with-id (:id opts) rec)))

(defn merge-data [current changes]
  (reduce-kv (fn [acc key value]
               (if (nil? value) (dissoc acc key) (assoc acc key value)))
             (or current {}) (or changes {})))

(defn set-data! [{:keys [fs] :as opts} changes]
  (let [path (instance-edn-path opts)
        rec  (or (read-edn fs path)
                 (throw (ex-info (str "unknown instance: " (name (:id opts))) {:id (:id opts)})))
        updated (update rec :data merge-data changes)]
    (write-edn! fs path updated)
    (with-id (:id opts) updated)))

(defn record-transition!
  [{:keys [fs from to event actions now event-id source data crew session request-id] :as opts}]
  (let [edn-path (instance-edn-path opts)
        rec      (or (read-edn fs edn-path)
                     (throw (ex-info (str "unknown instance: " (name (:id opts)))
                                     {:id (:id opts)})))
        updated  (assoc rec :state to :since now :data (merge-data (:data rec) data))]
    (append-event! opts (cond-> {:type    :transition
                               :from    from
                               :to      to
                               :event   event
                               :actions (vec actions)
                               :at      now
                               :id      event-id
                               :source  source
                               :data    data
                               :crew    crew
                               :session session
                               :request-id request-id}
                         (nil? event-id) (dissoc :id :source :data :crew :session :request-id)))
    (write-edn! fs edn-path updated)
    (with-id (:id opts) updated)))

(defn force-state!
  "Replace only the state and since timestamp; retain data and pending actions.
   Publish after the new state and the audit record have both been persisted."
  [{:keys [fs state now reason] :as opts}]
  (let [path (instance-edn-path opts)
        rec (or (read-edn fs path)
                (throw (ex-info (str "unknown instance: " (name (:id opts))) {:id (:id opts)})))
        updated (assoc rec :state state :since now)
        event (cond-> {:type :transition :event :forced :forced true
                       :from (:state rec) :to state :at now}
                reason (assoc :reason reason))]
    (write-edn! fs path updated)
    (append-event! opts event)
    (with-id (:id opts) updated)))

(defn record-unhandled!
  [{:keys [fs state event now event-id source data crew session request-id] :as opts}]
  (let [edn-path (instance-edn-path opts)
        rec      (or (read-edn fs edn-path)
                     (throw (ex-info (str "unknown instance: " (name (:id opts)))
                                     {:id (:id opts)})))]
    (append-event! opts (cond-> {:type  :unhandled
                               :event event
                               :state state
                               :at    now
                               :id    event-id
                               :source source
                               :data data
                               :crew crew
                               :session session
                               :request-id request-id}
                         (nil? event-id) (dissoc :id :source :data :crew :session :request-id)))
    (with-id (:id opts) rec)))

(declare set-pending!)

(defn record-turn-started!
  [{:keys [fs event-id now source request-id action] :as opts}]
  (append-event! opts
                 {:type :turn-started :id event-id :at now :source source
                  :request-id request-id :action action})
  (get-instance opts))

(defn record-action-skipped! [{:keys [fs action] :as opts} reason]
  (append-event! opts
                 {:type :action-skipped :action action :reason reason}))

(defn record-turn-submitted!
  [{:keys [fs request-id key] :as opts}]
  (append-event! opts
                 {:type :turn-submitted :request-id request-id :key key}))

(defn clear-pending-turn!
  [{:keys [request-id] :as opts}]
  (when request-id
    (let [entries (:pending-actions (get-instance opts))
          remaining (filterv #(not (and (= :turn (:type %))
                                        (= request-id (:request-id %)))) entries)]
      (when (not= entries remaining)
        (set-pending! (assoc opts :pending remaining))))))

(defn history
  [{:keys [fs] :as opts}]
  (or (read-events fs (instance-events-path opts)) []))

(defn receive!
  "Append the incoming envelope before acknowledging it. Duplicate ids are audit records only."
  [{:keys [fs event-id] :as opts} envelope]
  (let [history (history opts)
        duplicate? (some #(= event-id (:id %)) history)]
    (append-event! opts
                   (assoc envelope :type (if duplicate? :duplicate :received)))
    {:id event-id :duplicate (boolean duplicate?)}))

(defn unconsumed [opts]
  (let [records (history opts)
        done (into #{} (keep #(when (#{:transition :unhandled :turn-started} (:type %)) (:id %))) records)]
    (filterv #(and (= :received (:type %)) (not (contains? done (:id %)))) records)))

(declare list-instances set-pending!)

(defn all-instance-keys [{:keys [fs root]}]
  (let [dir (str root "/foreman")]
    (for [machine (when (fs/exists? fs dir) (fs/children fs dir))
          inst (list-instances {:fs fs :root root :machine machine})]
      {:machine machine :id (:id inst)})))

(defn set-pending!
  [{:keys [fs pending] :as opts}]
  (let [edn-path (instance-edn-path opts)
        rec      (or (read-edn fs edn-path)
                     (throw (ex-info (str "unknown instance: " (name (:id opts)))
                                     {:id (:id opts)})))
        updated  (assoc rec :pending-actions (vec pending))]
    (write-edn! fs edn-path updated)
    (with-id (:id opts) updated)))

(defn list-instances
  [{:keys [fs root machine state]}]
  (let [dir   (str root "/foreman/" (name machine))
        names (or (when (fs/exists? fs dir) (fs/children fs dir)) [])
        ids   (->> names
                   (filter #(str/ends-with? % ".edn"))
                   (map #(subs % 0 (- (count %) 4)))
                   sort)]
    (cond->> (keep (fn [id]
                     (get-instance {:fs fs :root root :machine machine :id id}))
                   ids)
      state (filter #(= state (:state %)))
      true  vec)))
