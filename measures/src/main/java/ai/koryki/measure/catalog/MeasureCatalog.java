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
package ai.koryki.measure.catalog;

import java.util.ArrayList;
import java.util.List;

/**
 * The measures of a catalog, by the table they belong to. Kept beside the catalog ({@code
 * db.json}), not in it, so that they are not tied to the classes of core ({@code Table} is not
 * extended), survive a catalog that is written again, and change without a release of core.
 *
 * <p>In JSON, one entry per table, the qualifier only for a table that has one of its own:
 *
 * <pre>
 * { "tables": [
 *     { "table": "orders", "measures": [ { "name": "revenue", "expression": "sum(amount)" } ] },
 *     { "table": "orders", "qualifier": ["archive"], "measures": [ ... ] } ] }
 * </pre>
 *
 * <p>Beside the tables a catalog may say how measures are evaluated: {@code "domain": "rooted"}
 * and, for the relations of the schema, the direction a filter travels along them:
 *
 * <pre>
 * { "domain": "rooted",
 *   "relations": [ { "name": "fk_pet_emp", "filterDirection": "from_to" } ],
 *   "tables": [ ... ] }
 * </pre>
 *
 * <p>The older form, an object from table name to measures, is still read (see {@code
 * MeasureCatalogLoader}) and never written.
 *
 * <p>Plain data, like the classes of {@code ai.koryki.catalog.schema}: no logic. Reading, writing,
 * copying, checking against a schema and looking measures up are in {@code ai.koryki.measure}.
 */
public class MeasureCatalog {

    private MeasureDomain domain;
    private List<RelationDirection> relations = new ArrayList<>();
    private List<TableMeasures> tables = new ArrayList<>();

    /** The domain of the measures; null says nothing, and is {@link MeasureDomain#SHARED}. */
    public MeasureDomain getDomain() {
        return domain;
    }

    public void setDomain(MeasureDomain domain) {
        this.domain = domain;
    }

    /**
     * The direction a filter travels along the relations of the schema, by name; a relation that is
     * not in it is {@link FilterDirection#BOTH}. Read only in the {@link MeasureDomain#ROOTED}
     * domain.
     */
    public List<RelationDirection> getRelations() {
        return relations;
    }

    public void setRelations(List<RelationDirection> relations) {
        this.relations = relations == null ? new ArrayList<>() : new ArrayList<>(relations);
    }

    public List<TableMeasures> getTables() {
        return tables;
    }

    public void setTables(List<TableMeasures> tables) {
        this.tables = tables;
    }
}
