(ns reagenttest.testreagent
  (:require [clojure.string :as string]
            [clojure.test :as t :refer-macros [is deftest testing]]
            [goog.object :as gobj]
            [goog.string :as gstr]
            [promesa.core :as p]
            [react :as react]
            [reagent.core :as r]
            [reagent.debug :as debug :refer [dev?]]
            [reagent.dom.client :as rdomc]
            [reagent.dom.server :as server]
            [reagent.impl.component :as comp]
            [reagent.impl.template :as tmpl]
            [reagent.ratom :as rv :refer [reaction]]
            [reagenttest.utils :as u :refer [as-string]]))

(t/use-fixtures :once
  {:before (fn []
             (set! rv/debug true))
   :after  (fn []
             (set! rv/debug false))})

(u/deftest ^:dom really-simple-test
  (let [ran (atom 0)
        really-simple (fn []
                        (swap! ran inc)
                        [:div "div in really-simple"])]
    (u/async
      (u/with-render [div [really-simple nil nil]]
        (is (= 1 @ran))
        (is (= "div in really-simple" (.-innerText div)))))))

(u/deftest ^:dom test-simple-callback
  (let [ran (atom 0)
        comp (r/create-class
              {:component-did-mount #(swap! ran inc)
               :render
               (fn [this]
                 (let [props (r/props this)]
                   (is (map? props))
                   (is (= props ((r/argv this) 1)))
                   (is (= 1 (first (r/children this))))
                   (is (= 1 (count (r/children this))))
                   (swap! ran inc)
                   [:div (str "hi " (:foo props) ".")]))})]
    (u/async
      (u/with-render [div [comp {:foo "you"} 1]]
        (is (= "hi you." (.-innerText div)))
        ;; 1 from render, 1 from component did mount
        (is (= 2 @ran))))))

(u/deftest ^:dom test-state-change
  (let [ran (atom 0)
        self (r/atom nil)
        comp (r/create-class
              {:get-initial-state (fn [] {:foo "initial"})
               :reagent-render
               (fn []
                 (let [this (r/current-component)]
                   (reset! self this)
                   (swap! ran inc)
                   [:div (str "hi " (:foo (r/state this)))]))})]
    (u/async
      (u/with-render [div [comp]]
        (swap! ran inc)
        (is (= "hi initial" (.-innerText div)))

        (u/act (r/replace-state @self {:foo "there"}))

        (is (= "hi there" (.-innerText div)))

        (u/act (r/set-state @self {:foo "you"}))
        (is (= "hi you" (.-innerText div))))
      (is (= 4 @ran)))))

(u/deftest ^:dom test-ratom-change
  (let [compiler u/*test-compiler*
        ran (atom 0)
        runs (rv/running)
        val (r/atom 0)
        secval (r/atom 0)
        reaction-ran (atom 0)
        v1 (reaction (swap! reaction-ran inc) @val)
        comp (fn []
               (swap! ran inc)
               [:div (str "val " @v1 " " @val " " @secval)])]
    (u/async
      (u/with-render [div [comp]]
        {:compiler compiler}

        (is (not= runs (rv/running)))
        (is (= "val 0 0 0" (.-innerText div)))
        (is (= 1 @ran))

        (u/act
          (reset! secval 1)
          (reset! secval 0)
          (reset! val 1)
          (reset! val 2)
          (reset! val 1))

        (is (= "val 1 1 0" (.-innerText div)))
        (is (= 2 @ran) "ran once more")
        (is (= 2 @reaction-ran))

        ;; should not be rendered
        (u/act (reset! val 1))
        (is (= 2 @reaction-ran))
        (is (= 2 @reaction-ran))
        (is (= "val 1 1 0" (.-innerText div)))
        (is (= 2 @ran) "did not run"))

      (is (= runs (rv/running)))
      (is (= 2 @ran)))))

(u/deftest ^:dom batched-update-test []
  (let [ran (atom 0)
        v1 (r/atom 0)
        v2 (r/atom 0)
        c2 (fn [{val :val}]
             (swap! ran inc)
             (is (= val @v1))
             [:div @v2])
        c1 (fn []
             (swap! ran inc)
             [:div @v1
              [c2 {:val @v1}]])]
    (u/async
      (u/with-render [div [c1]]
        (is (= 2 @ran))
        (u/act (swap! v2 inc))
        (is (= 3 @ran))
        (u/act (swap! v1 inc))
        (is (= 5 @ran))
        ;; TODO: Failing on optimized build
        ; (swap! v2 inc)
        ; (swap! v1 inc)
        ; (r/flush)
        ; (is (= 7 @ran))
        ; (swap! v1 inc)
        ; (swap! v1 inc)
        ; (swap! v2 inc)
        ; (r/flush)
        ; (is (= 9 @ran))
        ))))

(u/deftest ^:dom init-state-test
  (let [ran (atom 0)
        really-simple (fn []
                        (let [this (r/current-component)]
                          (swap! ran inc)
                          (r/set-state this {:foo "foobar"})
                          (fn []
                            [:div (str "this is "
                                       (:foo (r/state this)))])))]
    (u/async
      (u/with-render [div [really-simple nil nil]]
        (swap! ran inc)
        (is (= "this is foobar" (.-innerText div))))
      (is (= 2 @ran)))))

(u/deftest ^:dom should-update-test
  (let [parent-ran (atom 0)
        child-ran (atom 0)
        child-props (r/atom nil)
        f (fn [])
        f1 (fn [])
        child (fn [p]
                (swap! child-ran inc)
                [:div (:val p)])
        parent (fn []
                 (swap! parent-ran inc)
                 [:div "child-foo" [child @child-props]])]
    (u/async
      (u/with-render [div [parent nil nil]]
        (is (= 1 @child-ran))
        (is (= "child-foo" (.-innerText div)))

        (u/act (reset! child-props {:style {:display :none}}))
        (is (= 2 @child-ran))

        (u/act (reset! child-props {:style {:display :none}}))
        (is (= 2 @child-ran) "keyw is equal")

        (u/act (reset! child-props {:class :foo})) (r/flush)
        (is (= 3 @child-ran))

        (u/act (reset! child-props {:class :foo})) (r/flush)
        (is (= 3 @child-ran))

        (u/act (reset! child-props {:class 'foo}))
        (is (= 4 @child-ran) "symbols are different from keyw")

        (u/act (reset! child-props {:class 'foo}))
        (is (= 4 @child-ran) "symbols are equal")

        (u/act (reset! child-props {:style {:color 'red}}))
        (is (= 5 @child-ran))

        (u/act (reset! child-props {:on-change (r/partial f)}))
        (is (= 6 @child-ran))

        (u/act (reset! child-props {:on-change (r/partial f)}))
        (is (= 6 @child-ran))

        (u/act (reset! child-props {:on-change (r/partial f1)}))
        (is (= 7 @child-ran))))))

(u/deftest to-string-test []
  (let [comp (fn [props]
               [:div (str "i am " (:foo props))])]
    (is (= "<div>i am foobar</div>" (as-string [comp {:foo "foobar"}])))))

(u/deftest data-aria-test []
  (is (= "<div data-foo=\"x\"></div>"
         (as-string [:div {:data-foo "x"}])))
  (is (= "<div aria-labelledby=\"x\"></div>"
         (as-string [:div {:aria-labelledby "x"}])))
  ;; Skip test: produces warning in new React
  ;; (is (not (re-find #"enctype"
  ;;                   (as-string [:div {"enc-type" "x"}])))
  ;;     "Strings are passed through to React.")
  ;; FIXME: For some reason UMD module returns everything in
  ;; lowercase, and CommonJS with upper T
  (is (re-find #"enc[tT]ype"
               (as-string [:div {"encType" "x"}]))
      "Strings are passed through to React, and have to be camelcase.")
  (is (re-find #"enc[tT]ype"
               (as-string [:div {:enc-type "x"}]))
      "Strings are passed through to React, and have to be camelcase."))

(u/deftest dynamic-id-class []
  (is (re-find #"id=.foo"
               (as-string [:div#foo {:class "bar"}])))
  (is (= "<div class=\"foo bar\"></div>"
         (as-string [:div.foo {:class "bar"}])))
  (is (= "<div class=\"foo bar\"></div>"
         (as-string [:div.foo.bar])))
  (is (= "<div class=\"foo bar\"></div>"
         (as-string [:div.foo {:className "bar"}])))
  (is (= "<div class=\"foo bar\"></div>"
         (as-string [:div {:className "foo bar"}])))
  (is (re-find #"id=.foo"
               (as-string [:div#foo.foo.bar])))
  (is (re-find #"class=.xxx bar"
               (as-string [:div#foo.xxx.bar])))
  (is (re-find #"id=.foo"
               (as-string [:div.bar {:id "foo"}])))
  (is (re-find #"id=.foo"
               (as-string [:div.bar.xxx {:id "foo"}])))
  (is (= "<div id=\"foo\"></div>"
         (as-string [:div#bar {:id "foo"}]))
      "Dynamic id overwrites static"))

(defmulti my-div :type)
(defmethod my-div :fooish [child] [:div.foo (:content child)])
(defmethod my-div :barish [child] [:div.bar (:content child)])

(u/deftest ifn-component []
  (let [comp {:foo [:div "foodiv"]
              :bar [:div "bardiv"]}]
    (is (= "<div><div>foodiv</div></div>"
           (as-string [:div [comp :foo]])))
    (is (= "<div><div>bardiv</div></div>"
           (as-string [:div [comp :bar]])))
    (is (= "<div class=\"foo\">inner</div>"
           (as-string [my-div {:type :fooish :content "inner"}])))))

(u/deftest component-argument-counts []
  ;; Calls with up to 6 arguments are unrolled, more go through .apply
  (let [variadic (fn [& args]
                   [:div (string/join "," args)])
        fixed {0 (fn [] [:div ""])
               1 (fn [a] [:div (str a)])
               2 (fn [a b] [:div (str a "," b)])
               5 (fn [a b c d e] [:div (string/join "," [a b c d e])])
               6 (fn [a b c d e f] [:div (string/join "," [a b c d e f])])
               7 (fn [a b c d e f g] [:div (string/join "," [a b c d e f g])])
               8 (fn [a b c d e f g h] [:div (string/join "," [a b c d e f g h])])}
        form-2 (fn [& _]
                 (fn [& args]
                   [:div (string/join "," args)]))]
    (doseq [n (range 9)
            :let [args (range n)
                  expected (str "<div>" (string/join "," args) "</div>")]]
      (testing (str n " arguments")
        (is (= expected (as-string (into [variadic] args))))
        (when-some [f (fixed n)]
          (is (= expected (as-string (into [f] args))))
          ;; Function component: arguments start from index 2 of argv
          (is (= expected (as-string (into [:f> f] args)))))
        (is (= expected (as-string (into [form-2] args))))))))

(u/deftest same-fn-as-component-and-f>
  ;; https://github.com/reagent-project/reagent/issues/718
  ;; With the class compiler, [f] and [:f> f] need separate cached
  ;; components: a class for [f], a function component for [:f> f].
  (let [make-f (fn []
                 ;; Uses a hook only when asked, so that it also works as a
                 ;; class component.
                 (fn [hook? a b]
                   (let [v (if hook?
                             (first (react/useState "h"))
                             "-")]
                     [:div (str a "," b "," v)])))]
    (testing "[f] first, then [:f> f]"
      (let [f (make-f)]
        (is (= "<div>0,1,-</div>" (as-string [f false 0 1])))
        (is (= "<div>0,1,h</div>" (as-string [:f> f true 0 1])))
        (is (= "<div>0,1,-</div>" (as-string [f false 0 1])))))
    (testing "[:f> f] first, then [f]"
      (let [f (make-f)]
        (is (= "<div>0,1,h</div>" (as-string [:f> f true 0 1])))
        (is (= "<div>0,1,-</div>" (as-string [f false 0 1])))
        (is (= "<div>0,1,h</div>" (as-string [:f> f true 0 1])))))))

(u/deftest ^:dom render-this-is-current-component
  (let [this-ok (atom nil)
        comp (fn [a b c d e f g]
               (this-as this
                 (reset! this-ok (= this (r/current-component))))
               [:div a b c d e f g])]
    (u/async
      (u/with-render [div [comp 1 2 3 4 5 6 7]]
        (is (= "1234567" (.-textContent div)))
        (is (true? @this-ok))))))

(u/deftest symbol-string-tag []
  (is (= "<div>foobar</div>" (as-string ['div "foobar"])))
  (is (= "<div>foobar</div>" (as-string ["div" "foobar"])))
  (is (= "<div id=\"foo\">x</div>" (as-string ['div#foo "x"])))
  (is (= "<div id=\"foo\">x</div>" (as-string ["div#foo" "x"])))
  (is (= "<div class=\"foo bar\"></div>" (as-string ['div.foo {:class "bar"}])))
  (is (= "<div class=\"foo bar\"></div>" (as-string ["div.foo.bar"])))
  (is (re-find #"id=.foo"
               (as-string ['div#foo.foo.bar]))))

(deftest partial-test []
  (let [p1 (r/partial vector 1 2)]
    (is (= [1 2 3] (p1 3)))
    (is (= p1 (r/partial vector 1 2)))
    (is (ifn? p1))
    (is (= (r/partial vector 1 2) p1))
    (is (not= p1 (r/partial vector 1 3)))
    (is (= (hash p1) (hash (r/partial vector 1 2))))))

(u/deftest test-null-component
  (let [null-comp (fn [do-show]
                    (when do-show
                      [:div "div in test-null-component"]))]
    (is (= ""
           (as-string [null-comp false])))
    (is (= "<div>div in test-null-component</div>"
           (as-string [null-comp true])))))

(u/deftest test-string
  (is (= "<div>foo</div>"
         (server/render-to-string [:div "foo"] u/*test-compiler*)))

  (is (= "<div><p>foo</p></div>"
         (server/render-to-string [:div [:p "foo"]] u/*test-compiler*))))

(u/deftest test-static-markup
  (is (= "<div>foo</div>"
         (as-string [:div "foo"])))
  (is (= "<div class=\"bar\"><p>foo</p></div>"
         (as-string [:div.bar [:p "foo"]])))
  (is (= "<div class=\"bar\"><p>foobar</p></div>"
         (as-string [:div.bar {:dangerously-set-inner-HTML
                               (r/unsafe-html "<p>foobar</p>")}]))))

(u/deftest ^:dom test-return-class
  (let [ran (atom 0)
        top-ran (atom 0)
        comp (fn []
               (swap! top-ran inc)
               (r/create-class
                {:component-did-mount #(swap! ran inc)
                 :render
                 (fn [this]
                   (let [props (r/props this)]
                     (is (map? props))
                     (is (= props ((r/argv this) 1)))
                     (is (= 1 (first (r/children this))))
                     (is (= 1 (count (r/children this))))
                     (swap! ran inc)
                     [:div (str "hi " (:foo props) ".")]))}))
        prop (r/atom {:foo "you"})
        parent (fn [] [comp @prop 1])]
    (u/async
      (u/with-render [div [parent]]
        (is (= "hi you." (.-innerText div)))
        (is (= 1 @top-ran))
        (is (= 2 @ran))

        (u/act (swap! prop assoc :foo "me"))
        (is (= "hi me." (.-innerText div)))
        (is (= 1 @top-ran))
        (is (= 3 @ran))))))

(u/deftest ^:dom test-return-class-fn
  (let [ran (atom 0)
        top-ran (atom 0)
        comp (fn []
               (swap! top-ran inc)
               (r/create-class
                {:component-did-mount #(swap! ran inc)
                 :reagent-render
                 (fn [p a]
                   (is (= 1 a))
                   (swap! ran inc)
                   [:div (str "hi " (:foo p) ".")])}))
        prop (r/atom {:foo "you"})
        parent (fn [] [comp @prop 1])]
    (u/async
      (u/with-render [div [parent]]
        (is (= "hi you." (.-innerText div)))
        (is (= 1 @top-ran))
        (is (= 2 @ran))

        (u/act (swap! prop assoc :foo "me"))
        (is (= "hi me." (.-innerText div)))
        (is (= 1 @top-ran))
        (is (= 3 @ran))))))

(deftest form-2-render-to-string
  ;; https://github.com/reagent-project/reagent/issues/581
  (let [comp (fn []
               (r/create-class {:reagent-render (fn [] [:span "x"])}))
        form-2 (fn [a]
                 (fn [a]
                   [:span a]))]
    (testing "class compiler"
      (is (= "<span>x</span>" (server/render-to-string [comp])))
      (is (= "<span>y</span>" (server/render-to-string [form-2 "y"]))))
    (testing "function components compiler"
      (is (= "<span>x</span>" (server/render-to-string [comp] u/fn-compiler)))
      (is (= "<span>y</span>" (server/render-to-string [form-2 "y"] u/fn-compiler))))
    (testing "function components compiler as default compiler"
      (let [prev tmpl/*current-default-compiler*]
        (try
          (r/set-default-compiler! u/fn-compiler)
          (is (= "<span>x</span>" (server/render-to-string [comp])))
          (finally
            (r/set-default-compiler! prev)))))))

(u/deftest test-create-element
  (let [ae r/as-element
        ce r/create-element
        rstr #(as-string %)]
    (is (= (rstr (ce "div"))
           (rstr (ae [:div]))))
    (is (= (rstr (ce "div" nil))
           (rstr (ae [:div]))))
    (is (= (rstr (ce "div" nil "foo"))
           (rstr (ae [:div "foo"]))))
    (is (= (rstr (ce "div" nil "foo" "bar"))
           (rstr (ae [:div "foo" "bar"]))))
    (is (= (rstr (ce "div" nil "foo" "bar" "foobar"))
           (rstr (ae [:div "foo" "bar" "foobar"]))))

    (is (= (rstr (ce "div" #js{:className "foo"} "bar"))
           (rstr (ae [:div.foo "bar"]))))

    (is (= (rstr (ce "div" nil (ce "div" nil "foo")))
           (rstr (ae [:div [:div "foo"]]))))
    (is (= (rstr (ce "div" nil (ae [:div "foo"])))
           (rstr (ae [:div [:div "foo"]]))))
    (is (= (rstr (ae [:div (ce "div" nil "foo")]))
           (rstr (ae [:div [:div "foo"]]))))))

(def ndiv (let [cmp (fn [])]
            (gobj/extend
             (.-prototype cmp)
              (.-prototype react/Component)
              #js {:render (fn []
                             (this-as
                              this
                               (r/create-element
                                "div" #js {:className (.. this -props -className)}
                                (.. this -props -children))))})
            (gobj/extend cmp react/Component)
            cmp))

(u/deftest test-adapt-class
  (let [d1 (r/adapt-react-class ndiv)
        d2 (r/adapt-react-class "div")
        rstr #(as-string %)]
    (is (= (rstr [:div])
           (rstr [d1])))
    (is (= (rstr [:div "a"])
           (rstr [d1 "a"])))
    (is (= (rstr [:div "a" "b"])
           (rstr [d1 "a" "b"])))
    (is (= (rstr [:div.foo "a"])
           (rstr [d1 {:class "foo"} "a"])))
    (is (= (rstr [:div "a" "b" [:div "c"]])
           (rstr [d1 "a" "b" [:div "c"]])))

    (is (= (rstr [:div])
           (rstr [d2])))
    (is (= (rstr [:div "a"])
           (rstr [d2 "a"])))
    (is (= (rstr [:div "a" "b"])
           (rstr [d2 "a" "b"])))
    (is (= (rstr [:div.foo "a"])
           (rstr [d2 {:class "foo"} "a"])))
    (is (= (rstr [:div "a" "b" [:div "c"]])
           (rstr [d2 "a" "b" [:div "c"]])))))

(u/deftest test-adapt-class-2
  (let [d1 ndiv
        d2 "div"
        rstr #(as-string %)]
    (is (= (rstr [:div])
           (rstr [:> d1])))
    (is (= (rstr [:div "a"])
           (rstr [:> d1 "a"])))
    (is (= (rstr [:div "a" "b"])
           (rstr [:> d1 "a" "b"])))
    (is (= (rstr [:div.foo "a"])
           (rstr [:> d1 {:class "foo"} "a"])))
    (is (= (rstr [:div "a" "b" [:div "c"]])
           (rstr [:> d1 "a" "b" [:div "c"]])))

    (is (= (rstr [:div])
           (rstr [:> d2])))
    (is (= (rstr [:div "a"])
           (rstr [:> d2 "a"])))
    (is (= (rstr [:div "a" "b"])
           (rstr [:> d2 "a" "b"])))
    (is (= (rstr [:div.foo "a"])
           (rstr [:> d2 {:class "foo"} "a"])))
    (is (= (rstr [:div "a" "b" [:div "c"]])
           (rstr [:> d2 "a" "b" [:div "c"]])))))

(deftest ^:dom create-element-shortcut-test
  (let [p (atom nil)
        comp (fn [props]
               (reset! p props)
               (r/as-element [:div "a" (.-children props)]))]
    (u/async
      (u/with-render [div [:r> comp #js {:foo {:bar "x"}}
                           [:p "bar"]]]
        (is (= {:bar "x"}
               (gobj/get @p "foo")))
        (is (= "<div>a<p>bar</p></div>" (.-innerHTML div)))))))

(deftest ^:dom shortcut-key-warning
  ;; TODO: Test create-element with key prop

  (u/async
    (u/with-render [div [:div
                         (list
                          [:> "div" {:key 1} "a"]
                          [:> "div" {:key 2} "b"])]]
      {:capture-errors true}
      (is (empty? (:warn @reagent.debug/warnings))))

    (u/with-render [div [:div
                         (list
                          [:r> "div" #js {:key 1} "a"]
                          [:r> "div" #js {:key 2} "b"])]]
      {:capture-errors true}
      (is (empty? (:warn @reagent.debug/warnings))))

    (let [f (fn [props c]
              [:div props c])]
      (u/with-render [div [:div
                           (list
                            [:f> f {:key 1} "a"]
                            [:f> f {:key 2} "b"])]]
        {:capture-errors true}
        (is (empty? (:warn @reagent.debug/warnings)))))))

(u/deftest test-reactize-component
  (let [ae r/as-element
        ce r/create-element
        rstr #(as-string %)
        a (atom nil)
        c1r (fn reactize [p & args]
              (reset! a args)
              [:p "p:" (:a p) (:children p)])
        c1 (r/reactify-component c1r u/*test-compiler*)]
    (is (= (rstr (ce c1 #js{:a "a"}))
           (rstr [:p "p:a"])))
    (is (= nil @a))
    (is (= (rstr (ce c1 #js{:a nil}))
           (rstr [:p "p:"])))
    (is (= (rstr (ce c1 nil))
           (rstr [:p "p:"])))

    (is (= (rstr (ce c1 #js{:a "a"}
                     (ae [:b "b"])))
           (rstr [:p "p:a" [:b "b"]])))
    (is (= nil @a))
    (is (= (rstr (ce c1 #js{:a "a"}
                     (ae [:b "b"])
                     (ae [:i "i"])))
           (rstr [:p "p:a" [:b "b"] [:i "i"]])))
    (is (= nil @a))))

(u/deftest ^:dom test-keys
  (u/async
    (let [c (fn key-tester []
              [:div
               (for [i (range 3)]
                 ^{:key i} [:p i])
               (for [i (range 3)]
                 [:p {:key i} i])])]
      (u/with-render [_div [c]]
        {:capture-errors true}
        (is (empty? (:warn @reagent.debug/warnings)))))

    (testing "Check warning text can be produced even if hiccup contains function literals"
      (let [c (fn key-tester []
                [:div
                 (for [i (range 3)]
                   ^{:key nil}
                   [:button {:on-click #(js/console.log %)}])])]
        (u/with-render [_div [c]]
          {:capture-errors true}
          (when (dev?)
            (is (re-find #"Warning: Every element in a seq should have a unique :key: \(\[:button \{:on-click #object\[Function\]\}\] \[:button \{:on-click #object\[Function\]\}\] \[:button \{:on-click #object\[Function\]\}\]\)\n \(in reagenttest.testreagent.key_tester\)"
                         (first (:warn @reagent.debug/warnings))))))))))

(u/deftest test-extended-syntax
  (is (= "<p><b>foo</b></p>"
         (as-string [:p>b "foo"])))
  (is (= (as-string [:p.foo [:b "x"]])
         (as-string [:p.foo>b "x"])))
  (is (= (as-string [:div.foo [:p.bar.foo [:b.foobar "xy"]]])
         (as-string [:div.foo>p.bar.foo>b.foobar "xy"])))
  (is (= (as-string [:div.foo [:p.bar.foo [:b.foobar "xy"]]])
         (as-string [:div.foo>p.bar.foo>b.foobar {} "xy"])))
  (is (= (as-string [:div [:p.bar.foo [:a.foobar {:href "href"} "xy"]]])
         (as-string [:div>p.bar.foo>a.foobar {:href "href"} "xy"]))))

(deftest ^:dom extended-syntax-metadata
  (let [comp (fn []
               [:div
                (for [k [1 2]]
                  ^{:key k} [:div>div "a"])])]
    (u/async
      (u/with-render [div [comp]]
        ;; Just make sure this doesn't print a debug message
        ))))

(u/deftest test-class-from-collection
  (is (= (as-string [:p {:class "a b c d"}])
         (as-string [:p {:class ["a" "b" "c" "d"]}])))
  (is (= (as-string [:p {:class "a b c"}])
         (as-string [:p {:class ["a" nil "b" false "c" nil]}])))
  (is (= (as-string [:p {:class "a b c"}])
         (as-string [:p {:class '("a" "b" "c")}])))
  (is (= (as-string [:p {:class "a b c"}])
         (as-string [:p {:class #{"a" "b" "c"}}]))))

(u/deftest class-different-types
  (testing "named values are supported"
    (is (= (as-string [:p {:class "a"}])
           (as-string [:p {:class :a}])))
    (is (= (as-string [:p {:class "a b"}])
           (as-string [:p.a {:class :b}])))
    (is (= (as-string [:p {:class "a b"}])
           (as-string [:p.a {:class 'b}])))
    (is (= (as-string [:p {:class "a b"}])
           (as-string [:p {:class [:a :b]}])))
    (is (= (as-string [:p {:class "a b"}])
           (as-string [:p {:class ['a :b]}]))))

  (testing "non-named values like numbers"
    (is (= (as-string [:p {:class "1 b"}])
           (as-string [:p {:class [1 :b]}]))))

  (testing "falsey values are filtered from collections"
    (is (= (as-string [:p {:class "a b"}])
           (as-string [:p {:class [:a :b false nil]}]))))

  (testing "nested collections are flattened"
    (is (= (as-string [:p {:class "a b c"}])
           (as-string [:p {:class [:a [nil "b" [:c]]]}])))
    (is (= (as-string [:p {:class "x a b"}])
           (as-string [:p.x {:class [[:a] '("b")]}])))))

(defn class-parent [{:keys [class]}]
  ;; No class-names call, :class on HTML elements is normalized
  [:span {:class [:child class]}])

(defn class-grandparent [{:keys [class]}]
  [class-parent {:class [:parent class]}])

(u/deftest class-passed-down-components
  ;; https://github.com/reagent-project/reagent/issues/601
  ;; The span gets a nested collection: [:child [:parent :grandparent]]
  (is (= "<span class=\"child parent grandparent\"></span>"
         (as-string [class-grandparent {:class :grandparent}])))
  (is (= "<span class=\"child parent grandparent x\"></span>"
         (as-string [class-grandparent {:class [:grandparent :x]}]))))

;; Class component only
(deftest ^:dom test-force-update
  (let [renders (atom {:c1 0
                       :c2 0})
        comps (atom {})
        c1 (fn []
             (swap! comps assoc :c1 (r/current-component))
             [:p "" (swap! renders update-in [:c1] inc)])
        c2 (fn []
             (swap! comps assoc :c2 (r/current-component))
             [:div "" (swap! renders update-in [:c2] inc)
              [c1]])
        state (r/atom 0)
        spy (r/atom 0)
        t (fn [] @state)
        t1 (fn [] @(r/track t))
        c3 (fn []
             (swap! comps assoc :c3 (r/current-component))
             [:div "" (reset! spy @(r/track t1))])]
    (u/async
      (u/with-render [div [c2]]
        (is (= {:c1 1 :c2 1} @renders))

        (u/act (r/force-update (:c2 @comps)))
        (testing "shallow parent force-update only renders the parent"
          (is (= {:c1 1 :c2 2} @renders)))

        (u/act (r/force-update (:c1 @comps)))
        (testing "shallow children force-update only renders the children"
          (is (= {:c1 2 :c2 2} @renders))))

      (u/with-render [div [c3]]
        (is (= 0 @spy))
        ;; swap! without act doesn't instantly trigger render.
        (swap! state inc)
        (is (= 0 @spy))
        (u/act (r/force-update (:c3 @comps)))
        (is (= 1 @spy))))))

;; A Track isn't watchable, track! is the way to watch one (#510). The
;; track! result shares the cached reaction with equal tracks in components.
(u/deftest ^:dom test-watch-track!-shared-with-components
  (let [runs (rv/running)
        state (r/atom 1)
        calls (atom 0)
        doubled (fn []
                  (swap! calls inc)
                  (* 2 @state))
        seen (atom [])
        watched (r/track! doubled)
        _ (add-watch watched ::log (fn [_ _ old new]
                                     (swap! seen conj [old new])))
        c (fn []
            [:div (str "value " @(r/track doubled))])]
    (is (= 1 @calls))
    (u/async
      (u/with-render [div [c]]
        (is (= "value 2" (.-innerText div)))
        (is (= 1 @calls) "component uses the reaction created by track!")

        (u/act (reset! state 2))
        (is (= "value 4" (.-innerText div)))
        (is (= 2 @calls) "one run for both the component and track!")
        ;; No [nil 2]: track! computed 2 before the watch was added, and
        ;; watches are only called for later changes, as with Clojure atoms.
        (is (= [[2 4]] @seen)))

      (testing "track! keeps running after the component is unmounted"
        (reset! state 3)
        (r/flush)
        (is (= 3 @calls))
        (is (= [[2 4] [4 6]] @seen)))

      (testing "dispose! stops it"
        (remove-watch watched ::log)
        (r/dispose! watched)
        (reset! state 4)
        (r/flush)
        (is (= 3 @calls))
        (is (= runs (rv/running)))))))

;; Class component only
(deftest ^:dom test-component-path
  (let [a (atom nil)
        tc (r/create-class {:display-name "atestcomponent"
                            :render (fn []
                                      (let [c (r/current-component)]
                                        (reset! a (comp/component-name c))
                                        [:div]))})]
    (u/async
      (u/with-render [div [tc]]
        (is (seq @a))
        (is (re-find #"atestcomponent" @a) "component-path should work")))))

(u/deftest test-sorted-map-key
  (let [c1 (fn [map]
             [:div (map 1)])
        c2 (fn []
             [c1 (sorted-map 1 "foo" 2 "bar")])]
    (is (= "<div>foo</div>"
           (as-string [c2])))))

(u/deftest ^:dom basic-with-let
  (let [compiler u/*test-compiler*
        n1 (atom 0)
        n2 (atom 0)
        n3 (atom 0)
        val (r/atom 0)
        c (fn []
            (r/with-let [v (swap! n1 inc)]
              (swap! n2 inc)
              [:div @val]
              (finally
                (swap! n3 inc))))]
    (u/async
      (u/with-render [div [c]]
        (is (= [1 1 0] [@n1 @n2 @n3]))
        (u/act (swap! val inc))
        (is (= [1 2 0] [@n1 @n2 @n3])))
      (is (= [1 2 1] [@n1 @n2 @n3])))))

(u/deftest ^:dom with-let-destroy-only
  (let [compiler u/*test-compiler*
        n1 (atom 0)
        n2 (atom 0)
        c (fn []
            (r/with-let []
              (swap! n1 inc)
              [:div]
              (finally
                (swap! n2 inc))))]
    (u/async
      (u/with-render [_div [c]]
        (is (= [1 0] [@n1 @n2])))
      (is (= [1 1] [@n1 @n2])))))

(u/deftest ^:dom with-let-arg
  (let [a (atom 0)
        s (r/atom "foo")
        f (fn [x]
            (r/with-let []
              (reset! a x)
              [:div x]))
        c (fn []
            (r/with-let []
              [f @s]))]
    (u/async
      (u/with-render [div [c]]
        (is (= "foo" @a))
        (u/act (reset! s "bar"))
        (is (= "bar" @a))))))

(u/deftest with-let-non-reactive
  (let [n1 (atom 0)
        n2 (atom 0)
        n3 (atom 0)
        c (fn []
            (r/with-let [a (swap! n1 inc)]
              (swap! n2 inc)
              [:div a]
              (finally
                (swap! n3 inc))))]
    (is (= (as-string [c])
           (as-string [:div 1])))
    (is (= [1 1 1] [@n1 @n2 @n3]))))

(u/deftest ^:dom lifecycle
  (let [n1 (atom 0)
        t (atom 0)
        res (atom {})
        add-args (fn [key args]
                   (swap! res assoc key
                          {:at (swap! n1 inc)
                           :args (vec args)}))
        render (fn [& args]
                 (this-as c (is (= c (r/current-component))))
                 (add-args :render args)
                 [:div "" (first args)])
        render2 (fn [& args]
                  (add-args :render args)
                  [:div "" (first args)])
        ls {:get-initial-state
            (fn [& args]
              (reset! t (first args))
              (add-args :initial-state args)
              {:foo "bar"})
            :UNSAFE_component-will-mount
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :will-mount args))
            :component-did-mount
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :did-mount args))
            :should-component-update
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :should-update args) true)
            :UNSAFE_component-will-receive-props
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :will-receive args))
            :UNSAFE_component-will-update
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :will-update args))
            :component-did-update
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :did-update args))
            :component-will-unmount
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :will-unmount args))}
        c1 (r/create-class
            (assoc ls :reagent-render render))
        defarg ["a" "b"]
        arg (r/atom defarg)
        comp (atom c1)
        c2 (fn []
             (apply vector @comp @arg))
        cnative (fn []
                  (into [:> @comp] @arg))
        check (fn []
                (p/do
                  (is (= {:at 1 :args [@t]}
                         (:initial-state @res)))
                  (is (= {:at 2 :args [@t]}
                         (:will-mount @res)))
                  (is (= {:at 3 :args ["a" "b"]}
                         (:render @res)))
                  (is (= {:at 4 :args [@t]}
                         (:did-mount @res)))

                  (u/act (reset! arg ["a" "c"]))

                  (is (= {:at 5 :args [@t [@comp "a" "c"]]}
                         (:will-receive @res)))
                  (is (= {:at 6 :args [@t [@comp "a" "b"] [@comp "a" "c"]]}
                         (:should-update @res)))
                  (is (= {:at 7 :args [@t [@comp "a" "c"] {:foo "bar"}]}
                         (:will-update @res)))
                  (is (= {:at 8 :args ["a" "c"]}
                         (:render @res)))
                  (is (= {:at 9 :args [@t [@comp "a" "b"] {:foo "bar"} nil]}
                         (:did-update @res)))))]
    (u/async
      (u/with-render [_div [c2]]
        {:compiler u/*test-compiler*}
        (check))
      (is (= {:at 10 :args [@t]}
             (:will-unmount @res)))

      (reset! comp (with-meta render2 ls))
      (reset! arg defarg)
      (reset! n1 0)

      (u/with-render [_div [c2]]
        (check))

      (is (= {:at 10 :args [@t]}
             (:will-unmount @res))))))

(u/deftest ^:dom lifecycle-native
  (let [n1 (atom 0)
        t (atom 0)
        res (atom {})
        oldprops (atom nil)
        newprops (atom nil)
        add-args (fn [key args]
                   (swap! res assoc key
                          {:at (swap! n1 inc)
                           :args (vec args)}))
        render (fn [& args]
                 (this-as
                  c
                   (when @newprops
                     (is (= (first args) @newprops))
                     (is (= (r/props c) @newprops)))
                   (is (= c (r/current-component)))
                   (is (= (first args) (r/props c)))
                   (add-args :render
                             {:children (r/children c)})
                   [:div "" (first args)]))
        ls {:get-initial-state
            (fn [& args]
              (reset! t (first args))
              (reset! oldprops (-> args first r/props))
              (add-args :initial-state args)
              {:foo "bar"})
            :UNSAFE_component-will-mount
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :will-mount args))
            :component-did-mount
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :did-mount args))
            :should-component-update
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :should-update args) true)
            :UNSAFE_component-will-receive-props
            (fn [& args]
              (reset! newprops (-> args second second))
              (this-as c
                (is (= c (first args)))
                (add-args :will-receive (into [(dissoc (r/props c) :children)]
                                              (:children (r/props c))))))
            :UNSAFE_component-will-update
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :will-update args))
            :component-did-update
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :did-update args))
            :component-will-unmount
            (fn [& args]
              (this-as c (is (= c (first args))))
              (add-args :will-unmount args))}
        c1 (r/create-class
            (assoc ls :reagent-render render))
        defarg [{:foo "bar"} "a" "b"]
        arg (r/atom defarg)
        comp (atom c1)
        cnative (fn []
                  (into [:> @comp] @arg))
        check (fn []
                (p/do
                  (is (= {:at 1 :args [@t]}
                         (:initial-state @res)))
                  (is (= {:at 2 :args [@t]}
                         (:will-mount @res)))
                  (is (= {:at 3 :args [[:children ["a" "b"]]]}
                         (:render @res)))
                  (is (= {:at 4 :args [@t]}
                         (:did-mount @res)))

                  (u/act (reset! arg [{:f "oo"} "a" "c"]))

                  (is (= {:at 5 :args [{:foo "bar"} "a" "b"]}
                         (:will-receive @res)))
                  (let [a (:should-update @res)
                        {at :at
                         [this oldv newv] :args} a]
                    (is (= 6 at))
                    (is (= 3 (count (:args a))))
                    (is (= (js->clj [@comp @oldprops]) (js->clj oldv)))
                    (is (= [@comp @newprops] newv)))
                  (let [a (:will-update @res)
                        {at :at
                         [this newv] :args} a]
                    (is (= 7 at))
                    (is (= [@comp @newprops] newv)))
                  (is (= {:at 8 :args [[:children ["a" "c"]]]}
                         (:render @res)))
                  (let [a (:did-update @res)
                        {at :at
                         [this oldv] :args} a]
                    (is (= 9 at))
                    (is (= [@comp @oldprops] oldv)))))]
    (u/async
      (u/with-render [_div [cnative]]
        (check))
      (is (= {:at 10 :args [@t]}
             (:will-unmount @res))))))

(defn foo []
  [:div])

(defn safe-re-find [re s]
  (if (string? s)
    (re-find re s)
    false))

(u/deftest ^:dom test-err-messages
  (when (dev?)
    (is (thrown-with-msg?
         :default #"Hiccup form should not be empty: \[]"
         (as-string [])))
    (is (thrown-with-msg?
         :default #"Invalid Hiccup tag: \[:>div \[reagenttest.testreagent.foo]]"
         (as-string [:>div [foo]])))
    (is (thrown-with-msg?
         :default #"Invalid Hiccup form: \[23]"
         (as-string [23])))
    ;; This used to be asserted by Reagent, but because it is hard to validate
    ;; components, now we just trust React will validate elements.
    ; (is (thrown-with-msg?
    ;      :default #"Expected React component in: \[:> \[:div]]"
    ;      (rstr [:> [:div]])))
    ;; This is from React.createElement
    ;; NOTE: browser-npm uses production cjs bundle for now which only shows
    ;; the minified error
    (debug/track-warnings
     (u/wrap-capture-console-error
      #(is (thrown-with-msg?
            :default #"(Element type is invalid:|Minified React error)"
            (as-string [:> [:div]])))))

    (is (thrown-with-msg?
         :default #"Invalid tag: 'p.'"
         (as-string [:p.])))

    (let [comp1 (fn comp1 [x]
                  x)
          comp2 (fn comp2 [x]
                  [comp1 x])
          comp3 (fn comp3 []
                  (r/with-let [a (r/atom "foo")]
                    [:div (for [i (range 0 1)]
                            ^{:key i} [:p @a])]))
          comp4 (fn comp4 []
                  (for [i (range 0 1)]
                    [:p "foo"]))
          nat (let [cmp (fn [])]
                (gobj/extend
                 (.-prototype cmp)
                  (.-prototype react/Component)
                  #js {:render (fn [])})
                (gobj/extend cmp react/Component)
                cmp)
          compiler u/*test-compiler*]

      (u/async
        ;; Error is orginally caused by comp1, so only that is shown in the error
        (u/with-render [div [comp2 [:div. "foo"]]]
          {:capture-errors true}
          ;; The render call itself throws the exception
          (is (safe-re-find #"Invalid tag: 'div.' \(in reagenttest.testreagent.comp1\)"
                            (first (:error @reagent.debug/warnings))))
          ;; React 19 only writes out one error, other message is warnings
          ;; React 18 has multiple errors
          (if (= 1 (count (:error @reagent.debug/warnings)))
            (is (safe-re-find #"An error occurred in the <reagenttest\.testreagent\.comp1> component\."
                              (first (:warn @reagent.debug/warnings))))
            (is (safe-re-find #"The above error occurred in the <reagenttest\.testreagent\.comp1> component[:.]"
                              (second (:error @reagent.debug/warnings)))))
          nil)

        (u/with-render [div [comp1 [:div. "foo"]]]
          {:capture-errors true}
          (is (safe-re-find #"Invalid tag: 'div.' \(in reagenttest.testreagent.comp1\)"
                            (first (:error @reagent.debug/warnings))))
          (if (= 1 (count (:error @reagent.debug/warnings)))
            (is (safe-re-find #"An error occurred in the <reagenttest\.testreagent\.comp1> component\."
                              (first (:warn @reagent.debug/warnings))))
            (is (safe-re-find #"The above error occurred in the <reagenttest\.testreagent\.comp1> component[:.]"
                              (second (:error @reagent.debug/warnings)))))
          nil)

        (let [e (debug/track-warnings #(r/as-element [nat] compiler))]
          (is (safe-re-find #"Using native React classes directly"
                            (-> e :warn first))))

        (u/with-render [div [comp3]]
          {:capture-errors true}
          (is (safe-re-find #"Reactive deref not supported"
                            (-> @reagent.debug/warnings :warn first))))

        (let [e (debug/track-warnings
                 #(r/as-element (comp4) compiler))]
          (is (safe-re-find #"Every element in a seq should have a unique :key"
                            (-> e :warn first))))))))

(u/deftest ^:dom test-error-boundary
  (let [error (atom nil)
        info (atom nil)
        ;; Seems like component-did-catch works correctly only if the
        ;; component STATE is updated? Not if error state is stored in a ratom.
        error-boundary (fn error-boundary [comp]
                         (r/create-class
                          {:constructor (fn [this _props]
                                          (let [o #js {}]
                                            ;; Use property access, same as in reagent-render so Closure optimization works for both
                                            ;; property set and access?
                                            (set! (.-didCatch o) false)
                                            (set! (.-state this) o)))
                           :component-did-catch (fn [this e i]
                                                  (reset! info i))
                           :get-derived-state-from-error (fn [e]
                                                           (reset! error e)
                                                           (let [o #js {}]
                                                             (set! (.-didCatch o) true)
                                                             o))
                           :reagent-render (fn [comp]
                                             (let [^js this (r/current-component)]
                                               (if (.-didCatch (.-state this))
                                                 [:div "Something went wrong."]
                                                 comp)))}))
        comp1 (fn comp1 []
                (throw (js/Error. "Test error")))
        comp2 (fn comp2 []
                [comp1])]
    (u/async
      (u/with-render [div [error-boundary [comp2]]]
        {:capture-errors true}
        (is (= "Test error" (.-message @error)))
        (is (re-find #"Something went wrong\." (.-innerHTML div)))
        (if (dev?)
          ;; FIXME: Firefox formats the stack traces differently, and perhaps there is a real problem that
          ;; the component function names aren't being used correctly, and all components are named "cmp"?
          (when-not (.. js/navigator -userAgent toLowerCase (includes "firefox"))
            (is (re-find #"^\n    at reagenttest.testreagent.comp1 \([^)]*\)\n    at reagenttest.testreagent.comp2 \([^)]*\)\n    at reagent[0-9]+ \([^)]*\)\n    at reagenttest.testreagent.error_boundary \([^)]*\)"
                         (.-componentStack ^js @info))))
          ;; Names are completely manged on adv compilation
          (is (re-find #"^\n    at .* \([^)]*\)\n    at .* \([^)]*\)\n    at .* \([^)]*\)\n    at .+ \([^)]*\)"
                       (.-componentStack ^js @info))))))))

(u/deftest test-empty-input
  (is (= "<div><input/></div>"
         (as-string [:div [:input]]))))

(u/deftest test-object-children
  (is (= "<p>foo bar1</p>"
         (as-string [:p 'foo " " :bar nil 1])))
  (is (= "<p>#object[reagent.ratom.RAtom {:val 1}]</p>"
         (as-string [:p (r/atom 1)]))))

(u/deftest ^:dom test-after-render
  (let [spy (atom 0)
        val (atom 0)
        exp (atom 0)
        node (atom nil)
        state (r/atom 0)
        component-instance (atom nil)
        comp (fn []
               (reset! component-instance (r/current-component))
               (let [old @spy]
                 (r/after-render
                  (fn []
                    (is (= "DIV" (.-tagName @node)))
                    (swap! spy inc)))
                 (is (= @spy old))
                 (is (= @exp @val))
                 [:div
                  {:ref #(reset! node %)}
                  @state]))]
    (u/async
      (u/with-render [div [comp]]
        (testing "after-render was already called after the initial render"
          (is (= 1 @spy)))

        (u/act (swap! state inc))
        ;; FIXME: Sometimes this case fails without this additional wait?
        (u/act :FIXME)

        (is (= 2 @spy))

        ;; Update some non reactive values
        (r/next-tick #(swap! val inc))
        (reset! exp 1)

        (u/act nil)

        (testing "After waiting for render, the next-tick update has also happened"
          (is (= 1 @val))
          (is (= 2 @spy)))

        (r/force-update @component-instance)
        ;; Have to wait for React batching to be cleared?
        (u/act nil)
        (testing "Now if we force render directly, spy is also updated from after-render callback"
          (is (= 3 @spy)))

        (r/next-tick #(reset! spy 0))
        (testing "next-tick callback isn't called right away,"
          (is (= 3 @spy)))

        (u/act nil)
        (testing "the update is run when waiting for the component to finish rendering"
          (is (= 0 @spy))))
      (is (= nil @node)))))

(u/deftest style-property-names-are-camel-cased
  (is (= "<div style=\"text-align:center\">foo</div>"
         (as-string [:div {:style {:text-align "center"}} "foo"]))))

(u/deftest custom-element-class-prop
  (is (= "<custom-element class=\"foobar\">foo</custom-element>"
         (as-string [:custom-element {:class "foobar"} "foo"])))

  (is (= "<custom-element class=\"foobar\">foo</custom-element>"
         (as-string [:custom-element.foobar "foo"]))))

(u/deftest custom-element-props
  (testing ":class is kept as class, and supports collections"
    (is (= "<custom-element class=\"a b c\"></custom-element>"
           (as-string [:custom-element.a {:class ["b" "c"]}]))))

  (testing "keyword prop names are camelCased, string keys are used as is"
    (is (= "<custom-element myAttr=\"a\" my-attr=\"b\"></custom-element>"
           (as-string [:custom-element {:my-attr "a" "my-attr" "b"}]))))

  (testing "data- and aria- props keep their dashes"
    (is (= "<custom-element data-foo-bar=\"a\" aria-label=\"b\"></custom-element>"
           (as-string [:custom-element {:data-foo-bar "a" :aria-label "b"}])))))

;; Minimal custom element with an `items` property, defined without
;; ES6 class syntax so this works with all test build setups.
(defn define-test-element! []
  (when-not (.get js/customElements "reagent-test-element")
    (let [ctor (fn ctor []
                 (js/Reflect.construct js/HTMLElement #js [] ctor))]
      (set! (.-prototype ctor) (js/Object.create (.-prototype js/HTMLElement)))
      (set! (.. ctor -prototype -constructor) ctor)
      (set! (.. ctor -prototype -items) nil)
      (js/Object.setPrototypeOf ctor js/HTMLElement)
      (.define js/customElements "reagent-test-element" ctor))))

(defn- test-element [^js div]
  (.querySelector div "reagent-test-element"))

(u/deftest ^:dom custom-element-dom
  (define-test-element!)
  (let [;; React 18 sets all custom element props as attributes and
        ;; doesn't add listeners for custom events.
        react-19? (not u/OLD-REACT)
        events (atom [])
        state (r/atom ["a"])
        comp (fn []
               [:reagent-test-element
                {:class ["x" "y"]
                 ;; Element has this property: set as a JS property
                 :items @state
                 ;; No such property: set as an attribute
                 "my-attr" "a"
                 :my-attr "b"
                 :flag true
                 :other-flag false
                 ;; Known React event: React synthetic event
                 :on-click (fn [e] (swap! events conj [:click (.-type e)]))
                 ;; Other on* function props: addEventListener, event name
                 ;; is the rest of the prop name as is
                 "onmy-event" (fn [e] (swap! events conj [:my-event (.-detail e)]))
                 :on-other-event (fn [e] (swap! events conj [:other-event (.-type e)]))}])]
    (u/async
      (u/with-render [div [comp]]
        (let [el (test-element div)]
          (is (= "x y" (.getAttribute el "class")))

          (is (= "a" (.getAttribute el "my-attr")))
          ;; :my-attr => myAttr, HTML attribute names are case-insensitive
          (is (= "b" (.getAttribute el "myattr")))

          (.click el)
          (is (= [[:click "click"]] @events))

          (when react-19?
            (is (array? (.-items el)))
            (is (= ["a"] (js->clj (.-items el))))
            (is (not (.hasAttribute el "items")))

            (is (= "" (.getAttribute el "flag")))
            (is (not (.hasAttribute el "otherflag")))

            (reset! events [])
            (.dispatchEvent el (js/CustomEvent. "my-event" #js {:detail 42}))
            ;; :on-other-event => onOtherEvent => listens to "OtherEvent"
            (.dispatchEvent el (js/CustomEvent. "other-event"))
            (.dispatchEvent el (js/CustomEvent. "OtherEvent"))
            (is (= [[:my-event 42] [:other-event "OtherEvent"]]
                   @events))))

        (u/act (reset! state ["b" "c"]))
        (when react-19?
          (is (= ["b" "c"] (js->clj (.-items (test-element div))))))))))

(u/deftest html-entities
  (testing "entity numbers can be unescaped always"
    (is (= "<i> </i>"
           (as-string [:i (gstr/unescapeEntities "&#160;")])))))

(u/deftest ^:dom html-entities-dom
  (testing "When DOM is available, all named entities can be unescaped"
    (is (= "<i> </i>"
           (as-string [:i (gstr/unescapeEntities "&nbsp;")])))))

(def Foo (react/createContext))

(defn context-wrapper [child]
  [:r> (.-Provider Foo)
   #js {:value #js {:foo "bar"}}
   [:div
    "parent,"
    child]])

(defn context-child []
  (r/create-class
   {:context-type Foo
    :reagent-render (fn []
                      (let [this (r/current-component)]
                        ;; Context property name is not mangled, so need to  use gobj/get to access property by string name
                        ;; React extern handles context name.
                        [:div "child," (gobj/get (.-context this) "foo")]))}))

;; Class component only
(deftest ^:dom context-test
  (u/async
    (u/with-render [div [context-wrapper [context-child]]]
      (is (= "parent,child,bar"
             (.-innerText div))))))

(u/deftest test-fragments
  (testing "Fragment as array"
    (let [compiler u/*test-compiler*
          comp (fn comp1 []
                 #js [(r/as-element [:div {:key 1} "hello"] compiler)
                      (r/as-element [:div {:key 2} "world"] compiler)])]
      (is (= "<div>hello</div><div>world</div>"
             (as-string [comp]))))))

;; In bundle version, the names aren't optimized.
;; In node module processed versions, names probably are optimized.
(defonce my-context ^js/MyContext (react/createContext "default"))

(def Provider (.-Provider my-context))
(def Consumer (.-Consumer my-context))

(u/deftest new-context-test
  (is (= "<div>Context: foo</div>"
         (as-string
          (r/create-element
           Provider #js {:value "foo"}
           (r/create-element
            Consumer #js {}
            (fn [v]
              (r/as-element [:div "Context: " v])))))))

  (testing "context default value works"
    (is (= "<div>Context: default</div>"
           (as-string
            (r/create-element
             Consumer #js {}
             (fn [v]
               (r/as-element [:div "Context: " v])))))))

  (testing "context works with adapt-react-class"
    (let [provider (r/adapt-react-class Provider)
          consumer (r/adapt-react-class Consumer)]
      (is (= "<div>Context: bar</div>"
             (as-string
              [provider {:value "bar"}
               [consumer {}
                (fn [v]
                  (r/as-element [:div "Context: " v]))]])))))

  (testing "context works with :>"
    (is (= "<div>Context: bar</div>"
           (as-string
            [:> Provider {:value "bar"}
             [:> Consumer {}
              (fn [v]
                (r/as-element [:div "Context: " v]))]]))))

  (testing "static contextType"
    (let [comp (r/create-class
                {:context-type my-context
                 :reagent-render (fn []
                                   (this-as this
                                     (r/as-element [:div "Context: " (.-context this)])))})]
      (is (= "<div>Context: default</div>"
             (as-string
              [comp])))))

  (testing "useContext hook"
    (let [comp (fn [v]
                 (let [v (react/useContext my-context)]
                   [:div "Context: " v]))]
      (is (= "<div>Context: foo</div>"
             (as-string
              [:r> Provider
               #js {:value "foo"}
               [:f> comp]]))))))

(u/deftest ^:dom on-failed-prop-comparison-in-should-update-swallow-exception-and-do-not-update-component
  (let [prop (r/atom {:todos 1})
        component-was-updated (atom false)
        error-thrown-after-updating-props (atom false)
        component-class (r/create-class {:reagent-render (fn [& args]
                                                           [:div (str (first args))])
                                         :component-did-update (fn [& args]
                                                                 (reset! component-was-updated true))})
        component (fn []
                    [component-class @prop])]

    (u/async
      (when (dev?)
        (u/with-render [div [component]]
          {:capture-errors true}
          (u/act (reset! prop (sorted-map 1 2)))
          ; (try
          ;   (r/flush)
          ;   (catch :default e
          ;     (reset! error-thrown-after-updating-props true)))

          (is (not @component-was-updated))
          (is (not @error-thrown-after-updating-props))
          (is (re-find #"Warning: Exception thrown while comparing argv's in shouldComponentUpdate:"
                       (first (:warn @reagent.debug/warnings)))))))))

(u/deftest ^:dom get-derived-state-from-props-test
  (let [prop (r/atom 0)
        ;; Usually one can use Cljs object as React state. However,
        ;; getDerivedStateFromProps implementation in React uses
        ;; Object.assign to merge current state and partial state returned
        ;; from the method, so the state has to be plain old object.
        pure-component (r/create-class
                        {:constructor (fn [this]
                                        (set! (.-state this) #js {}))
                         :get-derived-state-from-props (fn [props state]
                                                         ;; "Expensive" calculation based on the props
                                                         #js {:v (string/join " " (repeat (inc (:value props)) "foo"))})
                         :render (fn [this]
                                   (r/as-element [:p "Value " (gobj/get (.-state this) "v")]))})
        component (fn []
                    [pure-component {:value @prop}])]
    (u/async
      (u/with-render [div [component]]
        (is (= "Value foo" (.-innerText div)))
        (u/act (swap! prop inc))
        (is (= "Value foo foo" (.-innerText div)))))))

(u/deftest ^:dom get-derived-state-from-error-test
  (let [prop (r/atom 0)
        component (r/create-class
                   {:constructor (fn [this props]
                                   (let [o #js {}]
                                     (set! (.-hasError o) false)
                                     (set! (.-state this) o)))
                    :get-derived-state-from-error (fn [error]
                                                    (let [o #js {}]
                                                      (set! (.-hasError o) true)
                                                      o))
                    :component-did-catch (fn [this e info])
                    :render (fn [^js/React.Component this]
                              (r/as-element (if (.-hasError (.-state this))
                                              [:p "Error"]
                                              (into [:<>] (r/children this)))))})
        bad-component (fn []
                        (if (= 0 @prop)
                          [:div "Ok"]
                          (throw (js/Error. "foo"))))]
    (u/async
      (u/with-render [div [component [bad-component]]]
        {:capture-errors true}
        (is (= "Ok" (.-innerText div)))
        (u/act (swap! prop inc))
        (is (= "Error" (.-innerText div)))))))

(defn- wait-until
  "Promise that resolves when (pred) is true, or after about 2 seconds."
  ([pred] (wait-until pred 100))
  ([pred tries]
   (if (or (pred) (zero? tries))
     (p/resolved nil)
     (p/then (p/delay 20) #(wait-until pred (dec tries))))))

(u/deftest ^:dom suspense-first-render-keeps-derefed-track
  ;; The component suspends on its first render by throwing a Promise that a
  ;; track made. React renders it again when the Promise resolves: the track
  ;; must still be the same one, or the retry makes a new Promise and the
  ;; component suspends forever.
  (let [runs (rv/running)
        calls (atom 0)
        user-id (r/atom 1)
        result (atom nil)
        resolve-fn (atom nil)
        load (fn []
               (swap! calls inc)
               (let [id @user-id]
                 (js/Promise. (fn [resolve _]
                                (reset! resolve-fn (fn []
                                                     (reset! result (str "user " id))
                                                     (resolve nil)))))))
        user (fn []
               (let [p @(r/track load)]
                 (if-some [v @result]
                   [:p v]
                   (throw p))))]
    (u/async
      (p/do
        ;; No fallback: with :npm-deps and advanced compilation Closure
        ;; renames the prop inside React, and React doesn't see it.
        (u/with-render [div [:> react/Suspense [user]]]
          (is (= "" (.-innerText div)))
          (is (= 1 @calls))
          (@resolve-fn)
          ;; React can wait some hundred ms before it shows the content
          (wait-until #(not= "" (.-innerText div)))
          (is (= "user 1" (.-innerText div)))
          (is (= 1 @calls) "the retry got the same Promise"))
        (is (= runs (rv/running)))))))

(u/deftest ^:dom error-boundary-shared-reaction-recovers
  ;; sub and other are shared reactions that live outside the tree, like
  ;; re-frame subscriptions. When sub throws in a render inside an error
  ;; boundary, the component outside the boundary keeps updating, and a
  ;; remount of the boundary's content gets a working sub once db is fixed.
  (let [runs (rv/running)
        db (r/atom {:n 1 :other 1})
        sub (reaction (let [n (:n @db)]
                        (when (neg? n)
                          (throw (js/Error. "bad n")))
                        n))
        other (reaction (:other @db))
        attempt (r/atom 0)
        boundary (r/create-class
                  {:constructor (fn [this _props]
                                  (let [o #js {}]
                                    (set! (.-hasError o) false)
                                    (set! (.-state this) o)))
                   :get-derived-state-from-error (fn [_error]
                                                   (let [o #js {}]
                                                     (set! (.-hasError o) true)
                                                     o))
                   :component-did-catch (fn [_this _e _info])
                   :render (fn [^js/React.Component this]
                             (r/as-element (if (.-hasError (.-state this))
                                             [:span "Error"]
                                             (into [:<>] (r/children this)))))})
        view (fn []
               [:span "n=" @sub])
        bystander (fn []
                    [:span " other=" @other])
        app (fn []
              [:div
               ^{:key @attempt} [boundary [view]]
               [bystander]])
        in-error (atom nil)]
    (u/async
      (p/do
        (u/with-render [div [app]]
          {:capture-errors true}
          (is (= "n=1 other=1" (.-innerText div)))

          ;; sub throws when a mounted component renders again
          (u/act (swap! db assoc :n -1 :other 2))
          (is (= "Error other=2" (.-innerText div)))
          (reset! in-error (rv/running))
          (u/act (swap! db assoc :other 3))
          (is (= "Error other=3" (.-innerText div)))
          (u/act (swap! db assoc :n 5)
                 (swap! attempt inc))
          (is (= "n=5 other=3" (.-innerText div)))
          (u/act (swap! db assoc :n 6))
          (is (= "n=6 other=3" (.-innerText div)))

          ;; sub throws in a first render
          (u/act (swap! db assoc :n -1))
          (is (= "Error other=3" (.-innerText div)))
          (u/act (swap! attempt inc))
          (is (= "Error other=3" (.-innerText div)))
          (is (= @in-error (rv/running))
              "the failed first render left nothing watching db")
          (u/act (swap! db assoc :other 4))
          (is (= "Error other=4" (.-innerText div)))
          (u/act (swap! db assoc :n 7)
                 (swap! attempt inc))
          (is (= "n=7 other=4" (.-innerText div)))
          (u/act (swap! db assoc :n 8 :other 5))
          (is (= "n=8 other=5" (.-innerText div))))
        (is (= runs (rv/running)))))))

(u/deftest ^:dom get-snapshot-before-update-test
  (let [ref (react/createRef)
        prop (r/atom 0)
        did-update (atom nil)
        component (r/create-class
                   {:get-snapshot-before-update (fn [this [_ prev-props] prev-state]
                                                  {:height (.. ref -current -scrollHeight)})
                    :component-did-update (fn [this [_ prev-props] prev-state snapshot]
                                            (reset! did-update snapshot))
                    :render (fn [this]
                              (r/as-element
                               [:div
                                {:ref ref
                                 :style {:height "20px"}}
                                "foo"]))})
        component-2 (fn []
                      [component {:value @prop}])]
    (u/async
      (u/with-render [div [component-2]]
        ;; Attach to DOM to get real height value
        (.appendChild js/document.body div)
        (is (= "foo" (.-innerText div)))
        (u/act (swap! prop inc))
        ;; (p/delay 16)
        (is (= {:height 20} @did-update))
        (.removeChild js/document.body div)))))

(u/deftest ^:dom issue-462-test
  (let [val (r/atom 0)
        render (atom 0)
        a (fn issue-462-a [nr]
            (swap! render inc)
            [:h1 "Value " nr])
        b (fn issue-462-b []
            [:div
             ^{:key @val}
             [a @val]])
        c (fn issue-462-c []
            ^{:key @val}
            [b])]
    (u/async
      (u/with-render [div [c]]
        (is (= 1 @render))
        (u/act (reset! val 1))
        ;; FIXME: Sometimes this case fails without this additional wait?
        (u/act :FIXME)
        (is (= 2 @render))
        (u/act (reset! val 0))
        (is (= 3 @render))))))

(r/defc test-1 [x]
  [:span "Hello " x])

(deftest ^:dom functional-component-poc-simple
  (let [c (fn [x]
            [:span "Hello " x])]
    (u/async
      (testing ":f>"
        (u/with-render [div [:f> c "foo"]]
          {:compiler u/class-compiler}
          (is (= "Hello foo" (.-innerText div)))))

      (testing "defc"
        (u/with-render [div [test-1 "foo"]]
          {:compiler u/class-compiler}
          (is (= "Hello foo" (.-innerText div)))))

      ;; Doesn't work, :> presumes callable function, which React.memo wrapped
      ;; component isn't
      ; (testing "defc with :> (not recommended)"
      ;   (u/with-render [div [:f> test-1 "foo"]]
      ;     {:compiler u/class-compiler}
      ;     (is (= "Hello foo" (.-innerText div)))))

      (testing "defc with :r>"
        (let [props #js {}]
          (set! (.-argv props) ["foo"])
          (u/with-render [div [:r> test-1 props]]
            {:compiler u/class-compiler}
            (is (= "Hello foo" (.-innerText div))))))

      (testing "compiler options"
        (u/with-render [div [c "foo"]]
          {:compiler u/fn-compiler}
          (is (= "Hello foo" (.-innerText div)))))

      (testing "setting default compiler"
        (try
          (r/set-default-compiler! u/fn-compiler)
          (u/with-render [div [c "foo"]]
            {:compiler nil}
            (is (= "Hello foo" (.-innerText div))))
          (finally
            (r/set-default-compiler! nil)))))))

(deftest ^:dom functional-component-poc-state-hook
  (let [;; Probably not the best idea to keep
        ;; refernce to state hook update fn, but
        ;; works for testing.
        set-count! (atom nil)
        c (fn [x]
            (let [[c set-count] (react/useState x)]
              (reset! set-count! set-count)
              [:span "Count " c]))]
    (u/async
      (u/with-render [div [c 5]]
        {:compiler u/fn-compiler}
        (is (= "Count 5" (.-innerText div)))
        (u/act (@set-count! 6))
        (is (= "Count 6" (.-innerText div)))))))

(deftest ^:dom functional-component-poc-ratom
  (let [count (r/atom 5)
        c (fn [x]
            [:span "Count " @count])]
    (u/async
      (u/with-render [div [c 5]]
        {:compiler u/fn-compiler}
        (is (= "Count 5" (.-innerText div)))
        (u/act (reset! count 6))

        ;; TODO: Test that component RAtom is disposed
        (is (= "Count 6" (.-innerText div)))))))

(deftest ^:dom class-strict
  ;; Ensure mount->unmount->mount done by StrictMode
  ;; doesn't prematurely dispose the render ratom
  (let [numbers (r/atom [0 1])
        num-c (fn [i]
                (let [x (get @numbers i)]
                  [:span x]))
        c (fn []
            (let [xs @numbers]
              [:span
               "counting "
               (for [i (range (count xs))]
                 ^{:key i}
                 [num-c i])]))
        runs (rv/running)]
    (u/async
      (u/with-render [div [c]]
        {:compiler u/class-compiler
         :strict? true}

        (is (= "counting 01" (.-innerText div)))

        (u/act (reset! numbers [2 4 6]))

        (is (= "counting 246" (.-innerText div))))

      (testing "after unmount ratom watches are cleaned"
        (is (= {} (.-watches ^clj numbers)))
        (is (= runs (rv/running)))))))

(deftest ^:dom functional-strict
  (let [numbers (r/atom [0 1])
        num-c (fn [i]
                (let [x (get @numbers i)]
                  [:span x]))
        c (fn []
            (let [xs @numbers
                  ;; Test that hooks can be used.
                  ref (react/useRef nil)]
              [:span
               "counting "
               (for [i (range (count xs))]
                 ^{:key i}
                 [num-c i])]))
        runs (rv/running)]
    (u/async
      (u/with-render [div [c]]
        {:compiler u/fn-compiler
         :capture-errors true
         :strict? true}

        (u/act (reset! numbers [0 1 2]))
        (is (= "counting 012" (.-innerText div)))

        (when (dev?)
          (is (string/blank? (string/join "\n" (reverse (remove #(string/starts-with? % "Warning: ReactDOM.render is no longer supported in React 18.") (:error @debug/warnings))))))))

      (testing "after unmount ratom watches are cleaned"
        (is (= {} (.-watches ^clj numbers)))
        (is (= runs (rv/running)))))))

(defn activity-test [compiler]
  ;; <Activity mode="hidden"> runs unmount cleanup, which disposes the render
  ;; ratom, but keeps the component and mounts it again when shown.
  (let [a (r/atom 0)
        tick (r/atom 0)
        mode (r/atom "visible")
        show? (r/atom true)
        child (fn [t] [:span "a" @a " t" t])
        parent (fn []
                 (when @show?
                   [:> react/Activity {:mode @mode} [child @tick]]))
        runs (rv/running)]
    (u/async
      (u/with-render [div [parent]]
        {:compiler compiler}
        (is (= "a0 t0" (.-textContent div)))

        (u/act (reset! mode "hidden"))
        (u/act (swap! a inc))
        (u/act (reset! mode "visible"))
        (is (= "a1 t0" (.-textContent div))
            "ratom change while hidden is rendered when shown")

        (u/act (swap! a inc))
        (is (= "a2 t0" (.-textContent div))
            "updates from ratoms after being shown again")

        (u/act (reset! mode "hidden"))
        (u/act (swap! tick inc))
        (u/act (reset! mode "visible"))
        (is (= "a2 t1" (.-textContent div)) "re-rendered while hidden")
        (u/act (swap! a inc))
        (is (= "a3 t1" (.-textContent div))
            "updates from ratoms after re-rendered while hidden")

        (u/act (reset! mode "hidden"))
        (u/act (swap! tick inc))
        (u/act (reset! show? false))
        (is (= {} (.-watches ^clj a))
            "removed while hidden doesn't leave watches"))

      (testing "after unmount ratom watches are cleaned"
        (is (= runs (rv/running)))))))

(defn activity-with-let-test [compiler]
  ;; Hiding disposes the render ratom, which runs with-let finally, like
  ;; React runs effect cleanup. Showing again runs with-let bindings again.
  ;; Form-2 setup runs only once, as the component instance is kept.
  (let [a (r/atom 0)
        tick (r/atom 0)
        mode (r/atom "visible")
        log (atom [])
        child (fn [_]
                (swap! log conj :setup)
                (fn [t]
                  (r/with-let [_ (swap! log conj :init)]
                    [:span "a" @a " t" t]
                    (finally (swap! log conj :finally)))))
        parent (fn [] [:> react/Activity {:mode @mode} [child @tick]])]
    (u/async
      (u/with-render [div [parent]]
        {:compiler compiler}
        (is (= [:setup :init] @log))
        (u/act (reset! mode "hidden"))
        (is (= [:setup :init :finally] @log) "hiding runs finally")
        (u/act (reset! mode "visible"))
        (is (= [:setup :init :finally :init] @log)
            "showing runs with-let bindings again, form-2 setup isn't")
        (u/act (swap! a inc))
        (is (= "a1 t0" (.-textContent div)))
        (is (= [:setup :init :finally :init] @log))

        (u/act (reset! mode "hidden"))
        (reset! log [])
        (u/act (swap! tick inc))
        (is (= [:init :finally] @log)
            "re-render while hidden runs bindings and finally right away")
        (u/act (reset! mode "visible"))
        (is (= [:init :finally :init] @log))
        (is (= "a1 t1" (.-textContent div)))))))

;; Activity is in React 19.2+.

(deftest ^:dom class-activity
  (when (some? react/Activity)
    (activity-test u/class-compiler)))

(deftest ^:dom functional-activity
  (when (some? react/Activity)
    (activity-test u/fn-compiler)))

(deftest ^:dom class-activity-with-let
  (when (some? react/Activity)
    (activity-with-let-test u/class-compiler)))

(deftest ^:dom functional-activity-with-let
  (when (some? react/Activity)
    (activity-with-let-test u/fn-compiler)))

(deftest ^:dom functional-strict-transitive
  (let [cnt (r/atom 2)
        numbers (reaction (vec (range @cnt)))
        num-c (fn [i]
                (let [x (get @numbers i)]
                  [:span x]))
        c (fn []
            (let [xs @numbers
                  ;; Test that hooks can be used.
                  ref (react/useRef nil)]
              [:span
               "counting "
               (for [i (range (count xs))]
                 ^{:key i}
                 [num-c i])]))

        runs (rv/running)]
    (u/async
      (u/with-render [div [c]]
        {:compiler u/fn-compiler
         :capture-errors true
         :strict? true}

        (u/act (reset! cnt 3))
        (is (= "counting 012" (.-innerText div)))
        (is (= [0 1 2] @numbers))

        (u/act (reset! cnt 2))
        (is (= "counting 01" (.-innerText div)))

        (when (dev?)
          (is (string/blank? (string/join "\n" (reverse (remove #(string/starts-with? % "Warning: ReactDOM.render is no longer supported in React 18.") (:error @debug/warnings))))))))

      (testing "after unmount ratom watches are cleaned"
        (is (= {} (.-watches ^clj numbers)))
        (is (= runs (rv/running)))))))

(deftest ^:dom functional-component-poc-ratom-state-hook
  (let [r-count (r/atom 3)
        set-count! (atom nil)
        c (fn [x]
            (let [[c set-count] (react/useState x)]
              (reset! set-count! set-count)
              [:span "Counts " @r-count " " c]))]
    (u/async
      (u/with-render [div [c 15]]
        {:compiler u/fn-compiler}
        (is (= "Counts 3 15" (.-innerText div)))
        (u/act (reset! r-count 6))
        (is (= "Counts 6 15" (.-innerText div)))
        (u/act (@set-count! 17))
        (is (= "Counts 6 17" (.-innerText div)))))))

(r/defc test-2
  "doc-1"
  ([a] (test-2 a "x"))
  ([a b]
   (let [[v set-v] (react/useState 1)]
     [:div "Hello " a " " b " " v])))

(deftest ^:dom defc-component
  (is (= "doc-1" (:doc (meta #'test-2))))

  (u/async
    (u/with-render [div [test-2 "foo"]]
      {:compiler u/class-compiler}
      (is (= "Hello foo x 1" (.-innerText div))))))

(u/deftest ^:dom test-input-el-ref
  (let [ref-1 (atom nil)
        ref-1-fn #(reset! ref-1 %)

        ref-2 (react/createRef)

        c (fn [x]
            [:div
             [:input
              {:ref ref-1-fn
               :value nil
               :on-change (fn [_])}]

             [:input
              {:ref ref-2
               :value nil
               :on-change (fn [_])}]])]
    (u/async
      (u/with-render [div [c]]
        (is (some? @ref-1))
        (is (some? (.-current ref-2)))))))

(deftest test-element-key
  (is (= "0" (.-key (r/as-element           [:div {:key 0}]))))
  (is (= "0" (.-key (r/as-element ^{:key 0} [:div]))))
  (is (= "0" (.-key (r/as-element           [:input {:key 0}]))))
  (is (= "0" (.-key (r/as-element ^{:key 0} [:input])))))

;; Note: you still pretty much need to access the impl.template namespace to
;; implement your own parse-tag
(defn parse-tag [hiccup-tag]
  (let [[tag id className] (->> hiccup-tag name (re-matches tmpl/re-tag) next)
        ;; For testing, prefix class names with foo_
        className (when-not (nil? className)
                    (->> (string/split className #"\.")
                         (map (fn [s] (str "foo_" s)))
                         (string/join " ")))]
    (assert tag (str "Invalid tag: '" hiccup-tag "'" (comp/comp-name)))
    (tmpl/->HiccupTag tag
                      id
                      className
                      ;; Custom element names must contain hyphen
                      ;; https://www.w3.org/TR/custom-elements/#custom-elements-core-concepts
                      (not= -1 (.indexOf tag "-")))))

(def tag-name-cache #js {})

(defn cached-parse [this x _]
  (if-some [s (tmpl/cache-get tag-name-cache x)]
    s
    (let [v (parse-tag x)]
      (gobj/set tag-name-cache x v)
      v)))

(deftest parse-tag-test
  (let [compiler (r/create-compiler {:parse-tag cached-parse})]
    (gobj/clear tag-name-cache)
    (is (= "<div class=\"foo_asd foo_xyz bar\"></div>"
           (server/render-to-static-markup
            [:div.asd.xyz {:class "bar"}]
            compiler)))))

(deftest ^:dom react-concurrent-mode-test
  ;; 18 has this API, but skip on those tests, because calling
  ;; rdomc/render once, will setup react-flush for concurrent mode.
  (when (>= (js/parseInt react/version) 19)
    (let [div (.createElement js/document "div")
          root (rdomc/create-root div)
          i (r/atom 0)
          ran (atom 0)
          test-wrap (fn [check-fn el]
                      (react/useEffect (fn []
                                         (check-fn)
                                         js/undefined)
                                       #js [])
                      el)
          really-simple (fn []
                          (swap! ran inc)
                          [:div "foo " @i])]
      (u/async
        ;; TODO: Create helper to render to div and check after initial render
        ;; is done.
        (js/Promise.
         (fn [resolve reject]
           (rdomc/render
            root
            [:f> test-wrap
             (fn []
               (is (= "foo 0" (.-innerText div)))
               (is (= 1 @ran))

               (swap! i inc)

               ;; Wait for Reagent to flush ratom queue.
               (r/after-render
                (fn []
                  ;; NOTE: React act isn't usable as it isn't available on production bundles.
                  ;; Wait 16ms, this is probably enough for
                  ;; React to render the results.
                  (js/setTimeout (fn []
                                   (is (= "foo 1" (.-innerText div)))
                                   (is (= 2 @ran))
                                   (resolve))
                                 u/RENDER-WAIT))))
             [really-simple]]
            u/fn-compiler)))))))

(u/deftest test-unsafe-html
  (testing "Regular value is ignored"
    (is (= "<div></div>"
           (as-string (r/as-element [:div {:dangerouslySetInnerHTML {:__html "<img/>"}}])))))

  (testing "Tagged value is allowed"
    (is (= "<div><img/></div>"
           (as-string (r/as-element [:div {:dangerouslySetInnerHTML (r/unsafe-html "<img/>")}]))))))
