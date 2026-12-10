(ns metabase.driver.duckdb-motherduck
  "Test-only driver: runs the suite with the DuckDB driver against MotherDuck. Not named `:motherduck`, which is
  Metabase's own driver."
  (:require
   [metabase.driver :as driver]))

(driver/register! :duckdb-motherduck, :parent :duckdb)
