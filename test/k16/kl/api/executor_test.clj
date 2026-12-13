(ns k16.kl.api.executor-test
  (:require
   [clojure.test :refer [deftest is]]
   [k16.kl.api.executor :as api.executor]))

(def ^:private module
  {:containers {:web {:image "web"}
                :custom {:image "custom" :dns "10.0.0.1"}
                :disabled {:image "disabled" :enabled false}}})

(deftest containers-use-the-given-dns-server-test
  (is (= {:networks {:kl {:external true}}
          :services {:web {:image "web"
                           :networks {:kl {}}
                           :dns "172.17.0.1"}
                     :custom {:image "custom"
                              :networks {:kl {}}
                              :dns "10.0.0.1"}}}
         (#'api.executor/build-docker-compose module "172.17.0.1"))))
