package org.icij.datashare.tasks;

import org.icij.datashare.model.ModelEntity;
import org.icij.datashare.model.Statement;
import org.icij.datashare.model.StatementRepository;
import org.icij.datashare.user.User;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toList;

public class InMemoryStatementRepository implements StatementRepository {
    final Map<String, Statement> stored = new LinkedHashMap<>();
    final List<String> writers = new ArrayList<>();

    @Override
    public int save(String projectId, String runId, Stream<Statement> statements) {
        List<Statement> written = statements.filter(statement -> !stored.containsKey(statement.id())).toList();
        written.forEach(statement -> stored.put(statement.id(), statement));
        return written.size();
    }

    @Override
    public int deleteBySheet(String projectId, String documentId, String sheet) {
        String section = Statement.Provenance.sheetOrEmpty(sheet);
        List<String> doomed = stored.values().stream()
                                    .filter(statement -> statement.provenance().documentId().equals(documentId))
                                    .filter(statement -> statement.provenance().sheet().equals(section))
                                    .map(Statement::id).collect(toList());
        doomed.forEach(stored::remove);
        return doomed.size();
    }

    @Override
    public Replaced replace(String projectId, String runId, User user, String documentId, String sheet,
                            Stream<Statement> statements, boolean verbatimIds,
                            Runnable beforeCommit) {
        writers.add(user.id);
        String section = Statement.Provenance.sheetOrEmpty(sheet);
        Map<String, Statement> before = new LinkedHashMap<>(stored);
        int retracted = 0;
        int written = 0;
        // The first statement is pulled before the retraction, the stream is never materialised, and a
        // failure puts the previous sheet back, because that is what JooqStatementRepository does: a
        // double that retracts first, buffers or keeps half a sheet cannot fail on the cases those
        // properties exist to cover.
        try (statements) {
            Iterator<Statement> source = statements.iterator();
            boolean pending = true;
            while (source.hasNext()) {
                Statement statement = source.next();
                if (pending) {
                    retracted = deleteBySheet(projectId, documentId, sheet);
                    pending = false;
                }
                requireWrittenBy(statement, documentId, section);
                stored.put(statement.id(), statement);
                written++;
            }
            if (pending) {
                retracted = deleteBySheet(projectId, documentId, sheet);
            }
            beforeCommit.run();
        } catch (RuntimeException e) {
            stored.clear();
            stored.putAll(before);
            throw e;
        }
        return new Replaced(retracted, written);
    }

    private static void requireWrittenBy(Statement statement, String documentId, String sheet) {
        Statement.Provenance provenance = statement.provenance();
        if (!provenance.documentId().equals(documentId) || !provenance.sheet().equals(sheet)) {
            throw new IllegalArgumentException(
                    "statement " + statement.id() + " comes from (" + provenance.documentId() + ", " +
                    provenance.sheet() + "), not (" + documentId + ", " + sheet + ")");
        }
    }

    @Override
    public <R> R entities(String projectId, Function<Stream<ModelEntity>, R> consumer) {
        List<ModelEntity> entities = new ArrayList<>();
        stored.values().stream().collect(groupingBy(Statement::entityId))
              .forEach((id, group) -> entities.add(ModelEntity.from(group, Set.of("1"))));
        return consumer.apply(entities.stream());
    }

    @Override
    public List<String> typeClashes(String projectId) {
        Map<List<String>, Set<String>> typesOf = new LinkedHashMap<>();
        for (Statement statement : stored.values()) {
            List<String> entity = List.of(statement.entityId(), statement.model());
            typesOf.computeIfAbsent(entity, key -> new HashSet<>()).add(statement.entityType());
        }
        return typesOf.entrySet().stream().filter(entity -> entity.getValue().size() > 1)
                      .map(entity -> entity.getKey().get(0)).distinct().toList();
    }

    @Override
    public Optional<ModelEntity> entity(String projectId, String entityId) {
        return entities(projectId, all -> all.filter(entity -> entity.id().equals(entityId)).findFirst());
    }
}
