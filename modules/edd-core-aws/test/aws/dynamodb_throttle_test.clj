(ns aws.dynamodb-throttle-test
  (:require [clojure.test :refer [deftest is]]
            [aws.dynamodb :as dynamodb]
            [lambda.util :as util]))

(def ^:private ctx
  {:aws    {:region                "eu-west-1"
            :aws-access-key-id     "key"
            :aws-secret-access-key "secret"
            :aws-session-token     ""}
   :action "Query"
   :body   {:TableName "events"}})

(def ^:private throttled
  {:status 400
   :body   {:__type "com.amazon.coral.availability#ThrottlingException"}})

(def ^:private answered
  {:status 200
   :body   {:Items []}})

(defn- replying
  "http-post answering each call with the next response."
  [responses calls]
  (fn [_url _request]
    (let [n (swap! calls inc)]
      (nth responses (min (dec n) (dec (count responses)))))))

(deftest throttled-request-is-sent-again-test
  (let [calls
        (atom 0)]
    (with-redefs [util/http-post (replying [throttled throttled answered] calls)
                  dynamodb/backoff-ms (constantly 0)]
      (is
       (= {:Items []}
          (dynamodb/make-request ctx)))

      (is
       (= 3
          @calls)))))

(deftest throttled-transaction-is-sent-again-test
  (let [calls
        (atom 0)

        index-throttled
        {:status 400
         :body   {:__type              "com.amazonaws.dynamodb.v20120810#TransactionCanceledException"
                  :CancellationReasons [{:Code "None"} {:Code "ThrottlingError"}]}}]
    (with-redefs [util/http-post (replying [index-throttled answered] calls)
                  dynamodb/backoff-ms (constantly 0)]
      (is
       (= {:Items []}
          (dynamodb/make-request (assoc ctx :action "TransactWriteItems")))))))

(deftest conditional-failure-is-not-retried-test
  (let [calls
        (atom 0)

        conflict
        {:status 400
         :body   {:__type              "com.amazonaws.dynamodb.v20120810#TransactionCanceledException"
                  :CancellationReasons [{:Code "ConditionalCheckFailed"}]}}]
    (with-redefs [util/http-post (replying [conflict answered] calls)
                  dynamodb/backoff-ms (constantly 0)]
      (is
       (thrown? clojure.lang.ExceptionInfo
                (dynamodb/make-request ctx)))

      (is
       (= 1
          @calls)))))

(deftest throttling-that-persists-fails-test
  (let [calls
        (atom 0)]
    (with-redefs [util/http-post (replying [throttled] calls)
                  dynamodb/backoff-ms (constantly 0)]
      (is
       (thrown? clojure.lang.ExceptionInfo
                (dynamodb/make-request ctx)))

      (is
       (= 8
          @calls)))))
