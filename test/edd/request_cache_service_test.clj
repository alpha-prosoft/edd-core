(ns edd.request-cache-service-test
  (:require [clojure.test :refer [deftest is]]
            [edd.request-cache :as request-cache]
            [lambda.request :as request]
            [lambda.uuid :as uuid]))

(defn- service-ctx [service-name]
  {:service-name service-name
   :meta         {:realm :test}})

(deftest aggregates-cached-per-service-test
  (binding [request/*request* (atom {})]
    (let [id
          (uuid/gen)]
      (request-cache/update-aggregate (service-ctx :svc-a) {:id id :version 2 :owner :a})

      (is
       (nil? (request-cache/get-aggregate (service-ctx :svc-b) id)))

      (is
       (= :a
          (:owner (request-cache/get-aggregate (service-ctx :svc-a) id)))))))

(deftest identities-cached-per-service-test
  (binding [request/*request* (atom {})]
    (let [id
          (uuid/gen)]
      (request-cache/store-identities (service-ctx :svc-a) [{:identity "shared" :id id}])

      (is
       (nil? (request-cache/get-identity (service-ctx :svc-b) "shared")))

      (is
       (= id
          (request-cache/get-identity (service-ctx :svc-a) "shared"))))))
