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

/**
 * The direction a filter travels along one relation of the schema, by the relation's name. Plain
 * data. In the file: {@code { "name": "fk_pet_emp", "filterDirection": "from_to" }}.
 */
public class RelationDirection {

    private String name;
    private FilterDirection filterDirection;

    public RelationDirection() {}

    public RelationDirection(String name, FilterDirection filterDirection) {
        this.name = name;
        this.filterDirection = filterDirection;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public FilterDirection getFilterDirection() {
        return filterDirection;
    }

    public void setFilterDirection(FilterDirection filterDirection) {
        this.filterDirection = filterDirection;
    }
}
