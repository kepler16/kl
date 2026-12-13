(ns k16.kl.api.krout
  "Hands a module's networking over to krout.

  kl writes the module's services and routes as a krout namespace file and
  points containers at krout's docker agent for DNS. Running krout, and
  switching endpoints afterwards, is left to krout itself."
  (:require
   [babashka.process :as proc]
   [cli-matic.utils :as cli.utils]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [jsonista.core :as json]
   [k16.kl.api.executor :as api.executor]
   [k16.kl.log :as log]))

(set! *warn-on-reflection* true)

(defn namespace-name
  "The krout namespace that holds a module's services and routes."
  [module-name]
  (str "kl-" module-name))

(defn managed-notice [module-name]
  (let [krout-namespace (namespace-name module-name)]
    (str "Module '" module-name "' uses the krout backend, so its services and routes "
         "are managed by krout.\n"
         "Use krout with the namespace '" krout-namespace "', for example: "
         "krout service list -n " krout-namespace)))

(def ^:private url-pattern
  #"^([a-zA-Z0-9+.-]+)://([^/:?#\[\]]+)(?::(\d+))?([/?#].*)?$")

(def ^:private container-schemes
  {"http" "container+http"
   "h2c" "container+h2c"})

(defn- container-name [module-name container-key container]
  (or (:container_name container)
      (str (api.executor/project-name module-name) "-" (name container-key) "-1")))

(defn translate-url
  "Rewrite an endpoint url written for kl's proxy container, which runs inside
  the docker network, into one that krout can reach from the host.

  Returns the new `:url` and a `:warning` when the result is unlikely to work."
  [module-name containers url]
  (let [[_ scheme host port path] (re-matches url-pattern url)
        container-key (some-> host keyword)
        container (get containers container-key)
        rebuild (fn [scheme host]
                  (str scheme "://" host (when port (str ":" port)) path))]
    (cond
      (nil? host)
      {:url url}

      (= "host.docker.internal" host)
      {:url (rebuild scheme "localhost")}

      (and container (contains? container-schemes scheme))
      {:url (rebuild (get container-schemes scheme)
                     (container-name module-name container-key container))}

      container
      {:url url
       :warning (str "Endpoint " url " points at the container '" host "' using " scheme
                     ", which krout cannot reach inside docker. Use http or h2c.")}

      (or (str/includes? host ".") (= "localhost" host))
      {:url url}

      :else
      {:url url
       :warning (str "Endpoint " url " uses the host '" host "', which is not a container "
                     "in this module. krout will try to reach it from the host.")})))

(defn- valid-name? [value]
  (boolean (re-matches #"[A-Za-z0-9_-][A-Za-z0-9_.-]*" value)))

(defn- build-service [module-name containers service]
  (let [endpoints (->> (:endpoints service)
                       (mapv (fn [[endpoint-name endpoint]]
                               (assoc (translate-url module-name containers (:url endpoint))
                                      :name (name endpoint-name)))))]
    {:service (cond-> {:endpoints (into (sorted-map)
                                        (map (juxt :name :url))
                                        endpoints)}
                (:default-endpoint service)
                (assoc :default-endpoint (name (:default-endpoint service))))
     :warnings (keep :warning endpoints)}))

(defn- route-problem [services route]
  (let [service (get services (:service route))]
    (cond
      (not service)
      (str "Unknown service " (:service route))

      (and (:endpoint route)
           (not (contains? (:endpoints service) (:endpoint route))))
      (str "Unknown endpoint " (:endpoint route)))))

(defn build-namespace
  "Describe a module's services and routes the way krout models them.

  Returns the `:namespace` data, `:warnings` for entries that were changed,
  look wrong or had to be left out, and `:errors` for anything krout cannot
  represent at all."
  [module-name module]
  (let [containers (:containers module)
        services (get-in module [:network :services])
        routes (->> (get-in module [:network :routes])
                    (filterv (fn [[_ route]] (get route :enabled true))))

        invalid-names (->> (concat (keys services)
                                   (mapcat (comp keys :endpoints) (vals services))
                                   (map first routes))
                           (map name)
                           (remove valid-name?)
                           distinct)

        built-services (->> services
                            (mapv (fn [[service-name service]]
                                    (assoc (build-service module-name containers service)
                                           :id (name service-name)))))

        checked-routes (->> routes
                            (mapv (fn [[route-name route]]
                                    {:id (name route-name)
                                     :problem (route-problem services route)
                                     :route (cond-> {:host (:host route)
                                                     :service (name (:service route))}
                                              (:path-prefix route)
                                              (assoc :path-prefix (:path-prefix route))

                                              (:endpoint route)
                                              (assoc :endpoint (name (:endpoint route))))})))]

    {:namespace {:services (into (sorted-map)
                                 (map (juxt :id :service))
                                 built-services)
                 :routes (into (sorted-map)
                               (comp (remove :problem)
                                     (map (juxt :id :route)))
                               checked-routes)}

     :warnings (vec (concat
                     (distinct (mapcat :warnings built-services))
                     (keep (fn [{:keys [id problem]}]
                             (when problem
                               (str "Route " id " was left out: " problem)))
                           checked-routes)))

     :errors (mapv (fn [invalid]
                     (str "The name '" invalid "' is not accepted by krout. Use letters, "
                          "digits, '_', '-' and '.'."))
                   invalid-names)}))

(defn- toml-string [value]
  (when (re-find #"[\p{Cntrl}]" value)
    (throw (ex-info "Value contains a control character" {:value value})))
  (str "\""
       (-> value
           (str/replace "\\" "\\\\")
           (str/replace "\"" "\\\""))
       "\""))

(defn- toml-pairs [pairs]
  (->> pairs
       (keep (fn [[k v]]
               (when v
                 (str k " = " (toml-string v)))))
       (str/join "\n")))

(defn render-toml
  "Render the output of `build-namespace` as a krout namespace file."
  [module-name {:keys [services routes]}]
  (let [service-tables
        (mapcat (fn [[service-name service]]
                  (let [table (str "services." (toml-string service-name))]
                    [(str "[" table "]\n"
                          (toml-pairs [["default_endpoint" (:default-endpoint service)]]))
                     (str "[" table ".endpoints]\n"
                          (toml-pairs (map (fn [[endpoint-name url]]
                                             [(toml-string endpoint-name) url])
                                           (:endpoints service))))]))
                services)

        route-tables
        (map (fn [[route-name route]]
               (str "[routes." (toml-string route-name) "]\n"
                    (toml-pairs [["host" (:host route)]
                                 ["path_prefix" (:path-prefix route)]
                                 ["service" (:service route)]
                                 ["endpoint" (:endpoint route)]])))
             routes)]

    (str "# Generated by kl from the module '" module-name "'.\n"
         "# Changes made here are overwritten the next time kl applies the module.\n"
         "\n"
         (->> (concat service-tables route-tables)
              (map str/trim)
              (str/join "\n\n"))
         "\n")))

(defn- read-status []
  (try
    (let [result (proc/sh ["krout" "status" "--json"])]
      (when (zero? (:exit result))
        (json/read-value (:out result) json/keyword-keys-object-mapper)))
    (catch Exception _
      nil)))

(defn- require-status []
  (or (read-status)
      (cli.utils/exit! (str "This module uses the krout backend, but `krout status` could not be run. "
                            "Is krout installed and on your PATH?")
                       1)))

(defn- config-file ^java.io.File [status module-name]
  (io/file (:config_dir status) (str (namespace-name module-name) ".toml")))

(defn- write-atomically!
  "Write through a temporary file so that krout never reads a partial file."
  [^java.io.File file contents]
  (let [temporary (io/file (.getParentFile file) (str "." (.getName file) ".tmp"))]
    (io/make-parents file)
    (spit temporary contents)
    (when-not (.renameTo temporary file)
      (spit file contents)
      (.delete temporary))))

(defn write-config!
  "Write a module's services and routes into krout's configuration."
  [{:keys [module-name module]}]
  (let [status (require-status)
        {:keys [warnings errors] krout-namespace :namespace} (build-namespace module-name module)
        file (config-file status module-name)]

    (when (seq errors)
      (cli.utils/exit! (str/join "\n" errors) 1))

    (run! log/warn warnings)
    (write-atomically! file (render-toml module-name krout-namespace))

    ;; krout validates the file as a whole, which catches what kl cannot see
    ;; from one module, such as a host already routed by another namespace.
    (doseq [problem (:problems (read-status))
            :when (or (str/includes? problem (str "`" (namespace-name module-name) "/"))
                      (str/includes? problem (.getPath file)))]
      (log/warn (str "krout: " problem)))

    (when-not (= "running" (get-in status [:daemon :state]))
      (log/warn "The krout daemon is not running. Routes take effect once it is started."))

    file))

(defn remove-config!
  "Remove whatever kl wrote into krout for a module. Does nothing when krout
  is not installed."
  [module-name]
  (when-let [status (read-status)]
    (let [file (config-file status module-name)]
      (when (.exists file)
        (.delete file)))))

(defn agent-dns
  "The address containers must use for DNS so that they resolve .test domains
  through krout. Exits when krout's docker agent is not available."
  []
  (let [status (require-status)
        [_ host port] (some->> (get-in status [:agent :dns])
                               (re-matches #"^\[?([^\]]+)\]?:(\d+)$"))]
    (cond
      (nil? host)
      (cli.utils/exit! (str "The krout docker agent is not connected, so containers would not be able "
                            "to resolve .test domains.\n"
                            "Start the krout daemon and its agent (`krout docker enable`), then try again.")
                       1)

      (not= "53" port)
      (cli.utils/exit! (str "The krout docker agent serves DNS on port " port ", but docker can only "
                            "send container DNS queries to port 53.")
                       1)

      :else host)))
