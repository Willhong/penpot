;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.executor-api-test
  (:require
   [app.executor.api :as api]
   [cljs.test :as t :include-macros true]))

(defn- js-error
  "A plain error as penpotMgmt rejects with: the backend type and code as
  properties, no ex-data."
  [type code]
  (doto (js/Error. "authentication required for this endpoint")
    (unchecked-set "type" type)
    (unchecked-set "code" code)))

(t/deftest error-code-marks-a-refused-token-as-forbidden
  ;; the workspace API rejects with the backend's ex-info
  (t/is (= "forbidden"
           (api/errorCode (ex-info "refused" {:type :authentication
                                              :code :authentication-required}))))
  ;; penpotMgmt rejects with a plain error carrying the type
  (t/is (= "forbidden"
           (api/errorCode (js-error "authentication" "authentication-required")))))

(t/deftest error-code-leaves-other-errors-alone
  (t/is (nil? (api/errorCode (ex-info "missing" {:type :not-found}))))
  (t/is (nil? (api/errorCode (js-error "validation" "params-validation"))))
  (t/is (nil? (api/errorCode (js/Error. "plain"))))
  (t/is (nil? (api/errorCode "a string"))))
