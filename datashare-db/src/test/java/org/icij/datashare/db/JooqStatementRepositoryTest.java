package org.icij.datashare.db;

import com.zaxxer.hikari.HikariDataSource;
import org.icij.datashare.model.EntityTypeClash;
import org.icij.datashare.model.ModelEntity;
import org.icij.datashare.model.Statement;
import org.icij.datashare.model.StatementRepository;
import org.icij.datashare.tabular.ExtractionMapping;
import org.icij.datashare.tabular.Row;
import org.icij.datashare.tabular.RowSourceOptions;
import org.icij.datashare.tabular.StatementBuilder;
import org.icij.datashare.test.DatashareTimeRule;
import org.icij.datashare.time.DatashareTime;
import org.icij.datashare.user.User;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static java.util.Arrays.asList;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.db.Tables.STATEMENT;
import static org.icij.datashare.user.User.nullUser;
import static org.junit.Assert.assertThrows;

@RunWith(Parameterized.class)
public class JooqStatementRepositoryTest {
    @Rule public DbSetupRule dbRule;
    @Rule public DatashareTimeRule time = new DatashareTimeRule("2020-07-08T12:13:14Z");
    private final JooqStatementRepository repository;

    private static Statement statement(String entityId, String type, String property, String value) {
        return Statement.of("ftm", entityId, type, property, value,
                new Statement.Provenance("doc-1", "", 12L, property));
    }

    private static Statement statementOn(String sheet, String property, String value) {
        return Statement.of("ftm", "e-1", "Person", property, value, new Statement.Provenance("doc-1", sheet, 12L, property));
    }

    private void replaceAs(String userId, String sheet, Statement... statements) {
        repository.replace("prj", "run-" + userId, new User(userId), "doc-1", sheet, Stream.of(statements), false, () -> {});
    }

    @Test
    public void test_replace_stores_the_user_on_every_row() {
        replaceAs("alice", "s1", statementOn("s1", "name", "Ada"), statementOn("s1", "birthDate", "1815-12-10"));

        assertThat(dbRule.dsl().select(STATEMENT.USER_ID).from(STATEMENT).fetch(STATEMENT.USER_ID))
                .containsExactly("alice", "alice");
    }

    @Test
    public void test_an_entity_carries_the_earliest_write_date_and_every_creator() {
        replaceAs("bob", "s1", statementOn("s1", "name", "Ada"));
        DatashareTime.getInstance().addMilliseconds(60_000);
        replaceAs("alice", "s2", statementOn("s2", "birthDate", "1815-12-10"));

        ModelEntity entity = repository.entity("prj", "e-1").orElseThrow();

        assertThat(entity.createdAt()).isEqualTo(time.now);
        assertThat(new ArrayList<>(entity.creators())).containsExactly("alice", "bob");
    }

    @Test
    public void test_the_streamed_entities_carry_the_date_and_the_creators_too() {
        replaceAs("bob", "s1", statementOn("s1", "name", "Ada"));
        DatashareTime.getInstance().addMilliseconds(60_000);
        replaceAs("alice", "s2", statementOn("s2", "birthDate", "1815-12-10"));

        List<ModelEntity> entities = repository.entities("prj", Stream::toList);

        assertThat(entities).hasSize(1);
        assertThat(entities.get(0).createdAt()).isEqualTo(time.now);
        assertThat(new ArrayList<>(entities.get(0).creators())).containsExactly("alice", "bob");
    }

    @Test
    public void test_a_rerun_resets_the_date_and_replaces_the_creator_of_its_sheet() {
        replaceAs("bob", "s1", statementOn("s1", "name", "Ada"));
        DatashareTime.getInstance().addMilliseconds(60_000);
        replaceAs("alice", "s1", statementOn("s1", "name", "Ada"));

        ModelEntity entity = repository.entity("prj", "e-1").orElseThrow();

        assertThat(entity.createdAt()).isEqualTo(new Date(time.now.getTime() + 60_000));
        assertThat(entity.creators()).containsOnly("alice");
    }

    @Test
    public void test_rerunning_one_sheet_keeps_the_date_and_creator_of_the_other() {
        replaceAs("bob", "s1", statementOn("s1", "name", "Ada"));
        DatashareTime.getInstance().addMilliseconds(60_000);
        replaceAs("alice", "s2", statementOn("s2", "birthDate", "1815-12-10"));
        DatashareTime.getInstance().addMilliseconds(60_000);
        replaceAs("carol", "s2", statementOn("s2", "birthDate", "1815-12-10"));

        ModelEntity entity = repository.entity("prj", "e-1").orElseThrow();

        assertThat(entity.createdAt()).isEqualTo(time.now);
        assertThat(new ArrayList<>(entity.creators())).containsExactly("bob", "carol");
    }

    @Test
    public void test_a_run_without_user_gives_the_entity_no_creator() {
        replaceAs(null, "s1", statementOn("s1", "name", "Ada"));
        repository.save("prj", "run-2", Stream.of(statementOn("s2", "birthDate", "1815-12-10")));

        ModelEntity entity = repository.entity("prj", "e-1").orElseThrow();

        assertThat(entity.creators()).isEmpty();
        assertThat(entity.createdAt()).isEqualTo(time.now);
        assertThat(repository.entities("prj", Stream::toList).get(0).creators()).isEmpty();
    }

    @Test
    public void test_the_creation_date_survives_a_non_utc_default_zone() {
        TimeZone previous = TimeZone.getDefault();
        TimeZone paris = TimeZone.getTimeZone("Europe/Paris");
        try {
            TimeZone.setDefault(paris);
            replaceAs("alice", "s1", statementOn("s1", "name", "Ada"));
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

            ModelEntity entity = repository.entity("prj", "e-1").orElseThrow();

            assertThat(entity.createdAt()).isEqualTo(time.now);
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    @Test
    public void test_save_writes_the_original_value_when_a_format_changed_it() {
        repository.save("prj", "run-1", Stream.of(statement("entity-1", "Person", "birthDate", "1970-01-01")
                .withOriginalValue("01/01/1970")));

        assertThat(dbRule.dsl().select(STATEMENT.ORIGINAL_VALUE).from(STATEMENT).fetchOne().value1())
                .isEqualTo("01/01/1970");
    }

    @Test
    public void test_a_statement_with_an_original_value_still_rebuilds_its_entity() {
        repository.save("prj", "run-1", Stream.of(statement("entity-1", "Person", "birthDate", "1970-01-01")
                .withOriginalValue("01/01/1970")));

        assertThat(repository.entity("prj", "entity-1").orElseThrow().properties().get("birthDate"))
                .containsExactly("1970-01-01");
    }

    @Test
    public void test_a_resave_refreshes_the_original_value() {
        Statement fact = statement("entity-1", "Person", "birthDate", "1970-01-01");

        repository.save("prj", "run-1", Stream.of(fact.withOriginalValue("01/01/1970")));
        repository.save("prj", "run-2", Stream.of(fact.withOriginalValue("1970/01/01")));

        assertThat(dbRule.dsl().select(STATEMENT.ORIGINAL_VALUE).from(STATEMENT).fetchOne().value1())
                .isEqualTo("1970/01/01");
    }

    @Test
    public void test_a_resave_refreshes_the_user_with_the_date() {
        Statement fact = statement("entity-1", "Person", "birthDate", "1970-01-01");

        replaceAs("alice", "", fact.withOriginalValue("01/01/1970"));
        repository.save("prj", "run-2", Stream.of(fact.withOriginalValue("1970/01/01")));

        assertThat(dbRule.dsl().select(STATEMENT.USER_ID).from(STATEMENT).fetchOne().value1()).isNull();
    }

    @Test
    public void test_save_binds_original_value_when_the_first_row_of_a_batch_has_none() {
        repository.save("prj", "run-1", Stream.of(
                statement("entity-1", "Person", "name", "Jane Doe"),
                statement("entity-2", "Person", "birthDate", "1970-01-01").withOriginalValue("01/01/1970")));

        assertThat(dbRule.dsl().select(STATEMENT.ORIGINAL_VALUE).from(STATEMENT)
                .where(STATEMENT.ENTITY_ID.eq("entity-2")).fetchOne().value1())
                .isEqualTo("01/01/1970");
        assertThat(dbRule.dsl().select(STATEMENT.ORIGINAL_VALUE).from(STATEMENT)
                .where(STATEMENT.ENTITY_ID.eq("entity-1")).fetchOne().value1()).isNull();
    }

    @Test
    public void test_save_writes_one_row_per_statement() {
        List<Statement> statements = List.of(statement("entity-1", "Person", "birthDate", "1970-01-01"));
        assertThat(repository.save("prj", "run-1", statements.stream())).isEqualTo(1);
        assertThat(dbRule.dsl().fetchCount(STATEMENT)).isEqualTo(1);
    }

    @Test
    public void test_save_fills_the_ontology_version_without_the_caller_supplying_it() {
        repository.save("prj", "run-1", Stream.of(statement("entity-1", "Person", "birthDate", "1970-01-01")));
        assertThat(dbRule.dsl().select(STATEMENT.MODEL_VERSION).from(STATEMENT).fetchOne().value1())
                .isEqualTo("4.10.2");
    }

    @Test
    public void test_save_stores_the_property_namespaced() {
        repository.save("prj", "run-1", Stream.of(statement("entity-1", "Person", "birthDate", "1970-01-01")));
        assertThat(dbRule.dsl().select(STATEMENT.PROPERTY).from(STATEMENT).fetchOne().value1())
                .isEqualTo("ftm:birthDate");
    }

    @Test
    public void test_save_stores_the_provenance() {
        repository.save("prj", "run-1", Stream.of(statement("entity-1", "Person", "birthDate", "1970-01-01")));
        var row = dbRule.dsl().selectFrom(STATEMENT).fetchOne();
        assertThat(row.getDocId()).isEqualTo("doc-1");
        assertThat(row.getSheet()).isEqualTo("");
        assertThat(row.getRowNumber()).isEqualTo(12L);
        assertThat(row.getColumnName()).isEqualTo("birthDate");
        assertThat(row.getRunId()).isEqualTo("run-1");
        assertThat(row.getPrjId()).isEqualTo("prj");
    }

    // A no-op re-run must not rewrite rows: unconditional refresh doubled the table's churn on
    // every identical save, for run and last-seen values nothing reads.
    @Test
    public void test_saving_the_same_data_twice_rewrites_nothing() {
        List<Statement> statements = List.of(statement("entity-1", "Person", "birthDate", "1970-01-01"));
        repository.save("prj", "run-1", statements.stream());
        var first = dbRule.dsl().selectFrom(STATEMENT).fetchOne();

        DatashareTime.getInstance().addMilliseconds(60_000);
        assertThat(repository.save("prj", "run-2", statements.stream())).isEqualTo(0);

        assertThat(dbRule.dsl().fetchCount(STATEMENT)).isEqualTo(1);
        var second = dbRule.dsl().selectFrom(STATEMENT).fetchOne();
        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(second.getWrittenAt()).isEqualTo(first.getWrittenAt());
        assertThat(second.getRunId()).isEqualTo("run-1");
    }

    @Test
    public void test_a_row_written_under_an_older_ontology_is_refreshed_on_resave() {
        Statement fact = statement("entity-1", "Person", "birthDate", "1970-01-01");
        insertRawStatement(fact.id(), "ftm", "entity-1", "Person", "ftm:birthDate", "1970-01-01",
                LocalDateTime.now());
        dbRule.dsl().update(STATEMENT).set(STATEMENT.MODEL_VERSION, "1.0").execute();

        repository.save("prj", "run-2", Stream.of(fact));

        var row = dbRule.dsl().selectFrom(STATEMENT).fetchOne();
        assertThat(row.getModelVersion()).isEqualTo("4.10.2");
        assertThat(row.getRunId()).isEqualTo("run-2");
    }

    @Test
    public void test_saving_the_same_row_twice_writes_it_once() {
        ExtractionMapping mapping = new ExtractionMapping("map-1", "prj", "jdoe", "staff",
                "ftm", "doc-1", null, RowSourceOptions.defaults(), Map.of("member",
                new ExtractionMapping.EntityMapping("Person", List.of("passport"), Map.of("name",
                        new ExtractionMapping.PropertyMapping(List.of("full_name"), null, null, null, null)))));
        Map<String, List<String>> cells = Map.of("passport", List.of("AB123"), "full_name", List.of("Jane Doe"));
        List<Statement> first = new StatementBuilder(mapping, "").statements(new Row(1L, cells));
        List<Statement> second = new StatementBuilder(mapping, "").statements(new Row(1L, cells));

        assertThat(first.stream().map(Statement::id).toList())
                .isEqualTo(second.stream().map(Statement::id).toList());
        assertThat(first).hasSize(1);
        assertThat(repository.save("prj", "run-1", first.stream())).isEqualTo(1);
        assertThat(repository.save("prj", "run-2", second.stream())).isEqualTo(0);
        assertThat(dbRule.dsl().fetchCount(STATEMENT)).isEqualTo(1);
    }

    @Test
    public void test_a_different_value_is_a_different_statement() {
        List<Statement> statements = List.of(
                statement("entity-1", "Person", "birthDate", "1970-01-01"),
                statement("entity-1", "Person", "birthDate", "1980-02-02"));
        assertThat(repository.save("prj", "run-1", statements.stream())).isEqualTo(2);
        assertThat(dbRule.dsl().fetchCount(STATEMENT)).isEqualTo(2);
    }

    @Test
    public void test_the_same_statement_saved_under_two_projects_keeps_both_rows() {
        List<Statement> statements = List.of(statement("entity-1", "Person", "birthDate", "1970-01-01"));
        repository.save("prj-a", "run-1", statements.stream());
        repository.save("prj-b", "run-2", statements.stream());

        assertThat(dbRule.dsl().fetchCount(STATEMENT)).isEqualTo(2);
        assertThat(repository.entity("prj-a", "entity-1")).isNotEqualTo(Optional.empty());
        assertThat(repository.entity("prj-b", "entity-1")).isNotEqualTo(Optional.empty());
        assertThat(dbRule.dsl().select(STATEMENT.RUN_ID).from(STATEMENT)
                .where(STATEMENT.PRJ_ID.eq("prj-a")).fetchOne().value1()).isEqualTo("run-1");
        assertThat(dbRule.dsl().select(STATEMENT.RUN_ID).from(STATEMENT)
                .where(STATEMENT.PRJ_ID.eq("prj-b")).fetchOne().value1()).isEqualTo("run-2");
    }

    @Test
    public void test_two_types_under_one_entity_id_are_refused() {
        repository.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));
        repository.save("prj", "run-2", Stream.of(statement("e-1", "LegalEntity", "name", "Ada")));

        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> repository.entity("prj", "e-1"));
        assertThat(thrown.getMessage()).contains("Person").contains("LegalEntity");
    }

    @Test
    public void test_delete_by_sheet_removes_its_statements_and_no_other() {
        repository.save("prj", "run-1", Stream.of(
                statement("e-1", "Person", "name", "Ada"),
                Statement.of("ftm", "e-1", "Person", "birthDate", "1815-12-10",
                        new Statement.Provenance("doc-2", "", 3, "dob"))));
        repository.save("other", "run-2", Stream.of(statement("e-2", "Person", "name", "Grace")));

        assertThat(repository.deleteBySheet("prj", "doc-1", "")).isEqualTo(1);

        assertThat(repository.entity("prj", "e-1").orElseThrow().properties().keySet())
                .containsOnly("birthDate");
        assertThat(repository.entity("other", "e-2").isPresent()).isTrue();
    }

    @Test
    public void test_delete_by_sheet_spares_the_other_sheets_of_the_same_document() {
        repository.save("prj", "run-1", Stream.of(
                Statement.of("ftm", "e-1", "Person", "name", "Ada",
                        new Statement.Provenance("doc-1", "Sheet1", 2, "name")),
                Statement.of("ftm", "e-2", "Person", "name", "Grace",
                        new Statement.Provenance("doc-1", "Sheet2", 2, "name"))));

        assertThat(repository.deleteBySheet("prj", "doc-1", "Sheet1")).isEqualTo(1);

        assertThat(repository.entity("prj", "e-1").isPresent()).isFalse();
        assertThat(repository.entity("prj", "e-2").isPresent()).isTrue();
    }

    @Test
    public void test_delete_by_sheet_reads_a_null_sheet_as_the_empty_one_the_write_stored() {
        repository.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));

        assertThat(repository.deleteBySheet("prj", "doc-1", null)).isEqualTo(1);

        assertThat(repository.entity("prj", "e-1").isPresent()).isFalse();
    }

    @Test
    public void test_replace_leaves_no_stale_statement() {
        repository.save("prj", "run-1", Stream.of(
                statement("e-1", "Person", "name", "Ada"),
                statement("e-1", "Person", "birthDate", "1815-12-10")));

        assertThat(repository.replace("prj", "run-2", "doc-1", "",
                Stream.of(statement("e-1", "Person", "name", "Ada Lovelace"))))
                .isEqualTo(new StatementRepository.Replaced(2, 1));

        assertThat(repository.entity("prj", "e-1").orElseThrow().properties())
                .isEqualTo(Map.of("name", List.of("Ada Lovelace")));
    }

    @Test
    public void test_replace_spares_the_other_sheets_of_the_same_document() {
        Statement onSheet2 = Statement.of("ftm", "e-2", "Person", "name", "Grace",
                new Statement.Provenance("doc-1", "Sheet2", 2, "name"));
        repository.save("prj", "run-1", Stream.of(
                Statement.of("ftm", "e-1", "Person", "name", "Ada",
                        new Statement.Provenance("doc-1", "Sheet1", 2, "name")),
                onSheet2));

        assertThat(repository.replace("prj", "run-2", "doc-1", "Sheet2", Stream.of(onSheet2)))
                .isEqualTo(new StatementRepository.Replaced(1, 1));

        assertThat(repository.entity("prj", "e-1").isPresent()).isTrue();
        assertThat(repository.entity("prj", "e-2").isPresent()).isTrue();
    }

    @Test
    public void test_replace_retracts_a_sheet_the_extraction_no_longer_yields_anything_for() {
        repository.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));

        assertThat(repository.replace("prj", "run-2", "doc-1", "", Stream.of()))
                .isEqualTo(new StatementRepository.Replaced(1, 0));

        assertThat(repository.entity("prj", "e-1").isPresent()).isFalse();
    }

    @Test
    public void test_replace_leaves_the_sheet_alone_when_the_extraction_fails_on_its_first_row() {
        repository.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));
        Stream<Statement> failing = Stream.of(1).map(row -> {
            throw new IllegalStateException("the source has no column name");
        });

        assertThrows(IllegalStateException.class,
                () -> repository.replace("prj", "run-2", "doc-1", "", failing));

        assertThat(repository.entity("prj", "e-1").orElseThrow().properties())
                .isEqualTo(Map.of("name", List.of("Ada")));
    }

    @Test
    public void test_replace_leaves_the_sheet_alone_when_the_extraction_fails_after_a_chunk() {
        SQLDialect dialect = RepositoryFactoryImpl.guessSqlDialectFrom(dbRule.dataSourceUrl);
        JooqStatementRepository chunked = new JooqStatementRepository(dbRule.dataSource, dialect, 2);
        chunked.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));
        Stream<Statement> failing = Stream.of("Grace", "Alan", "Edsger").map(name -> {
            if (name.equals("Edsger")) {
                throw new IllegalStateException("the source has no column name");
            }
            return statement("e-" + name, "Person", "name", name);
        });

        assertThrows(IllegalStateException.class, () -> chunked.replace("prj", "run-2", "doc-1", "", failing));

        assertThat(dbRule.dsl().fetchCount(STATEMENT)).isEqualTo(1);
        assertThat(chunked.entity("prj", "e-1").orElseThrow().properties())
                .isEqualTo(Map.of("name", List.of("Ada")));
    }

    @Test
    public void test_replace_lets_another_document_hold_an_id_under_another_type() {
        repository.save("prj", "run-1", Stream.of(Statement.of("ftm", "e-1", "Person", "name", "Ada",
                new Statement.Provenance("doc-2", "", 2, "name"))));

        StatementRepository.Replaced replaced = repository.replace("prj", "run-2", nullUser(), "doc-1", "",
                Stream.of(statement("e-1", "Company", "name", "ACME")), true, () -> {});

        assertThat(replaced.written()).isEqualTo(1);
        assertThat(dbRule.dsl().fetchCount(STATEMENT)).isEqualTo(2);
    }

    @Test
    public void test_type_clashes_names_an_id_two_documents_hold_under_two_types() {
        repository.save("prj", "run-1", Stream.of(Statement.of("ftm", "e-1", "Person", "name", "Ada",
                new Statement.Provenance("doc-2", "", 2, "name"))));
        repository.save("prj", "run-2", Stream.of(statement("e-1", "Company", "name", "ACME"),
                                                  statement("e-2", "Person", "name", "Grace")));
        repository.save("other", "run-1", Stream.of(statement("e-2", "Company", "name", "ACME")));

        assertThat(repository.typeClashes("prj")).containsOnly("e-1");
    }

    @Test
    public void test_replace_refuses_one_id_under_two_types_across_rows() {
        SQLDialect dialect = RepositoryFactoryImpl.guessSqlDialectFrom(dbRule.dataSourceUrl);
        JooqStatementRepository chunked = new JooqStatementRepository(dbRule.dataSource, dialect, 1);
        Stream<Statement> clashing = Stream.of(statement("e-1", "Person", "name", "Ada"),
                                               statement("e-1", "Company", "name", "ACME"));
        EntityTypeClash clash = assertThrows(EntityTypeClash.class,
                () -> chunked.replace("prj", "run-1", nullUser(), "doc-1", "", clashing, true, () -> {}));

        assertThat(clash.entityIds).containsOnly("e-1");
        assertThat(dbRule.dsl().fetchCount(STATEMENT)).isEqualTo(0);
    }

    @Test
    public void test_replace_checks_type_clashes_once_per_run_not_once_per_chunk() {
        SQLDialect dialect = RepositoryFactoryImpl.guessSqlDialectFrom(dbRule.dataSourceUrl);
        AtomicInteger clashChecks = new AtomicInteger();
        DataSource counting = countingDataSource(dbRule.dataSource, "count(distinct", clashChecks);
        JooqStatementRepository chunked = new JooqStatementRepository(counting, dialect, 1);
        Stream<Statement> statements = Stream.of(statement("e-1", "Person", "name", "Ada"),
                                                  statement("e-2", "Person", "name", "Grace"),
                                                  statement("e-3", "Company", "name", "ACME"));

        chunked.replace("prj", "run-1", nullUser(), "doc-1", "", statements, true, () -> {});

        assertThat(clashChecks.get()).isEqualTo(1);
    }

    @Test
    public void test_one_id_under_one_type_in_two_projects_and_two_models_is_not_a_clash() {
        repository.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));
        repository.save("other", "run-1", Stream.of(statement("e-1", "Company", "name", "ACME")));

        assertThat(dbRule.dsl().fetchCount(STATEMENT)).isEqualTo(2);
    }

    @Test
    public void test_replace_refuses_a_statement_written_by_another_sheet() {
        repository.save("prj", "run-1", Stream.of(
                Statement.of("ftm", "e-1", "Person", "name", "Ada",
                        new Statement.Provenance("doc-1", "Sheet1", 2, "name"))));

        assertThrows(IllegalArgumentException.class, () -> repository.replace("prj", "run-2", "doc-1",
                "Sheet1", Stream.of(Statement.of("ftm", "e-2", "Person", "name", "Grace",
                        new Statement.Provenance("doc-1", "Sheet2", 2, "name")))));

        assertThat(repository.entity("prj", "e-1").isPresent()).isTrue();
    }

    @Test
    public void test_entity_regroups_its_statements() {
        repository.save("prj", "run-1", Stream.of(
                statement("e-1", "Person", "name", "Ada"),
                statement("e-1", "Person", "birthDate", "1815-12-10")));

        ModelEntity entity = repository.entity("prj", "e-1").orElseThrow();
        assertThat(entity.id()).isEqualTo("e-1");
        assertThat(entity.properties().get("name")).containsExactly("Ada");
        assertThat(entity.properties().get("birthDate")).containsExactly("1815-12-10");
    }

    @Test
    public void test_a_property_keeps_every_one_of_its_values() {
        repository.save("prj", "run-1", Stream.of(
                statement("e-1", "Person", "name", "Ada"),
                statement("e-1", "Person", "name", "Ada Lovelace")));

        assertThat(repository.entity("prj", "e-1").orElseThrow().properties().get("name"))
                .containsOnly("Ada", "Ada Lovelace");
    }

    @Test
    public void test_entity_is_empty_when_the_project_holds_no_statement_for_it() {
        repository.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));
        assertThat(repository.entity("other", "e-1")).isEqualTo(Optional.empty());
        assertThat(repository.entity("prj", "e-2")).isEqualTo(Optional.empty());
    }

    @Test
    public void test_entities_returns_every_entity_of_the_project_and_no_other() {
        repository.save("prj", "run-1", Stream.of(
                statement("e-1", "Person", "name", "Ada"),
                statement("e-2", "Person", "name", "Grace")));
        repository.save("other", "run-2", Stream.of(statement("e-3", "Person", "name", "Alan")));

        List<ModelEntity> found = repository.entities("prj", Stream::toList);
        assertThat(found.stream().map(ModelEntity::id).toList()).containsOnly("e-1", "e-2");
    }

    @Test
    public void test_entities_does_not_split_an_entity_across_two_results() {
        repository.save("prj", "run-1", Stream.of(
                statement("e-1", "Person", "name", "Ada"),
                statement("e-2", "Person", "name", "Grace"),
                statement("e-1", "Person", "birthDate", "1815-12-10")));

        List<ModelEntity> found = repository.entities("prj", Stream::toList);
        assertThat(found.size()).isEqualTo(2);
        assertThat(found.stream().filter(e -> e.id().equals("e-1")).findFirst().orElseThrow()
                .properties().keySet()).containsOnly("name", "birthDate");
    }

    @Test
    public void test_entities_produces_bare_property_keys_not_namespaced() {
        repository.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));

        List<ModelEntity> found = repository.entities("prj", Stream::toList);

        assertThat(found.get(0).properties().keySet()).containsOnly("name");
    }

    @Test
    public void test_property_values_come_back_in_a_stable_order_across_a_resave() {
        List<Statement> statements = List.of(
                statement("e-1", "Person", "tag", "b"),
                statement("e-1", "Person", "tag", "a"),
                statement("e-1", "Person", "tag", "c"));

        repository.save("prj", "run-1", statements.stream());
        assertThat(repository.entity("prj", "e-1").orElseThrow().properties().get("tag"))
                .isEqualTo(List.of("a", "b", "c"));

        repository.save("prj", "run-2", statements.stream());
        assertThat(repository.entity("prj", "e-1").orElseThrow().properties().get("tag"))
                .isEqualTo(List.of("a", "b", "c"));
    }

    @Test
    public void test_property_values_are_ordered_the_same_way_on_every_dialect() {
        repository.save("prj", "run-1", Stream.of(
                statement("e-1", "Person", "tag", "b-c"),
                statement("e-1", "Person", "tag", "Zoe"),
                statement("e-1", "Person", "tag", "abc"),
                statement("e-1", "Person", "tag", "Abc")));

        assertThat(repository.entity("prj", "e-1").orElseThrow().properties().get("tag"))
                .isEqualTo(List.of("Abc", "Zoe", "abc", "b-c"));
    }

    @Test
    public void test_entities_splits_an_entity_id_shared_by_two_models_into_two_entities() {
        insertRawStatement("ftm", "shared");
        insertRawStatement("other", "shared");

        List<ModelEntity> entities = repository.entities("prj", Stream::toList);

        assertThat(entities.size()).isEqualTo(2);
        assertThat(entities.stream().allMatch(entity -> entity.id().equals("shared"))).isTrue();
        assertThat(entities.stream().map(ModelEntity::model).toList()).containsOnly("ftm", "other");
    }

    @Test
    public void test_entities_of_a_model_leaves_out_the_other_models() {
        insertRawStatement("ftm", "shared");
        insertRawStatement("other", "shared");
        insertRawStatement("other", "only-other");

        List<ModelEntity> found = repository.entities("prj", "ftm", Stream::toList);

        assertThat(found.stream().map(ModelEntity::id).toList()).isEqualTo(List.of("shared"));
        assertThat(found.get(0).model()).isEqualTo("ftm");
    }

    @Test
    public void test_entities_of_a_model_the_project_does_not_hold_is_empty() {
        repository.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));

        List<ModelEntity> found = repository.entities("prj", "wikidata", Stream::toList);

        assertThat(found).isEmpty();
    }

    @Test
    public void test_entity_serves_the_first_model_of_an_entity_id_shared_by_two() {
        LocalDateTime now = LocalDateTime.now();
        insertRawStatement("id-1", "ftm", "shared", "Person", "ftm:name", "Ada", now);
        insertRawStatement("id-2", "other", "shared", "Thing", "other:name", "Grace", now);

        ModelEntity entity = repository.entity("prj", "shared").orElseThrow();
        assertThat(entity.id()).isEqualTo("shared");
        assertThat(entity.type()).isEqualTo("Person");
        assertThat(entity.properties().get("name")).containsOnly("Ada");
    }

    @Test
    public void test_a_property_that_is_not_namespaced_under_its_model_names_the_row_it_came_from() {
        insertRawStatement("id-1", "ftm", "e-1", "Person", "nm", "Ada", LocalDateTime.now());

        DataAccessException thrown = assertThrows(DataAccessException.class,
                () -> repository.entity("prj", "e-1"));
        assertThat(thrown.getMessage()).contains("id-1").contains("nm").contains("ftm");
    }

    // The two read paths fail differently. The buffered one maps every row before grouping, so a row
    // it cannot read aborts the call outright. The lazy one fails part way through a group, and that
    // must not take the rest of the stream down with it: an aborted fold used to leave the iterator
    // reading as exhausted, which turned a truncated index into a successful rebuild.
    @Test
    public void test_a_group_that_fails_part_way_does_not_end_the_stream() {
        LocalDateTime now = LocalDateTime.now();
        insertRawStatement("id-1", "ftm", "e-1", "Person", "ftm:name", "Ada", now);
        insertRawStatement("id-2", "ftm", "e-2", "Person", "nm", "Grace", now);
        insertRawStatement("id-3", "ftm", "e-3", "Person", "ftm:name", "Hedy", now);

        if (RepositoryFactoryImpl.guessSqlDialectFrom(dbRule.dataSourceUrl) != SQLDialect.POSTGRES) {
            assertThrows(DataAccessException.class, () -> repository.entities("prj", Stream::toList));
            return;
        }
        repository.entities("prj", entities -> {
            Iterator<ModelEntity> iterator = entities.iterator();
            assertThrows(DataAccessException.class, iterator::next);

            assertThat(iterator.hasNext()).isTrue();
            assertThat(iterator.next().id()).isEqualTo("e-3");
            return null;
        });
    }

    private void insertRawStatement(String model, String entityId) {
        insertRawStatement(model + "-" + entityId, model, entityId, "Thing", model + ":name", "a value",
                           LocalDateTime.now());
    }

    private void insertRawStatement(String id, String model, String entityId, String entityType,
                                     String property, String value, LocalDateTime now) {
        dbRule.dsl().insertInto(STATEMENT)
                .set(STATEMENT.ID, id)
                .set(STATEMENT.PRJ_ID, "prj")
                .set(STATEMENT.RUN_ID, "run-1")
                .set(STATEMENT.MODEL, model)
                .set(STATEMENT.MODEL_VERSION, "1.0")
                .set(STATEMENT.ENTITY_ID, entityId)
                .set(STATEMENT.ENTITY_TYPE, entityType)
                .set(STATEMENT.PROPERTY, property)
                .set(STATEMENT.VALUE, value)
                .set(STATEMENT.DOC_ID, "doc-1")
                .set(STATEMENT.SHEET, "")
                .set(STATEMENT.ROW_NUMBER, 1L)
                .set(STATEMENT.COLUMN_NAME, "name")
                .set(STATEMENT.WRITTEN_AT, now)
                .execute();
    }

    @Test
    public void test_an_entity_carries_the_model_version_of_its_statements() {
        repository.save("prj", "run-1", Stream.of(
                Statement.of("ftm", "person-1", "Person", "name", "Jane Doe",
                        new Statement.Provenance("doc-1", "Sheet1", 12, "full_name"))));

        ModelEntity entity = repository.entity("prj", "person-1").orElseThrow();

        assertThat(entity.model()).isEqualTo("ftm");
        assertThat(entity.modelVersions()).containsOnly("4.10.2");
    }

    @Test
    public void test_an_entity_carries_the_documents_its_statements_came_from() {
        repository.save("prj", "run-1", Stream.of(
                Statement.of("ftm", "person-1", "Person", "name", "Jane Doe",
                        new Statement.Provenance("doc-1", "Sheet1", 12, "full_name")),
                Statement.of("ftm", "person-1", "Person", "birthDate", "1980-04-02",
                        new Statement.Provenance("doc-2", "Sheet1", 3, "dob"))));

        ModelEntity entity = repository.entity("prj", "person-1").orElseThrow();

        assertThat(entity.documentIds()).containsOnly("doc-1", "doc-2");
    }

    @Test
    public void test_the_streamed_entities_carry_the_model_version_too() {
        repository.save("prj", "run-1", Stream.of(
                Statement.of("ftm", "person-1", "Person", "name", "Jane Doe",
                        new Statement.Provenance("doc-1", "Sheet1", 12, "full_name"))));

        List<ModelEntity> entities = repository.entities("prj", Stream::toList);

        assertThat(entities).hasSize(1);
        assertThat(entities.get(0).modelVersions()).containsOnly("4.10.2");
        assertThat(entities.get(0).documentIds()).containsOnly("doc-1");
    }

    @Test
    public void test_entities_gives_the_connection_back_to_the_pool_on_a_short_circuit() {
        repository.save("prj", "run-1", Stream.of(
                statement("e-1", "Person", "name", "Ada"),
                statement("e-2", "Person", "name", "Grace")));

        assertThat(repository.entities("prj", Stream::findFirst).isPresent()).isTrue();
        assertThat(activeConnections()).isEqualTo(0);
    }

    @Test
    public void test_save_crosses_the_chunk_boundary() {
        SQLDialect dialect = RepositoryFactoryImpl.guessSqlDialectFrom(dbRule.dataSourceUrl);
        JooqStatementRepository chunked = new JooqStatementRepository(dbRule.dataSource, dialect, 2);
        List<Statement> statements = List.of(
                statement("e-1", "Person", "name", "Ada"),
                statement("e-2", "Person", "name", "Grace"),
                statement("e-3", "Person", "name", "Alan"));

        assertThat(chunked.save("prj", "run-1", statements.stream())).isEqualTo(3);
        assertThat(dbRule.dsl().fetchCount(STATEMENT)).isEqualTo(3);
    }

    // Only pgjdbc opens a server-side cursor, and only outside autocommit. SQLite ignores fetchSize
    // and would hold a shared lock on the whole file for as long as the consumer runs, so it must be
    // left in autocommit: this pins both halves of that split.
    @Test
    public void test_entities_streams_out_of_autocommit_on_postgres_only() {
        repository.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));
        SQLDialect dialect = RepositoryFactoryImpl.guessSqlDialectFrom(dbRule.dataSourceUrl);

        AtomicBoolean autoCommit = new AtomicBoolean(true);
        AtomicInteger fetchSize = new AtomicInteger(-1);
        JooqStatementRepository capturingRepository = new JooqStatementRepository(
                capturingDataSource(dbRule.dataSource, autoCommit, fetchSize), dialect);

        assertThat(capturingRepository.entities("prj", Stream::findFirst).isPresent()).isTrue();
        assertThat(autoCommit.get()).isEqualTo(dialect != SQLDialect.POSTGRES);
        assertThat(fetchSize.get()).isEqualTo(dialect == SQLDialect.POSTGRES ? 1_000 : -1);
    }

    @Test
    public void test_an_entity_names_the_model_it_was_rebuilt_from() {
        repository.save("prj", "run-1", Stream.of(statement("e-1", "Person", "name", "Ada")));

        assertThat(repository.entity("prj", "e-1").orElseThrow().model()).isEqualTo("ftm");
        List<String> models = repository.entities("prj", entities -> entities.map(ModelEntity::model).toList());
        assertThat(models).containsOnly("ftm");
    }

    private int activeConnections() {
        return ((HikariDataSource) dbRule.dataSource).getHikariPoolMXBean().getActiveConnections();
    }

    // No mocking framework is wired into this module: a JDK dynamic proxy delegating to the real
    // JDBC objects lets the test observe setAutoCommit/setFetchSize calls without faking the whole
    // driver's query behaviour.
    private static DataSource capturingDataSource(DataSource real, AtomicBoolean autoCommit, AtomicInteger fetchSize) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object result = invokeReal(real, method, args);
                    return "getConnection".equals(method.getName()) && result instanceof Connection connection
                            ? capturingConnection(connection, autoCommit, fetchSize) : result;
                });
    }

    private static DataSource countingDataSource(DataSource real, String sqlFragment, AtomicInteger prepared) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object result = invokeReal(real, method, args);
                    return "getConnection".equals(method.getName()) && result instanceof Connection connection
                            ? countingConnection(connection, sqlFragment, prepared) : result;
                });
    }

    private static Connection countingConnection(Connection real, String sqlFragment, AtomicInteger prepared) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    boolean preparing = "prepareStatement".equals(method.getName());
                    String sql = preparing ? args[0].toString().toLowerCase() : "";
                    if (sql.contains(sqlFragment)) {
                        prepared.incrementAndGet();
                    }
                    return invokeReal(real, method, args);
                });
    }

    private static Connection capturingConnection(Connection real, AtomicBoolean autoCommit, AtomicInteger fetchSize) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("setAutoCommit".equals(method.getName())) {
                        autoCommit.set((Boolean) args[0]);
                    }
                    Object result = invokeReal(real, method, args);
                    return result instanceof PreparedStatement statement
                            ? capturingStatement(statement, fetchSize) : result;
                });
    }

    private static PreparedStatement capturingStatement(PreparedStatement real, AtomicInteger fetchSize) {
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("setFetchSize".equals(method.getName())) {
                        fetchSize.set((Integer) args[0]);
                    }
                    return invokeReal(real, method, args);
                });
    }

    private static Object invokeReal(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Parameterized.Parameters
    public static Collection<Object[]> dataSources() {
        return asList(new Object[][]{
                {DbTestRuleProvider.getSqliteRule()},
                {DbTestRuleProvider.getPostgresRule()}
        });
    }

    public JooqStatementRepositoryTest(DbSetupRule rule) {
        dbRule = rule;
        repository = rule.createStatementRepository();
    }
}
