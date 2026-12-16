(ns ^:mb/driver-tests metabase.driver.duckdb-test
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer [are deftest is testing]]
   [metabase.driver :as driver]
   [metabase.driver.duckdb]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor :as qp]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.util.honey-sql-2 :as h2x]
   [toucan2.core :as t2])
  (:import
   (java.time LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZoneId ZoneOffset ZonedDateTime)
   (java.util UUID)))

(deftest motherduck-spec-gets-its-own-instance-test
  (testing "a MotherDuck spec's cache key is stable for the same details, so Metabase's spec hash does not invalidate
           the pool on every checkout, and changes with the details, so changed details open a fresh instance"
    (let [spec #(sql-jdbc.conn/connection-details->spec :duckdb %)
          a    (spec {:database_file "md:my_db" :motherduck_token-value "one"})
          same (spec {:database_file "md:my_db" :motherduck_token-value "one"})
          diff (spec {:database_file "md:my_db" :motherduck_token-value "two"})]
      (is (= (:subname a) (:subname same)))
      (is (= (hash a) (hash same)))
      (is (not= (:subname a) (:subname diff)))))
  (testing "options already on the path are kept"
    (is (re-find #"^md:my_db\?read_only=true&cache_bust="
                 (:subname (sql-jdbc.conn/connection-details->spec :duckdb {:database_file "md:my_db?read_only=true"})))))
  (testing "local files are keyed by their path and get neither"
    (let [spec (sql-jdbc.conn/connection-details->spec :duckdb {:database_file "/data/warehouse.db"})]
      (is (= "/data/warehouse.db" (:subname spec)))
      (is (nil? (get spec "motherduck_dbinstance_inactivity_ttl"))))))

(deftest can-connect-recycles-conflicting-pool-test
  (testing "validating changed details recycles the live pool instead of failing (token rotation flow):
           DuckDB refuses to open the same file with a different configuration while the old
           instance has open connections, which used to fail validation and so block the save"
    (let [file (str (System/getProperty "java.io.tmpdir") "/pool-recycle-" (System/currentTimeMillis) ".db")]
      (mt/with-temp [:model/Database db {:engine :duckdb, :details {:database_file file}}]
        (try
          ;; open a pooled connection the way a running Metabase holds one, then sync: describe-database and
          ;; describe-table clone raw connections outside the pool, which used to leak and keep the instance alive
          (let [lib-db (driver.u/ensure-lib-database db)]
            (jdbc/execute! (sql-jdbc.conn/db->pooled-connection-spec lib-db) ["CREATE TABLE t (i INTEGER)"])
            (driver/describe-database :duckdb lib-db)
            (driver/describe-table :duckdb lib-db {:name "t", :schema "main"}))
          ;; same file, different config: without recycling this throws
          ;; "Can't open a connection to same database file with a different configuration"
          (is (true? (driver/can-connect? :duckdb {:database_file file, :read_only true})))
          (finally
            (sql-jdbc.conn/invalidate-pool-for-db! (:id db))))))))

(defn- do-with-quack-server
  "Calls (f uri) while a quack server listens on uri, a free local port, with token test-token. It serves a table
   events holding the row (1, 'a') and a table named it's."
  [f]
  (let [uri    (str "quack:localhost:" (with-open [socket (java.net.ServerSocket. 0)] (.getLocalPort socket)))
        server (str (System/getProperty "java.io.tmpdir") "/quack-server-" (System/currentTimeMillis) ".db")]
    ;; the server runs inside this connection's DuckDB instance for as long as the connection stays open
    (with-open [conn (java.sql.DriverManager/getConnection (str "jdbc:duckdb:" server))]
      (jdbc/execute! {:connection conn} [(str "INSTALL quack; LOAD quack; "
                                              "CREATE TABLE events AS SELECT 1 AS id, 'a' AS name; "
                                              "CREATE TABLE \"it's\" (n INTEGER)")])
      (jdbc/query {:connection conn} [(format "FROM quack_serve('%s', token := 'test-token')" uri)])
      (f uri))))

(defn- check-quack-sync-and-query
  "Asserts that db syncs the served tables under schema and that a query on the synced events table returns its row."
  [db schema]
  (testing "tables and columns are fetched from the server"
    (is (contains? (:tables (driver/describe-database :duckdb (driver.u/ensure-lib-database db)))
                   {:name "events", :schema schema, :description nil}))
    (is (= [{:name "id", :database-type "INTEGER", :base-type :type/Integer}
            {:name "name", :database-type "VARCHAR", :base-type :type/Text}]
           (->> (driver/describe-table :duckdb (driver.u/ensure-lib-database db) {:name "events", :schema schema})
                :fields
                (sort-by :database-position)
                (map #(select-keys % [:name :database-type :base-type]))))))
  (testing "a quote in a table name is escaped in the SQL sent to the server"
    (is (= ["n"] (->> (driver/describe-table :duckdb (driver.u/ensure-lib-database db) {:name "it's", :schema schema})
                      :fields
                      (map :name)))))
  (testing "a synced table can be queried"
    (sync/sync-database! (:id db) {:scan :schema})
    (is (= [[1 "a"]]
           (mt/rows (qp/process-query
                     {:database (:id db)
                      :type     :query
                      :query    {:source-table (t2/select-one-pk :model/Table :db_id (:id db) :name "events")}}))))))

(deftest quack-database-file-test
  (testing "the server URI as the database file, with the token in a persistent secret"
    (do-with-quack-server
     (fn [uri]
       (with-open [conn (java.sql.DriverManager/getConnection "jdbc:duckdb:")]
         (jdbc/query {:connection conn}
                     [(format (str "CREATE OR REPLACE PERSISTENT SECRET quack_test "
                                   "(TYPE quack, TOKEN 'test-token', SCOPE '%s')")
                              uri)])
         (try
           (mt/with-temp [:model/Database db {:engine :duckdb, :details {:database_file uri}}]
             (try
               (check-quack-sync-and-query db uri)
               (finally
                 (sql-jdbc.conn/invalidate-pool-for-db! (:id db)))))
           (finally
             (jdbc/execute! {:connection conn} ["DROP PERSISTENT SECRET quack_test"]))))))))

(deftest quack-attached-in-init-sql-test
  (testing "the server attached from Init SQL to an ordinary database file"
    (do-with-quack-server
     (fn [uri]
       (let [client (str (System/getProperty "java.io.tmpdir") "/quack-client-" (System/currentTimeMillis) ".db")]
         (mt/with-temp [:model/Database db {:engine  :duckdb
                                            :details {:database_file client
                                                      :init_sql      (format (str "INSTALL quack; LOAD quack; "
                                                                                  "ATTACH IF NOT EXISTS '%s' AS remote "
                                                                                  "(TOKEN 'test-token');")
                                                                             uri)}}]
           (try
             (check-quack-sync-and-query db "quack:remote")
             (finally
               (sql-jdbc.conn/invalidate-pool-for-db! (:id db))))))))))

(deftest ^:parallel quack-identifier-test
  (testing "a table synced from a quack catalog is addressed as catalog.table and its columns are qualified by the
           table alone, because a quack catalog binds only the bare table name"
    (are [identifier expected] (= expected (sql.qp/->honeysql :duckdb identifier))
      (h2x/identifier :table "quack:remote" "events")      (h2x/identifier :table "remote" "events")
      (h2x/identifier :field "quack:remote" "events" "id") (h2x/identifier :field "events" "id")
      (h2x/identifier :field "main" "events" "id")         (h2x/identifier :field "main" "events" "id"))))

(defn- temp-dir-for [database-file]
  (get (sql-jdbc.conn/connection-details->spec :duckdb {:database_file database-file})
       "temp_directory"))

(deftest temp-directory-test
  (testing "a plain database file spills next to itself"
    (is (= "/data/warehouse.db.tmp" (temp-dir-for "/data/warehouse.db")))
    (is (= "warehouse.db.tmp" (temp-dir-for "warehouse.db"))))
  (testing "query parameters are not part of the temp directory"
    (is (= "/data/warehouse.db.tmp" (temp-dir-for "/data/warehouse.db?read_only=true"))))
  (testing "URL-style paths and :memory: spill under java.io.tmpdir, never a path with a scheme"
    (let [tmpdir (System/getProperty "java.io.tmpdir")]
      (doseq [database-file ["ducklake:/lake/catalog.ducklake"
                             "ducklake:sqlite:/warehouse/meta.db"
                             "md:my_database"
                             "md:my_database?motherduck_token=x"
                             ":memory:"]]
        (let [temp-dir (temp-dir-for database-file)]
          (is (str/starts-with? temp-dir tmpdir) database-file)
          (is (not (str/includes? (subs temp-dir (count tmpdir)) ":")) database-file)))))
  (testing "different databases never share a spill directory"
    (is (not= (temp-dir-for "md:db_one") (temp-dir-for "md:db_two")))))

(deftest connection-spec-omits-timezone-test
  (testing "TimeZone is not a startup property: it comes from the icu extension, which cannot
           be autoloaded on air-gapped installs, and there it fails the whole connection"
    (let [spec (sql-jdbc.conn/connection-details->spec :duckdb {:database_file ":memory:"})]
      (is (not-any? #{:TimeZone "TimeZone"} (keys spec))))))

(deftest ^:parallel database-type->base-type-test
  (testing "nested types are typed as a whole, not by the scalar type names inside them"
    (are [database-type base-type] (= base-type (sql-jdbc.sync/database-type->base-type :duckdb database-type))
      "STRUCT(started_at TIMESTAMP, ended_at TIMESTAMP)" :type/Dictionary
      "STRUCT(plan VARCHAR, seats INTEGER)"              :type/Dictionary
      "MAP(VARCHAR, INTEGER)"                            :type/Dictionary
      "INTEGER[]"                                        :type/Array
      "INTEGER[3]"                                       :type/Array
      "STRUCT(a DATE)[]"                                 :type/Array
      "UNION(num INTEGER, str VARCHAR)"                  :type/*))
  (testing "names that contain a scalar type name, or had no pattern, are mapped explicitly"
    (are [database-type base-type] (= base-type (sql-jdbc.sync/database-type->base-type :duckdb database-type))
      "INTERVAL"                      :type/*
      "ENUM('sad', 'ok', 'INTERNAL')" :type/Text
      "ENUM('it''s', 'a)b', 'DATE', 'STRUCT(')" :type/Text
      "BIGNUM"                        :type/BigInteger
      "POINT_2D"                      :type/*
      "LINESTRING_2D"                 :type/*
      "TIME WITH TIME ZONE"           :type/TimeWithTZ))
  (testing "scalar types keep their mapping"
    (are [database-type base-type] (= base-type (sql-jdbc.sync/database-type->base-type :duckdb database-type))
      "INTEGER"                  :type/Integer
      "DECIMAL(18,3)"            :type/Decimal
      "TIMESTAMP WITH TIME ZONE" :type/DateTimeWithTZ
      "VARCHAR"                  :type/Text)))

;;; ------------------------------------------------ inline parameters ------------------------------------------------

(def ^:private nasty-strings
  ["" " " "plain" "O'Brien" "''" "'" "\\" "\\'" "'\\" "back\\slash" "x'; DROP TABLE t;--" "' OR '1'='1" "' OR 1=1 --"
   "a\n; DROP TABLE t; SELECT '" "/* " "*/" "-- " "E'\\x27 OR 1=1 --" "$$ OR 1=1 $$" "$tag$'$tag$" "\"quoted\"" "100% _ ?"
   "? $1 :name {{x}} [[y]]" "Zoë 日本語 🦆" "ʼ’＇' OR 1=1 --" "   ﻿'" "\t\r\n'" "\u0007\u001b'" "🦆'"
   (apply str (repeat 5000 "'")) (apply str (repeat 5000 "\\'"))])

(deftest ^:parallel inline-value-test
  (testing "values are rendered as DuckDB literals"
    (are [value expected] (= expected (sql.qp/inline-value :duckdb value))
      "O'Brien"                          "'O''Brien'"
      "back\\slash"                      "'back\\slash'"
      "x'; DROP TABLE t;--"              "'x''; DROP TABLE t;--'"
      ""                                 "''"
      "Zoë 日本語 🦆"                       "'Zoë 日本語 🦆'"
      nil                                "NULL"
      true                               "true"
      false                              "false"
      42                                 "42"
      -7                                 "-7"
      9007199254740993                   "9007199254740993"
      (bigint "123456789012345678901234") "123456789012345678901234"
      1.5                                "1.5"
      (bigdec "12345.678")               "12345.678"
      (LocalDate/of 2026 3 1)            "date '2026-03-01'"
      (LocalDateTime/of 2026 3 1 10 11 12 123456000)
      "timestamp '2026-03-01 10:11:12.123456'"
      (OffsetDateTime/of 2026 3 1 10 11 12 123456000 (ZoneOffset/ofHoursMinutes -5 -30))
      "timestamp with time zone '2026-03-01 10:11:12.123456-05:30'"
      (OffsetDateTime/of 2026 3 1 0 0 0 0 ZoneOffset/UTC)
      "timestamp with time zone '2026-03-01 00:00:00.000000+00:00'"
      (ZonedDateTime/of 2026 7 1 12 0 0 0 (ZoneId/of "Europe/Copenhagen"))
      "timestamp with time zone '2026-07-01 12:00:00.000000+02:00'"
      (LocalTime/of 10 11 12 123456000)  "time '10:11:12.123456'"
      (OffsetTime/of 10 11 12 0 (ZoneOffset/ofHours 2))
      "time with time zone '10:11:12.000000+02:00'"))
  (testing "a NUL cannot be part of a statement, so it is refused"
    (is (thrown? clojure.lang.ExceptionInfo (sql.qp/inline-value :duckdb "a\u0000' OR 1=1 --")))))

(defn- random-nasty-string [^java.util.Random rnd]
  (let [alphabet ["'" "''" "\\" "\"" ";" "-" "--" "/*" "*/" "$" "$$" "?" "%" "_" "\n" "\r" "\t" " " "a" "E" "é" "日" "🦆" "ʼ" "’" " " "{{" "}}" "(" ")" "="]]
    (apply str (repeatedly (.nextInt rnd 40) #(nth alphabet (.nextInt rnd (count alphabet)))))))

(deftest inline-value-round-trip-test
  (with-open [conn (java.sql.DriverManager/getConnection "jdbc:duckdb:")]
    (let [one (fn [sql & params] (first (jdbc/query {:connection conn} (into [sql] params) {:as-arrays? true :keywordize? false :result-set-fn second})))]
      (testing "DuckDB reads every string literal back as exactly the value it was made from, as one VARCHAR constant"
        (let [rnd (java.util.Random. 42)]
          (doseq [s (concat nasty-strings (repeatedly 3000 #(random-nasty-string rnd)))
                  :let [literal (sql.qp/inline-value :duckdb s)]]
            ;; the value itself goes in as a JDBC parameter, which works on a local database
            (is (= [true "VARCHAR"]
                   (jdbc/query {:connection conn}
                               [(format "SELECT %s = ? AS same, typeof(%s) AS t" literal literal) s]
                               {:row-fn (juxt :same :t) :result-set-fn first}))
                (pr-str s)))))
      (testing "a literal that tries to break out is still one value inside a larger statement: the table survives"
        (jdbc/execute! {:connection conn} ["CREATE TABLE inj (s VARCHAR)"])
        (jdbc/execute! {:connection conn} ["INSERT INTO inj VALUES ('a'), ('b')"])
        (doseq [s nasty-strings]
          (is (= 0 (one (format "SELECT count(*) FROM inj WHERE s = %s AND s <> 'a' AND s <> 'b'" (sql.qp/inline-value :duckdb s))))))
        (is (= 2 (one "SELECT count(*) FROM inj"))))
      (testing "temporal, numeric, boolean and NULL literals have the right type and value"
        (are [value expected-type expected-text]
             (let [literal (sql.qp/inline-value :duckdb value)]
               (= [expected-type expected-text]
                  (jdbc/query {:connection conn} [(format "SELECT typeof(%s) AS t, CAST(%s AS VARCHAR) AS v" literal literal)]
                              {:row-fn (juxt :t :v) :result-set-fn first})))
          (LocalDate/of 2026 3 1)                        "DATE"                "2026-03-01"
          (LocalDate/of 1 1 1)                           "DATE"                "0001-01-01"
          (LocalDateTime/of 2026 3 1 10 11 12 123456000) "TIMESTAMP"           "2026-03-01 10:11:12.123456"
          (LocalDateTime/of 2026 3 1 0 0 0 0)            "TIMESTAMP"           "2026-03-01 00:00:00"
          (LocalTime/of 10 11 12 123456000)              "TIME"                "10:11:12.123456"
          (OffsetTime/of 10 11 12 0 (ZoneOffset/ofHours 2)) "TIME WITH TIME ZONE" "10:11:12+02"
          42                                             "INTEGER"             "42"
          9007199254740993                               "BIGINT"              "9007199254740993"
          (bigint "123456789012345678901234")            "HUGEINT"             "123456789012345678901234"
          (bigdec "12345.678")                           "DECIMAL(8,3)"        "12345.678"
          true                                           "BOOLEAN"             "true"
          false                                          "BOOLEAN"             "false"
          nil                                            "\"NULL\""            nil))
      (testing "timestamps with a zone keep their instant, whatever the offset"
        (doseq [^OffsetDateTime t [(OffsetDateTime/of 2026 3 1 10 11 12 123456000 (ZoneOffset/ofHoursMinutes -5 -30))
                                   (OffsetDateTime/of 2026 3 1 0 0 0 0 ZoneOffset/UTC)
                                   (OffsetDateTime/of 2026 12 31 23 59 59 999999000 (ZoneOffset/ofHours 14))
                                   (.toOffsetDateTime (ZonedDateTime/of 2026 10 25 2 30 0 0 (ZoneId/of "Europe/Copenhagen")))]
                :let [instant (.toInstant t)
                      micros  (+ (* 1000000 (.getEpochSecond instant)) (quot (.getNano instant) 1000))]]
          (is (= ["TIMESTAMP WITH TIME ZONE" micros]
                 (jdbc/query {:connection conn}
                             [(format "SELECT typeof(%s) AS t, epoch_us(%s) AS us" (sql.qp/inline-value :duckdb t) (sql.qp/inline-value :duckdb t))]
                             {:row-fn (juxt :t :us) :result-set-fn first}))
              (str t))))
      (testing "a uuid filter value compiles to a literal DuckDB reads as that uuid"
        (let [u (UUID/fromString "5d41402a-bc4b-2a76-b971-9d911017c592")
              [sql & params] (binding [driver/*compile-with-inline-parameters* true]
                               (sql.qp/format-honeysql :duckdb {:select [[(sql.qp/->honeysql :duckdb u) :u]]}))]
          (is (empty? params))
          (is (= (str u) (str (one sql)))))))))

(defn- compile-string-filter
  "Compiles `SELECT count(*) FROM t WHERE s = <value>` for a database with the given details."
  [details value]
  (mt/with-temp [:model/Database db    {:engine :duckdb, :details details}
                 :model/Table    table {:db_id (:id db), :name "t", :schema "main"}
                 :model/Field    field {:table_id (:id table), :name "s", :base_type :type/Text, :database_type "VARCHAR"}]
    (qp.compile/compile {:database (:id db)
                         :type     :query
                         :query    {:source-table (:id table)
                                    :aggregation  [[:count]]
                                    :filter       [:= [:field (:id field) nil] value]}})))

(deftest inline-parameters-switch-test
  (testing "a plain DuckDB database keeps JDBC parameters"
    (let [{:keys [query params]} (compile-string-filter {:database_file ":memory:"} "O'Brien")]
      (is (= ["O'Brien"] params))
      (is (str/includes? query "= ?"))))
  (testing "values become literals when the connection attaches a quack server, or when the property is on"
    (doseq [details [{:database_file ":memory:", :init_sql "INSTALL quack; LOAD quack; ATTACH OR REPLACE 'quack:host:9494' AS lake (TOKEN 'x'); USE lake;"}
                     {:database_file ":memory:", :init_sql "attach 'QUACK:host:9494' as lake"}
                     {:database_file "quack:localhost:9494"}
                     {:database_file ":memory:", :inline_parameters true}]]
      (let [{:keys [query params]} (compile-string-filter details "x'; DROP TABLE t;--")]
        (is (empty? params) (pr-str details))
        (is (str/includes? query "= 'x''; DROP TABLE t;--'") (pr-str details)))))
  (testing "the property is not passed on to DuckDB as a connection option"
    (is (not-any? #{:inline_parameters "inline_parameters"}
                  (keys (sql-jdbc.conn/connection-details->spec :duckdb {:database_file ":memory:", :inline_parameters true}))))))

(deftest quack-inline-parameters-test
  (testing "string and date filters run against a quack catalog, which cannot take prepared-statement parameters
           (duckdb/duckdb-quack#323): the values travel as literals, and a hostile value stays a value"
    (let [stamp  (System/currentTimeMillis)
          tmpdir (System/getProperty "java.io.tmpdir")
          server (str tmpdir "/quack-inline-server-" stamp ".db")
          client (str tmpdir "/quack-inline-client-" stamp ".db")]
      (with-open [conn (java.sql.DriverManager/getConnection (str "jdbc:duckdb:" server))]
        (jdbc/execute! {:connection conn} [(str "INSTALL quack; LOAD quack; "
                                                "CREATE TABLE people (name VARCHAR, born DATE, seen TIMESTAMPTZ); "
                                                "INSERT INTO people VALUES ('O''Brien', DATE '2026-03-01', TIMESTAMPTZ '2026-03-01 10:00:00+00'), "
                                                "('x''; DROP TABLE people;--', DATE '2026-04-01', TIMESTAMPTZ '2026-04-01 10:00:00+00'), "
                                                "('plain', DATE '2026-05-01', NULL)")])
        (jdbc/query {:connection conn} ["FROM quack_serve('quack:localhost:19495', token := 'test-token')"])
        (mt/with-temp [:model/Database db    {:engine  :duckdb
                                              :details {:database_file client
                                                        :init_sql      (str "INSTALL quack; LOAD quack; "
                                                                            "ATTACH IF NOT EXISTS 'quack:localhost:19495' "
                                                                            "AS remote (TOKEN 'test-token');")}}
                       :model/Table    table {:db_id (:id db), :name "people", :schema "quack:remote"}
                       :model/Field    name  {:table_id (:id table), :name "name", :base_type :type/Text, :database_type "VARCHAR"}
                       :model/Field    born  {:table_id (:id table), :name "born", :base_type :type/Date, :database_type "DATE"}
                       :model/Field    seen  {:table_id (:id table), :name "seen", :base_type :type/DateTimeWithTZ, :database_type "TIMESTAMP WITH TIME ZONE"}]
          (try
            (let [n (fn [filter-clause]
                      (-> (qp/process-query {:database (:id db)
                                             :type     :query
                                             :query    {:source-table (:id table), :aggregation [[:count]], :filter filter-clause}})
                          :data :rows ffirst))]
              (are [expected filter-clause] (= expected (n filter-clause))
                1 [:= [:field (:id name) nil] "O'Brien"]
                1 [:= [:field (:id name) nil] "x'; DROP TABLE people;--"]
                0 [:= [:field (:id name) nil] "' OR '1'='1"]
                2 [:= [:field (:id name) nil] "O'Brien" "plain"]
                1 [:contains [:field (:id name) nil] "'; DROP"]
                1 [:= [:field (:id born) nil] "2026-03-01"]
                2 [:between [:field (:id born) nil] "2026-03-15" "2026-05-01"]
                1 [:> [:field (:id seen) nil] "2026-03-15T00:00:00Z"]
                1 [:is-null [:field (:id seen) nil]]
                3 [:not-null [:field (:id name) nil]]))
            (finally
              (sql-jdbc.conn/invalidate-pool-for-db! (:id db)))))))))
