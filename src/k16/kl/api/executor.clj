(ns k16.kl.api.executor
  (:require
   [babashka.process :as proc]
   [cli-matic.utils :as cli.utils]
   [clj-yaml.core :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [k16.kl.api.fs :as api.fs]
   [meta-merge.core :as metamerge]))

(set! *warn-on-reflection* true)

(def ^:private network-name "kl")

;; The address of the CoreDNS container started by `kl network start`.
(def ^:private native-dns "172.5.0.100")

(defn project-name
  "The docker compose project that holds a module's containers."
  [module-name]
  (str "kl-" module-name))

(defn ensure-network!
  "Create the docker network shared by the containers of every module, unless
  it already exists. `kl network start` creates it for the native backend."
  []
  (let [inspect (proc/sh ["docker" "network" "inspect" network-name])]
    (when-not (zero? (:exit inspect))
      (let [create (proc/sh ["docker" "network" "create" network-name])]
        (when-not (zero? (:exit create))
          (cli.utils/exit! (str "Failed to create the docker network '" network-name "': "
                                (str/trim (:err create)))
                           1))))))

(defn- build-docker-compose [module dns]
  (let [base (cond-> {:networks {:kl {:external true}}}
               (:volumes module) (assoc :volumes (:volumes module))
               (:networks module) (assoc :networks (:networks module)))

        containers
        (into {}
              (comp
               (filter (fn [[_ container]]
                         (get container :enabled true)))
               (map (fn [[container-name container]]
                      [container-name
                       (metamerge/meta-merge {:networks {:kl {}}
                                              :dns dns}
                                             (dissoc container :enabled))])))
              (:containers module))]

    (cond-> base
      (seq containers) (assoc :services containers))))

(defn run-module-containers! [{:keys [module direction delete-volumes
                                      project-name workdir dns]}]
  (let [compose-data (build-docker-compose module (or dns native-dns))
        compose-file (io/file workdir "docker-compose.yaml")

        direction (if (:services compose-data) direction :down)

        args (case direction
               :up ["-f" (.toString compose-file) "up" "-d" "--remove-orphans"]
               :down (cond-> ["down"]
                       delete-volumes (conj "--volumes")))]

    (io/make-parents compose-file)
    (spit compose-file (yaml/generate-string compose-data))

    (try (proc/shell (into ["docker" "compose" "--project-name" project-name]
                           args))
         (catch Exception _))))

(defn run-module! [{:keys [module-name module direction delete-volumes dns]}]
  (run-module-containers! {:module module
                           :direction direction
                           :delete-volumes delete-volumes
                           :dns dns
                           :project-name (project-name module-name)
                           :workdir (api.fs/from-module-work-dir module-name)}))
