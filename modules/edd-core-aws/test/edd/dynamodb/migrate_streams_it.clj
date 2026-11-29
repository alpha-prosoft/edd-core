(ns edd.dynamodb.migrate-streams-it
  "Legacy events (partition <id>, shared by services) move to per-service
   stream partitions; stores read only stream partitions afterwards.
   Runs against the integration DynamoDB tables (see
   edd.dynamodb.event-store-compliance-it)."
  (:require [clojure.test :refer [deftest is testing]]
            [aws.dynamodb :as dynamodb]
            [edd.dal :as dal]
            [edd.dynamodb.event-store :as event-store]
            [edd.dynamodb.migrate-streams :as sut]
            [lambda.util :as util]
            [lambda.uuid :as uuid]))

(defn- ctx-of
  [service-name]
  (event-store/register
   {:service-name           service-name
    :meta                   {:realm :test}
    :environment-name-lower (util/get-env "EnvironmentNameLower")
    :hosted-zone-name       (util/get-env "PublicHostedZoneName" "example.com")
    :db                     {:name (util/get-env "DatabaseName" "dynamodb-svc")}
    :aws                    {:region                (util/get-env "AWS_DEFAULT_REGION")
                             :aws-access-key-id     (util/get-env "AWS_ACCESS_KEY_ID")
                             :aws-secret-access-key (util/get-env "AWS_SECRET_ACCESS_KEY")
                             :aws-session-token     (util/get-env "AWS_SESSION_TOKEN")}}))

(defn- service
  [label]
  (keyword (str "migrate-" label "-" (uuid/gen))))

(defn- event
  [id event-seq tag]
  {:event-id  :migrated
   :id        id
   :event-seq event-seq
   :tag       tag})

(defn- put-raw!
  "Writes an event item the way the store did before 2.344.0 (partition
   <id>) or, with `partition`, under any partition key."
  [ctx {:keys [id event-seq] :as e} & [partition]]
  (dynamodb/make-request
   (assoc ctx :action "PutItem"
          :body {:TableName (event-store/table-name ctx :event-store)
                 :Item      {"AggregateId" {:S (or partition id)}
                             "EventSeq"    {:N (str event-seq)}
                             "ItemType"    {:S :event}
                             "Service"     {:S (keyword (:service-name ctx))}
                             "Data"        {:S (util/to-json e)}}})))

(defn- raw-item
  "Item under `partition` (an aggregate id is encoded like the store does)."
  [ctx partition event-seq]
  (:Item (dynamodb/make-request
          (assoc ctx :action "GetItem"
                 :body {:TableName      (event-store/table-name ctx :event-store)
                        :Key            {:AggregateId {:S partition}
                                         :EventSeq    {:N (str event-seq)}}
                        :ConsistentRead true}))))

(defn- tags
  [ctx id]
  (mapv :tag (dal/get-events (assoc ctx :id id))))

(deftest moves-legacy-events-to-service-streams-it
  (let [svc-a
        (service "a")

        svc-b
        (service "b")

        svc-old
        (service "old")

        ctx-a
        (ctx-of svc-a)

        ctx-b
        (ctx-of svc-b)

        ctx-old
        (ctx-of svc-old)

        shared-id
        (uuid/gen)]
    (put-raw! ctx-a (event shared-id 1 "a1"))
    (put-raw! ctx-a (event shared-id 2 "a2"))
    (put-raw! ctx-b (event shared-id 3 "b3"))
    (put-raw! ctx-b (event shared-id 4 "b4"))
    (put-raw! ctx-old (event shared-id 5 "old5"))
    (put-raw! ctx-a (event shared-id 2 "a2") (event-store/stream-id ctx-a shared-id))

    (testing "before the move the stores do not see legacy events"
      (is
       (= ["a2"]
          (tags ctx-a shared-id))))

    (testing "copy writes missing stream items and recognises present ones"
      (is
       (= {:copied 3 :present 1}
          (sut/migrate! ctx-a :copy [svc-a svc-b]))))

    (testing "each service now reads exactly its own events"
      (is
       (= ["a1" "a2"]
          (tags ctx-a shared-id)))

      (is
       (= ["b3" "b4"]
          (tags ctx-b shared-id)))

      (is
       (= 2
          (dal/get-max-event-seq (assoc ctx-a :id shared-id)))))

    (testing "delete removes the moved legacy items, re-runs find nothing"
      (is
       (= {:deleted 4}
          (sut/migrate! ctx-a :delete [svc-a svc-b])))

      (is
       (= {}
          (sut/migrate! ctx-a :delete [svc-a svc-b])))

      (is
       (= {:legacy 0}
          (sut/migrate! ctx-a :verify [svc-a svc-b]))))

    (testing "services not migrated keep their legacy items"
      (is
       (some? (raw-item ctx-old shared-id 5))))

    (testing "events stay readable after the legacy items are gone"
      (is
       (= ["a1" "a2"]
          (tags ctx-a shared-id))))))

(deftest keeps-legacy-event-when-stream-differs-it
  (let [svc
        (service "conflict")

        ctx
        (ctx-of svc)

        id
        (uuid/gen)]
    (put-raw! ctx (event id 1 "legacy"))
    (put-raw! ctx (event id 1 "stream") (event-store/stream-id ctx id))

    (is
     (= {:conflict 1}
        (sut/migrate! ctx :copy [svc])))

    (is
     (= {:no-copy 1}
        (sut/migrate! ctx :delete [svc])))

    (is
     (some? (raw-item ctx id 1))
     "a legacy event whose copy differs is never deleted")))
