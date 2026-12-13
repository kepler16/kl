(ns k16.kl.api.module
  (:require
   [k16.kl.api.fs :as api.fs]
   [k16.kl.api.module.loader :as module.loader]
   [k16.kl.api.module.schema :as module.schema]
   [k16.kl.api.state :as api.state]
   [malli.core :as m]
   [malli.error :as me]
   [meta-merge.core :as metamerge]))

(set! *warn-on-reflection* true)

(defn backend
  "The networking backend a module asks for. `:native` runs kl's own proxy and
  DNS containers, `:krout` hands routing and DNS over to krout."
  [module]
  (get-in module [:network :backend] :native))

(defn- filter-by-known [left right]
  (into {}
        (filter (fn [[container-name]]
                  (contains? right container-name)))
        left))

(defn- merge-modules [module-name root-module sub-modules]
  (let [state (api.state/get-state module-name)

        merged-submodules
        (->> sub-modules
             (reduce (fn [acc [submodule-name]]
                       (let [module-file (api.fs/from-submodule-dir module-name submodule-name "module.edn")
                             module (api.fs/read-edn module-file)]
                         (metamerge/meta-merge acc module)))
                     {}))

        merged-root
        (metamerge/meta-merge merged-submodules root-module)

        state-containers
        (filter-by-known (:containers state) (:containers merged-root))

        ;; With the krout backend, endpoint selection lives in krout. Applying
        ;; selections left over in kl's state would silently change the
        ;; defaults that krout is given.
        native? (= :native (backend merged-root))

        state-services
        (if native?
          (filter-by-known (get-in state [:network :services])
                           (get-in merged-root [:network :services]))
          {})

        state-routes
        (if native?
          (filter-by-known (get-in state [:network :routes])
                           (get-in merged-root [:network :routes]))
          {})

        final
        (metamerge/meta-merge merged-root {:containers state-containers
                                           :network {:services state-services
                                                     :routes state-routes}})]

    (when-not (m/validate module.schema/?Module final)
      (throw (ex-info "Module invalid" {:reason (->> final
                                                     (m/explain module.schema/?Module)
                                                     me/humanize)})))

    final))

(defn get-resolved-module [module-name modules]
  (let [root-module (module.loader/read-module-file (api.fs/get-root-module-file module-name))]
    (dissoc (merge-modules module-name root-module modules) :modules)))
