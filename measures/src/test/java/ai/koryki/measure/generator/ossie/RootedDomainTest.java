/*
 * Copyright 2025-2026 Johannes Zemlin
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package ai.koryki.measure.generator.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.koryki.catalog.CatalogLoader;
import ai.koryki.catalog.domain.Model;
import ai.koryki.catalog.schema.Schema;
import ai.koryki.databases.cases.CSVAssert;
import ai.koryki.databases.cases.ListWithSqlResult;
import ai.koryki.duckdb.DuckdbDatabase;
import ai.koryki.duckdb.SqlQueryRenderer;
import ai.koryki.iql.LinkResolver;
import ai.koryki.kql.Engine;
import ai.koryki.kql.EngineBuilder;
import ai.koryki.kql.HeaderInfo;
import ai.koryki.measure.MeasureCatalogLoader;
import ai.koryki.measure.MeasureCopy;
import ai.koryki.measure.catalog.FilterDirection;
import ai.koryki.measure.catalog.MeasureCatalog;
import ai.koryki.measure.catalog.MeasureDomain;
import ai.koryki.measure.catalog.RelationDirection;
import ai.koryki.measure.generator.AggRewriter;
import ai.koryki.measure.generator.Rewritten;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * {@link AggRewriter#rooted}: a domain of its own for every measure, against the tables of Julian
 * Hyde's {@code filter_direction} experiment on the Apache Ossie mailing list (2026-11-28, EMP and
 * PET). One query text per question; the four models differ only in the direction of the one
 * relationship between pet (many) and emp (one):
 *
 * <ul>
 *   <li>B, both: {@link FilterDirection#BOTH}
 *   <li>E, emp to pet only: {@link FilterDirection#TO_FROM}
 *   <li>P, pet to emp only: {@link FilterDirection#FROM_TO}
 *   <li>N, none: {@link FilterDirection#NONE}
 * </ul>
 *
 * The default rewriter gives the same rows for B and E in Q1 and for B and P in Q2 (see {@code
 * FilterDirectionCasesTest}); it has one domain for every measure, and so cannot give the other
 * cells.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RootedDomainTest {

    private static final String CATALOG = "/ai/koryki/duckdb/databases/scott";
    private static final Pattern FIELD = Pattern.compile("\"((?:[^\"]|\"\")*)\"");

    private static final String LINK = "FIND emp e, e VIA same_owner pet p";
    private static final String BOTH_MEASURES =
            " FETCH agg(e.emp_count) empcount, agg(p.pet_count) petcount";

    private static final String Q1 = LINK + " FILTER e.job = 'MANAGER'" + BOTH_MEASURES;
    private static final String Q2 = LINK + " FILTER p.species = 'CAT'" + BOTH_MEASURES;
    private static final String Q3 = LINK + " FETCH e.job, agg(p.pet_count) petcount";
    private static final String Q4 = LINK + " FETCH p.species, agg(e.emp_count) empcount";

    private Schema schema;
    private Model model;
    private MeasureCatalog measures;
    private Engine<HeaderInfo, ListWithSqlResult<HeaderInfo>> engine;

    @BeforeAll
    void setup() throws IOException {
        Locale locale = Locale.ENGLISH;
        schema = CatalogLoader.db(CATALOG);
        model = CatalogLoader.model(CATALOG + "/model", locale);
        try (InputStream in = getClass().getResourceAsStream(CATALOG + "/measures.json")) {
            measures = MeasureCatalogLoader.read(in, schema);
        }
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
                        .build();
    }

    private AggRewriter model(FilterDirection direction) {
        return new AggRewriter(schema, model, measures).rooted(Map.of("same_owner", direction));
    }

    private List<String> rows(AggRewriter rewriter, String kql) {
        Rewritten r = rewriter.rewrite(kql);
        assertTrue(r.ok(), () -> kql + " was refused: " + r.violations());
        String[] lines = new CSVAssert<>(engine, r.kql(), "rooted").getCsv().split("\\R");
        List<String> rows = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            Matcher m = FIELD.matcher(lines[i]);
            List<String> cells = new ArrayList<>();
            while (m.find()) {
                cells.add(m.group(1).isEmpty() ? "null" : m.group(1));
            }
            rows.add(String.join("|", cells));
        }
        Collections.sort(rows);
        return rows;
    }

    private static List<String> table(String... rows) {
        List<String> list = new ArrayList<>(List.of(rows));
        Collections.sort(list);
        return list;
    }

    private void check(String kql, List<String> b, List<String> e, List<String> p, List<String> n) {
        assertEquals(b, rows(model(FilterDirection.BOTH), kql), "model B");
        assertEquals(e, rows(model(FilterDirection.TO_FROM), kql), "model E");
        assertEquals(p, rows(model(FilterDirection.FROM_TO), kql), "model P");
        assertEquals(n, rows(model(FilterDirection.NONE), kql), "model N");
    }

    /** Managers and their pets: the filter on emp reaches the pets only from emp to pet. */
    @Test
    void q1FilterOnEmp() {
        check(Q1, table("3|3"), table("3|3"), table("3|8"), table("3|8"));
    }

    /** Cats and their owners: the filter on pet reaches the employees only from pet to emp. */
    @Test
    void q2FilterOnPet() {
        check(Q2, table("3|4"), table("14|4"), table("3|4"), table("14|4"));
    }

    /**
     * Pets by the job of the owner. The thread's table has the four jobs that own pets, with 8 in
     * each, for P and N. A pet counted in every group of {@code emp.job} has every job of the table
     * in front of it, so the president is a group as well: the mailing list is asked which is
     * meant.
     */
    @Test
    void q3PetsByJob() {
        List<String> joined = table("ANALYST|2", "CLERK|1", "MANAGER|3", "SALESMAN|1", "null|1");
        List<String> crossed =
                table("ANALYST|8", "CLERK|8", "MANAGER|8", "PRESIDENT|8", "SALESMAN|8");
        check(Q3, joined, joined, crossed, crossed);
    }

    /**
     * Employees by species: 15 over 14 employees where the key is joined, and 14 in each where not.
     */
    @Test
    void q4EmployeesBySpecies() {
        List<String> joined = table("CAT|3", "DOG|2", "HAMSTER|1", "null|9");
        List<String> crossed = table("CAT|14", "DOG|14", "HAMSTER|14");
        check(Q4, joined, crossed, joined, crossed);
    }

    /** The default rewriter is not changed: pets first still gives one domain for both measures. */
    @Test
    void theDefaultKeepsTheSharedGraph() {
        String kql =
                "FIND pet p, p VIA same_owner + emp e FILTER e.job = 'MANAGER'" + BOTH_MEASURES;
        assertEquals(table("1|8"), rows(new AggRewriter(schema, model, measures), kql));
    }

    /** The link kind of the query is not the semantics: the directions are. */
    @Test
    void theWrittenLinkKindDoesNotChangeTheRows() {
        String optional =
                "FIND emp e, e VIA same_owner + pet p FILTER e.job = 'MANAGER'" + BOTH_MEASURES;
        assertEquals(table("3|3"), rows(model(FilterDirection.BOTH), optional));
        assertEquals(table("3|8"), rows(model(FilterDirection.FROM_TO), optional));
    }

    /**
     * Pet to emp only: the emp layer keeps the filter, the pet layer has neither it nor the link.
     */
    @Test
    void eachLayerStartsAtItsOwnTable() {
        String kql = model(FilterDirection.FROM_TO).rewrite(Q1).kql();
        assertTrue(kql.contains("FIND emp e\n FILTER e.job = 'MANAGER'\n FETCH DISTINCT"), kql);
        assertTrue(kql.contains("FIND pet p\n FETCH DISTINCT"), kql);
        String crossed = model(FilterDirection.NONE).rewrite(Q3).kql();
        assertTrue(crossed.contains("FIND pet p, p CROSS emp e"), crossed);
    }

    @Test
    void whatItCannotMeanIsRefused() {
        AggRewriter r = model(FilterDirection.BOTH);
        for (String kql :
                List.of(
                        "FIND emp e, e VIA same_owner FULL pet p" + BOTH_MEASURES,
                        "FIND emp e, e CROSS pet p" + BOTH_MEASURES,
                        "FIND emp e, e [empno = empno] pet p" + BOTH_MEASURES)) {
            Rewritten rw = r.rewrite(kql);
            assertFalse(rw.ok(), kql);
            assertTrue(rw.violations().get(0).startsWith("rooted()"), rw.violations().toString());
        }
    }

    // ----- how a direction is named -----

    /** The link of the query need not be named: the direction is the relation's. */
    @Test
    void aDirectionAppliesWhetherOrNotTheQueryNamesTheLink() {
        String unnamed = "FIND emp e, e pet p FILTER e.job = 'MANAGER'" + BOTH_MEASURES;
        assertEquals(table("3|8"), rows(model(FilterDirection.FROM_TO), unnamed));
        // by the name of the relation, as by that of the link
        AggRewriter byRelation =
                new AggRewriter(schema, model, measures)
                        .rooted(Map.of("fk_pet_emp", FilterDirection.FROM_TO));
        assertEquals(table("3|8"), rows(byRelation, unnamed));
        assertEquals(table("3|8"), rows(byRelation, Q1));
    }

    @Test
    void aNameThatIsNoRelationOrLinkIsRefusedAtOnce() {
        var base = new AggRewriter(schema, model, measures);
        var e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> base.rooted(Map.of("same_ownr", FilterDirection.FROM_TO)));
        assertTrue(e.getMessage().contains("same_ownr"), e.getMessage());
        // two names of one relation that disagree
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        base.rooted(
                                Map.of(
                                        "same_owner", FilterDirection.FROM_TO,
                                        "fk_pet_emp", FilterDirection.TO_FROM)));
    }

    // ----- a filter over several tables -----

    /** An OR over two tables would lose the rows with no partner on an inner link. */
    @Test
    void aFilterThatReadsSeveralTablesIsRefused() {
        Rewritten rw =
                model(FilterDirection.BOTH)
                        .rewrite(
                                LINK
                                        + " FILTER e.job = 'MANAGER' OR p.species = 'CAT'"
                                        + BOTH_MEASURES);
        assertFalse(rw.ok());
        assertTrue(
                rw.violations().get(0).contains("more than one table"), rw.violations().toString());
        // one filter for each table is how it is written
        assertTrue(
                model(FilterDirection.BOTH)
                        .rewrite(
                                LINK
                                        + " FILTER e.job = 'MANAGER' AND p.species = 'CAT'"
                                        + BOTH_MEASURES)
                        .ok());
    }

    /** Two relations between two tables: refused only where their directions differ. */
    @Test
    void severalRelationsBetweenTwoTablesAreAmbiguousOnlyIfTheirDirectionsDiffer() {
        Schema copy = ai.koryki.catalog.SchemaCopy.deepCopy(schema);
        var second =
                ai.koryki.catalog.SchemaCopy.deepCopy(
                        copy.getRelations().stream()
                                .filter(r -> r.getName().equals("fk_pet_emp"))
                                .findFirst()
                                .orElseThrow());
        second.setName("fk_pet_emp_2");
        copy.getRelations().add(second);
        String kql = "FIND emp e, e pet p FILTER e.job = 'MANAGER'" + BOTH_MEASURES;
        AggRewriter alike =
                new AggRewriter(copy, model, measures)
                        .rooted(
                                Map.of(
                                        "fk_pet_emp", FilterDirection.FROM_TO,
                                        "fk_pet_emp_2", FilterDirection.FROM_TO));
        assertTrue(alike.rewrite(kql).ok(), alike.rewrite(kql).violations().toString());
        AggRewriter differ =
                new AggRewriter(copy, model, measures)
                        .rooted(Map.of("fk_pet_emp", FilterDirection.FROM_TO));
        Rewritten rw = differ.rewrite(kql);
        assertFalse(rw.ok());
        assertTrue(
                rw.violations().get(0).contains("different directions"),
                rw.violations().toString());
    }

    // ----- the file: domain and relations of the measure catalog -----

    private MeasureCatalog rootedCatalog() {
        MeasureCatalog c = MeasureCopy.deepCopy(measures);
        c.setDomain(MeasureDomain.ROOTED);
        c.getRelations().add(new RelationDirection("fk_pet_emp", FilterDirection.FROM_TO));
        return c;
    }

    /** What the catalog says is used by the plain constructor; the variants override it. */
    @Test
    void theCatalogSaysTheDomainAndTheDirections() {
        MeasureCatalog c = rootedCatalog();
        assertEquals(table("3|8"), rows(new AggRewriter(schema, model, c), Q1));
        // the shared domain, whatever the catalog says: the inner link of the query decides
        assertEquals(table("1|3"), rows(new AggRewriter(schema, model, c).shared(), Q1));
        // the directions of the caller replace the catalog's
        assertEquals(table("3|3"), rows(new AggRewriter(schema, model, c).rooted(Map.of()), Q1));
        // a catalog that says nothing is shared
        assertEquals(table("1|3"), rows(new AggRewriter(schema, model, measures), Q1));
    }

    @Test
    void theFileIsReadWrittenCopiedAndChecked() {
        String json =
                "{\"domain\": \"ROOTED\", \"relations\": [ {\"name\": \"fk_pet_emp\","
                        + " \"filterDirection\": \"from_to\"} ], \"tables\": []}";
        MeasureCatalog c = MeasureCatalogLoader.read(json, schema);
        assertEquals(MeasureDomain.ROOTED, c.getDomain());
        assertEquals(FilterDirection.FROM_TO, c.getRelations().get(0).getFilterDirection());
        String written = MeasureCatalogLoader.toJson(c);
        assertTrue(written.contains("\"rooted\"") && written.contains("\"from_to\""), written);
        MeasureCatalog copy = MeasureCopy.deepCopy(c);
        assertEquals(MeasureDomain.ROOTED, copy.getDomain());
        assertEquals("fk_pet_emp", copy.getRelations().get(0).getName());

        for (String bad :
                List.of(
                        "{\"relations\": [ {\"name\": \"nope\", \"filterDirection\": \"both\"} ]}",
                        "{\"relations\": [ {\"name\": \"fk_pet_emp\"} ]}",
                        "{\"relations\": [ {\"name\": \"fk_pet_emp\", \"filterDirection\": \"both\"},"
                                + " {\"name\": \"FK_PET_EMP\", \"filterDirection\": \"none\"} ]}",
                        // from a table to itself: both ends are emp
                        "{\"relations\": [ {\"name\": \"fk_emp_mgr\", \"filterDirection\": \"from_to\"} ]}")) {
            assertThrows(RuntimeException.class, () -> MeasureCatalogLoader.read(bad, schema), bad);
        }
        // the same relation with none or both is fine
        MeasureCatalogLoader.read(
                "{\"relations\": [ {\"name\": \"fk_emp_mgr\", \"filterDirection\": \"none\"} ]}",
                schema);
    }

    @Test
    void aGroupALayerHasNoRowsForGetsWhatTheMeasureIsOverNoRows() {
        // jobs without a pet are groups of the emp layer only. What the pet layer gives them is not
        // written down per aggregate function: it is its own expression over no rows.
        MeasureCatalog more = MeasureCopy.deepCopy(measures);
        for (var m :
                Map.of(
                                "species_count", "count(species)",
                                "age_or_zero", "coalesce(sum(age), 0)",
                                "age_sum", "sum(age)")
                        .entrySet()) {
            ai.koryki.measure.Measures.add(
                    more, "pet", new ai.koryki.measure.catalog.Measure(m.getKey(), m.getValue()));
        }
        AggRewriter rewriter =
                new AggRewriter(schema, model, more)
                        .rooted(Map.of("same_owner", FilterDirection.BOTH));
        List<String> rows =
                rows(
                        rewriter,
                        LINK
                                + " FETCH e.job job, agg(e.emp_count) emps, agg(p.pet_count) pets,"
                                + " agg(p.species_count) species, agg(p.age_or_zero) age0,"
                                + " agg(p.age_sum) age");
        List<String> withoutPets =
                rows.stream().filter(r -> r.split("\\|")[2].equals("0")).toList();
        assertFalse(withoutPets.isEmpty(), "some job has no pet: " + rows);
        for (String r : withoutPets) {
            String[] c = r.split("\\|", -1);
            // count 0, count(col) 0, coalesce(sum) 0, sum NULL
            assertEquals(List.of("0", "0", "0", "null"), List.of(c[2], c[3], c[4], c[5]), r);
        }
        for (String r : rows) {
            assertFalse(r.split("\\|", -1)[2].equals("null"), "a count is never NULL: " + r);
        }
    }

    @Test
    void theSharedDomainTypesTheNullOfAMeasureWithoutConceptFromItsExpression() {
        // no concept to read the type from, and no function name to guess it from: core derives it
        MeasureCatalog more = MeasureCopy.deepCopy(measures);
        ai.koryki.measure.Measures.add(
                more,
                "pet",
                new ai.koryki.measure.catalog.Measure("species_count", "count(species)"));
        ai.koryki.measure.Measures.add(
                more, "pet", new ai.koryki.measure.catalog.Measure("age_sum", "sum(age)"));
        Rewritten r =
                new AggRewriter(schema, model, more)
                        .rewrite(
                                LINK
                                        + " FETCH e.job job, agg(e.emp_count) emps,"
                                        + " agg(p.species_count) species, agg(p.age_sum) age");
        assertTrue(r.ok(), () -> String.valueOf(r.violations()));
        assertTrue(r.kql().contains("to_integer(NULL)"), r.kql());
        assertFalse(r.kql().contains("FILTER FALSE"), r.kql());
        assertFalse(
                rows(
                                new AggRewriter(schema, model, more),
                                LINK
                                        + " FETCH e.job job, agg(e.emp_count) emps, agg(p.species_count) species")
                        .isEmpty());
    }
}
