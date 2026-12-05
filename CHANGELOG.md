# Changelog

All notable changes to this project are documented here.

## [0.5.0] - 2026-12-05

The first release. Named aggregates of the tables of a koryki catalog, and a rewriter that turns KQL
with `agg()` into plain KQL.

### Added

- **The measure catalog** (`ai.koryki.measure.catalog`, `MeasureCatalogLoader`): a JSON file beside the
  koryki catalog, a list of tables with their qualifiers, the measures of each, and the directions
  in which a filter travels along a relation. `MeasureCheck` checks it against a `Schema` when it is
  read and refuses a measure whose table is gone, naming it. A measure can join other tables, and a
  derived measure is an expression over other measures.
- **`AggRewriter`** (`ai.koryki.measure.generator`): KQL with `agg(alias.measure)` in, KQL out, built
  on koryki-core. Each measure counts the rows of its own table once, however the query joins or
  filters.
  - the plain form where no join can repeat the rows of the measure's table, and the layered form
    (`WITH` blocks, a distinct domain per table, one aggregate per layer, a `UNIONALL` of padded
    branches and a final merge) where one can; the identity of a row is its primary key, else a unique
    key over `NOT NULL` columns, and a table without one is read in the plain form;
  - optional (`+`) and `FULL` links, `ROLLUP`, `HAVING`, ordering and limit, `WITH` blocks, scalar
    and correlated sub-queries, set operations, windowed aggregates over `agg()`;
  - a group a layer has no rows for is padded: with a typed NULL in the shared domain, with the measure
    over no rows in a rooted one. Neither depends on the name of the aggregate function;
  - `rooted()`: an opt-in domain of its own for every measure, starting at the measure's table, where a
    filter reaches a measure only along a relation whose direction allows it (`BOTH`, `FROM_TO`,
    `TO_FROM`, `NONE`), after Apache Ossie's `filter_direction`.
- **`MeasureQueryRewriter`**, **`Rewritten`** and **`SourceMap`**: the rewritten query with the
  provenance of every result column (which measure, which expression as written) and a map from
  rewritten ranges back to the user's query. A trailing `VISUALIZE` clause is kept out of the rewrite.
- **Refusals instead of wrong answers.** What the rewriter cannot do correctly it refuses, with a
  range in the user's query and the reason: a plain aggregate next to `agg()`, reserved block names,
  `FETCH DISTINCT` with `ROLLUP`, a measure column of a block used as a value, among others. See
  [REWRITE.md](docs/REWRITE.md).
- **Tests against shared corpora:** the Northwind measures corpus (24 queries, rewritten KQL, rows,
  provenance and refusals as goldens), the TPC-DS corpus, the SCOTT corpus, and the query cases and
  discussions of Apache Ossie. The Northwind corpus ran on SQL Server, Snowflake, PostgreSQL, MariaDB,
  Oracle, Trino, SQLite and DuckDB, with the rows of the DuckDB golden (2026-12-05).
- **`./gradlew verify`**: runs every suite anew and writes `docs/verification/<version>.md`, the commit,
  the pinned versions, the corpus commits and the counts. See [VERIFICATION.md](docs/VERIFICATION.md).
- **Release plumbing:** signed publication to Maven Central from GitHub Actions, a CycloneDX SBOM next
  to the jar, a secret scan, and a reproducible jar manifest.

### Requires

- `koryki-core` 0.5.1 or later: the rewriter uses core's identity rules (unique keys over `NOT NULL`
  columns) and its type derivation for the typed NULL of the shared domain.
