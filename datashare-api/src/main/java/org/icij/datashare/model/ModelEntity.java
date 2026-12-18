package org.icij.datashare.model;

import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/** One type, not a set: a group is keyed on the entity id and the model, not the type, so statements
 *  carrying two types are refused rather than folded into an entity whose type depends on row order. */
public record ModelEntity(String model, String id, String type, Set<String> modelVersions, Set<String> documentIds, Map<String, List<String>> properties, Date createdAt, Set<String> creators) {
    public ModelEntity(String model, String id, String type, Set<String> modelVersions, Set<String> documentIds,
                       Map<String, List<String>> properties) {
        this(model, id, type, modelVersions, documentIds, properties, null, Set.of());
    }

    public ModelEntity {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(modelVersions, "modelVersions");
        Objects.requireNonNull(documentIds, "documentIds");
        Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(creators, "creators");
        modelVersions = Set.copyOf(modelVersions);
        documentIds = Set.copyOf(documentIds);
        Map<String, List<String>> copy = new LinkedHashMap<>();
        properties.forEach((property, values) -> copy.put(property, List.copyOf(values)));
        properties = Collections.unmodifiableMap(copy);
        creators = Collections.unmodifiableSortedSet(new TreeSet<>(creators));
    }

    /** Folds statements into the entity they describe, one at a time: only its distinct values are
     *  held, so a group larger than memory is not built to be collapsed. Properties and values come
     *  out in natural order, not in the order the statements arrived, so a database collation never
     *  decides what an entity looks like. */
    public static ModelEntity from(Iterable<Statement> statements, Set<String> modelVersions) {
        return from(statements, modelVersions, new TreeSet<>(), Set.of());
    }

    /** {@code writtenAt} and {@code userIds} are filled by the caller while {@code statements} is
     *  iterated, so they are only read once the loop is done. */
    public static ModelEntity from(Iterable<Statement> statements, Set<String> modelVersions, SortedSet<Date> writtenAt,
                                   Set<String> userIds) {
        SortedSet<String> ids = new TreeSet<>();
        SortedSet<String> models = new TreeSet<>();
        SortedSet<String> types = new TreeSet<>();
        Set<String> documentIds = new TreeSet<>();
        Map<String, SortedSet<String>> values = new TreeMap<>();
        for (Statement statement : statements) {
            ids.add(statement.entityId());
            models.add(statement.model());
            types.add(statement.entityType());
            documentIds.add(statement.provenance().documentId());
            values.computeIfAbsent(statement.property(), property -> new TreeSet<>()).add(statement.value());
        }
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("cannot rebuild an entity from no statement");
        }
        if (ids.size() > 1) {
            throw new IllegalArgumentException("statements belong to " + ids.size() + " entities: " + ids);
        }
        if (models.size() > 1) {
            throw new IllegalArgumentException("statements belong to " + models.size() + " models: " + models);
        }
        if (types.size() > 1) {
            throw new IllegalArgumentException("statements give the entity " + types.size() + " types: " + types);
        }
        Map<String, List<String>> properties = new LinkedHashMap<>();
        values.forEach((property, distinct) -> properties.put(property, List.copyOf(distinct)));
        Date createdAt = writtenAt.isEmpty() ? null : writtenAt.first();
        return new ModelEntity(models.first(), ids.first(), types.first(), modelVersions, documentIds, properties,
                               createdAt, userIds);
    }
}
