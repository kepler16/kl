(ns k16.kl.api.backend
  "Routes a module's networking to the backend it declares."
  (:require
   [k16.kl.api.executor :as api.executor]
   [k16.kl.api.krout :as api.krout]
   [k16.kl.api.module :as api.module]
   [k16.kl.api.proxy :as api.proxy]))

(set! *warn-on-reflection* true)

(defn krout? [module]
  (= :krout (api.module/backend module)))

(defn write-network-config!
  "Apply a module's services and routes to its backend, and clear them from
  the other one so that a module which changed backend leaves nothing behind."
  [{:keys [module-name module] :as props}]
  (if (krout? module)
    (do (api.krout/write-config! props)
        (api.proxy/remove-proxy-config! module-name))
    (do (api.proxy/write-proxy-config! props)
        (api.krout/remove-config! module-name))))

(defn container-dns
  "The DNS server a module's containers should use, or nil for the default.
  Exits when the krout backend is selected but krout cannot serve containers."
  [module]
  (when (krout? module)
    (api.krout/agent-dns)))

(defn run-module! [{:keys [module direction] :as props}]
  (when (and (krout? module) (= :up direction))
    (api.executor/ensure-network!))
  (api.executor/run-module! props))
