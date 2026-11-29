(ns aws.dynamodb
  (:require [clojure.string :as string]
            [clojure.tools.logging :as log]
            [lambda.util :as util]
            [sdk.aws.common :as common]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- extract-table-names
  "Extract all table names from DynamoDB request body"
  [body]
  (let [direct-table (when-let [t (:TableName body)] [t])
        transact-tables (when-let [items (:TransactItems body)]
                          (->> items
                               (keep (fn [item]
                                       (or (get-in item [:Put :TableName])
                                           (get-in item [:Update :TableName])
                                           (get-in item [:Delete :TableName])
                                           (get-in item [:ConditionCheck :TableName]))))
                               (distinct)))]
    (distinct (concat direct-table transact-tables))))

(def ^:private throttle-types
  #{"ThrottlingException"
    "ProvisionedThroughputExceededException"
    "RequestLimitExceeded"
    "TransactionInProgressException"})

(defn throttled?
  "DynamoDB refused the request for throughput; it did not run, so it may be
   sent again."
  [error-body]
  (let [error-type
        (last (string/split (str (:__type error-body)) #"#"))]
    (or (contains? throttle-types error-type)
        (and (= "TransactionCanceledException" error-type)
             (some #(#{"ThrottlingError" "TransactionConflict"} (:Code %))
                   (:CancellationReasons error-body))))))

(def ^:private max-throttle-attempts 8)

(defn backoff-ms
  [attempt]
  (+ (min 2000 (* 50 (bit-shift-left 1 attempt)))
     (rand-int 50)))

(defn- send-signed
  [{:keys [aws action body]}]
  (let [session-token (:aws-session-token aws)
        base-headers {"X-Amz-Target" (str "DynamoDB_20120810." action)
                      "Host"         (str "dynamodb." (:region aws) ".amazonaws.com")
                      "Content-Type" "application/x-amz-json-1.0"
                      "X-Amz-Date"   (common/create-date)}
        req {:method     "POST"
             :uri        "/"
             :query      ""
             :payload    (util/to-json body)
             :headers    (if (string/blank? session-token)
                           base-headers
                           (assoc base-headers
                                  "X-Amz-Security-Token" session-token))
             :service    "dynamodb"
             :region     (:region aws)
             :access-key (:aws-access-key-id aws)
             :secret-key (:aws-secret-access-key aws)}
        auth (common/authorize req)]
    (common/retry
     #(util/http-post
       (str "https://" (get (:headers req) "Host") "/")
       {:body    (:payload req)
        :headers (-> (:headers req)
                     (dissoc "Host")
                     (assoc "Authorization" auth))
        :timeout 5000})
     3)))

(defn make-request
  [{:keys [body] :as ctx}]
  (log/info "Make request" body)
  (let [table-names (extract-table-names body)
        response (loop [attempt 1]
                   (let [response (send-signed ctx)]
                     (if (and (> (long (or (:status response) 0)) 399)
                              (throttled? (:body response))
                              (< attempt max-throttle-attempts))
                       (do (log/warn "DynamoDB throttled, retrying" (:action ctx) "attempt" attempt)
                           (Thread/sleep (long (backoff-ms attempt)))
                           (recur (inc attempt)))
                       response)))
        status (long (:status response))]
    (when (contains? response :error)
      (throw (ex-info "Invocation error" (:error response))))
    (when (> status 399)
      (let [error-body (:body response)
            is-not-found? (and (map? error-body)
                               (= (:__type error-body) "com.amazonaws.dynamodb.v20120810#ResourceNotFoundException"))
            error-msg (if (and is-not-found? (seq table-names))
                        (str "Invocation error (table(s): " (string/join ", " table-names) ")")
                        "Invocation error")]
        (when (and is-not-found? (seq table-names))
          (log/error "DynamoDB table(s) not found:" (string/join ", " table-names)))
        (throw (ex-info error-msg error-body))))
    (:body response)))

(defn list-tables
  [ctx]
  (make-request
   (assoc ctx :action "ListTables"
          :body {})))
