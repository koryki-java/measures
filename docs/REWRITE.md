# The KQL the rewriter emits

`ai.koryki.measure.generator.AggRewriter` implements the pattern below (first version, DuckDB tests in
`AggRewriterTest`, each answer compared with a plain truth query). The rest of this page is the spike that
it rests on, and the list of what it does not do yet.

## Spike results

Status: **spike, six of eight dialects.** Everything below was run against the Northwind DuckDB with koryki-core 0.4.2 and
compared with a plain query that has no fan-out. The spike code was thrown away; the patterns are here.

Goal: rewrite a KQL query that reads measures with `agg(...)` into KQL without `agg`, so that each measure counts
each of its source rows once per group (Ossie G2), on every dialect, with nothing but KQL constructs that core
already renders.

## The pattern that works

One **distinct layer** per source table of the measures, one **aggregate block** per layer, a **pad-and-union
block**, and an **outer merge**. The query is: customers, their orders, the lines of the orders; two measures,
`freight` (sum of `orders.freight`) and `units` (sum of `order_details.quantity`), grouped by country.

```
WITH d1 AS (
 FIND customers c, c VIA same_customer orders o, o VIA same_order order_details od
 FETCH DISTINCT o.order_id oid, c.country k, o.freight f
),
d2 AS (
 FIND customers c, c VIA same_customer orders o, o VIA same_order order_details od
 FETCH DISTINCT od.order_id oid, od.product_id pid, c.country k, od.quantity q
),
m1 AS (FIND d1 x FETCH x.k k, sum(x.f) v1),
m2 AS (FIND d2 y FETCH y.k k, sum(y.q) v2),
u AS (
 FIND m1 a
 FETCH a.k k, a.v1 v1, to_integer(NULL) v2
 UNIONALL
 FIND m2 b
 FETCH b.k k, to_decimal(NULL, 18, 4) v1, b.v2 v2
)
FIND u t
FETCH t.k, max(t.v1) freight, max(t.v2) units
```

1. **Distinct layer** `dN`: the *whole* original `FIND` tree and its filters, then `FETCH DISTINCT` of the identity of
   the measure's table (its primary key, all columns, e.g. `order_id, product_id` for `order_details`), the group keys
   and the arguments of the aggregate. This is Ossie's reference strategy (section 9) without `ANY_VALUE`: the
   arguments are functionally determined by the identity, so one row per identity is exact.
2. **Aggregate block** `mN`: the measure's aggregate over its distinct layer, grouped by the keys. Measures of one
   table share a layer (`sum`, `count`, `avg` of `orders` all read `d1`).
3. **Pad-and-union** `u`: every block is padded with typed NULLs for the columns of the others, joined by
   `UNIONALL`. The padding sits in a level of its own so that no aggregate select has a constant to group by.
4. **Outer merge**: group by the keys, `max` of each measure column. Each key has one row per measure, the others
   are NULL, so `max` returns the value (`max` also works for text and dates).

## What was verified (DuckDB)

| Case | Result |
|---|---|
| Plain fan-out `sum(o.freight)` over customers, orders, lines | **wrong**: Argentina 1772.67, the truth is 598.58 |
| The pattern above, freight and units per country | equals the truth queries on all rows shown (Argentina 598.58 / 339) |
| `sum`, `count`, `avg` of the same table, per country | all equal the truth (Argentina 598.58, 16, 37.41125) |
| Nullable group key (`region`) | the NULL group is kept, 38239.05 freight and 30841 units, as the truth |
| No group key (grand total) | one row, freight 64942.69, as the truth |
| Integer measures | stay integers when the padding is `to_integer(NULL)` |
| Expression as aggregate argument over a distinct layer | works (`unit_price * quantity`) |

## Filters, HAVING, ordering (DuckDB)

Germany, freight (orders) and units (order lines), compared with plain truth queries.

| Case | How it is written | Result |
|---|---|---|
| Filter on a dimension | the original `FILTER` is copied into **every** distinct layer | equal (11283.28 / 9213) |
| Filter on another dataset than the measure (`od.product_id < 30`) | the same copy; the `DISTINCT` layer counts each order once | freight 8594.65 equals the distinct truth; the plain fan-out query gives **13539.01** |
| Measure with its own condition | `case(cond, value)` inside the aggregate, over the distinct layer: `sum(case(x.f > 100, x.f))`, `count(case(x.f > 100, x.oid))` | equal (7863.75, 6987, count 32) |
| Filter on measures (HAVING) | on the **outermost** `FIND`: `FILTER max(t.v1) > 10000 AND max(t.v2) > 9250` | equal (USA only); renders as `HAVING` |
| Order and limit on a measure | on the outermost `FIND`: `max(t.v1) freight DESC` ... `LIMIT 3` | equal (USA, Germany, Austria) |

Rules that follow:

- A measure's own condition goes **into its aggregate**, never into the layer's `FILTER`: the layer is shared by all
  measures of the table, and a `FILTER` there would change them all.
- The sort direction follows the header: `expr header DESC`. `expr DESC header` is a syntax error.
- `WITH` cannot be nested: `FIND (WITH ...)` and a `WITH` inside a block are refused. HAVING, ordering and limit
  therefore have to be written on the outermost `FIND`, and the rewriter has to merge the `WITH` blocks the user
  query already has with its own.
- A threshold above every group returns no rows without an error (a first test used 20000 and looked broken).

## Dialects

The query with sum, count and avg was run on each dialect through the core Northwind engine and compared per country
with two plain truth queries (all 21 countries, tolerance 1e-3). Run once, 2026-11-22.

| Dialect | Result |
|---|---|
| DuckDB | equal (earlier runs) |
| PostgreSQL 17, MariaDB 11.8, Oracle Free, Trino, SQLite | **equal**, 21 of 21 rows, no mismatch |
| SQL Server, Snowflake | not run then; see *The corpus on every dialect* below |

`AggRewriter` output (7 queries: two tables with a fan-out join, shared layer with count and avg, a filter on another
table, HAVING with sort and limit, `agg(a) / agg(b)`, a measure with its own `case`, no group key) was run on each
dialect through the core Northwind engine and compared with the DuckDB result, rounded to two decimals, run once
2026-11-22:

| Dialect | AggRewriter output |
|---|---|
| PostgreSQL 17, MariaDB 11.8, Oracle Free, Trino, SQLite | **equal** on all 7 queries |
| SQL Server, Snowflake | not run then; see *The corpus on every dialect* below |

Typed NULL padding with `to_integer(NULL)` and `to_decimal(NULL, 18, 4)` renders and runs on all six (text: see ROLLUP).
The spike test was a copy of each module's Northwind engine test; it is not kept.

## What does not work, and must never be emitted

- **Joining the aggregate blocks.** `FIND m1 a, a [k=k] m2 b` fails: the columns of `[..=..]` are resolved against the
  *entity* the block reads, not against the aliases of its `FETCH` ("unknown column 'k' on orders"), and a block whose
  source is itself a block fails with "unknown start entity: d1". A join on the group key is also not null-safe.
- **Two blocks without a link.** `FIND m1 a, m2 b` is not an error: koryki **infers** a join (here on `order_id`) and
  groups by it. A grand total of two blocks returned 830 rows. The rewriter must never emit a `FIND` with two or
  more sources and no explicit link.
- **Padding inside the aggregate block.** `FETCH x.k k, sum(x.f) v1, to_decimal(NULL, 18, 4) v2` renders
  `GROUP BY ..., CAST(NULL AS DECIMAL(18, 4))`. A constant in `GROUP BY` is refused by some dialects (SQL Server, not
  tried) and turns a grand total over no rows into zero rows instead of one row of NULLs.

## Open points

1. **Types.** The shared domain pads a union with a typed NULL of the measure's type: its concept
   (`typeFamily`), else the type core derives for its expression (`typeOf`, a probe query through the rewriter; never a
   guess from a function name). A declared concept that disagrees is refused (`checkDeclaredType`). Typed NULL
   spellings exist for the integer, decimal, float, text, date, timestamp and boolean families (`to_integer`,
   `to_decimal(NULL, 18, 4)`, `to_text(to_integer(NULL))`, `to_date`, `to_timestamp`, `to_boolean`). Only integer and
   decimal were run on the dialects; whether `to_decimal(NULL, 18, 4)` changes the declared precision of a DECIMAL
   result is not checked. `rooted()` pads with the measure over no rows instead (above), which needs no type;
   that sub-query in a `UNIONALL` branch was run on DuckDB only.
2. **Dialects.** All seven ran the Northwind corpus on 2026-11-28 (below), the derived and the joined measure included. The SCOTT and TPC-DS corpora are DuckDB only: their data is not on the other servers.
3. **Identity must be reachable.** Done: a measure whose key column is not an attribute of the entity is refused
   with that reason; a table without a primary key is refused where the layers are needed (it is read in the plain form).
4. **Not tried:** filters, HAVING, ordering and limit on dialects other than DuckDB; large data (each
   layer repeats the whole join tree and does a `DISTINCT`). Division by zero is not the rewriter's: it writes `/` as KQL and core guards the divisor with
   `NULLIF` (NULL on every dialect, `divide_semantics`); `aZeroDivisorGivesNullAsCoreGuardsTheDivision` runs it on DuckDB. A plain aggregate mixed with `agg()` is refused.
5. **Not built:** a to-many join, which needs an identity of the keys of both tables.
6. **Where the input is parsed.** Done: `KQLReader` parses the query and the rewriter splices the *text* of the
   source graph, the row filters and the group keys, so what the user wrote is what is copied.

## The plain form (no layers)

The layers exist because a join can repeat the rows of the measure's table. When it cannot, they only
cost: a `SELECT DISTINCT` over the whole join, a regrouping, and CTEs that hide the query from the
optimiser. The rewriter then emits the user's own query with each measure written out as its
aggregate:

```
FIND emp e, e VIA same_department dept d
FETCH d.dname dname, agg(e.sum_sal) sumsal   ->   FETCH d.dname dname, sum(e.sal) sumsal
```

It does so when **all** of these hold, and otherwise keeps the layers (the general form is always
correct; the plain form is an optimisation, never a different meaning):

- one table alias has measures, no `ROLLUP`;
- every link is an inner link written without a column list (`VIA name` or the default);
- walking the links away from the measure's alias, each one leads to one row of the other table:
  the columns compared on the far side are a key of it (its primary key, or a unique index over all rows, see `Tables.isKey`), in every relation between the two
  tables (the link a query means is not decided here, so all of them must say so), none of them a
  range join. A self-join, an alias that is not an entity, and a far table without a key of the
  columns compared are never plain.

A table **without a primary key** is read in the plain form (it has no `DISTINCT`, so it needs no identity of its rows) and
refused where the layers are needed: a link that can repeat its rows, an optional link, `ROLLUP`, measures of several
tables. The message names the table and says what the query needs. An identity is the primary key, else a unique key over NOT NULL
columns that the entity exposes (`Tables.identifying` in core, also used by derivation); a table with neither is the case
above. Not built: numbering the rows of a table that states no key.

`AggRewriter.layered()` returns a rewriter that never takes the shortcut. `FixturesTest` runs every
query of the corpus both ways on the database and requires the same rows, so a wrong decision fails a
test. A unique index counts only if the catalog has it (the loaders of core and ingest read the enforced ones); a catalog that says nothing counts as no key. Outer links and several measure
tables always keep the layers.

## Outer links

An optional link (`+`, and `FULL`) is copied into every layer with the rest of the graph. A layer then holds a NULL-padded
row (its identity is NULL) for each row that found no partner. It adds nothing to a measure: `sum`, `avg` and
`count(x)` skip NULLs, and `count()` is written `count(x.i1)`, the count of the identity. A group whose rows are
all padded stays, with 0 for a count and NULL for the other measures (Ossie b17). Only when the query has a `+`
is `count()` rewritten, so the plain output does not change. Verified on DuckDB (the Northwind `outer_link` and the
SCOTT cases b10, b11, b15, b17 against Ossie's rows) and on PostgreSQL, MariaDB, Oracle, Trino, SQLite and SQL
Server for `outer_link`. A FULL join pads both sides, so both are handled like `+` (Ossie b12); a CROSS
join pads nothing and needs no handling (b13). A range or other conditioned relationship of the catalog is
rewritten as any link (b06, b07): the layers copy the join. A RIGHT join is a LEFT join with the sides swapped; a filter in the ON clause is not
expressible in KQL.

## ROLLUP

`ROLLUP` is evaluated once per grouping set: all the keys, one fewer from the right, ... none. Each layer has one
aggregate block per set (`aggm1s2`, `aggm1s1`, `aggm1s0`), padded to the full key list with typed NULLs and a
constant `g` that numbers the set, joined by `UNIONALL`. A block `aggr` merges with `max` per `(g, keys)` and the
outer query drops `g`. Two things follow: a total row is the measure over all rows (the average of all employees,
not the average of the department averages, Ossie a09), and a group whose key really is NULL stays apart from its
subtotal. The output has no `ROLLUP`, so it also runs on SQLite, which has none, and on MariaDB with sorting.
The type of a key pads the totals: a column gives its type family, an expression the one the transpiler derives for
`FIND <the graph of the query> FETCH <the key>` (`upper(c.country)` is text, `year(o.order_date)` an integer). Checked: Ossie a09 on
DuckDB, the Northwind `rollup` (two layers, region NULL for some countries) against independent `GROUP BY ROLLUP`
queries on DuckDB (all 56 rows), and its SQL on PostgreSQL, MariaDB, Oracle, Trino, SQLite and SQL Server.
`to_text(NULL)` is ambiguous for core's validator; the text padding is `to_text(to_integer(NULL))`. Expression keys: the
Northwind `rollup_expression_key` (`upper(c.country)`, `year(o.order_date)`) on all seven dialects, 2026-11-28.
`FETCH DISTINCT` with `ROLLUP` is refused: a total row could equal a group whose key is NULL.

## WITH blocks, sub-queries and set operations

A query is rewritten select by select, innermost first: a scalar sub-query, a block of the user's own `WITH`, a branch
of a set operation, then the main query. Each select that reads a measure directly gets its blocks (`q1aggd1`,
`q1aggm1`, ..., the prefix `q<n>` when there is more than one) put in front of the block or main query that holds
it, and is itself replaced by the query that reads them. Blocks of the user stay where they are; the blocks they
read come first (the order matters, KQL sees a block only after it is defined). A block, a scalar sub-query and an
`IN (FIND block ...)` can all be read from the main query. Two consequences: a block with `agg` and a sort and limit
can be a filter ("the two departments with the largest payroll", Ossie b03), and an outer aggregate over `agg`
values is a plain aggregate over a block (Ossie a12). Provenance lists the output columns of the main query only: `columns()` holds one `OutputColumn` for each column that reads measures, by header. A column that is exactly one measure says so (`isMeasure()`, `measure()`); a column computed from measures through an expression such as `round(agg(o.avg_freight), 2)` or a ratio of two lists the measures it reads and the expression as written (`shown()`, each call as `{table.measure}`). A column without a header has no entry,
and for a set operation the first branch that names a header. Checked: Ossie a11, b03, a12; the Northwind
`with_block`, `subquery_scalar` (against plain SQL) and `union_branches`, on six dialects. A sub-query that reads an
alias of the main query (correlated) is rewritten in place, in the plain form, and in no other: the blocks of the layers
stand in front of the query that holds the select and cannot read the outer row. It works when the sub-query's measures
need no layers (one table with measures, inner links that reach one row, no `ROLLUP`), as in Ossie a14
(`e.sal > (FIND emp x FILTER x.deptno = e.deptno FETCH agg(x.avg_sal))`); otherwise it is refused, naming the reason.
A correlated sub-query is always plain, also in `AggRewriter.layered()`.

**A measure passed through blocks** (Ossie a10, a13). A block can fetch a measure (`FETCH e.sum_sal payroll`) and the
query that reads the block can evaluate it (`agg(u.payroll)`). The user's blocks stay in the SQL: the block over the
entity fetches the value the measure aggregates (`e.sal payroll`; `1` for `count()`), blocks in between pass the column
on, and `agg(u.payroll)` becomes the aggregate of the measure over that column (`sum(u.payroll)`, `count(u.headcount)`).
This needs a measure that is one aggregate over one expression of its table's own columns (no joins), read by one select
through blocks that nothing else reads, and blocks that do not group, aggregate, limit or filter on the measure column.
Otherwise the rewriter expands the block as a view: the select takes the block's source graph, joins the block's filter
to its own with `AND`, and each `alias.column` becomes the block's fetch expression; the chain is expanded one step at a
time and blocks nothing reads any more are dropped. Refused, naming the reason: a block that aggregates, is `DISTINCT`,
has `ROLLUP` or a limit, is a set operation, or has no such column. Positions in a refusal of an expanded query refer to
the expanded text. A block that more than one select reads is always expanded, for every reader, so the form does not depend on the order of the
selects. `AggRewriter.flat()` always expands, as `layered()` always layers; the fixture tests run both and compare the rows, and the
SQL of the flat form is kept next to the other goldens in `expected/duckdb/measures/flatsql` (only for queries where it differs). Checked: Ossie a10 and a13 (one and
three blocks) on DuckDB; a block with a join and a filter (expanded) in `AggRewriterFixturesTest`.

## Derived measures

A measure whose expression reads other measures, `to_double(agg(emp.sum_sal)) / agg(dept.dept_count)`
on `emp`, is expanded in the rewriter, not stored as a layer of its own. Each `agg(entity.measure)`
in it is bound to the one alias of that entity in the query and registered as an ordinary use, so
the layers, the identity and the fan-out protection are those of the measures it reads; the derived
expression is then written over their merged columns, in parentheses. The output column's
provenance lists every measure it reads (`~`, computed from). Refused: an entity that is not in the
query or has several aliases, a column or a plain aggregate in the expression, and a derived measure
reading a derived measure (which is also why there are no cycles). One aggregate over a join of
several tables is the next section.

## Measures that join

A measure may read columns of a table other than its own, when its rows meet exactly one row of
that table: an employee has one department. The measure declares the table, and its expression
names the columns `alias.column`:

```
emp.sum_sal_dallas
  expression  sum(case(d.loc = 'DALLAS', sal))
  joins       [ { alias: d, entity: dept, via: same_department } ]
```

Every layer of the measure adds the join to its own graph, as an optional link
(`<layer alias> VIA same_department + dept aggj1_1`), and fetches the columns the expression reads
next to the identity and the arguments:

```
aggd1 AS (FIND emp e, e VIA same_owner + pet p, e VIA same_department + dept aggj1_1
          FETCH DISTINCT e.empno i1, e.job k1, e.sal c1, aggj1_1.loc c2),
aggm1 AS (FIND aggd1 x FETCH x.k1 k1, sum(case(x.c2 = 'DALLAS', x.c1)) v1)
```

The identity stays the key of the measure's own table, so the join cannot repeat a row of it: a
salary is counted once however the query fans out (SCOTT `joined_measure_by_job`, whose query joins
pets). The joined table need not be in the query, and the query's own alias of it is not touched.
Two measures that name the same link and entity share one join in a layer.

Refused, each by name: an entity the model does not have; a link that does not lead to one row of
the entity (`emp` to `pet` is many rows: that is a different shape, see below); an `alias.column`
for an alias the measure did not declare; a column the entity does not expose as an attribute; a
derived measure with joins. `MeasureCheck` rejects a join without alias, entity or via, an alias
used twice, and joins on a derived measure when the catalog is loaded; the rest needs the model and
is said where the measure is used.

A join may start from an earlier join of the same measure (`from`), a chain of tables each reached from the one before
by a link to one row: `pet` to its owner `emp` to the `dept` of the owner. Each hop is checked like a first join, and
a chain that starts from an alias that is not an earlier join is refused (`MeasureCheck` also says so at load). In the
layer it is a chain of optional links: `<layer alias> VIA same_owner + emp aggj1_1, aggj1_1 VIA same_department +
dept aggj1_2`. Northwind `chained_join_measure` (`order_details` to `orders` to `customers`) runs on all seven
dialects.

The plain form is also taken for a measure with joins when the query cannot fan out: the tables the measure joins become
links of the query itself (`<from> VIA <via> + <entity> aggjN_K`, LEFT, each to one row, so no row is added or lost) and
the measure reads them there. A query with a fan-out keeps the layers, which carry the join. Checked: SCOTT
`aMeasureThatJoinsIsWrittenWithoutLayersWhenTheQueryCannotFanOut`, Northwind `chained_join_measure` (plain, six
dialects, same rows as the layers). Not covered:
a to-many join, which would need an identity made of the keys of both tables (a composite one) and a count of each
row of the measure's table, not of the joined rows. It is refused at present, not guessed.

## A domain for every measure (`rooted()`)

By default every layer holds the **whole** source graph of the query, so all measures are evaluated over
the same rows, and the links the author wrote (`+`, inner) say which rows are kept. Apache Ossie's layer 3
gives each measure a domain of its own instead: left joins starting at the measure's table, and a filter
reaches a measure only along a relationship that lets it. `AggRewriter.rooted(Map<String, FilterDirection>)`
is that, as an opt-in variant like `layered()` and `flat()`. The default is unchanged, and so is every golden.

The author writes the shape (which tables, which links); the directions say the rest. A direction belongs
to a **relation** of the schema, and is relative to it: it starts at the table with the foreign key (Ossie's
`from`, the many side). `both` is the default. Where it is said:

- **In the measure catalog** (`measures.json`), the file that is kept beside `db.json`: `"domain": "rooted"`
  and a `relations` list, one entry per relation. The plain `new AggRewriter(schema, model, measures)` reads
  them, so a dataset that builds its rewriter from the catalog (demosrv does) needs no other setting. A file
  that says nothing is `shared`, as before. The loader refuses a relation the schema does not have, one
  listed twice, a missing direction, and a one-way direction on a relation from a table to itself.

  ```json
  { "domain": "rooted",
    "relations": [ { "name": "fk_pet_emp", "filterDirection": "from_to" } ],
    "tables": [ ... ] }
  ```

- **By the caller**, `rooted(Map)`: the name of a relation, or of a link of the model that follows one, and
  its direction. It replaces what the catalog says, which is how the four models of the thread are run
  against one catalog. An unknown name is refused when the rewriter is made, not ignored.
  `shared()` is the default domain whatever the catalog says.

A direction applies to the relation, so it does not matter whether a query names the link (`VIA same_owner`)
or leaves it out. A link that could follow several relations (two between the same tables, no `VIA`) is
refused only if their directions differ.

For the layer of a measure on alias `h`, and every other alias `x` that a group key or a row filter reads,
along the path from `h` to `x`:

| `x` is read by | the filter can flow `x` to `h` | the layer gets |
|---|---|---|
| a filter | yes | the path as inner links, the filter in WHERE: it restricts the rows of `h` |
| a key only | yes | the path as optional links from `h`: a row without a partner stays, in a NULL group |
| a key only | no | `h CROSS x`: every row of `h` in every group |
| a filter | no | the filter is left out of this layer |

The measure is the root, so its own rows are never lost to a join: `emp_count` of "managers and their
pets" is 3 whichever way the pets are linked. Julian Hyde's models B, E, P and N (2026-11-28, EMP and
PET) are four direction maps for one relationship, with one query text per question: all sixteen cells
equal his tables except the president in Q3 under P and N, which this gives as a group (a pet counted in
every group of `emp.job` has every job in front of it; the thread's table lists four). `RootedDomainTest`
runs them. The shared graph cannot give the cells of P and N in Q1: with the pets written first the
employee layer holds only the owners, 1 manager, not 3 (`fd_q1_pet_first_left`).

```
Q1, model P (filter on emp reaches nothing but emp's own measure)
aggd1 AS (FIND emp e FILTER e.job = 'MANAGER' FETCH DISTINCT e.empno i1), ...
aggd2 AS (FIND pet p FETCH DISTINCT p.pname i1), ...
```

Refused, with a reason, as Ossie throws on what is ambiguous: a `FULL` or `CROSS` link, a link with its
columns written out (it names no relationship, so there is no direction), a source that is not an entity, a
correlated sub-query, a relationship that starts and ends at the same table with a one-way direction, two
relationships between two tables with different directions and no `VIA`, an alias not linked to the
measure's table, and a filter that reads more than one table (`e.job = 'MANAGER' OR p.species = 'CAT'`: on an
inner link it would lose the rows with no partner; write one filter for each table, joined with `AND`).
The plain form is not used: every query gets layers. A direction along a path that has several links is
`BOTH` only if every link says so.

A group that one layer has no rows for gets, from that layer, what the measure is over no rows: the
rewriter asks the database, as `(FIND aggd2 x FILTER FALSE FETCH <the measure's expression>)`. That is 0 for
a `count`, NULL for a `sum`, and whatever a `coalesce` or a ratio makes of them, with no list of aggregate
functions and no type to write. The shared domain does not need it: there every layer has every group and the
merge overwrites the padding, so it stays a typed NULL (see Open points, 1).

## The corpus on every dialect

The rewritten KQL of the Northwind corpus (`expected/kql/measures/rewrite/*.kql`, 14 queries) is run by
`MeasuresDBEngineTest` of each dialect module of koryki-java/core: rendered to the dialect's SQL, executed on the live
server, and compared with the stored rows and SQL. Run 2026-11-28 on the live servers, `skipped="0"` checked in
the result files:

| Dialect | Result |
|---|---|
| SQL Server | **14 of 14 pass** |
| Snowflake | **14 of 14 pass** |

That makes the six dialects of the earlier runs, plus these two, for the Northwind corpus. It covers what that corpus
has (layers, outer links, ROLLUP, WITH blocks, sub-queries, set operations). The SCOTT and TPC-DS corpora have their
data in DuckDB only, so the derived and the joined measures are also in the Northwind corpus (`derived_measure`,
`joined_measure`: `order_details.revenue_per_order` and `order_details.beverage_revenue`). With these two the corpus is
16 queries, and all 16 pass on SQL Server, Snowflake, PostgreSQL, MariaDB, Oracle, Trino and SQLite (2026-11-28; the
rows equal the DuckDB rows).

Five queries of the Northwind corpus have the domain of `rooted()` (the northwind test class picks them by their name
prefix, `FixturesTest.rewriterFor`; a filter on an order or customer does not reach the lines of the order). Their layers
differ, so a group has no row in one layer and the union pads it with the measure over no rows: `0` for the order count,
NULL for a sum, NULL for a ratio whose divisor is that 0.

| Query | What it adds |
|---|---|
| `rooted_left_flow` | the key reached by a left link (`o VIA same_order + od`), the German orders against all lines, and a derived ratio over a padded 0 |
| `rooted_rollup` | the same domains with ROLLUP: padding in the per-product grouping set, and a total row |
| `rooted_null_group` | a key behind two left links (`o`, `e`, `m`): the 96 orders of the employee who reports to nobody form the NULL group, which an inner link drops. No extra data is needed: the self relation `reports_to` gives a row without a partner |
| `rooted_cross_small` | a key and a filter the relation lets nothing reach (direction `NONE`): a CROSS with the six shippers, every order counted in every group, the filter dropped from every measure. Cheap, about 13,000 rows before the `DISTINCT` |
| `rooted_filter_does_not_reach_lines` | a key reached by `CROSS`, which is the rule of `rooted()` and not a cheap query: about 1.8 million rows before the `DISTINCT` |

All five ran on SQL Server, PostgreSQL, MariaDB, Oracle, Trino and SQLite with the rows of the DuckDB golden
(2026-12-05, 25 queries, `skipped="0"`). Snowflake was offline that day and is not run. A ratio is rounded in the
query: SQLite and DuckDB differ in the last digit of a double that ends in a 5 (769.9375).

## What the rewriter refuses

`FETCH DISTINCT` with `ROLLUP`,
a plain aggregate next to `agg`, a `FETCH` item that mixes `agg` with a column, `agg` with `OVER`, a correlated `agg` sub-query that needs layers,
`agg` without a `FETCH`, an unknown alias or measure, a table without a primary key where the layers are needed, a column of the key or of a
measure that is no attribute of the entity, a measure with a result type the padding is not written for (needs a
concept: INTEGER, DECIMAL, FLOAT, TEXT, DATE, TIMESTAMP, BOOLEAN; a `count` needs none).
A measure that passes through blocks: a column of a block that holds a measure used as a value (in a `FILTER` of a later
block or of the select that evaluates it; it is evaluated with `agg()` only), a block that aggregates, is `DISTINCT`, has
`ROLLUP` or a limit or is a set operation, a block column that does not exist, and a block that is linked to other
sources in the select that reads `agg()` over it.

Not checked yet: the typed NULLs other than integer and decimal on the dialects, the SCOTT and TPC-DS corpora on any
dialect but DuckDB, `COUNT(DISTINCT x)` and ordered-set aggregates as measures, large data, and the entity-to-table name
mapping beyond `Entity.table`.
