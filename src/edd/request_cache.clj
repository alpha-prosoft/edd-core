(ns edd.request-cache
  (:require [lambda.request :as request]
            [clojure.walk :as clojure-walk]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- scope
  "Cached entries belong to one realm and one service: services may use the
   same aggregate id and identity values."
  [ctx]
  [(get-in ctx [:meta :realm]) (:service-name ctx)])

(defn get-aggregate
  [ctx id]
  (get-in @request/*request* (concat [:edd-core :cache] (scope ctx) [:aggregate id])))

(defn clear
  []
  (swap! request/*request* #(assoc-in % [:edd-core
                                         :cache]
                                      nil)))

(defn update-aggregate
  "Here is very important to keywordize key. See more details on
  lambda.util/fix-keys"
  [ctx {:keys [id] :as aggregate}]
  (swap! request/*request*
         #(assoc-in % (concat [:edd-core :cache] (scope ctx) [:aggregate id])
                    (clojure-walk/keywordize-keys aggregate))))

(defn get-identity
  [ctx id]
  (get-in @request/*request* (concat [:edd-core :cache] (scope ctx) [:identities id])))

(defn store-identities
  [ctx identities]
  (let  [identities (if (vector? identities)
                      identities
                      [identities])]
    (swap! request/*request*
           #(update-in % (concat [:edd-core :cache] (scope ctx) [:identities])
                       (fn [i]
                         (reduce
                          (fn [p {:keys [identity id]}]
                            (assoc p identity id))
                          (or i {})
                          identities))))))
