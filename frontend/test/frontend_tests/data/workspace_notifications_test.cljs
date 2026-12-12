;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-notifications-test
  (:require
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as gpr]
   [app.common.test-helpers.files :as cthf]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.comments :as dcmt]
   [app.main.data.common :as dc]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.websocket :as dws]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.edition :as dwe]
   [app.main.data.workspace.layout :as dwly]
   [app.main.data.workspace.notifications :as dwntf]
   [app.main.repo :as rp]
   [app.util.i18n :as i18n]
   [app.util.mouse :as mse]
   [app.util.websocket :as websocket]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(defn- file-change-msg
  [extra]
  (merge {:type :file-change
          :profile-id (uuid/next)
          :file-id (uuid/next)
          :session-id (uuid/next)
          :revn 1
          :vern 0
          :changes []}
         extra))

(defn- ^:async watch-file-change
  [msg]
  (let [events (atom [])]
    (await (async/observe (ptk/watch (dwntf/handle-file-change msg) {} (rx/empty))
                          :on-next #(swap! events conj %)))
    @events))

(defn- ^:async shown-notice
  "The notification the watch of `event` shows on `state`."
  [event state]
  (let [events (atom [])]
    (await (async/observe (ptk/watch event state (rx/empty))
                          :on-next #(swap! events conj %)))
    (some #(when (= ::ntf/show (ptk/type %))
             (:notification (ptk/update % {})))
          @events)))

(t/deftest ^:async repaired-file-change-applies-and-notifies
  (let [events (await (watch-file-change (file-change-msg {:repaired true})))
        notice (await (shown-notice (last events) {}))]
    (t/is (= [::dch/commit ::dwe/clear-removed-edition ::dps/notify-repaired]
             (mapv ptk/type events)))
    (t/is (= :info (:level notice)))
    (t/is (nil? (:timeout notice)) "the toast stays until the user closes it")
    (t/is (= dps/file-repaired-tag (:tag notice)))
    (t/is (= (i18n/tr "workspace.notifications.file-repaired") (:content notice)))))

;; Scenario: a save of the open file came back rejected and its notice is
;; still on screen when the backend repairs the file. The store holds one
;; toast. Proves: the repair notice tells both and keeps the report link.
(t/deftest ^:async a-repair-notice-keeps-a-rejection-notice-on-screen
  (let [link   {:label "report.txt" :callback identity}
        notice (await (shown-notice (dps/notify-repaired)
                                    {:notification {:content "rejected"
                                                    :tag dps/rejected-tag
                                                    :links [link]}}))]
    (t/is (= (i18n/tr "workspace.notifications.file-repaired-changes-undone")
             (:content notice)))
    (t/is (= :warning (:level notice)))
    (t/is (= dps/repaired-rejected-tag (:tag notice)))
    (t/is (= [link] (:links notice)))
    (t/is (nil? (:timeout notice)))))

(t/deftest ^:async ordinary-file-change-does-not-notify
  (let [events (await (watch-file-change (file-change-msg {})))]
    (t/is (= [::dch/commit ::dwe/clear-removed-edition] (mapv ptk/type events)))))

(defn- restored-events
  "Events the watch of `handle-file-restored` emits for `msg` on `state`."
  [state msg]
  (let [events (atom [])]
    (-> (async/observe (ptk/watch (dwntf/handle-file-restored msg) state nil)
                       :on-next #(swap! events conj %))
        (.then (fn [_] @events)))))

(defn- shown-modal
  [events]
  (some #(when (= ::modal/show-modal (ptk/type %))
           (::modal/modal (ptk/update % {})))
        events))

;; Scenario: a peer restores an earlier version of the open file. The file
;; reloads and a modal names the peer. Proves: the reload is not silent.
(t/deftest ^:async a-peer-restore-reloads-and-names-the-peer
  (let [file-id    (uuid/next)
        session-id (uuid/next)
        profile-id (uuid/next)
        state      {:current-file-id file-id
                    :files {file-id {:id file-id :vern 1}}
                    :workspace-presence {session-id {:profile-id profile-id}}
                    :profiles {profile-id {:id profile-id :fullname "Ada"}}}
        events     (await (restored-events state {:type :file-restored
                                                  :file-id file-id
                                                  :session-id session-id
                                                  :vern 2}))
        modal      (shown-modal events)]
    (t/is (some #(= ::dw/reload-current-file (ptk/type %)) events))
    (t/is (= :file-restored (:type modal)))
    (t/is (= "Ada" (get-in modal [:props :fullname])))
    (t/is (false? (get-in modal [:props :unsaved])))))

;; Scenario: a peer restores a version they named, while this tab has a
;; rename not saved yet and the restorer has no presence. Proves: the modal
;; names the restorer by profile and the version by its label, and says the
;; unsaved rename is lost.
(t/deftest ^:async a-peer-restore-names-the-version-and-the-lost-edits
  (let [file-id    (uuid/next)
        profile-id (uuid/next)
        created-at (ct/now)
        commit-id  (uuid/next)
        state      {:current-file-id file-id
                    :files {file-id {:id file-id :vern 1}}
                    :profiles {profile-id {:id profile-id :fullname "Ada"}}
                    :persistence {:queue [commit-id]
                                  :index {commit-id {:id commit-id
                                                     :file-id file-id
                                                     :file-vern 1
                                                     :commits [{:redo-changes [{:type :mod-page}]}]}}}}
        events     (await (restored-events state {:type :file-restored
                                                  :file-id file-id
                                                  :session-id (uuid/next)
                                                  :profile-id profile-id
                                                  :label "Hand-off v2"
                                                  :created-at created-at
                                                  :vern 2}))
        props      (:props (shown-modal events))]
    (t/is (= "Ada" (:fullname props)))
    (t/is (= "Hand-off v2" (:label props)))
    (t/is (= created-at (:date props)))
    (t/is (true? (:unsaved props)))))

;; Scenario: the restoring session left before its message arrived, so it
;; has no presence. Proves: the modal still shows, without a name.
(t/deftest ^:async a-restore-from-an-unknown-session-shows-no-name
  (let [file-id (uuid/next)
        state   {:current-file-id file-id
                 :files {file-id {:id file-id :vern 1}}}
        events  (await (restored-events state {:type :file-restored
                                               :file-id file-id
                                               :session-id (uuid/next)
                                               :vern 2}))
        modal   (shown-modal events)]
    (t/is (= :file-restored (:type modal)))
    (t/is (nil? (get-in modal [:props :fullname])))))

;; Scenario: the file already shows the restored version. Proves: no reload
;; and no modal for a version the user already sees.
(t/deftest ^:async a-restore-of-the-loaded-version-does-nothing
  (let [file-id (uuid/next)
        state   {:current-file-id file-id
                 :files {file-id {:id file-id :vern 2}}}
        events  (await (restored-events state {:type :file-restored
                                               :file-id file-id
                                               :session-id (uuid/next)
                                               :vern 2}))]
    (t/is (empty? events))))

(defn- ^:async subscription-messages
  "Runs `scenario` with a store over `team-id`, `dws/send` and the pointer
  handler stubbed. `scenario` gets the store and a function that delivers
  a peer's pointer message for a file. Resolves to the messages sent over
  the websocket and the number of handled pointer messages."
  [team-id scenario]
  (let [sent    (atom [])
        handled (atom 0)
        result  (atom nil)
        store   (ptk/store {:state {:profile-id (uuid/next)
                                    :session-id (uuid/next)
                                    :teams {team-id {:id team-id}}}
                            :on-error #(t/is false (str %))})
        pointer (fn [file-id]
                  (ptk/emit! store (ptk/data-event ::dws/message
                                                   {:type :pointer-update
                                                    :topic file-id
                                                    :file-id file-id
                                                    :session-id (uuid/next)})))]
    (await
     (mock/with-mocks*
       {dws/send                    (mock/stub (fn [msg]
                                                 (swap! sent conj msg)
                                                 (ptk/data-event ::sent msg)))
        dwntf/handle-pointer-update (mock/stub (fn [_]
                                                 (swap! handled inc)
                                                 (ptk/data-event ::handled {})))}
       (try
         (await (scenario store pointer))
         ;; Taken before the store ends, which ends the subscriptions too
         (reset! result {:sent (mapv #(select-keys % [:type :file-id]) @sent)
                         :handled @handled})
         (finally
           (rx/dispose! store)))))
    @result))

(t/deftest ^:async workspace-producers-send-typed-transit-messages
  (let [team-id   (uuid/next)
        file-id   (uuid/next)
        page-id   (uuid/next)
        position  (gpt/point 42 23)
        viewport  (gpr/make-rect 0 0 800 600)
        frames    (atom [])
        errors    (atom [])
        previous  @dws/ws-conn
        socket    (reify websocket/IWebSocket
                    (-stream [_] nil)
                    (-send [_ frame] (swap! frames conj frame))
                    (-close [_] nil)
                    (-open? [_] true))
        store     (ptk/store {:state {:profile-id (uuid/next)
                                      :session-id (uuid/next)
                                      :current-page-id page-id
                                      :workspace-local {:zoom 1
                                                        :zoom-inverse 1
                                                        :vbox viewport
                                                        :vport viewport}
                                      :teams {team-id {:id team-id}}}
                              :on-error #(swap! errors conj %)})]
    (try
      (vreset! dws/ws-conn socket)
      (ptk/emit! store (dwntf/initialize team-id file-id))
      (await (async/wait-for #(>= (count @frames) 2) "initial subscriptions"))
      (ptk/emit! store (mse/->PointerEvent :viewport position false false false false nil))
      (await (async/wait-for #(>= (count @frames) 3) "pointer update"))
      (ptk/emit! store (dwntf/finalize file-id))
      (await (async/wait-for #(>= (count @frames) 4) "file unsubscribe"))
      (let [messages (mapv transit/decode-str @frames)
            by-type  (group-by :type messages)
            pointer  (first (get by-type :pointer-update))
            file-sub (first (get by-type :subscribe-file))
            team-sub (first (get by-type :subscribe-team))
            file-end (first (get by-type :unsubscribe-file))]
        (t/is (empty? @errors))
        (t/is (= file-id (:file-id file-sub) (:file-id file-end) (:file-id pointer)))
        (t/is (= team-id (:team-id team-sub)))
        (t/is (= page-id (:page-id pointer)))
        (t/is (every? uuid? [(:file-id file-sub) (:team-id team-sub)
                             (:file-id file-end) (:file-id pointer) (:page-id pointer)]))
        (t/is (= position (:position pointer)))
        (t/is (gpt/point? (:position pointer)))
        (t/is (= viewport (:vbox pointer) (:vport pointer)))
        (t/is (and (gpr/rect? (:vbox pointer)) (gpr/rect? (:vport pointer))))
        (t/is (= 1 (:zoom pointer) (:zoom-inverse pointer))))
      (finally
        (rx/dispose! store)
        (vreset! dws/ws-conn previous)))))

;; Scenario: the open file reloads three times (a peer's restore, the
;; restorer's own version reload, the rollback fallback), each starting a
;; new subscription, and then a peer's message arrives. Proves: one live
;; subscription per open file, so each message is handled once, and no
;; unsubscribe ends the server's subscription of the reloaded file.
(t/deftest ^:async a-reload-replaces-the-file-subscription
  (let [team-id (uuid/next)
        file-id (uuid/next)
        result  (await
                 (subscription-messages
                  team-id
                  (^:async fn [store pointer]
                    (ptk/emit! store
                               (dwntf/initialize team-id file-id)
                               (dwntf/initialize team-id file-id)
                               (dwntf/initialize team-id file-id))
                    (await (async/settle))
                    (pointer file-id)
                    (await (async/settle)))))]
    (t/is (= 1 (:handled result)) "the message is handled once")
    (t/is (= 3 (count (filter #(= :subscribe-file (:type %)) (:sent result)))))
    (t/is (not-any? #(= :unsubscribe-file (:type %)) (:sent result)))))

;; Scenario: the user leaves a file, and in another case opens another file
;; without leaving the first one. Proves: the subscription ends with an
;; unsubscribe of the file it was for, and the old file's messages are no
;; longer handled.
(t/deftest ^:async leaving-or-switching-files-ends-the-file-subscription
  (let [team-id (uuid/next)
        file-a  (uuid/next)
        file-b  (uuid/next)
        left    (await
                 (subscription-messages
                  team-id
                  (^:async fn [store _]
                    (ptk/emit! store
                               (dwntf/initialize team-id file-a)
                               (dwntf/finalize file-a))
                    (await (async/settle)))))
        switch  (await
                 (subscription-messages
                  team-id
                  (^:async fn [store pointer]
                    (ptk/emit! store
                               (dwntf/initialize team-id file-a)
                               (dwntf/initialize team-id file-b))
                    (await (async/settle))
                    (pointer file-a)
                    (pointer file-b)
                    (await (async/settle)))))]
    (t/is (= [{:type :unsubscribe-file :file-id file-a}]
             (filterv #(= :unsubscribe-file (:type %)) (:sent left))))
    (t/is (= [{:type :unsubscribe-file :file-id file-a}]
             (filterv #(= :unsubscribe-file (:type %)) (:sent switch))))
    (t/is (= 1 (:handled switch)) "only the new file's message is handled")))

(def ^:private editor-flags
  {:is-owner true :is-admin true :can-edit true})

(def ^:private read-only-owner-flags
  {:is-owner true :is-admin false :can-edit false})

(defn- ^:async refreshed-events
  "Every event a reconnect's permissions refresh emits on `state`, when
  the backend answers that `team-id` now has `permissions`."
  [state team-id permissions]
  (let [fetched (atom [])
        events  (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd params]
                                   (t/is (= :get-team cmd))
                                   (t/is (= {:id team-id} params))
                                   (rx/of {:id team-id :permissions permissions})))}
             (await (async/observe (ptk/watch (dwntf/refresh-team-permissions team-id) state (rx/empty))
                                   :on-next #(swap! fetched conj %)))))
    (t/is (= [::dwntf/apply-fetched-team-permissions] (mapv ptk/type @fetched)))
    (await (async/observe (ptk/watch (first @fetched) state (rx/empty))
                          :on-next #(swap! events conj %)))
    @events))

(defn- options-mode
  [events]
  (some #(when (= ::dwly/set-options-mode (ptk/type %))
           (get-in (ptk/update % {}) [:workspace-global :options-mode]))
        events))

;; Scenario: the open file's team made the user a read-only owner while
;; the socket was down, so the push was lost. Proves: the refresh after the
;; reconnect switches the open file to view and comment without a reload.
(t/deftest ^:async a-reconnect-applies-a-missed-downgrade
  (let [team-id (uuid/next)
        events  (await (refreshed-events {:current-team-id team-id
                                          :permissions editor-flags}
                                         team-id
                                         read-only-owner-flags))]
    (t/is (some #(= ::dc/change-team-permissions (ptk/type %)) events))
    (t/is (= :inspect (options-mode events)))
    (t/is (some #(= ::modal/hide-modal (ptk/type %)) events)
          "an open edition dialog closes")))

;; Scenario: editing came back while the socket was down. Proves: the
;; refresh after the reconnect switches the open file back to edition.
(t/deftest ^:async a-reconnect-applies-a-missed-upgrade
  (let [team-id (uuid/next)
        events  (await (refreshed-events {:current-team-id team-id
                                          :permissions read-only-owner-flags}
                                         team-id
                                         editor-flags))]
    (t/is (some #(= ::dc/change-team-permissions (ptk/type %)) events))
    (t/is (= :design (options-mode events)))))

(t/deftest ^:async a-reconnect-with-unchanged-permissions-does-nothing
  (let [team-id (uuid/next)
        events  (await (refreshed-events {:current-team-id team-id
                                          :permissions editor-flags}
                                         team-id
                                         editor-flags))]
    (t/is (empty? events))))

(def ^:private own-session (uuid/next))
(def ^:private other-session (uuid/next))

(defn- catch-up
  "Events `fetch-missed-changes` emits for a file at revn 3, given the
  backend's answer."
  [answer]
  (let [file   (-> (cthf/sample-file :file1 :page-label :page1)
                   (assoc :revn 3 :vern 0))
        store  (ths/setup-store file)
        state  (assoc @store :session-id own-session)
        events (atom [])
        calls  (atom [])]
    (with-redefs [rp/cmd! (mock/stub (fn [cmd params]
                                       (swap! calls conj [cmd params])
                                       (rx/of answer)))]
      (->> (ptk/watch (#'dwntf/fetch-missed-changes (:id file)) state (rx/empty))
           (rx/subs! #(swap! events conj %))))
    {:events @events :calls @calls :file-id (:id file)}))

(t/deftest catch-up-applies-what-other-sessions-saved
  (let [{:keys [events calls file-id]}
        (catch-up {:revn 6 :vern 0 :complete true
                   :changes [{:revn 4 :session-id other-session :changes [{:type :del-page :id (uuid/next)}]}
                             {:revn 5 :session-id own-session :changes [{:type :del-page :id (uuid/next)}]}
                             {:revn 6 :session-id other-session :changes [{:type :del-page :id (uuid/next)}]}]})]
    (t/is (= [[:get-file-changes {:file-id file-id :since-revn 3}]] calls))
    (t/testing "the other sessions' saves, in order, as remote commits; not this session's own"
      (t/is (= [4 6] (mapv #(:file-revn (deref %)) events)))
      (t/is (every? #(= :remote (:source (deref %))) events)))))

(t/deftest catch-up-reloads-when-saves-are-missing
  (let [{:keys [events]} (catch-up {:revn 6 :vern 0 :complete false :changes []})]
    (t/is (= [:app.main.data.workspace/reload-current-file] (mapv ptk/type events)))))

(t/deftest catch-up-reloads-a-restored-file
  (let [{:keys [events]} (catch-up {:revn 6 :vern 9 :complete true :changes []})]
    (t/is (= [:app.main.data.workspace/reload-current-file] (mapv ptk/type events)))))

(defn- viewport-sends
  "Events `handle-viewport-send` emits for a state, and what it records as
  last sent."
  [state last-sent force?]
  (let [last-sent (atom last-sent)
        events    (atom [])]
    (->> (ptk/watch (#'dwntf/handle-viewport-send (uuid/next) nil last-sent force?) state (rx/empty))
         (rx/subs! #(swap! events conj %)))
    {:types (mapv ptk/type @events) :last-sent @last-sent}))

(t/deftest viewport-is-sent-when-it-changes
  (let [vbox  {:x 0 :y 0 :width 100 :height 50}
        state {:current-page-id own-session
               :profile {:theme "light"}
               :workspace-local {:zoom 2 :vbox vbox}}
        sent  {:page-id own-session :zoom 2 :vbox vbox :theme "light" :ai-follow false}]
    (t/testing "a new viewport is sent and recorded"
      (t/is (= {:types [:app.main.data.websocket/send-message] :last-sent sent}
               (viewport-sends state nil false))))
    (t/testing "the same viewport is not sent again, unless forced (a session joined)"
      (t/is (= [] (:types (viewport-sends state sent false))))
      (t/is (= [:app.main.data.websocket/send-message] (:types (viewport-sends state sent true)))))
    (t/testing "turning AI follow on is sent: the user's executor learns the tab follows (PEN-24)"
      (t/is (= [:app.main.data.websocket/send-message]
               (:types (viewport-sends (assoc state :workspace-ai-follow true) sent false)))))
    (t/testing "a session without a screen sends nothing"
      (t/is (= [] (:types (viewport-sends (update state :workspace-local dissoc :vbox) nil true)))))))

(t/deftest comment-change-replaces-the-threads-and-refetches-an-open-one
  ;; A `:comment-change` notification refreshes the threads in place: the
  ;; ones another session deleted go, with their pins, and the comments of an
  ;; open thread are fetched again.
  (let [file-id (uuid/next)
        page-id (uuid/next)
        kept    (uuid/next)
        gone    (uuid/next)
        state   {:comment-threads {kept {:id kept} gone {:id gone}}
                 :comments {kept {}}
                 :files {file-id {:data {:pages-index {page-id {:comment-thread-positions
                                                                {kept {:position {:x 0 :y 0}}
                                                                 gone {:position {:x 9 :y 9}}}}}}}}}
        events  (atom [])]
    (with-redefs [rp/cmd! (mock/stub (fn [_ _]
                                       (rx/of [{:id kept :file-id file-id :page-id page-id
                                                :position {:x 5 :y 6} :frame-id uuid/zero}])))]
      (->> (ptk/watch (dcmt/refresh-comment-threads file-id kept) state (rx/empty))
           (rx/subs! #(swap! events conj %))))
    (let [state (reduce (fn [state event]
                          (cond
                            (fn? event) (event state)
                            (ptk/update? event) (ptk/update event state)
                            :else state))
                        state @events)]
      (t/is (= #{kept} (set (keys (:comment-threads state)))))
      (t/is (= {kept {:position {:x 5 :y 6} :frame-id uuid/zero}}
               (get-in state [:files file-id :data :pages-index page-id :comment-thread-positions])))
      (t/is (some #(= ::dcmt/retrieve-comments (ptk/type %)) (remove fn? @events))))))

(t/deftest presence-keeps-the-ai-mark-of-a-session
  (let [profile-id (uuid/next)
        joined     (fn [message]
                     (-> (ptk/update (dwntf/handle-presence (merge {:type :join-file
                                                                    :profile-id profile-id}
                                                                   message))
                                     {})
                         :workspace-presence))]
    (t/testing "the server-side MCP executor shows as AI (D3)"
      (t/is (true? (get-in (joined {:session-id other-session :ai true}) [other-session :ai]))))
    (t/testing "a browser session does not"
      (t/is (not (contains? (get (joined {:session-id other-session}) other-session) :ai))))))
