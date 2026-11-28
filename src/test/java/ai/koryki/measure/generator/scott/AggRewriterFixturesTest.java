package ai.koryki.measure.generator.scott;

import ai.koryki.catalog.CatalogLoader;
import ai.koryki.catalog.domain.Model;
import ai.koryki.catalog.schema.Schema;
import ai.koryki.databases.cases.ListWithSqlResult;
import ai.koryki.databases.cases.StableFormat;
import ai.koryki.duckdb.DuckdbDatabase;
import ai.koryki.duckdb.SqlQueryRenderer;
import ai.koryki.iql.LinkResolver;
import ai.koryki.kql.Engine;
import ai.koryki.kql.EngineBuilder;
import ai.koryki.kql.HeaderInfo;
import ai.koryki.measure.generator.AggRewriter;
import ai.koryki.measure.generator.FixturesTest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The measures corpus of koryki-java/scott, on the SCOTT database of Apache Ossie's query
 * compliance cases.
 */
class AggRewriterFixturesTest extends FixturesTest {

    private static final String CATALOG = "/ai/koryki/duckdb/databases/scott";

    private Schema schema;
    private Model model;
    private ai.koryki.measure.catalog.MeasureCatalog measures;
    private AggRewriter rewriter;
    private Engine<HeaderInfo, ListWithSqlResult<HeaderInfo>> engine;

    @BeforeAll
    void setup() throws IOException {
        Locale locale = Locale.ENGLISH;
        schema = CatalogLoader.db(CATALOG);
        model = CatalogLoader.model(CATALOG + "/model", locale);
        measures = measures(getClass(), CATALOG, schema);
        rewriter = rewriter(schema, model, measures);

        // The database is a resource of the jar: a copy of its own for this process.
        Path file = Files.createTempFile("scott-", ".duckdb");
        file.toFile().deleteOnExit();
        var database =
                new DuckdbDatabase<ListWithSqlResult<HeaderInfo>>(
                        "scottdb",
                        DuckdbDatabase.fromResource(CATALOG + "/scottdb.duckdb", file),
                        ZoneId.of("UTC"));
        engine =
                EngineBuilder.headers(
                                database,
                                new LinkResolver(locale, schema, model, true),
                                () -> new SqlQueryRenderer(ZoneId.of("UTC")))
                        .valueFormat(new StableFormat(Locale.ROOT))
                        .build();
    }

    private static final String BY_DEPARTMENT =
            "FIND emp e, e VIA same_department dept d FETCH d.dname dname, agg(e.sum_sal) sumsal";

    /** A catalog whose dept has no primary key, and what it says instead of one. */
    private AggRewriter withDeptKey(
            java.util.function.Consumer<ai.koryki.catalog.schema.Table> key) {
        Schema copy = ai.koryki.catalog.SchemaCopy.deepCopy(schema);
        var dept =
                copy.getTables().stream()
                        .filter(t -> t.getName().equalsIgnoreCase("dept"))
                        .findFirst()
                        .orElseThrow();
        dept.getColumns().forEach(c -> c.setPkPos(0));
        key.accept(dept);
        return new AggRewriter(copy, model, measures);
    }

    private static ai.koryki.catalog.schema.Index index(boolean unique, String where) {
        var i =
                new ai.koryki.catalog.schema.Index(
                        "dept_deptno",
                        null,
                        List.of(new ai.koryki.catalog.schema.IndexKey("deptno", null, null)));
        i.setUnique(unique);
        i.setWhere(where);
        return i;
    }

    @Test
    void aUniqueIndexOfTheOtherTableCountsAsItsKey() {
        assertPlainOrLayered(
                withDeptKey(t -> t.setIndexes(List.of(index(true, null)))), BY_DEPARTMENT, true);
    }

    @Test
    void aWindowedTotalOfAMeasureIsAWindowOverTheGroups() {
        // the share-of-total follow-up: the windowed sum adds up the groups, not the rows
        String share =
                "FIND dept d, d emp e FETCH d.dname dname, agg(e.emp_count) employees,"
                        + " agg(e.emp_count) / sum(agg(e.emp_count)) OVER () share";
        assertPlainOrLayered(share, true);
    }

    @Test
    void whatIsNoKeyOfAllRowsLeavesTheLayers() {
        // not known; a plain index; a partial unique index: none proves one row per join
        assertPlainOrLayered(withDeptKey(t -> {}), BY_DEPARTMENT, false);
        assertPlainOrLayered(
                withDeptKey(t -> t.setIndexes(List.of(index(false, null)))), BY_DEPARTMENT, false);
        assertPlainOrLayered(
                withDeptKey(t -> t.setIndexes(List.of(index(true, "deptno > 10")))),
                BY_DEPARTMENT,
                false);
    }

    /** A derived measure (spike): a stored ratio of two measures of two tables. */
    private AggRewriter withDerived(String expression) {
        var copy = new ai.koryki.measure.catalog.MeasureCatalog();
        measures.getTables()
                .forEach((k, v) -> copy.getTables().put(k, new java.util.ArrayList<>(v)));
        ai.koryki.measure.Measures.add(
                copy, "emp", new ai.koryki.measure.catalog.Measure("sal_per_dept", expression));
        return new AggRewriter(schema, model, copy);
    }

    @Test
    void aDerivedMeasureIsItsExpressionOverTheMeasuresItReads() {
        AggRewriter r = withDerived("to_double(agg(emp.sum_sal)) / agg(dept.dept_count)");
        String stored =
                "FIND dept d, d VIA same_department emp e FETCH agg(e.sal_per_dept) sal_per_dept";
        String written =
                "FIND dept d, d VIA same_department emp e"
                        + " FETCH (to_double(agg(e.sum_sal)) / agg(d.dept_count)) sal_per_dept";
        var a = r.rewrite(stored);
        var b = r.rewrite(written);
        org.junit.jupiter.api.Assertions.assertTrue(a.ok(), () -> "" + a.violations());
        org.junit.jupiter.api.Assertions.assertEquals(b.kql(), a.kql());
        assertPlainOrLayered(r, stored, false);
    }

    @Test
    void theTypeOfAMeasureIsWhatItsExpressionGives() {
        AggRewriter r = withDerived("to_double(agg(emp.sum_sal)) / agg(dept.dept_count)");
        org.junit.jupiter.api.Assertions.assertEquals(
                "FLOAT", r.typeOf("emp", "sal_per_dept").getTypeFamily().name());
        org.junit.jupiter.api.Assertions.assertEquals(
                "INTEGER", r.typeOf("emp", "emp_count").getTypeFamily().name());
        // a declared concept of another kind than the expression
        var bad =
                new ai.koryki.measure.catalog.Measure(
                        "bad", "agg(emp.sum_sal) / agg(emp.emp_count)");
        var c = new ai.koryki.catalog.schema.Concept();
        c.setTypeFamily("TEXT");
        bad.setConcept(c);
        var copy = new ai.koryki.measure.catalog.MeasureCatalog();
        measures.getTables()
                .forEach((k, v) -> copy.getTables().put(k, new java.util.ArrayList<>(v)));
        ai.koryki.measure.Measures.add(copy, "emp", bad);
        var rb = new AggRewriter(schema, model, copy);
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> rb.checkDeclaredType("emp", "bad"));
        r.checkDeclaredType("emp", "sal_per_dept");
    }

    @Test
    void aDerivedMeasureNeedsItsEntityOnceInTheQuery() {
        AggRewriter r = withDerived("to_double(agg(emp.sum_sal)) / agg(dept.dept_count)");
        var none = r.rewrite("FIND emp e FETCH agg(e.sal_per_dept) x");
        org.junit.jupiter.api.Assertions.assertFalse(none.ok());
        org.junit.jupiter.api.Assertions.assertTrue(
                none.violations().toString().contains("must read 'dept' too"),
                none.violations().toString());
        // through a block that does not read the table: the same, with the way out in the text
        var block =
                r.rewrite(
                        "WITH a AS (FIND emp e FETCH e.deptno deptno, e.sal_per_dept x)"
                                + " FIND a u FETCH u.deptno deptno, agg(u.x) x");
        org.junit.jupiter.api.Assertions.assertFalse(block.ok());
        org.junit.jupiter.api.Assertions.assertTrue(
                block.violations().toString().contains("the block must read 'dept' too"),
                block.violations().toString());
    }

    private AggRewriter withJoinMeasure(String expression, String via, String entity) {
        var copy = new ai.koryki.measure.catalog.MeasureCatalog();
        measures.getTables()
                .forEach((k, v) -> copy.getTables().put(k, new java.util.ArrayList<>(v)));
        var m = new ai.koryki.measure.catalog.Measure("sal_x", expression);
        m.setJoins(List.of(new ai.koryki.measure.catalog.MeasureJoin("d", entity, via)));
        var c = new ai.koryki.catalog.schema.Concept();
        c.setTypeFamily("DECIMAL");
        m.setConcept(c);
        ai.koryki.measure.Measures.add(copy, "emp", m);
        return new AggRewriter(schema, model, copy);
    }

    private String csv(String kql) {
        String[] lines =
                new ai.koryki.databases.cases.CSVAssert<>(engine, kql, "probe")
                        .getCsv()
                        .split("\\R");
        return lines[0]
                + "\n"
                + java.util.stream.Stream.of(lines)
                        .skip(1)
                        .sorted()
                        .collect(java.util.stream.Collectors.joining("\n"));
    }

    private void sameRowsAsPlainQuery(AggRewriter r, String withAgg, String plain) {
        var rw = r.rewrite(withAgg);
        org.junit.jupiter.api.Assertions.assertTrue(rw.ok(), () -> "" + rw.violations());
        org.junit.jupiter.api.Assertions.assertEquals(csv(plain), csv(rw.kql()), rw.kql());
    }

    @Test
    void aMeasureCanReadColumnsOfATableItMeetsOnce() {
        AggRewriter r = withJoinMeasure("sum(sal * d.deptno)", "same_department", "dept");
        // the joined table need not be in the query
        sameRowsAsPlainQuery(
                r,
                "FIND emp e FETCH agg(e.sal_x) x",
                "FIND emp e, e VIA same_department dept d FETCH sum(e.sal * d.deptno) x");
        // or be, as a dimension
        sameRowsAsPlainQuery(
                r,
                "FIND dept d, d VIA same_department emp e FETCH d.dname dname, agg(e.sal_x) x",
                "FIND dept d, d VIA same_department emp e"
                        + " FETCH d.dname dname, sum(e.sal * d.deptno) x");
        // a fan-out of the query does not count an employee twice: as with the employees alone
        sameRowsAsPlainQuery(
                r,
                "FIND emp e, e VIA same_owner + pet p FETCH e.job job, agg(e.sal_x) x",
                "FIND emp e, e VIA same_department dept d FETCH e.job job,"
                        + " sum(e.sal * d.deptno) x");
    }

    @Test
    void aMeasureCannotJoinATableItMeetsManyTimes() {
        AggRewriter r = withJoinMeasure("sum(d.age)", "same_owner", "pet");
        var rw = r.rewrite("FIND emp e FETCH agg(e.sal_x) x");
        org.junit.jupiter.api.Assertions.assertFalse(rw.ok());
        org.junit.jupiter.api.Assertions.assertTrue(
                rw.violations().toString().contains("does not lead to one row"),
                rw.violations().toString());
    }

    @Test
    void aDerivedMeasureIsBoundToTheAliasItIsReadThroughInASelfJoin() {
        AggRewriter r = withDerived("to_double(agg(emp.sum_sal)) / agg(dept.dept_count)");
        var rw =
                r.rewrite(
                        "FIND dept d, d VIA same_department emp e, e VIA same_manager emp m"
                                + " FETCH agg(e.sal_per_dept) x");
        org.junit.jupiter.api.Assertions.assertTrue(rw.ok(), () -> "" + rw.violations());
        var by =
                r.rewrite(
                        "FIND dept d, d VIA same_department emp e, e VIA same_manager emp m"
                                + " FETCH to_double(agg(e.sum_sal)) / agg(d.dept_count) x");
        org.junit.jupiter.api.Assertions.assertEquals(csv(by.kql()), csv(rw.kql()));
    }

    @Override
    protected AggRewriter rewriter() {
        return rewriter;
    }

    @Override
    protected Engine<HeaderInfo, ListWithSqlResult<HeaderInfo>> engine() {
        return engine;
    }

    @Test
    void aCorrelatedSubQueryKeepsItsMeasureInPlace() {
        String kql =
                "FIND emp e FILTER e.sal > (FIND emp x FILTER x.deptno = e.deptno"
                        + " FETCH agg(x.avg_sal)) FETCH e.deptno ASC, agg(e.emp_count) n";
        var rw = rewriter.rewrite(kql);
        org.junit.jupiter.api.Assertions.assertTrue(rw.ok(), () -> "" + rw.violations());
        // also the rewriter that never takes the plain form: the layers cannot read 'e'
        var layered = rewriter.layered().rewrite(kql);
        org.junit.jupiter.api.Assertions.assertTrue(layered.ok(), () -> "" + layered.violations());
        org.junit.jupiter.api.Assertions.assertEquals(
                csv(rw.kql()).substring(csv(rw.kql()).indexOf('\n')),
                csv(layered.kql()).substring(csv(layered.kql()).indexOf('\n')));
        sameRowsAsPlainQuery(
                rewriter,
                kql,
                "FIND emp e FILTER e.sal > (FIND emp x FILTER x.deptno = e.deptno"
                        + " FETCH avg(to_double(x.sal))) FETCH e.deptno deptno ASC, count() n");
    }

    @Test
    void aCorrelatedSubQueryThatNeedsLayersIsRefused() {
        // the pets repeat an employee: the plain form would count a salary once per pet
        var rw =
                rewriter.rewrite(
                        "FIND emp e FILTER e.sal > (FIND emp x, x VIA same_owner + pet p"
                                + " FILTER x.deptno = e.deptno FETCH agg(x.avg_sal))"
                                + " FETCH e.deptno ASC, agg(e.emp_count) n");
        org.junit.jupiter.api.Assertions.assertFalse(rw.ok());
        org.junit.jupiter.api.Assertions.assertTrue(
                rw.violations().toString().contains("correlated"), rw.violations().toString());
    }

    @Test
    void fetchDistinctIsPassedOnAndChangesNoRows() {
        String by = "FIND emp e FETCH %s e.deptno deptno, agg(e.sum_sal) s";
        for (var r : List.of(rewriter, rewriter.layered())) {
            var plain = r.rewrite(by.formatted(""));
            var distinct = r.rewrite(by.formatted("DISTINCT"));
            org.junit.jupiter.api.Assertions.assertTrue(
                    distinct.ok(), () -> "" + distinct.violations());
            org.junit.jupiter.api.Assertions.assertTrue(distinct.kql().contains("FETCH DISTINCT"));
            org.junit.jupiter.api.Assertions.assertEquals(csv(plain.kql()), csv(distinct.kql()));
        }
    }

    @Test
    void fetchDistinctWithRollupIsRefused() {
        var rw =
                rewriter.rewrite(
                        "FIND emp e FETCH DISTINCT e.deptno deptno, agg(e.sum_sal) s ROLLUP");
        org.junit.jupiter.api.Assertions.assertFalse(rw.ok());
        org.junit.jupiter.api.Assertions.assertTrue(rw.violations().toString().contains("ROLLUP"));
    }

    @Test
    void aMeasureCanJoinAChainOfTablesItMeetsOnce() {
        // a pet has one owner, the owner one department: pet to emp to dept
        var copy = new ai.koryki.measure.catalog.MeasureCatalog();
        measures.getTables()
                .forEach((k, v) -> copy.getTables().put(k, new java.util.ArrayList<>(v)));
        var m =
                new ai.koryki.measure.catalog.Measure(
                        "pets_dallas", "count(case(d.loc = 'DALLAS', pname))");
        m.setJoins(
                List.of(
                        new ai.koryki.measure.catalog.MeasureJoin("o", "emp", "same_owner"),
                        new ai.koryki.measure.catalog.MeasureJoin(
                                "d", "dept", "same_department", "o")));
        ai.koryki.measure.Measures.add(copy, "pet", m);
        AggRewriter r = new AggRewriter(schema, model, copy);

        sameRowsAsPlainQuery(
                r,
                "FIND pet p FETCH p.species species, agg(p.pets_dallas) n",
                "FIND pet p, p VIA same_owner emp o, o VIA same_department dept d"
                        + " FETCH p.species species, count(case(d.loc = 'DALLAS', p.pname)) n");
        // the chain is the layer's, whatever the query joins: a department repeats its pets' rows
        sameRowsAsPlainQuery(
                r,
                "FIND dept d, d VIA same_department emp e, e VIA same_owner pet p"
                        + " FETCH d.dname dname, agg(p.pets_dallas) n",
                "FIND pet p, p VIA same_owner emp o, o VIA same_department dept d"
                        + " FETCH d.dname dname, count(case(d.loc = 'DALLAS', p.pname)) n");
    }

    @Test
    void aJoinThatStartsFromAnUnknownAliasIsRefused() {
        var copy = new ai.koryki.measure.catalog.MeasureCatalog();
        measures.getTables()
                .forEach((k, v) -> copy.getTables().put(k, new java.util.ArrayList<>(v)));
        var m = new ai.koryki.measure.catalog.Measure("x", "count(d.loc)");
        m.setJoins(
                List.of(
                        new ai.koryki.measure.catalog.MeasureJoin(
                                "d", "dept", "same_department", "nowhere")));
        ai.koryki.measure.Measures.add(copy, "emp", m);
        var rw = new AggRewriter(schema, model, copy).rewrite("FIND emp e FETCH agg(e.x) n");
        org.junit.jupiter.api.Assertions.assertFalse(rw.ok());
        org.junit.jupiter.api.Assertions.assertTrue(
                rw.violations().toString().contains("not an earlier join"),
                rw.violations().toString());
    }

    @Test
    void aRollupOverAnExpressionKeyPadsItsTotalsWithTheKeysType() {
        // the key is a number made from a column; the total rows carry a NULL of that type
        for (var r : List.of(rewriter, rewriter.layered())) {
            var rw =
                    r.rewrite(
                            "FIND emp e FETCH to_integer(e.deptno / 10) tens, agg(e.sum_sal) s"
                                    + " ROLLUP");
            org.junit.jupiter.api.Assertions.assertTrue(rw.ok(), () -> "" + rw.violations());
            String rows = csv(rw.kql());
            // groups 1, 2 and 3 (departments 10 to 30) and the grand total with a NULL key
            org.junit.jupiter.api.Assertions.assertTrue(rows.contains("\"1\", \"8750\""), rows);
            org.junit.jupiter.api.Assertions.assertTrue(rows.contains("\"\", \"29025\""), rows);
        }
    }

    @Test
    void aRollupOverATextExpressionKey() {
        var rw = rewriter.rewrite("FIND emp e FETCH upper(e.job) job, agg(e.sum_sal) s ROLLUP");
        org.junit.jupiter.api.Assertions.assertTrue(rw.ok(), () -> "" + rw.violations());
        String rows = csv(rw.kql());
        org.junit.jupiter.api.Assertions.assertTrue(rows.contains("\"CLERK\", \"4150\""), rows);
        org.junit.jupiter.api.Assertions.assertTrue(rows.contains("\"\", \"29025\""), rows);
    }

    @Test
    void aMeasureCanPassThroughABlockThatFiltersAndJoins() {
        sameRowsAsPlainQuery(
                rewriter,
                "WITH s AS (FIND emp e, e VIA same_department dept d FILTER e.sal > 1000"
                        + " FETCH d.dname dn, e.job j, e.sum_sal pay)"
                        + " FIND s x FILTER x.j = 'CLERK' FETCH x.dn ASC, agg(x.pay) p",
                "FIND emp e, e VIA same_department dept d FILTER e.sal > 1000 AND e.job = 'CLERK'"
                        + " FETCH d.dname dn ASC, sum(e.sal) p");
    }

    @Test
    void aMeasureDoesNotPassThroughABlockThatAggregates() {
        var rw =
                rewriter.rewrite(
                        "WITH s AS (FIND emp e FETCH e.deptno d, sum(e.sal) pay)"
                                + " FIND s x FETCH x.d, agg(x.pay) p");
        org.junit.jupiter.api.Assertions.assertFalse(rw.ok());
        org.junit.jupiter.api.Assertions.assertTrue(
                rw.violations().toString().contains("aggregates"), rw.violations().toString());
    }

    @Test
    void aMeasureNeedsTheColumnOfTheBlock() {
        var rw =
                rewriter.rewrite(
                        "WITH s AS (FIND emp e FETCH e.deptno d, e.sum_sal pay)"
                                + " FIND s x FETCH x.d, agg(x.nothing) p");
        org.junit.jupiter.api.Assertions.assertFalse(rw.ok());
        org.junit.jupiter.api.Assertions.assertTrue(
                rw.violations().toString().contains("no column 'nothing'"),
                rw.violations().toString());
    }

    private void refusedWith(String kql, String part) {
        refusedWith(rewriter, kql, part);
    }

    private void refusedWith(AggRewriter r, String kql, String part) {
        var rw = r.rewrite(kql);
        org.junit.jupiter.api.Assertions.assertFalse(rw.ok(), kql);
        org.junit.jupiter.api.Assertions.assertTrue(
                rw.violations().toString().contains(part), rw.violations().toString());
    }

    @Test
    void aMeasureColumnOfABlockIsNoValueToFilterOn() {
        // in a later block
        refusedWith(
                "WITH a AS (FIND emp e FETCH e.deptno deptno, e.sum_sal pay),"
                        + " b AS (FIND a s FILTER s.pay > 3000 FETCH s.deptno deptno, s.pay pay)"
                        + " FIND b u FETCH u.deptno deptno ASC, agg(u.pay) pay",
                "is a measure");
        // in the select that evaluates it
        refusedWith(
                "WITH a AS (FIND emp e FETCH e.deptno deptno, e.sum_sal pay)"
                        + " FIND a u FILTER u.pay > 1 FETCH u.deptno deptno, agg(u.pay) pay",
                "is a measure");
    }

    @Test
    void aBlockWithMeasuresCannotBeLinkedToOtherSources() {
        refusedWith(
                "WITH a AS (FIND emp e FETCH e.deptno deptno, e.sum_sal pay)"
                        + " FIND a u, u [deptno] dept d FETCH d.dname dname ASC, agg(u.pay) pay",
                "only source");
    }

    @Test
    void aBlockThatFansOutKeepsTheMeasureFanOutSafe() {
        // the block joins pets: a keeping form would count a salary once per pet
        String blocked =
                "WITH a AS (FIND emp e, e VIA same_owner + pet p FETCH e.job job,"
                        + " e.sum_sal pay) FIND a u FETCH u.job job ASC, agg(u.pay) pay";
        sameRowsAsPlainQuery(rewriter, blocked, "FIND emp e FETCH e.job job ASC, sum(e.sal) pay");
    }

    @Test
    void aBlockReadTwiceAndAnAverageAndAnExpressionAroundAgg() {
        sameRowsAsPlainQuery(
                rewriter,
                "WITH a AS (FIND emp e FETCH e.deptno deptno, e.avg_sal av, e.sum_sal pay)"
                        + " FIND a u FETCH u.deptno deptno ASC, agg(u.av) av, agg(u.pay) * 2 p2",
                "FIND emp e FETCH e.deptno deptno ASC, avg(to_double(e.sal)) av,"
                        + " sum(e.sal) * 2 p2");
        sameRowsAsPlainQuery(
                rewriter,
                "WITH a AS (FIND emp e FETCH e.deptno deptno, e.sum_sal pay)"
                        + " FIND a u FETCH u.deptno deptno, agg(u.pay) pay"
                        + " UNIONALL FIND a v FETCH v.deptno deptno, agg(v.pay) pay",
                "FIND emp e FETCH e.deptno deptno, sum(e.sal) pay"
                        + " UNIONALL FIND emp e FETCH e.deptno deptno, sum(e.sal) pay");
    }

    @Test
    void aMeasureThatJoinsIsExpandedNotKeptInTheBlocks() {
        // the measure reads a joined table, so a block cannot fetch "the value": the blocks are
        // expanded into one query, and the rows are those of the plain query
        AggRewriter r = withJoinMeasure("sum(sal * d.deptno)", "same_department", "dept");
        String kql =
                "WITH a AS (FIND emp e FETCH e.deptno deptno, e.sal_x x)"
                        + " FIND a u FETCH u.deptno deptno ASC, agg(u.x) x";
        var rw = r.rewrite(kql);
        org.junit.jupiter.api.Assertions.assertTrue(rw.ok(), () -> "" + rw.violations());
        org.junit.jupiter.api.Assertions.assertFalse(rw.kql().contains("WITH\na AS"), rw.kql());
        org.junit.jupiter.api.Assertions.assertFalse(rw.kql().contains("sum(u."), rw.kql());
        sameRowsAsPlainQuery(
                r,
                kql,
                "FIND emp e, e VIA same_department dept d"
                        + " FETCH e.deptno deptno ASC, sum(e.sal * d.deptno) x");
        // flat() gives the same query: nothing to keep
        org.junit.jupiter.api.Assertions.assertEquals(rw.kql(), r.flat().rewrite(kql).kql());
    }

    @Test
    void aSimpleMeasureKeepsTheBlocksAndFlatExpandsThem() {
        String kql =
                "WITH a AS (FIND emp e FETCH e.deptno deptno, e.sum_sal pay)"
                        + " FIND a u FETCH u.deptno deptno ASC, agg(u.pay) pay";
        var kept = rewriter.rewrite(kql);
        var flat = rewriter.flat().rewrite(kql);
        org.junit.jupiter.api.Assertions.assertTrue(kept.kql().contains("sum(u.pay)"), kept.kql());
        org.junit.jupiter.api.Assertions.assertFalse(flat.kql().contains("WITH"), flat.kql());
        org.junit.jupiter.api.Assertions.assertEquals(csv(flat.kql()), csv(kept.kql()));
    }

    @Test
    void everyReaderOfASharedBlockGetsTheSameForm() {
        String kql =
                "WITH a AS (FIND emp e FETCH e.deptno deptno, e.sum_sal pay)"
                        + " FIND a u FETCH u.deptno deptno, agg(u.pay) pay"
                        + " UNIONALL FIND a v FETCH v.deptno deptno, agg(v.pay) pay";
        var rw = rewriter.rewrite(kql);
        org.junit.jupiter.api.Assertions.assertTrue(rw.ok(), () -> "" + rw.violations());
        // both expanded, the block gone: not one select kept and the other expanded
        org.junit.jupiter.api.Assertions.assertFalse(rw.kql().contains("WITH"), rw.kql());
        org.junit.jupiter.api.Assertions.assertFalse(rw.kql().contains("FIND a "), rw.kql());
    }

    @Test
    void aDerivedMeasurePassesThroughABlockThatReadsItsTables() {
        AggRewriter r = withDerived("to_double(agg(emp.sum_sal)) / agg(dept.dept_count)");
        sameRowsAsPlainQuery(
                r,
                "WITH a AS (FIND emp e, e VIA same_department dept d"
                        + " FETCH e.deptno deptno, e.sal_per_dept x)"
                        + " FIND a u FETCH u.deptno deptno ASC, agg(u.x) x",
                // the measure read directly over the same graph
                r.rewrite(
                                "FIND emp e, e VIA same_department dept d"
                                        + " FETCH e.deptno deptno ASC, agg(e.sal_per_dept) x")
                        .kql());
    }

    @Test
    void aZeroDivisorGivesNullAsCoreGuardsTheDivision() {
        // the rewriter writes a division as KQL; core makes it NULL on every dialect
        String viaQuery =
                "FIND emp e FETCH e.deptno deptno ASC,"
                        + " to_double(agg(e.sum_sal)) / (agg(e.emp_count) - agg(e.emp_count)) r";
        var rw = rewriter.rewrite(viaQuery);
        org.junit.jupiter.api.Assertions.assertTrue(rw.ok(), () -> "" + rw.violations());
        String[] lines = csv(rw.kql()).split("\\R");
        org.junit.jupiter.api.Assertions.assertEquals(4, lines.length, csv(rw.kql()));
        for (int i = 1; i < lines.length; i++) {
            org.junit.jupiter.api.Assertions.assertTrue(
                    lines[i].matches("\"\\d+\", \"\"?"), lines[i]);
        }
        // the derived measure: its own sum_sal / dept_count with a zero divisor
        AggRewriter r = withDerived("to_double(agg(emp.sum_sal)) / (agg(dept.dept_count) - 1)");
        var d =
                r.rewrite(
                        "FIND emp e, e VIA same_department dept d"
                                + " FETCH e.deptno deptno ASC, agg(e.sal_per_dept) x");
        org.junit.jupiter.api.Assertions.assertTrue(d.ok(), () -> "" + d.violations());
        for (String line : csv(d.kql()).split("\\R")) {
            org.junit.jupiter.api.Assertions.assertFalse(line.toLowerCase().contains("inf"), line);
        }
    }

    @Test
    void aMeasureThatJoinsIsWrittenWithoutLayersWhenTheQueryCannotFanOut() {
        AggRewriter r = withJoinMeasure("sum(sal * d.deptno)", "same_department", "dept");
        // the joined table is a link of the query itself; the rows are those of the layers
        assertPlainOrLayered(r, "FIND emp e FETCH e.job job ASC, agg(e.sal_x) x", true);
        assertPlainOrLayered(
                r,
                "FIND emp e, e VIA same_department dept dd FETCH dd.dname dname ASC,"
                        + " agg(e.sal_x) x",
                true);
        // a fan-out in the query: the layers
        assertPlainOrLayered(
                r, "FIND emp e, e VIA same_owner pet p FETCH e.job job ASC, agg(e.sal_x) x", false);
        var rw = r.rewrite("FIND emp e FETCH e.job job ASC, agg(e.sal_x) x");
        org.junit.jupiter.api.Assertions.assertTrue(
                rw.kql().contains("VIA same_department + dept aggj1_1")
                        || rw.kql().contains(" + dept aggj1_1"),
                rw.kql());
    }

    private AggRewriter withBonusMeasure() {
        var copy = new ai.koryki.measure.catalog.MeasureCatalog();
        measures.getTables()
                .forEach((k, v) -> copy.getTables().put(k, new java.util.ArrayList<>(v)));
        var m = new ai.koryki.measure.catalog.Measure("bonus_sal", "sum(sal)");
        var c = new ai.koryki.catalog.schema.Concept();
        c.setTypeFamily("DECIMAL");
        m.setConcept(c);
        ai.koryki.measure.Measures.add(copy, "bonus", m);
        return new AggRewriter(schema, model, copy);
    }

    /**
     * The catalog declares all four columns of bonus as its key (each row is distinct); here it is
     * a table with no key, as the database has it. Restored afterwards: the schema is shared.
     */
    private void withBonusKeyless(Runnable test) {
        var columns = schema.getTable("bonus").orElseThrow().getColumns();
        List<Integer> saved = columns.stream().map(c -> c.getPkPos()).toList();
        columns.forEach(c -> c.setPkPos(0));
        try {
            test.run();
        } finally {
            for (int i = 0; i < columns.size(); i++) {
                columns.get(i).setPkPos(saved.get(i));
            }
        }
    }

    @Test
    void aTableWithoutAKeyIsReadWhenTheQueryNeedsNoIdentity() {
        withBonusKeyless(this::bonusPlain);
    }

    private void bonusPlain() {
        // bonus has no primary key; the plain form counts its rows as they are
        AggRewriter r = withBonusMeasure();
        var rw = r.rewrite("FIND bonus b FETCH b.job job ASC, agg(b.bonus_sal) s");
        org.junit.jupiter.api.Assertions.assertTrue(rw.ok(), () -> "" + rw.violations());
        org.junit.jupiter.api.Assertions.assertFalse(rw.kql().contains("aggd"), rw.kql());
        // the layers cannot be written for it: no identity
        org.junit.jupiter.api.Assertions.assertFalse(
                r.layered().rewrite("FIND bonus b FETCH b.job job, agg(b.bonus_sal) s").ok());
        sameRowsAsPlainQuery(
                r,
                "FIND bonus b FETCH b.job job ASC, agg(b.bonus_sal) s",
                "FIND bonus b FETCH b.job job ASC, sum(b.sal) s");
    }

    @Test
    void aTableWithoutAKeyIsRefusedWhereTheLayersNeedItsIdentity() {
        withBonusKeyless(this::bonusRefused);
    }

    private void bonusRefused() {
        AggRewriter r = withBonusMeasure();
        // ROLLUP, an optional link and a link that repeats the rows need the layers
        for (String kql :
                List.of(
                        "FIND bonus b FETCH b.job job, agg(b.bonus_sal) s ROLLUP",
                        "FIND bonus b, b VIA fk_bonus_emp + emp e FETCH e.job job,"
                                + " agg(b.bonus_sal) s",
                        "FIND bonus b, b VIA fk_bonus_emp emp e FETCH e.job job,"
                                + " agg(b.bonus_sal) s")) {
            refusedWith(r, kql, "has no primary key");
        }
    }

    @Test
    void aUniqueKeyOfColumnsThatAreNotNullIsTheIdentityOfATableWithoutAPrimaryKey() {
        var table = schema.getTable("bonus").orElseThrow();
        var savedIndexes = table.getIndexes();
        var unique = new ai.koryki.catalog.schema.Index();
        unique.setName("bonus_all");
        unique.setUnique(true);
        unique.setKeys(
                table.getColumns().stream()
                        .map(c -> new ai.koryki.catalog.schema.IndexKey(c.getName(), null, null))
                        .toList());
        table.setIndexes(List.of(unique));
        try {
            withBonusKeyless(
                    () -> {
                        AggRewriter r = withBonusMeasure();
                        // ROLLUP needs the layers, and the layers have an identity now
                        var rw =
                                r.rewrite(
                                        "FIND bonus b FETCH b.job job, agg(b.bonus_sal) s ROLLUP");
                        org.junit.jupiter.api.Assertions.assertTrue(
                                rw.ok(), () -> "" + rw.violations());
                        org.junit.jupiter.api.Assertions.assertTrue(
                                rw.kql().contains("FETCH DISTINCT"), rw.kql());
                        org.junit.jupiter.api.Assertions.assertEquals(
                                csv("FIND bonus b FETCH b.job job, sum(b.sal) s ROLLUP"),
                                csv(rw.kql()));
                    });
        } finally {
            table.setIndexes(savedIndexes);
        }
    }
}
