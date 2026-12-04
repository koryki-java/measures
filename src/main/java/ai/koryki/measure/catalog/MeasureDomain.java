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

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * The rows a measure is evaluated over in a query that reads several.
 *
 * <p>In JSON the lower-case name; any case is read. A catalog that says nothing is {@link #SHARED}.
 */
public enum MeasureDomain {
    /**
     * The source graph of the query, as written, for every measure: the links the author wrote, and
     * whether they are optional, say which rows are kept.
     */
    SHARED,
    /**
     * A domain of its own for every measure, as Apache Ossie's layer 3 has it: it starts at the
     * table of the measure, and the {@link FilterDirection} of the relations say where a filter
     * reaches and a group key is joined (see {@code AggRewriter#rooted}).
     */
    ROOTED;

    @JsonValue
    public String json() {
        return name().toLowerCase(Locale.ROOT);
    }

    @JsonCreator
    public static MeasureDomain of(String text) {
        return valueOf(text.trim().toUpperCase(Locale.ROOT));
    }
}
