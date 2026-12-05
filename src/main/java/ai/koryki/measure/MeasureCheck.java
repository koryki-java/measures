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
package ai.koryki.measure;

import ai.koryki.catalog.Tables;
import ai.koryki.catalog.schema.Column;
import ai.koryki.catalog.schema.Schema;
import ai.koryki.catalog.schema.Table;
import ai.koryki.catalog.schema.TableIdentifier;
import ai.koryki.catalog.types.ConceptResolver;
import ai.koryki.catalog.types.TypeDescriptorParser;
import ai.koryki.measure.catalog.Measure;
import ai.koryki.measure.catalog.MeasureCatalog;
import ai.koryki.measure.catalog.MeasureJoin;
import ai.koryki.measure.catalog.TableMeasures;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Whether the measures fit the schema they are kept beside. What can be said about a measure
 * without parsing its expression: that it belongs to a table the schema has, has a name that is its
 * own, an expression, and at most one concept, which the schema can resolve.
 *
 * <p>The expression itself is not parsed here. The measures do not know the query language at load;
 * whoever evaluates a measure reads it, and reports what is wrong with it where it is used.
 *
 * <p>Not checked, on purpose: whether the table has a primary key. A measure counts each row of its
 * table once, and the key is the identity of the row, but a model may state it another way (a
 * unique key, for one). Whoever evaluates the measure needs an identity where the layers are
 * written (the plain form needs none) and refuses the one that has none there, in the words of the
 * query.
 */
public final class MeasureCheck {

    /** A call of {@code agg()}: the sign of a derived measure, as the rewriter detects it. */
    private static final Pattern DERIVED = Pattern.compile("(?<![a-z_0-9])agg\\s*\\(");

    private MeasureCheck() {}

    /**
     * @throws IllegalArgumentException for the first mistake, naming the table and the measure
     */
    public static void check(Schema schema, MeasureCatalog catalog) {
        directions(schema, catalog);
        Set<TableIdentifier> listed = new HashSet<>();
        for (TableMeasures entry : catalog.getTables()) {
            TableIdentifier id = Measures.identifier(entry);
            if (!listed.add(id)) {
                throw new IllegalArgumentException(
                        "measures of table '" + Tables.text(id) + "': the table is listed twice");
            }
            Optional<Table> table =
                    schema.getTables() == null ? Optional.empty() : Tables.find(schema, id);
            if (table.isEmpty()) {
                throw new IllegalArgumentException(
                        "measures of table '"
                                + Tables.text(id)
                                + "': the schema has no such table");
            }
            check(schema, table.get(), entry.getMeasures());
        }
    }

    /**
     * The directions name relations of the schema, each once, and say something: a direction other
     * than {@code both} on a relation from a table to itself has no meaning, as the table is on
     * both ends.
     */
    private static void directions(Schema schema, MeasureCatalog catalog) {
        Set<String> seen = new HashSet<>();
        for (var d : catalog.getRelations()) {
            if (d.getName() == null || d.getName().isBlank()) {
                throw new IllegalArgumentException("a relation direction has no name");
            }
            String where = "relation '" + d.getName() + "'";
            if (d.getFilterDirection() == null) {
                throw new IllegalArgumentException(where + ": it has no filterDirection");
            }
            if (!seen.add(lower(d.getName()))) {
                throw new IllegalArgumentException(where + ": the relation is listed twice");
            }
            var relation =
                    schema.getRelations() == null
                            ? Optional.<ai.koryki.catalog.schema.Relation>empty()
                            : schema.getRelations().stream()
                                    .filter(r -> d.getName().equalsIgnoreCase(r.getName()))
                                    .findFirst();
            if (relation.isEmpty()) {
                throw new IllegalArgumentException(where + ": the schema has no such relation");
            }
            var r = relation.get();
            boolean oneWay =
                    d.getFilterDirection() == ai.koryki.measure.catalog.FilterDirection.FROM_TO
                            || d.getFilterDirection()
                                    == ai.koryki.measure.catalog.FilterDirection.TO_FROM;
            if (oneWay
                    && Tables.startIdentifier(r)
                            .name()
                            .equalsIgnoreCase(Tables.endIdentifier(r).name())
                    && Tables.startIdentifier(r)
                            .qualifier()
                            .equals(Tables.endIdentifier(r).qualifier())) {
                throw new IllegalArgumentException(
                        where
                                + ": a relation from a table to itself has no one-way direction:"
                                + " use both or none");
            }
        }
    }

    private static void check(Schema schema, Table table, List<Measure> measures) {
        Set<String> columns = new HashSet<>();
        for (Column column : table.getColumns()) {
            columns.add(lower(column.getName()));
        }
        Set<String> seen = new HashSet<>();
        for (Measure measure : measures) {
            if (measure.getName() == null || measure.getName().isBlank()) {
                throw new IllegalArgumentException(
                        "table '" + table.getName() + "': a measure has no name");
            }
            String where = "measure '" + table.getName() + "." + measure.getName() + "'";
            if (!seen.add(lower(measure.getName()))) {
                throw new IllegalArgumentException(where + ": the name is used twice");
            }
            if (columns.contains(lower(measure.getName()))) {
                throw new IllegalArgumentException(
                        where + ": the name is the name of a column of the same table");
            }
            if (measure.getExpression() == null || measure.getExpression().isBlank()) {
                throw new IllegalArgumentException(where + ": it has no expression");
            }
            joins(measure, where);
            concept(schema, table, measure, where);
        }
    }

    /**
     * What can be said about the joins of a measure without the model: each names an alias, an
     * entity and a link, an alias is used once, and a derived measure (one that reads {@code
     * agg()}) has no columns to read, so no joins. That the entity and the link exist, and that the
     * link leads to one row, is decided where the model is at hand: the rewriter says so when the
     * measure is used.
     */
    private static void joins(Measure measure, String where) {
        if (measure.getJoins() == null || measure.getJoins().isEmpty()) {
            return;
        }
        if (DERIVED.matcher(measure.getExpression()).find()) {
            throw new IllegalArgumentException(
                    where + ": a measure that reads other measures has no columns, so no joins");
        }
        Set<String> aliases = new HashSet<>();
        for (MeasureJoin join : measure.getJoins()) {
            if (blank(join.getAlias()) || blank(join.getEntity()) || blank(join.getVia())) {
                throw new IllegalArgumentException(
                        where + ": a join needs an alias, an entity and a via");
            }
            if (join.getFrom() != null && !aliases.contains(join.getFrom())) {
                throw new IllegalArgumentException(
                        where
                                + ": the join '"
                                + join.getAlias()
                                + "' starts from '"
                                + join.getFrom()
                                + "', which is not an earlier join");
            }
            if (!aliases.add(join.getAlias())) {
                throw new IllegalArgumentException(
                        where + ": the join alias '" + join.getAlias() + "' is used twice");
            }
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static void concept(Schema schema, Table table, Measure measure, String where) {
        if (measure.getConcept() != null && measure.getConceptRef() != null) {
            throw new IllegalArgumentException(
                    where
                            + ": it has a concept of its own and refers to '"
                            + measure.getConceptRef()
                            + "'; a measure has one or the other");
        }
        if (measure.getConceptRef() != null
                && (schema.getConcepts() == null
                        || !schema.getConcepts().containsKey(measure.getConceptRef()))) {
            throw new IllegalArgumentException(
                    where
                            + ": it refers to the concept '"
                            + measure.getConceptRef()
                            + "', which the schema does not have");
        }
        if (measure.getConcept() != null) {
            // core checks the concepts of columns; a measure's own is put in a column of a schema
            // of
            // its own, with the concepts of this one, and checked the same way
            Column column = new Column(measure.getName());
            column.setConcept(measure.getConcept());
            Table probe = new Table(table.getName());
            probe.addColumn(column);
            Schema alone = new Schema();
            alone.setName(schema.getName());
            alone.setConcepts(schema.getConcepts());
            alone.setTables(List.of(probe));
            try {
                new ConceptResolver(alone).check(new TypeDescriptorParser() {});
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(where + ": " + e.getMessage(), e);
            }
        }
    }

    private static String lower(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
