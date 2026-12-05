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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The queries Julian Hyde ran against four models of {@code filter_direction} on the Ossie mailing
 * list (2026-11-28), on the EMP and PET tables, as KQL: the rows of the {@code csv} golden against
 * the tables of the thread.
 *
 * <p>The models: B (both), E (emp to pet), P (pet to emp), N (none). A model is a way to write the
 * join in KQL: which side is written first, whether the link is optional ({@code +}), inner, or a
 * {@code CROSS}. The queries are {@code fd_*.kql} of the schema {@code ossie} of the corpus.
 *
 * <p>The tests named {@code q1..q4} are what is equal. {@link #whereTheyDiffer} pins what is not,
 * so a change of either side shows up here.
 */
class FilterDirectionCasesTest {

    private static final Pattern FIELD = Pattern.compile("\"((?:[^\"]|\"\")*)\"");

    private static List<String> rows(String query) throws IOException {
        Path root = Path.of(System.getProperty("test.root"), System.getProperty("test.corpus"));
        List<String> lines =
                Files.readAllLines(root.resolve("expected/kql/ossie/csv/" + query + ".csv"));
        List<String> rows = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            Matcher m = FIELD.matcher(line);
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

    /** Models B and E, KQL: employees first, the pets optional, the filter on the first side. */
    @Test
    void q1FilterOnEmpGivesThreeAndThreeWhenEmpIsWrittenFirst() throws IOException {
        assertEquals(table("3|3"), rows("fd_q1_emp_first_left"));
    }

    /** Models E and N: the filter on pet does not reach emp, so all 14 employees stay. */
    @Test
    void q2EmployeesStayWhenTheFilterIsOnTheOptionalPet() throws IOException {
        assertEquals(table("14|4"), rows("fd_q2_emp_first_left"));
    }

    /** Models B and P: JONES has two cats and is counted once. */
    @Test
    void q2OwnersOfCatsAreThreeBecauseJonesCountsOnce() throws IOException {
        assertEquals(table("3|4"), rows("fd_q2_pet_first_left"));
        assertEquals(table("3|4"), rows("fd_q2_inner"));
    }

    /** Models B and E: the null group is TRAMP; PRESIDENT is absent because KING has no pet. */
    @Test
    void q3PetsByJob() throws IOException {
        assertEquals(
                table("ANALYST|2", "CLERK|1", "MANAGER|3", "SALESMAN|1", "null|1"),
                rows("fd_q3_pet_first_left"));
    }

    /**
     * Models B and P: the rows add up to 15 for 14 employees; the null row is the nine without a
     * pet.
     */
    @Test
    void q4EmployeesBySpecies() throws IOException {
        assertEquals(table("CAT|3", "DOG|2", "HAMSTER|1", "null|9"), rows("fd_q4_emp_first_left"));
    }

    /** Models E and N: 14 in every group, no null row. */
    @Test
    void q4EveryEmployeeInEverySpeciesWithoutFlow() throws IOException {
        assertEquals(table("CAT|14", "DOG|14", "HAMSTER|14"), rows("fd_q4_cross"));
    }

    /**
     * Models P and N, Q1. The thread: 3 employees, 8 pets. One FIND shares its join graph between
     * the measures, so the managers that own no pet are not in the employee layer: 1, not 3. A FULL
     * link keeps them but also every other employee: 14.
     */
    @Test
    void whereTheyDiffer() throws IOException {
        assertEquals(table("1|8"), rows("fd_q1_pet_first_left"));
        assertEquals(table("14|8"), rows("fd_q1_full"));
        // Models P and N, Q3. The thread's table has four jobs and 8 in each; with CROSS the
        // president is a group as well, as nothing links the employee to a pet.
        assertEquals(
                table("ANALYST|8", "CLERK|8", "MANAGER|8", "PRESIDENT|8", "SALESMAN|8"),
                rows("fd_q3_cross"));
    }
}
