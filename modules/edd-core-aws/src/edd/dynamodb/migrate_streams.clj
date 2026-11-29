(ns edd.dynamodb.migrate-streams
  "Moves events written before 2.344.0 (partition key <id>, shared by every
   service using that id) to the service's stream partition <service>/<id>.

   Phases, each safe to re-run:
   - :copy    put the stream item when absent; the legacy item stays
   - :delete  delete the legacy item in a transaction that checks the copy
   - :verify  count legacy items left

   Copy completes before delete starts: moving an item in one step could slip
   between a running 2.344 service's stream query and its legacy query.

   Only services running 2.344.x (which reads both partitions) may be
   migrated while they run; later versions read stream partitions only.

   Run from a service or edd-core-aws checkout with AWS credentials:
     clojure -M -m edd.dynamodb.migrate-streams <copy|delete|verify> \\
       <environment-name-lower> <db-name> <realm> <service,service,...>"
  (:require [clojure.string :as string]
            [clojure.tools.logging :as log]
            [aws.ctx :as aws-ctx]
            [aws.dynamodb :as dynamodb]
            [edd.dynamodb.event-store :as event-store]))

(defn- legacy?
  [item]
  (not (string/includes? (str (get-in item [:AggregateId :S])) "/")))

(defn- service-of
  "Service attribute, decoded either as keyword or as \":name\" string."
  [item]
  (keyword (string/replace-first (str (get-in item [:Service :S])) #"^:" "")))

(defn legacy-events
  "Key, Service, EventSeq and Data of every legacy event of `services`."
  [ctx services]
  (let [wanted
        (set services)]
    (loop [start-key nil
           found []]
      (let [resp
            (dynamodb/make-request
             (assoc ctx :action "Scan"
                    :body (cond-> {:TableName                (event-store/table-name ctx :event-store)
                                   :ProjectionExpression     "AggregateId, EventSeq, Service, #data"
                                   :ExpressionAttributeNames {"#data" "Data"}}
                            start-key (assoc :ExclusiveStartKey start-key))))

            matching
            (filter #(and (legacy? %)
                          (contains? wanted (service-of %)))
                    (:Items resp))

            all-found
            (into found matching)]
        (if-let [next-key (:LastEvaluatedKey resp)]
          (recur next-key all-found)
          all-found)))))

(defn- key-of
  [item]
  (select-keys item [:AggregateId :EventSeq]))

(defn- stream-key
  [item]
  {:AggregateId {:S (event-store/stream-id {:service-name (service-of item)}
                                           (get-in item [:AggregateId :S]))}
   :EventSeq    (:EventSeq item)})

(defn- get-item
  [ctx key]
  (:Item (dynamodb/make-request
          (assoc ctx :action "GetItem"
                 :body {:TableName      (event-store/table-name ctx :event-store)
                        :Key            key
                        :ConsistentRead true}))))

(defn- error-type
  [e]
  (str (:__type (ex-data e))))

(defn- cancellation-reasons
  [e]
  (mapv :Code (:CancellationReasons (ex-data e))))

(defn copy!
  "Puts the stream copy of a legacy event unless one exists. Returns :copied,
   :present (identical copy already there), :conflict or :gone."
  [ctx item]
  (if-let [legacy (get-item ctx (key-of item))]
    (let [moved
          (merge legacy (stream-key item))]
      (try
        (dynamodb/make-request
         (assoc ctx :action "PutItem"
                :body {:TableName           (event-store/table-name ctx :event-store)
                       :Item                moved
                       :ConditionExpression "attribute_not_exists(AggregateId)"}))
        :copied
        (catch clojure.lang.ExceptionInfo e
          (if (string/includes? (error-type e) "ConditionalCheckFailed")
            (if (= (:Data legacy) (:Data (get-item ctx (stream-key item))))
              :present
              :conflict)
            (throw e)))))
    :gone))

(defn delete!
  "Deletes a legacy event whose stream copy holds the same event. Returns
   :deleted, :gone or :no-copy (missing or different copy: kept)."
  [ctx item]
  (try
    (dynamodb/make-request
     (assoc ctx :action "TransactWriteItems"
            :body {:TransactItems
                   [{:ConditionCheck {:TableName                 (event-store/table-name ctx :event-store)
                                      :Key                       (stream-key item)
                                      :ConditionExpression       "attribute_exists(AggregateId) AND #data = :data"
                                      :ExpressionAttributeNames  {"#data" "Data"}
                                      :ExpressionAttributeValues {":data" (:Data item)}}}
                    {:Delete {:TableName           (event-store/table-name ctx :event-store)
                              :Key                 (key-of item)
                              :ConditionExpression "attribute_exists(AggregateId)"}}]}))
    :deleted
    (catch clojure.lang.ExceptionInfo e
      (case (cancellation-reasons e)
        ["ConditionalCheckFailed" "None"] :no-copy
        ["None" "ConditionalCheckFailed"] :gone
        (throw e)))))

(defn migrate!
  "Runs `phase` (:copy, :delete or :verify) for the legacy events of
   `services` and returns how each item ended."
  [ctx phase services]
  (let [items
        (legacy-events ctx services)]
    (log/info "Legacy events" (count items) "phase" phase)
    (if (= :verify phase)
      {:legacy (count items)}
      (let [step
            (case phase
              :copy   copy!
              :delete delete!)]
        (frequencies (pmap #(step ctx %) items))))))

(defn -main
  [phase environment-name-lower db-name realm services]
  (let [ctx
        (aws-ctx/init {:environment-name-lower environment-name-lower
                       :db                     {:name db-name}
                       :meta                   {:realm (keyword realm)}})

        outcome
        (migrate! ctx
                  (keyword phase)
                  (mapv keyword (string/split services #",")))]
    (println outcome)
    (shutdown-agents)
    (System/exit (if (some outcome [:conflict :no-copy]) 1 0))))
