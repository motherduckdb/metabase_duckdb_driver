(ns metabase.driver.duckdb-motherduck
  "Test-only driver: runs the suite with the DuckDB driver against MotherDuck. Not named `:motherduck`, which is
  Metabase's own driver."
  (:require
   [metabase.driver :as driver]
   [metabase.test.initialize.plugins :as initialize.plugins]))

(driver/register! :duckdb-motherduck, :parent :duckdb)

;; Metabase loads plugin manifests only for the drivers under test, and this one has none of its own: without the
;; parent's, there are no connection properties to inherit.
(initialize.plugins/init-test-drivers! [:duckdb])
