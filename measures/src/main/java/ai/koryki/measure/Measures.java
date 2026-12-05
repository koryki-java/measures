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
import ai.koryki.catalog.schema.TableIdentifier;
import ai.koryki.measure.catalog.Measure;
import ai.koryki.measure.catalog.MeasureCatalog;
import ai.koryki.measure.catalog.TableMeasures;
import java.util.List;
import java.util.Optional;

/**
 * Lookups in and additions to a {@link MeasureCatalog}, kept off the data class as core keeps its
 * own.
 */
public final class Measures {

    private Measures() {}

    /** The measures of the table, in the order they were written; none for a table without. */
    public static List<Measure> of(MeasureCatalog catalog, TableIdentifier table) {
        return catalog.getTables().stream()
                .filter(t -> identifier(t).equals(table))
                .flatMap(t -> t.getMeasures().stream())
                .toList();
    }

    /** The measures of the table of this name that has no qualifier of its own. */
    public static List<Measure> of(MeasureCatalog catalog, String table) {
        return of(catalog, Tables.identifier(null, table));
    }

    public static Optional<Measure> find(
            MeasureCatalog catalog, TableIdentifier table, String name) {
        return of(catalog, table).stream().filter(m -> name.equals(m.getName())).findFirst();
    }

    public static Optional<Measure> find(MeasureCatalog catalog, String table, String name) {
        return find(catalog, Tables.identifier(null, table), name);
    }

    /** Adds the measure to the table, which is created if it is new; returns the catalog. */
    public static MeasureCatalog add(
            MeasureCatalog catalog, TableIdentifier table, Measure measure) {
        TableMeasures entry =
                catalog.getTables().stream()
                        .filter(t -> identifier(t).equals(table))
                        .findFirst()
                        .orElseGet(
                                () -> {
                                    TableMeasures created = new TableMeasures();
                                    created.setTable(table.name());
                                    created.setQualifier(
                                            table.qualifier().isEmpty() ? null : table.qualifier());
                                    catalog.getTables().add(created);
                                    return created;
                                });
        entry.getMeasures().add(measure);
        return catalog;
    }

    public static MeasureCatalog add(MeasureCatalog catalog, String table, Measure measure) {
        return add(catalog, Tables.identifier(null, table), measure);
    }

    /** The table an entry of the catalog is about. */
    public static TableIdentifier identifier(TableMeasures entry) {
        return Tables.identifier(entry.getQualifier(), entry.getTable());
    }

    /** True if no table has a measure. */
    public static boolean isEmpty(MeasureCatalog catalog) {
        return catalog.getTables().stream().allMatch(t -> t.getMeasures().isEmpty());
    }
}
