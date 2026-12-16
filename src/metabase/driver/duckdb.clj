(ns metabase.driver.duckdb
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.sql-jdbc.common :as sql-jdbc.common]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.log :as log])
  (:import
   (java.sql
    Connection
    PreparedStatement
    ResultSet
    ResultSetMetaData
    Statement
    Time
    Types)
   (java.time LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime)
   (java.time.temporal ChronoField)))

(set! *warn-on-reflection* true)

;; Track initialized connections using WeakHashMap keyed by connection identity.
;; This ensures init SQL runs on each new connection from the pool, while avoiding
;; redundant execution on reused connections. WeakHashMap allows GC of closed connections.
(def ^:private initialized-connections
  (java.util.Collections/synchronizedMap (java.util.WeakHashMap.)))

(defn- connection-initialized?
  "Check if init SQL has already been executed on this specific connection instance."
  [^Connection conn]
  (.containsKey initialized-connections conn))

(defn- mark-connection-initialized!
  "Mark a connection as having had init SQL executed."
  [^Connection conn]
  (.put initialized-connections conn true))

(defn- already-attached-error?
  "Check if the error is due to a database already being attached.
   This is expected when C3P0 reuses connections or wraps them in new proxies."
  [^Throwable e]
  (let [msg (str/lower-case (str (.getMessage e)))]
    (or (str/includes? msg "already attached")
        (and (str/includes? msg "attach")
             (str/includes? msg "already exists")))))

(defn- ensure-init-sql!
  "Execute init SQL on a connection if it hasn't been executed yet.
   This is safe to call multiple times on the same connection.

   Handles ATTACH failures caused by the database already being attached, which
   can happen when C3P0 reuses underlying connections but wraps them in new
   proxy objects."
  [^Connection conn init-sql]
  (when (and init-sql
             (seq (str/trim init-sql))
             (not (connection-initialized? conn)))
    (log/infof "Executing DuckDB init SQL on connection...")
    (try
      (with-open [stmt (.createStatement conn)]
        (.execute stmt init-sql))
      (mark-connection-initialized! conn)
      (log/tracef "Successfully executed DuckDB init SQL")
      (catch Throwable e
        (if (already-attached-error? e)
          (do
            (log/tracef "DuckDB database already attached, marking connection as initialized")
            (mark-connection-initialized! conn))
          (do
            (log/errorf e "Failed to execute DuckDB init SQL")
            (throw e)))))))

(driver/register! :duckdb, :parent :sql-jdbc)

(doseq [[feature supported?] {:metadata/key-constraints      false  ;; fetching metadata about foreign key constraints is not supported, but JOINs generally are.
                              :upload-with-auto-pk           false
                              :regex/lookaheads-and-lookbehinds false  ;; DuckDB's regex engine is RE2, which has neither
                              :datetime-diff                 true}]
  (defmethod driver/database-supports? [:duckdb feature] [_driver _feature _db] supported?))

(defmethod sql-jdbc.conn/data-source-name :duckdb
  [_driver details]
  ((some-fn :database_file)
   details))

(def premium-features-namespace
  (try
    (require '[metabase.premium-features.core :as premium-features])    ;; For Metabase 0.52 or after
    'metabase.premium-features.core
    (catch Exception _
      (try
        (require '[metabase.public-settings.premium-features :as premium-features])   ;; For Metabase < 0.52
        'metabase.public-settings.premium-features
        (catch Exception e
          (throw (ex-info "Could not load either premium features namespace"
                          {:error e})))))))

(defn- is-hosted?  []
  (let [premium-feature-ns (find-ns premium-features-namespace)]
    ((ns-resolve premium-feature-ns 'is-hosted?))))

(defn- get-motherduck-token [details-map]
  (try
    ;; For Metabase 0.55 or after
    ((requiring-resolve 'metabase.secrets.models.secret/value-as-string) :duckdb details-map "motherduck_token")
    (catch Exception _
      (try
        ;; For Metabase < 0.55
        ((requiring-resolve 'metabase.models.secret/value-as-string) :duckdb details-map "motherduck_token")
        (catch Exception _
          ;; For Metabase < 0.52
          (or (-> ((requiring-resolve 'metabase.models.secret/db-details-prop->secret-map) details-map "motherduck_token")
                  ((requiring-resolve 'metabase.models.secret/value->string)))
              ((requiring-resolve 'metabase.models.secret/get-secret-string) details-map "motherduck_token")))))))

(defn- database-file-path-split [database_file]
  (let [url-parts (str/split database_file #"\?")]
    (if (= 2 (count url-parts))
      (let [database-file (first url-parts)
            additional-options (second url-parts)]
        [database-file additional-options])
      [database_file ""])))

(defn- temp-directory
  "Directory DuckDB may spill to. `<database file>.tmp` is only a usable directory for plain
   file paths: for URL-style paths (`md:`, `ducklake:`, ...) and `:memory:` both this and
   DuckDB's own default produce a bogus path, so spilling queries fail with
   `Failed to create directory \"ducklake:...\"`. Those get a per-database directory under
   `java.io.tmpdir` instead. A single leading letter (`C:\\...`) is a Windows drive, not a scheme."
  [database_file_base]
  (if (and (seq database_file_base)
           (not (str/starts-with? database_file_base ":memory:"))
           (not (re-find #"^[A-Za-z][A-Za-z0-9+.-]+:" database_file_base)))
    (str database_file_base ".tmp")
    (let [slug (str/replace database_file_base #"[^A-Za-z0-9._-]" "_")
          slug (subs slug 0 (min 40 (count slug)))]
      (str (io/file (System/getProperty "java.io.tmpdir")
                    (format "metabase-duckdb-%s-%08x.tmp" slug (hash database_file_base)))))))

(defn- remove-internal-connection-keys
  "Metabase annotates effective connection details with internal keys that should
   not be forwarded to DuckDB as JDBC properties."
  [details]
  (m/filter-keys
   (fn [k]
     (not (or (#{:connection-pool-type "connection-pool-type"
                 :destination-database "destination-database"
                 :let-user-control-scheduling "let-user-control-scheduling"} k)
              (and (keyword? k) (some? (namespace k)))
              (and (string? k) (or (str/starts-with? k "metabase.")
                                   (str/starts-with? k "metabase/"))))))
   details))

(defn- jdbc-spec
  "Creates a spec for `clojure.java.jdbc` to use for connecting to DuckDB via JDBC from the given `opts`"
  [{:keys [database_file, read_only, allow_unsigned_extensions, old_implicit_casting,
           motherduck_token, memory_limit, azure_transport_option_type, attach_mode], :as details}]
  (let [[database_file_base database_file_additional_options] (database-file-path-split database_file)
        motherduck? (boolean (re-find #"^md:" (or database_file "")))]
    (-> details
        remove-internal-connection-keys
        (merge
         {:classname         "org.duckdb.DuckDBDriver"
          :subprotocol       "duckdb"
          ;; DuckDB keeps one instance per database path and fails with "Can't open a connection to same database file
          ;; with a different configuration" if the path is opened again with other settings (a new token, say) while
          ;; that instance is alive. The MotherDuck extension keeps the instance alive for 15 minutes after its last
          ;; connection closes, so without a workaround users could not change a MotherDuck database's connection
          ;; details: validating the new details would hit that error. To avoid it we append a `cache_bust` parameter to
          ;; the path, so changed details get a different path and DuckDB opens a fresh instance instead of reusing the
          ;; old one. The TTL of 0 frees each instance as soon as its last connection closes.
          ;; Any value that differs between details would avoid the error, but a random one would break Metabase:
          ;; it hashes this spec to decide whether the pool is stale, so the pool would be invalidated on every
          ;; connection checkout, causing instances to churn all the time. Hence a hash of the details: stable
          ;; while they are unchanged, different once they change.
          :subname           (cond-> (or database_file "")
                               motherduck? (str (if (str/includes? database_file "?") "&" "?")
                                                (format "cache_bust=%08x" (hash (remove-internal-connection-keys details)))))
          "custom_user_agent" (str "metabase" (if (is-hosted?) " metabase-cloud" ""))
          "temp_directory"   (temp-directory database_file_base)
          "jdbc_stream_results" "true"}
         (when (some? read_only)
           {"duckdb.read_only" (str read_only)})
         (when old_implicit_casting
           {"old_implicit_casting" (str old_implicit_casting)})
         (when memory_limit
           {"memory_limit" (str memory_limit)})
         (when azure_transport_option_type
           {"azure_transport_option_type" (str azure_transport_option_type)})
         (when allow_unsigned_extensions
           {"allow_unsigned_extensions" (str allow_unsigned_extensions)})
         (when motherduck?
            ;; attach_mode option is not settable by the user, it's always single mode when
            ;; using motherduck, but in tests we need to be able to connect to motherduck in
            ;; workspace mode, so it's handled here.
           {"motherduck_attach_mode"  (or attach_mode "single")    ;; when connecting to MotherDuck, explicitly connect to a single database
            "motherduck_dbinstance_inactivity_ttl" "0s"})
         (when (seq motherduck_token)     ;; Only configure the option if token is provided
           {"motherduck_token" motherduck_token})
         (sql-jdbc.common/additional-options->map (:additional-options details) :url)
         (sql-jdbc.common/additional-options->map database_file_additional_options :url))
        ;; remove fields from the metabase config that do not directly go into the jdbc spec
        (dissoc :database_file :read_only :port :engine :allow_unsigned_extensions
                :old_implicit_casting :motherduck_token :memory_limit :azure_transport_option_type
                :advanced-options :additional-options :attach_mode :init_sql :inline_parameters))))

(defn- remove-keys-with-prefix [details prefix]
  (apply dissoc details (filter #(str/starts-with? (name %) prefix) (keys details))))

(defmethod sql-jdbc.conn/connection-details->spec :duckdb
  [_ details-map]
  (-> details-map
      (merge {:motherduck_token (get-motherduck-token details-map)})
      (remove-keys-with-prefix "motherduck_token-")
      jdbc-spec))

(defn- same-file-different-config-error?
  "DuckDB allows one instance per database file per process: opening the same file with
   changed settings (e.g. read-only toggled on a database file) is refused while the old instance
   has open connections."
  [^Throwable e]
  (boolean (some #(some-> (ex-message %) (str/includes? "with a different configuration"))
                 (take-while some? (iterate #(.getCause ^Throwable %) e)))))

(defn- database-ids-with-file
  "Ids of saved DuckDB databases whose details point at `database-file`."
  [database-file]
  (let [select (requiring-resolve 'toucan2.core/select)]
    (for [db (select :model/Database :engine "duckdb")
          :when (= database-file (get-in db [:details :database_file]))]
      (:id db))))

(defmethod driver/can-connect? :duckdb
  [driver details]
  (try
    (sql-jdbc.conn/can-connect? driver details)
    (catch Throwable e
      (let [db-ids (when (same-file-different-config-error? e)
                     (seq (database-ids-with-file (:database_file details))))]
        (when-not db-ids
          (throw e))
        ;; The user is saving changed details (e.g. read-only toggled) for a database file this
        ;; process already holds open. Validation runs before the save, so without
        ;; recycling the old pools here the new details could never be validated, let
        ;; alone saved.
        (log/warnf "Recycling connection pool(s) of database(s) %s to validate changed connection details; queries running at this moment will be interrupted"
                   (str/join ", " db-ids))
        (doseq [id db-ids]
          (sql-jdbc.conn/invalidate-pool-for-db! id))
        ;; c3p0 closes the evicted connections on helper threads, so the old instance can
        ;; outlive invalidate-pool-for-db! by a moment; keep retrying while it does.
        (loop [attempts-left 20]
          (let [result (try
                         (sql-jdbc.conn/can-connect? driver details)
                         (catch Throwable retry-e
                           (when-not (and (pos? attempts-left) (same-file-different-config-error? retry-e))
                             (throw retry-e))
                           ::old-instance-still-open))]
            (if (= result ::old-instance-still-open)
              (do (Thread/sleep 250)
                  (recur (dec attempts-left)))
              result)))))))

(defmethod sql-jdbc.execute/do-with-connection-with-options :duckdb
  [driver db-or-id-or-spec {:keys [^String session-timezone report-timezone] :as options} f]
  ;; First use the parent implementation to get the connection with standard options
  (sql-jdbc.execute/do-with-resolved-connection
   driver
   db-or-id-or-spec
   options
   (fn [^Connection conn]
     ;; Execute init SQL on this connection if not already done.
     ;; Uses per-connection tracking to ensure init SQL runs on each new connection
     ;; from the pool, which is critical for DuckLake attachments that are session-scoped.
     (when (not (sql-jdbc.execute/recursive-connection?))
       (when-let [init-sql (-> db-or-id-or-spec :details :init_sql)]
         (ensure-init-sql! conn init-sql)))
     ;; Set the timezone here rather than as a connection property: TimeZone comes from the
     ;; icu extension, and passing it at startup makes the whole connection fail when icu
     ;; cannot be autoloaded (air-gapped installs). Failing here costs only the setting --
     ;; but the session then runs in the JVM's zone, which silently shifts timestamps with
     ;; a time zone, so say so. Without icu there is no way to pin the zone at all.
     (when (not (sql-jdbc.execute/recursive-connection?))
       (let [timezone-to-use (or report-timezone session-timezone "UTC")]
         (try
           (with-open [stmt (.createStatement conn)]
             (.execute stmt (format "SET TimeZone='%s';" timezone-to-use)))
           (catch Throwable e
             (log/warnf e "Could not set DuckDB TimeZone to '%s'; this connection will use the server timezone instead"
                        timezone-to-use)))))
     ;; Call the function with the configured connection
     (f conn))))

(defmethod sql-jdbc.execute/set-timezone-sql :duckdb [_]
  "SET GLOBAL TimeZone=%s;")

(def ^:private database-type->base-type
  (sql-jdbc.sync/pattern-based-database-type->base-type
   ;; First match wins. Nested types arrive as their full definition, e.g. STRUCT(started_at TIMESTAMP), so they and
   ;; the names that merely contain a scalar type name (INTERVAL, POINT_2D) go before the substring-matched scalars.
   [[#"\[\d*\]$"                 :type/Array]
    [#"^(?:STRUCT|MAP)\("        :type/Dictionary]
    [#"^UNION\("                 :type/*]
    [#"^ENUM\("                  :type/Text]
    [#"^INTERVAL$"               :type/*]
    [#"^BIGNUM$"                 :type/BigInteger]
    [#"_2D$"                     :type/*]          ; spatial extension: POINT_2D, LINESTRING_2D, POLYGON_2D, BOX_2D
    [#"^TIME WITH TIME ZONE$"    :type/TimeWithTZ]
    [#"BOOLEAN"                  :type/Boolean]
    [#"BOOL"                     :type/Boolean]
    [#"LOGICAL"                  :type/Boolean]
    [#"HUGEINT"                  :type/BigInteger]
    [#"UBIGINT"                  :type/BigInteger]
    [#"BIGINT"                   :type/BigInteger]
    [#"INT8"                     :type/BigInteger]
    [#"LONG"                     :type/BigInteger]
    [#"INT4"                     :type/Integer]
    [#"SIGNED"                   :type/Integer]
    [#"INT2"                     :type/Integer]
    [#"SHORT"                    :type/Integer]
    [#"INT1"                     :type/Integer]
    [#"UINTEGER"                 :type/Integer]
    [#"USMALLINT"                :type/Integer]
    [#"UTINYINT"                 :type/Integer]
    [#"INTEGER"                  :type/Integer]
    [#"SMALLINT"                 :type/Integer]
    [#"TINYINT"                  :type/Integer]
    [#"INT"                      :type/Integer]
    [#"DECIMAL"                  :type/Decimal]
    [#"DOUBLE"                   :type/Float]
    [#"FLOAT8"                   :type/Float]
    [#"NUMERIC"                  :type/Float]
    [#"REAL"                     :type/Float]
    [#"FLOAT4"                   :type/Float]
    [#"FLOAT"                    :type/Float]
    [#"VARCHAR"                  :type/Text]
    [#"BPCHAR"                   :type/Text]
    [#"CHAR"                     :type/Text]
    [#"TEXT"                     :type/Text]
    [#"STRING"                   :type/Text]
    [#"JSON"                     :type/JSON]
    [#"BLOB"                     :type/*]
    [#"BYTEA"                    :type/*]
    [#"VARBINARY"                :type/*]
    [#"BINARY"                   :type/*]
    [#"UUID"                     :type/UUID]
    [#"TIMESTAMPTZ"              :type/DateTimeWithTZ]
    [#"TIMESTAMP WITH TIME ZONE" :type/DateTimeWithTZ]
    [#"DATETIME"                 :type/DateTime]
    [#"TIMESTAMP_S"              :type/DateTime]
    [#"TIMESTAMP_MS"             :type/DateTime]
    [#"TIMESTAMP_NS"             :type/DateTime]
    [#"TIMESTAMP"                :type/DateTime]
    [#"DATE"                     :type/Date]
    [#"TIME"                     :type/Time]
    [#"GEOMETRY"                 :type/*]]))

(defmethod sql-jdbc.sync/database-type->base-type :duckdb
  [_ field-type]
  (database-type->base-type field-type))

;;; Inline parameters.
;;;
;;; A quack catalog pushes the whole statement down to the server, and the quack client of DuckDB 2.0.1 ships the
;;; `?` placeholders of a prepared statement without their values (duckdb/duckdb-quack#323):
;;;
;;;    Invalid Input Error: Values were not provided for the following parameters: 1
;;;
;;; Metabase binds every string and temporal value, so string and date filters, dashboard filters, native query
;;; variables, field filters and filter type-ahead all fail against a quack server. For those connections the
;;; values are compiled into the SQL as literals instead, with the mechanism Metabase has for databases without
;;; JDBC parameters (Athena, Spark SQL): [[driver/*compile-with-inline-parameters*]], which renders every value
;;; through [[sql.qp/inline-value]]. The query then has no parameters and runs as a plain `Statement`.
;;;
;;; Once a released client has the fix, [[quack-connection?]] can go; the `inline_parameters` property and the
;;; DuckDB literal formats below are worth keeping on their own.

(defn- quack-connection?
  [{:keys [database_file init_sql]}]
  (boolean (some #(re-find #"(?i)\bquack:" (str %)) [database_file init_sql])))

(defn- inline-parameters?
  "Whether queries of the database being compiled carry their values as SQL literals instead of JDBC parameters:
   when the `inline_parameters` connection property is on, or when the connection attaches a quack server."
  []
  (boolean
   (when (driver-api/initialized?)
     (let [details (:details (driver-api/database (driver-api/metadata-provider)))]
       (or (true? (:inline_parameters details))
           (quack-connection? details))))))

(defmethod sql.qp/format-honeysql :duckdb
  [driver honeysql-form]
  (binding [driver/*compile-with-inline-parameters* (or driver/*compile-with-inline-parameters* (inline-parameters?))]
    ((get-method sql.qp/format-honeysql :sql) driver honeysql-form)))

;; Strings: DuckDB string literals have no escape character (backslash is an ordinary character, there is no
;; setting that changes this), so doubling the single quote is the complete escaping rule. Stated here instead of
;; inherited from Honey SQL because it is what stands between a filter value and the SQL text. A NUL cannot be
;; part of a statement, so it is refused rather than passed on.
(defmethod sql.qp/inline-value [:duckdb String]
  [_driver ^String s]
  (when (str/includes? s "\u0000")
    (throw (ex-info "A text value with a NUL character cannot be sent to DuckDB as a literal" {})))
  (str \' (str/replace s "'" "''") \'))

;; The :sql defaults put a space before the UTC offset ('2026-03-01 00:00:00.000 +00:00'), which DuckDB reads as a
;; time zone name and rejects (Unknown TimeZone '+00:00'). ZonedDateTime goes through OffsetDateTime.
(defmethod sql.qp/inline-value [:duckdb OffsetDateTime]
  [_driver t]
  (format "timestamp with time zone '%s'" (t/format "yyyy-MM-dd HH:mm:ss.SSSSSSxxx" t)))

(defmethod sql.qp/inline-value [:duckdb OffsetTime]
  [_driver t]
  (format "time with time zone '%s'" (t/format "HH:mm:ss.SSSSSSxxx" t)))

(defmethod sql.qp/inline-value [:duckdb LocalDateTime]
  [_driver t]
  (format "timestamp '%s'" (t/format "yyyy-MM-dd HH:mm:ss.SSSSSS" t)))

(defmethod sql.qp/inline-value [:duckdb LocalTime]
  [_driver t]
  (format "time '%s'" (t/format "HH:mm:ss.SSSSSS" t)))

(defn- local-time-to-time [^LocalTime lt]
  (Time. (.getLong lt ChronoField/MILLI_OF_DAY)))

(defmethod sql-jdbc.execute/set-parameter [:duckdb LocalDate]
  [_ ^PreparedStatement prepared-statement i t]
  (.setObject prepared-statement i (t/local-date-time t (t/local-time 0))))

(defmethod sql-jdbc.execute/set-parameter [:duckdb LocalTime]
  [_ ^PreparedStatement prepared-statement i t]
  (.setObject prepared-statement i (local-time-to-time t)))

(defmethod sql-jdbc.execute/set-parameter [:duckdb OffsetTime]
  [_ ^PreparedStatement prepared-statement i ^OffsetTime t]
  (let [adjusted-tz  (local-time-to-time (t/local-time (t/with-offset-same-instant t (t/zone-offset 0))))]
    (.setObject prepared-statement i adjusted-tz)))

(defmethod sql-jdbc.execute/set-parameter [:duckdb String]
  [_ ^PreparedStatement prepared-statement i t]
  (.setObject prepared-statement i t))

;; .getObject of DuckDB (v0.4.0) does't handle the java.time.LocalDate but sql.Date only,
;; so get the sql.Date from DuckDB and convert it to java.time.LocalDate
(defmethod sql-jdbc.execute/read-column-thunk [:duckdb Types/DATE]
  [_ ^ResultSet rs _rsmeta ^Integer i]
  (fn []
    (when-let [sqlDate (.getDate rs i)]
      (.toLocalDate sqlDate))))

;; .getObject of DuckDB (v0.4.0) does't handle the java.time.LocalTime but sql.Time only,
;; so get the sql.Time from DuckDB and convert it to java.time.LocalTime
(defmethod sql-jdbc.execute/read-column-thunk [:duckdb Types/TIME]
  [_ ^ResultSet rs _rsmeta ^Integer i]
  (fn []
    (when-let [sql-time-string (.getString rs i)]
      (LocalTime/parse sql-time-string))))

;; override the sql-jdbc.execute/read-column-thunk for TIMESTAMP based on
;; DuckDB JDBC implementation.
(defmethod sql-jdbc.execute/read-column-thunk [:duckdb Types/TIMESTAMP]
  [_ ^ResultSet rs _ ^Integer i]
  (fn []
    (when-let [t (.getTimestamp rs i)]
      (t/local-date-time t))))

;; date processing for aggregation
(defmethod driver/db-start-of-week :duckdb [_] :monday)

(defmethod sql.qp/add-interval-honeysql-form :duckdb
  [driver hsql-form amount unit]
  (if (= unit :quarter)
    (recur driver hsql-form (* amount 3) :month)
    (h2x/+ (h2x/->timestamp-with-time-zone hsql-form) [:raw (format "(INTERVAL '%d' %s)" (int amount) (name unit))])))

(defmethod sql.qp/date [:duckdb :default]         [_ _ expr] expr)
(defmethod sql.qp/date [:duckdb :minute]          [_ _ expr] [:date_trunc (h2x/literal :minute) expr])
(defmethod sql.qp/date [:duckdb :minute-of-hour]  [_ _ expr] [:minute expr])
(defmethod sql.qp/date [:duckdb :hour]            [_ _ expr] [:date_trunc (h2x/literal :hour) expr])
(defmethod sql.qp/date [:duckdb :hour-of-day]     [_ _ expr] [:hour expr])
(defmethod sql.qp/date [:duckdb :day]             [_ _ expr] [:date_trunc (h2x/literal :day) expr])
(defmethod sql.qp/date [:duckdb :day-of-month]    [_ _ expr] [:day expr])
(defmethod sql.qp/date [:duckdb :day-of-year]     [_ _ expr] [:dayofyear expr])

(defmethod sql.qp/date [:duckdb :day-of-week]
  [driver _ expr]
  (sql.qp/adjust-day-of-week driver [:isodow expr]))

(defmethod sql.qp/date [:duckdb :week]
  [driver _ expr]
  (sql.qp/adjust-start-of-week driver (partial conj [:date_trunc] (h2x/literal :week)) expr))

(defmethod sql.qp/date [:duckdb :month]           [_ _ expr] [:date_trunc (h2x/literal :month) expr])
(defmethod sql.qp/date [:duckdb :month-of-year]   [_ _ expr] [:month expr])
(defmethod sql.qp/date [:duckdb :quarter]         [_ _ expr] [:date_trunc (h2x/literal :quarter) expr])
(defmethod sql.qp/date [:duckdb :quarter-of-year] [_ _ expr] [:quarter expr])
(defmethod sql.qp/date [:duckdb :year]            [_ _ expr] [:date_trunc (h2x/literal :year) expr])

(defmethod sql.qp/datetime-diff [:duckdb :year]
  [_driver _unit x y]
  [:datesub (h2x/literal :year) (h2x/cast "date" x) (h2x/cast "date" y)])

(defmethod sql.qp/datetime-diff [:duckdb :quarter]
  [_driver _unit x y]
  [:datesub (h2x/literal :quarter) (h2x/cast "date" x) (h2x/cast "date" y)])

(defmethod sql.qp/datetime-diff [:duckdb :month]
  [_driver _unit x y]
  [:datesub (h2x/literal :month) (h2x/cast "date" x) (h2x/cast "date" y)])

(defmethod sql.qp/datetime-diff [:duckdb :week]
  [_driver _unit x y]
  (h2x// [:datesub (h2x/literal :day) (h2x/cast "date" x) (h2x/cast "date" y)] 7))

(defmethod sql.qp/datetime-diff [:duckdb :day]
  [_driver _unit x y]
  [:datesub (h2x/literal :day) (h2x/cast "date" x) (h2x/cast "date" y)])

(defmethod sql.qp/datetime-diff [:duckdb :hour]
  [_driver _unit x y]
  [:datesub (h2x/literal :hour) x y])

(defmethod sql.qp/datetime-diff [:duckdb :minute]
  [_driver _unit x y]
  [:datesub (h2x/literal :minute) x y])

(defmethod sql.qp/datetime-diff [:duckdb :second]
  [_driver _unit x y]
  [:datesub (h2x/literal :second) x y])

(defmethod sql.qp/unix-timestamp->honeysql [:duckdb :seconds]
  [_ _ expr]
  [:to_timestamp (h2x/cast :DOUBLE expr)])

(defmethod sql.qp/->honeysql [:duckdb :regex-match-first]
  [driver clause]
  ;; Metabase 0.65 put an options map ahead of the arguments
  (let [[arg pattern] (take-last 2 clause)]
    [:regexp_extract (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver pattern)]))

(defmethod sql.qp/cast-temporal-string [:duckdb :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _coercion-strategy expr]
  [:strptime expr (h2x/literal "%Y%m%d%H%M%S")])

;; empty result set for queries without result (like insert...)
(defn- empty-rs []
  (reify
    ResultSet
    (getMetaData [_]
      (reify
        ResultSetMetaData
        (getColumnCount [_] 1)
        (getColumnLabel [_ _idx] "WARNING")
        (getColumnTypeName [_ _] "CHAR")
        (getColumnType [_ _] Types/CHAR)))
    (next [_] false)
    (close [_])))

;; override native execute-statement! to make queries that does't returns ResultSet

(defmethod sql-jdbc.execute/execute-statement! :duckdb
  [_driver ^Statement stmt ^String sql]
  (if (.execute stmt sql)
    (.getResultSet stmt)
    (empty-rs)))

(defn- is_motherduck
  [database_file]
  (and (seq (re-find #"^md:" database_file)) (> (count database_file) 3)))

(defn- motherduck_db_name
  [database_file]
  (subs database_file 3))

;; Creates a new connection to the same DuckDB instance to avoid deadlocks during concurrent operations.
;; context: observed in tests that sometimes multiple syncs can be triggered on the same db at the same time,
;; (and potentially the deletion of the local duckdb file) that results in bad_weak_ptr errors on the duckdb
;; connection object and deadlocks, so creating a lightweight clone of the connection to the same duckdb
;; instance to avoid deadlocks.
(defn- clone-raw-connection [connection]
  (let [c3p0-conn (cast com.mchange.v2.c3p0.C3P0ProxyConnection connection)
        clone-method (.getMethod org.duckdb.DuckDBConnection "duplicate" (into-array Class []))
        raw-conn-token com.mchange.v2.c3p0.C3P0ProxyConnection/RAW_CONNECTION
        args (into-array Object [])]
    (.rawConnectionOperation c3p0-conn clone-method raw-conn-token args)))

(defn- quack-databases
  "Names of the attached quack catalogs. Their tables and columns are fetched from the server through the catalog's
   query macro: DuckDB 1.5 listed nothing for them in information_schema."
  [conn]
  (map :database_name
       (jdbc/query {:connection conn} ["select database_name from duckdb_databases() where type = 'quack'"])))

(defn- quack-remote-query
  "Runs sql on the server behind the quack catalog db."
  [conn db sql]
  (jdbc/query {:connection conn} [(format "select * from \"%s\".query('%s')"
                                          (str/replace db "\"" "\"\"") (str/replace sql "'" "''"))]))

(def ^:private quack-schema-prefix "quack:")

(defn- quack-catalog
  "The quack catalog behind a schema the sync recorded for one of its tables, nil for any other schema."
  [schema]
  (when (and schema (str/starts-with? schema quack-schema-prefix))
    (subs schema (count quack-schema-prefix))))

(defn- quack-tables
  "Tables in the default schema of each quack server's current database, recorded under a \"quack:<catalog>\"
   schema so the query compiler can tell them apart (see the identifier method below)."
  [conn]
  (for [db (quack-databases conn)
        {:keys [table_name comment]}
        (quack-remote-query conn db (str "select table_name, comment from duckdb_tables() where not internal "
                                         "and database_name = current_database() and schema_name = current_schema()"))]
    {:name table_name :schema (str quack-schema-prefix db) :description comment}))

(defn- fields-from-quack
  "Columns of table_name in the default schema of the quack catalog db, from the server."
  [driver conn db table_name]
  (set
   (for [[idx {:keys [column_name data_type comment]}]
         (m/indexed (quack-remote-query conn db (format (str "select column_name, data_type, comment from duckdb_columns() "
                                                             "where database_name = current_database() "
                                                             "and schema_name = current_schema() and table_name = '%s' "
                                                             "order by column_index")
                                                        (str/replace table_name "'" "''"))))
         :let [base-type (sql-jdbc.sync/database-type->base-type driver (keyword data_type))]
         :when (some? base-type)]
     {:name              column_name
      :database-type     data_type
      :base-type         base-type
      :database-position idx
      :field-comment     comment})))

(defmethod sql.qp/->honeysql [:duckdb ::h2x/identifier]
  [_driver [tag identifier-type components :as identifier]]
  ;; A quack catalog binds only the bare table name, so a table synced under a "quack:<catalog>" schema is
  ;; addressed as catalog.table and its columns are qualified by the table alone, without the schema.
  (if-let [catalog (quack-catalog (first components))]
    [tag identifier-type (case identifier-type
                           :table (into [catalog] (rest components))
                           :field (vec (rest components))
                           components)]
    identifier))

(defmethod driver/describe-database* :duckdb
  [driver database]
  (let
   [database_file (get (get database :details) :database_file)
    database_file (first (database-file-path-split database_file))  ;; remove additional options in connection string
    init-sql (-> database :details :init_sql)
    get_tables_query (str "select table_catalog, table_schema, table_name, table_comment from information_schema.tables where table_catalog not like '__ducklake_metadata%' "
                          "and table_schema not in ('information_schema', 'pg_catalog') "
                          ;; quack-tables records these under their own schema; DuckDB 2.0 started listing them here too
                          "and table_catalog not in (select database_name from duckdb_databases() where type = 'quack') "
                               ;; Additionally filter by db_name if connecting to MotherDuck, since
                               ;; multiple databases can be attached and information about the
                               ;; non-target database will be present in information_schema.
                          (if (is_motherduck database_file)
                            (let [db_name_without_md (motherduck_db_name database_file)]
                              (format "and table_catalog = '%s' " db_name_without_md))
                            ""))]
    {:tables
     (sql-jdbc.execute/do-with-connection-with-options
      driver database nil
      (fn [conn]
        ;; The clone is a raw connection outside the pool: left open it keeps the DuckDB instance alive, which
        ;; then refuses to reopen with changed details (see can-connect?).
        (with-open [^java.sql.Connection cloned-conn (clone-raw-connection conn)]
          ;; Cloned connections don't inherit attachments, so we must run init SQL on them too.
          ;; This is critical for DuckLake where the catalog attachment is session-scoped.
          (ensure-init-sql! cloned-conn init-sql)
          (into
           (set
            (for [{:keys [table_catalog table_schema table_name table_comment]}
                  (jdbc/query {:connection cloned-conn}
                              [get_tables_query])]
              {:name table_name
               :schema table_schema
               :description table_comment}))
           (quack-tables cloned-conn)))))}))

(defn- split-composite-schema
  "Splits a composite schema 'catalog.schema' into [catalog schema].
   If there's no dot, returns [nil schema] for backwards compatibility."
  [composite-schema]
  (if (and composite-schema (str/includes? composite-schema "."))
    (let [idx (str/index-of composite-schema ".")]
      [(subs composite-schema 0 idx) (subs composite-schema (inc idx))])
    [nil composite-schema]))

(defn- qualified-table-ref
  "Build a SQL table reference from an optional catalog, schema, and table name."
  [catalog schema table_name]
  (if catalog
    (format "%s.%s.\"%s\"" catalog schema table_name)
    (format "%s.\"%s\"" schema table_name)))

(defn- fields-from-describe
  "Fallback: get fields via DESCRIBE SELECT * FROM table. Works for Iceberg and other
   extensions that don't populate information_schema.columns."
  [driver conn schema table_name]
  (let [[catalog actual-schema] (split-composite-schema schema)
        query (format "DESCRIBE SELECT * FROM %s" (qualified-table-ref catalog actual-schema table_name))
        results (jdbc/query {:connection conn} [query])]
    (set
     (for [[idx {column_name :column_name, data_type :column_type}] (m/indexed results)
           :let [base-type (sql-jdbc.sync/database-type->base-type driver (keyword data_type))]
           :when (some? base-type)]
       {:name              column_name
        :database-type     data_type
        :base-type         base-type
        :database-position idx}))))

(defmethod driver/describe-table :duckdb
  [driver database {table_name :name, schema :schema}]
  (let [database_file (get (get database :details) :database_file)
        database_file (first (database-file-path-split database_file))  ;; remove additional options in connection string
        init-sql (-> database :details :init_sql)
        [catalog actual-schema] (split-composite-schema schema)
        get_columns_query (str
                           (format
                            "select * from information_schema.columns where table_name = '%s' and table_schema = '%s' and table_catalog not like '__ducklake_metadata%%' "
                            table_name actual-schema)
                           (if catalog
                             (format "and table_catalog = '%s' " catalog)
                                  ;; Additionally filter by db_name if connecting to MotherDuck, since
                                  ;; multiple databases can be attached and information about the
                                  ;; non-target database will be present in information_schema.
                             (if (is_motherduck database_file)
                               (let [db_name_without_md (motherduck_db_name database_file)]
                                 (format "and table_catalog = '%s' " db_name_without_md))
                               "")))]
    {:name   table_name
     :schema schema
     :fields
     (sql-jdbc.execute/do-with-connection-with-options
      driver database nil
      (fn [conn]
        (with-open [^java.sql.Connection cloned-conn (clone-raw-connection conn)]
          (let [;; Cloned connections don't inherit attachments, so we must run init SQL on them too.
                _ (ensure-init-sql! cloned-conn init-sql)
                catalog (quack-catalog schema)
                results (when-not catalog (jdbc/query {:connection cloned-conn} [get_columns_query]))
                info-schema-fields
                (set
                 (for [[idx {column_name :column_name, data_type :data_type, column_comment :column_comment}] (m/indexed results)
                       :let [base-type (sql-jdbc.sync/database-type->base-type driver (keyword data_type))]
                       :when (some? base-type)]
                   {:name              column_name
                    :database-type     data_type
                    :base-type         base-type
                    :database-position idx
                    :field-comment     column_comment}))]
            (or (not-empty info-schema-fields)
                (when catalog (fields-from-quack driver cloned-conn catalog table_name))
                (do
                  (log/infof "No columns found in information_schema for %s.%s, falling back to DESCRIBE"
                             schema table_name)
                  (fields-from-describe driver cloned-conn schema table_name)))))))}))

