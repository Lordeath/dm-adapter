package com.github.dmadapter.cli;

import com.github.dmadapter.core.DamengTargetCapabilities;
import com.github.dmadapter.core.SqlScriptMigrationReport;
import com.github.dmadapter.core.SqlScriptManualReviewItem;
import com.github.dmadapter.mybatis.SqlRewriteConfig;
import com.github.dmadapter.sql.MySqlToDmSqlConverter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class SqlScriptMigratorTest {
    @TempDir
    Path tempDir;

    @Test
    void migratesSqlRootToOutputRootAndRoutesSystemScriptsToSystemSchema() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260423.sql"), """
                DELIMITER $$
                CREATE DEFINER=`root`@`%` PROCEDURE bill_proc()
                BEGIN
                    select "ACTIVE" from dual;
                END$$
                DELIMITER ;
                """);
        write(sqlRoot.resolve("nested/20260423_system.sql"), """
                select "SYSTEM" from dual;
                """);
        RecordingValidator validator = new RecordingValidator();

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.scannedFileCount()).isEqualTo(2);
        assertThat(report.convertedFileCount()).isEqualTo(2);
        assertThat(report.validationSuccessCount()).isEqualTo(2);
        assertThat(report.validationFailureCount()).isZero();
        assertThat(Files.readString(sqlRoot.resolve("20260423.sql")))
                .contains("DELIMITER $$")
                .contains("DEFINER=`root`@`%`");
        assertThat(Files.readString(sqlRootOut.resolve("20260423.sql")))
                .doesNotContain("DELIMITER")
                .doesNotContain("DEFINER")
                .contains("CREATE OR REPLACE PROCEDURE bill_proc() AS")
                .contains("select 'ACTIVE' from dual;")
                .contains("END;\n/");
        assertThat(Files.readString(sqlRootOut.resolve("nested/20260423_system.sql")))
                .contains("select 'SYSTEM' from dual;");
        assertThat(validator.files)
                .extracting(SqlScriptMigrator.PlannedSqlScriptFile::schema)
                .containsExactly("sample-bill", "sample-system");
        assertThat(validator.files)
                .filteredOn(SqlScriptMigrator.PlannedSqlScriptFile::systemScript)
                .singleElement()
                .satisfies(file -> assertThat(file.outputDisplay().replace('\\', '/'))
                        .endsWith("nested/20260423_system.sql"));
    }

    @Test
    void routesDelimitedLegacySystemFilenameTokensWithoutMatchingOrdinaryWords() throws Exception {
        Path sqlRoot = tempDir.resolve("sql");
        Path sqlRootOut = tempDir.resolve("sql-dm");
        write(sqlRoot.resolve("01_Update_System_Enterprise.sql"), "select 1 from dual;\n");
        write(sqlRoot.resolve("2024.system.sql"), "select 2 from dual;\n");
        write(sqlRoot.resolve("system.sql"), "select 3 from dual;\n");
        write(sqlRoot.resolve("ecosystem.sql"), "select 4 from dual;\n");
        write(sqlRoot.resolve("systematic.sql"), "select 5 from dual;\n");
        RecordingValidator validator = new RecordingValidator();

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-enterprise",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.scannedFileCount()).isEqualTo(5);
        assertThat(validator.files)
                .filteredOn(SqlScriptMigrator.PlannedSqlScriptFile::systemScript)
                .extracting(file -> Path.of(file.outputDisplay()).getFileName().toString())
                .containsExactlyInAnyOrder(
                        "01_Update_System_Enterprise.sql",
                        "2024.system.sql",
                        "system.sql"
                );
        assertThat(validator.files)
                .filteredOn(file -> !file.systemScript())
                .extracting(file -> Path.of(file.outputDisplay()).getFileName().toString())
                .containsExactlyInAnyOrder("ecosystem.sql", "systematic.sql");
        assertThat(validator.files)
                .filteredOn(SqlScriptMigrator.PlannedSqlScriptFile::systemScript)
                .allSatisfy(file -> assertThat(file.schema()).isEqualTo("sample-system"));
        assertThat(validator.files)
                .filteredOn(file -> !file.systemScript())
                .allSatisfy(file -> assertThat(file.schema()).isEqualTo("sample-enterprise"));
    }

    @Test
    void convertsScriptLeftJoinUpdateWhenProjectDdlProvesSourceKeyUnique() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        Path projectRoot = tempDir.resolve("java/sample-app");
        Files.createDirectories(projectRoot);
        write(tempDir.resolve("sql/00_Create.sql"), """
                CREATE TABLE sample_header (
                    id BIGINT NOT NULL,
                    document_type VARCHAR(40),
                    PRIMARY KEY (id)
                );
                CREATE TABLE sample_detail (
                    id BIGINT NOT NULL,
                    header_id BIGINT,
                    document_type VARCHAR(40),
                    PRIMARY KEY (id)
                );
                """);
        write(sqlRoot.resolve("20260729.sql"), """
                UPDATE sample_detail detail
                LEFT JOIN sample_header header ON detail.header_id = header.id
                SET detail.document_type = header.document_type;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        projectRoot,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("20260729.sql")))
                .contains("update sample_detail detail set document_type = "
                        + "(SELECT header.document_type FROM sample_header header "
                        + "WHERE detail.header_id = header.id)")
                .doesNotContain("LEFT JOIN");
        assertThat(report.files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(MySqlToDmSqlConverter.MYSQL_UPDATE_JOIN_RULE));
    }

    @Test
    void validatesOutputOnlySqlFilesFromOutputRootInRelativePathOrder() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260423.sql"), "select 1 from dual;\n");
        write(sqlRootOut.resolve("00000000.sql"), "select 0 from dual;\n");
        write(sqlRootOut.resolve("nested/00000000_system.sql"), "select 2 from dual;\n");
        RecordingValidator validator = new RecordingValidator();

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.scannedFileCount()).isEqualTo(1);
        assertThat(report.files()).hasSize(3);
        assertThat(report.validationSuccessCount()).isEqualTo(3);
        assertThat(validator.files)
                .extracting(file -> Path.of(file.outputDisplay()).getFileName().toString())
                .containsExactly("00000000.sql", "20260423.sql", "00000000_system.sql");
        assertThat(report.files())
                .filteredOn(file -> file.sourceFile().contains("(output-only)"))
                .hasSize(2)
                .allSatisfy(file -> {
                    assertThat(file.written()).isFalse();
                    assertThat(file.converted()).isFalse();
                });
        assertThat(validator.files)
                .filteredOn(file -> Path.of(file.outputDisplay()).getFileName().toString().equals("00000000.sql"))
                .singleElement()
                .satisfies(file -> assertThat(file.schema()).isEqualTo("sample-bill"));
        assertThat(validator.files)
                .filteredOn(SqlScriptMigrator.PlannedSqlScriptFile::systemScript)
                .singleElement()
                .satisfies(file -> assertThat(file.schema()).isEqualTo("sample-system"));
    }

    @Test
    void parserKeepsSlashTerminatedDamengProcedureAsSingleStatement() {
        String content = """
                CREATE OR REPLACE PROCEDURE demo_proc() AS
                BEGIN
                    EXECUTE IMMEDIATE 'select 1';
                END;
                /
                CALL demo_proc();
                DROP PROCEDURE IF EXISTS demo_proc;
                /
                """;

        List<String> statements = SqlScriptParser.statements(content);

        assertThat(statements).hasSize(3);
        assertThat(statements.get(0))
                .contains("CREATE OR REPLACE PROCEDURE demo_proc() AS")
                .contains("EXECUTE IMMEDIATE 'select 1'")
                .contains("END");
        assertThat(statements.get(1)).isEqualTo("CALL demo_proc()");
        assertThat(statements.get(2)).isEqualTo("DROP PROCEDURE IF EXISTS demo_proc");
        assertThat(statements).doesNotContain("/");
    }

    @Test
    void parserKeepsSlashTerminatedAnonymousBlockAsSingleStatement() {
        String content = """
                DECLARE
                    v CLOB;
                BEGIN
                    v := TO_CLOB('hello');
                    CALL demo_proc(v);
                END;
                /
                select 1 from dual;
                """;

        List<String> statements = SqlScriptParser.statements(content);

        assertThat(statements).hasSize(2);
        assertThat(statements.get(0))
                .contains("DECLARE")
                .contains("CALL demo_proc(v)")
                .contains("END");
        assertThat(statements.get(1)).isEqualTo("select 1 from dual");
    }

    @Test
    void parserDoesNotMergePendingSqlWithFollowingDelimiterDirective() {
        String content = """
                DELIMITER $$
                CREATE PROCEDURE demo_proc()
                BEGIN
                    SELECT 1;
                END$$
                DELIMITER ;
                END$$
                DELIMITER ;
                SELECT 2;
                """;

        List<String> statements = SqlScriptParser.statements(content);

        assertThat(statements).hasSize(3);
        assertThat(statements.get(0)).contains("CREATE PROCEDURE demo_proc()").endsWith("END");
        assertThat(statements.get(1)).isEqualTo("END$$");
        assertThat(statements.get(2)).isEqualTo("SELECT 2");
        assertThat(statements).noneMatch(statement -> statement.contains("DELIMITER"));
    }

    @Test
    void replacesOrphanMysqlRoutineTerminatorWithSafeManualReviewBlock() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SELECT 1;
                END$$
                DELIMITER ;
                SELECT 2;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(1);
        assertThat(converted.report().manualReviewItems())
                .singleElement()
                .satisfies(item -> {
                    assertThat(item.originalSql()).isEqualTo("END$$");
                    assertThat(item.reason()).contains("孤立过程结束符");
                });
        assertThat(converted.sql())
                .contains("NULL /* DM_ADAPTER: omitted orphan MySQL routine terminator */;")
                .doesNotContain("END$$")
                .doesNotContain("DELIMITER");
    }

    @Test
    void decodesUtf8HexTextInGuardedMultiRowInsert() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS sample_init_regions;
                DELIMITER $$
                CREATE PROCEDURE sample_init_regions()
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM sample_region LIMIT 1) THEN
                        INSERT INTO sample_region (sample_code, sample_name, sample_parent, sample_kind) VALUES
                            ('S001', CONVERT(0xe6a0b7e4be8be5b882 USING utf8mb4), NULL, 'SAMPLE'),
                            ('S002', CONVERT(0xe6bc94e7a4bae58cba USING utf8mb4), 'S001', 'SAMPLE');
                    END IF;
                END$$
                DELIMITER ;
                CALL sample_init_regions();
                DROP PROCEDURE IF EXISTS sample_init_regions;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).containsSubsequence("DECLARE", "SELECT COUNT(*) INTO dm_adapter_exists",
                        "IF dm_adapter_exists = 0 THEN", "INSERT INTO sample_region",
                        "('S001', '样例市', NULL, 'SAMPLE')", "('S002', '演示区', 'S001', 'SAMPLE')", "END IF;")
                .doesNotContain("CREATE OR REPLACE PROCEDURE", "USING utf8mb4");
    }

    @Test
    void dryRunDoesNotWriteOutputOrRunValidation() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260423.sql"), "select \"ACTIVE\" from dual;\n");
        FailingValidator validator = new FailingValidator();

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                true,
                "sample-bill",
                "sample-system",
                DmValidationEnvironment.from(Map.of(
                        "DM_SQL_VALIDATION", "true",
                        "DM_JDBC_URL", "jdbc:dm://example:5236",
                        "DM_DB_USERNAME", "SYSDBA",
                        "DM_DB_PASSWORD", "secret"
                ))
        ));

        assertThat(report.dryRun()).isTrue();
        assertThat(report.convertedFileCount()).isEqualTo(1);
        assertThat(report.validationAttempted()).isFalse();
        assertThat(report.validationStatus()).contains("Dry run");
        assertThat(Files.exists(sqlRootOut)).isFalse();
    }

    @Test
    void skipsValidationWhenEnvironmentVariablesAreMissing() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260423.sql"), "select 1 from dual;\n");

        SqlScriptMigrationReport report = new SqlScriptMigrator(
                new MySqlToDmSqlConverter(),
                new SqlScriptValidator()
        ).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "sample-system",
                DmValidationEnvironment.from(Map.of("DM_SQL_VALIDATION", "true"))
        ));

        assertThat(Files.exists(sqlRootOut.resolve("20260423.sql"))).isTrue();
        assertThat(report.validationAttempted()).isFalse();
        assertThat(report.validationFailureCount()).isZero();
        assertThat(report.validationStatus())
                .contains("DM_JDBC_URL")
                .contains("DM_DB_USERNAME")
                .contains("DM_DB_PASSWORD");
    }

    @Test
    void inlinesLiteralScriptVariablesAndIgnoresMysqlForeignKeyChecks() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205.sql"), """
                # 默认创建人和企业
                set @enterpriseID=107;
                set @adminUserName='超级管理员';
                insert into demo_config(enterprise_id, user_name)
                values (@enterpriseID, @adminUserName);
                SET FOREIGN_KEY_CHECKS = 1;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("20260205.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .startsWith("-- 默认创建人和企业")
                .doesNotContain("\n# 默认创建人和企业")
                .contains("-- DM_ADAPTER: MySQL script variable @enterpriseID was inlined as 107")
                .contains("-- DM_ADAPTER: MySQL script variable @adminUserName was inlined as '超级管理员'")
                .contains("values (107, '超级管理员')")
                .contains("-- DM_ADAPTER: ignored MySQL FOREIGN_KEY_CHECKS = 1")
                .doesNotContain("values (@")
                .doesNotContain("SET FOREIGN_KEY_CHECKS");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.MYSQL_SCRIPT_USER_VARIABLE_LITERAL_RULE,
                                SqlScriptMigrator.MYSQL_FOREIGN_KEY_CHECKS_NOOP_RULE
                        ));
    }

    @Test
    void ignoresMysqlUseWithoutEmbeddingSourceOrConfiguredSchema() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205.sql"), "USE tenant_alpha;");
        write(sqlRoot.resolve("20260205_system.sql"), "USE `tenant-beta`;");

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "tenant_alpha",
                "tenant-beta",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(List.of(
                Files.readString(sqlRootOut.resolve("20260205.sql")),
                Files.readString(sqlRootOut.resolve("20260205_system.sql"))
        )).allSatisfy(converted -> assertThat(converted)
                .contains("-- DM_ADAPTER: ignored MySQL USE; target schema is selected externally")
                .doesNotContain("tenant_alpha", "tenant-beta")
                .doesNotContainPattern("(?im)^\\s*(?:USE|SET\\s+SCHEMA)\\b"));
        assertThat(report.files())
                .allSatisfy(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_USE_SCHEMA_TO_DM_RULE));
    }

    @Test
    void retainsMysqlUseForManualMappingWhenTargetSchemaDiffers() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205.sql"), "USE source_alpha;");

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "target_beta",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(Files.readString(sqlRootOut.resolve("20260205.sql")))
                .contains("USE source_alpha")
                .doesNotContain("target_beta");
        assertThat(report.manualReviewSqlCount()).isOne();
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason())
                        .contains("does not match the configured target schema"));
    }

    @Test
    void ignoresMysqlSetNamesBecauseJdbcControlsClientEncoding() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205.sql"), """
                SET NAMES utf8mb4;
                SET NAMES 'utf8' COLLATE 'utf8_general_ci';
                SELECT 1;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-schema",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("20260205.sql"));
        assertThat(converted)
                .contains("-- DM_ADAPTER: ignored MySQL SET NAMES utf8mb4")
                .contains("-- DM_ADAPTER: ignored MySQL SET NAMES 'utf8'")
                .contains("BEGIN\n    NULL;\nEND;\n/")
                .contains("SELECT 1;")
                .doesNotContainPattern("(?im)^\\s*SET\\s+NAMES\\b");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SET_NAMES_NOOP_RULE));
    }

    @Test
    void removesMysqlNumericAttributesBeforeWrappingProcedureAlterDdl() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260423.sql"), """
                DELIMITER $$
                CREATE PROCEDURE add_direction()
                BEGIN
                    IF 1 = 1 THEN
                        ALTER TABLE ns_ipaas_interface
                            ADD COLUMN direction tinyint(1) unsigned zerofill DEFAULT '0';
                    END IF;
                END$$
                DELIMITER ;
                """);

        migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-center-pay",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(Files.readString(sqlRootOut.resolve("20260423.sql")))
                .contains("EXECUTE IMMEDIATE ('ALTER TABLE ns_ipaas_interface")
                .contains("ADD direction tinyint DEFAULT ''0'''")
                .doesNotContainIgnoringCase("unsigned")
                .doesNotContainIgnoringCase("zerofill");
    }

    @Test
    void removesMysqlRoutineCharacteristicsFromProcedureHeader() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE alter_city_user()
                DETERMINISTIC
                READS SQL DATA
                SQL SECURITY DEFINER
                BEGIN
                    SELECT 1;
                END$$
                DELIMITER ;
                """);

        migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-schema",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("CREATE OR REPLACE PROCEDURE alter_city_user() AS")
                .doesNotContain("DETERMINISTIC")
                .doesNotContain("READS SQL DATA")
                .doesNotContain("SQL SECURITY DEFINER");
    }

    @Test
    void writesExecutableNoOpsForConsumedMysqlStatementsInStrictValidationPlan() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        Path validationPlan = tempDir.resolve(".dm-adapter/sql-script-validation-plan.json");
        write(sqlRoot.resolve("20260604.sql"), """
                SET @db_name = (SELECT database());
                SELECT 1;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-association",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        validationPlan
                )
        );

        String converted = Files.readString(sqlRootOut.resolve("20260604.sql"));
        assertThat(report.validationPlan()).isEqualTo(validationPlan.toAbsolutePath().normalize().toString());
        assertThat(converted)
                .contains("-- DM_ADAPTER: MySQL script variable @db_name uses "
                        + "SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID) in converted metadata checks")
                .contains("BEGIN\n    NULL;\nEND;\n/")
                .contains("SELECT 1;");
        assertThat(SqlScriptParser.statements(converted)).hasSize(2);
    }

    @Test
    void convertsScriptDynamicColumnDdlToDamengAnonymousBlock() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260521.sql"), """
                set @db_name = database();

                set @ddl = (
                    select if(count(*) = 0,
                        'alter table sample_canal_config_item add column `targetDatabase` varchar(128) null comment ''跨库写入目标逻辑库，例如 DataCenter'' after `targetTableName`',
                        'do 0')
                    from information_schema.columns
                    where table_schema = @db_name
                      and table_name = 'sample_canal_config_item'
                      and column_name = 'targetDatabase'
                );
                prepare stmt from @ddl;
                execute stmt;
                deallocate prepare stmt;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-report",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("20260521.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("FROM ALL_TAB_COLUMNS")
                .contains("WHERE OWNER = SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID)")
                .contains("AND TABLE_NAME = 'sample_canal_config_item'")
                .contains("AND COLUMN_NAME = 'targetDatabase'")
                .contains("EXECUTE IMMEDIATE 'alter table sample_canal_config_item ADD `targetDatabase` varchar(128) null'")
                .contains("-- DM_ADAPTER: MySQL PREPARE stmt is handled by the previous EXECUTE IMMEDIATE block")
                .contains("-- DM_ADAPTER: MySQL EXECUTE stmt is handled by the previous EXECUTE IMMEDIATE block")
                .contains("-- DM_ADAPTER: MySQL DEALLOCATE PREPARE stmt is unnecessary after the previous EXECUTE IMMEDIATE block")
                .doesNotContain("set @ddl")
                .doesNotContain("prepare stmt")
                .doesNotContain("execute stmt")
                .doesNotContain("deallocate prepare stmt")
                .doesNotContain("comment ''跨库写入目标逻辑库")
                .doesNotContain(" after `targetTableName`");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SCRIPT_DYNAMIC_DDL_TO_EXECUTE_IMMEDIATE_RULE));
    }

    @Test
    void convertsMysqlScriptIndexExistencePrepareSequenceToDamengBlock() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260522.sql"), """
                SET @idx_mail_user_count_exists = (
                    SELECT COUNT(*)
                    FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE()
                      AND TABLE_NAME = 'sample_mail_user'
                      AND INDEX_NAME = 'idx_mail_user_count'
                );
                SET @idx_mail_user_count_sql = IF(
                    @idx_mail_user_count_exists = 0,
                    'ALTER TABLE `sample_mail_user` ADD INDEX `idx_mail_user_count` (`user_id`, `delete_flag`, `is_read`, `mail_id`)',
                    'SELECT 1'
                );
                PREPARE idx_mail_user_count_stmt FROM @idx_mail_user_count_sql;
                EXECUTE idx_mail_user_count_stmt;
                DEALLOCATE PREPARE idx_mail_user_count_stmt;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-office",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("20260522.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("FROM ALL_INDEXES")
                .contains("I.OWNER = SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID)")
                .contains("UPPER(I.TABLE_NAME) = UPPER('sample_mail_user')")
                .contains("I.UNIQUENESS = 'NONUNIQUE'")
                .contains("FROM ALL_IND_COLUMNS C")
                .contains(") = 4")
                .contains("AND EXISTS (")
                .contains("C.COLUMN_POSITION = 1")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('user_id')")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX sample_mail_user_idx_mail_user_count"
                        + " ON `sample_mail_user` (`user_id`, `delete_flag`, `is_read`, `mail_id`)'")
                .contains("MySQL PREPARE idx_mail_user_count_stmt is handled")
                .contains("MySQL EXECUTE idx_mail_user_count_stmt is handled")
                .contains("MySQL DEALLOCATE PREPARE idx_mail_user_count_stmt is unnecessary")
                .doesNotContain("SET @idx_mail_user_count_exists")
                .doesNotContain("SET @idx_mail_user_count_sql")
                .doesNotContain("INDEX_NAME = UPPER('idx_mail_user_count')")
                .doesNotContain("ALTER TABLE `sample_mail_user` ADD INDEX")
                .doesNotContain("PREPARE idx_mail_user_count_stmt FROM")
                .doesNotContain("EXECUTE idx_mail_user_count_stmt;");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SCRIPT_DYNAMIC_DDL_TO_EXECUTE_IMMEDIATE_RULE));
    }

    @Test
    void convertsCombinedReusableScriptIndexDdlAssignmentsForAddAndDrop() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260522.sql"), """
                SET @ddl := (
                    SELECT IF(
                        NOT EXISTS (
                            SELECT 1
                            FROM information_schema.STATISTICS
                            WHERE TABLE_SCHEMA = DATABASE()
                              AND TABLE_NAME = 'tenant_alpha_event'
                              AND INDEX_NAME = 'idx_event_state'
                        ),
                        'ALTER TABLE `tenant_alpha_event` ADD INDEX `idx_event_state` (`state`, `event_id`)',
                        'SELECT 1'
                    )
                );
                PREPARE stmt FROM @ddl;
                EXECUTE stmt;
                DEALLOCATE PREPARE stmt;

                SET @ddl := (
                    SELECT IF(
                        EXISTS (
                            SELECT 1
                            FROM information_schema.STATISTICS
                            WHERE TABLE_SCHEMA = DATABASE()
                              AND TABLE_NAME = 'tenant_beta_event'
                              AND INDEX_NAME = 'idx_obsolete'
                        ),
                        'ALTER TABLE `tenant_beta_event` DROP INDEX `idx_obsolete`',
                        'SELECT 1'
                    )
                );
                PREPARE stmt FROM @ddl;
                EXECUTE stmt;
                DEALLOCATE PREPARE stmt;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-office",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("20260522.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("UPPER(I.TABLE_NAME) = UPPER('tenant_alpha_event')")
                .contains("I.UNIQUENESS = 'NONUNIQUE'")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('state')")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('event_id')")
                .contains("IF dm_existing_count = 0 THEN")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX tenant_alpha_event_idx_event_state"
                        + " ON `tenant_alpha_event` (`state`, `event_id`)'")
                .contains("TABLE_NAME = UPPER('tenant_beta_event')")
                .contains("INDEX_NAME = UPPER('idx_obsolete')")
                .contains("IF dm_existing_count > 0 THEN")
                .contains("EXECUTE IMMEDIATE 'DROP INDEX tenant_beta_event_idx_obsolete'")
                .doesNotContain("SET @ddl")
                .doesNotContain("INDEX_NAME = UPPER('idx_event_state')")
                .doesNotContain("PREPARE stmt FROM @ddl")
                .doesNotContain("EXECUTE stmt;");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SCRIPT_DYNAMIC_DDL_TO_EXECUTE_IMMEDIATE_RULE));
    }

    @Test
    void convertsCountGuardedIndexesWithReassignedNamesAndPreservesSkipResults() throws Exception {
        String sequence = countGuardedIndexSequence();
        String nextSequence = sequence.replace("sample_event", "sample_task")
                .replace("sample_state", "sample_owner").replace("COUNT(*)", "COUNT(1)");

        ConvertedScript converted = migrateSingleScript(sequence + nextSequence);

        assertThat(converted.report().manualReviewItems()).isEmpty();
        assertThat(converted.sql()).doesNotContain("SET @", "information_schema", "PREPARE sample_stmt FROM");
        List<String> statements = SqlScriptParser.statements(converted.sql());
        assertThat(statements).hasSize(10);
        assertThat(statements.get(3)).contains("I.OWNER = SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID)",
                "UPPER(I.TABLE_NAME) = UPPER('sample_event')", "UPPER(C.COLUMN_NAME) = UPPER('sample_state')",
                "IF dm_existing_count = 0 THEN",
                "EXECUTE IMMEDIATE 'CREATE INDEX sample_event_lookup ON `sample_event` (`sample_state`, `sample_id`)';",
                "ELSE\n        SELECT '示例索引 ''sample_event_lookup'' 已存在' AS \"msg\" FROM DUAL;");
        assertThat(statements.get(8)).contains("UPPER(I.TABLE_NAME) = UPPER('sample_task')",
                "UPPER(C.COLUMN_NAME) = UPPER('sample_owner')",
                "EXECUTE IMMEDIATE 'CREATE INDEX sample_task_lookup ON `sample_task` (`sample_owner`, `sample_id`)';",
                "SELECT '示例索引 ''sample_task_lookup'' 已存在' AS \"msg\" FROM DUAL;")
                .doesNotContain("sample_event");
        assertThat(List.of(statements.get(0), statements.get(1), statements.get(2), statements.get(4),
                statements.get(5), statements.get(6), statements.get(7), statements.get(9)))
                .allSatisfy(statement -> assertThat(statement).contains("NULL;").doesNotContain("CREATE INDEX"));
    }

    @Test
    void retainsCountGuardedIndexesWhenNamesActionsOrExecutionCannotBeMatched() throws Exception {
        String source = countGuardedIndexSequence();
        for (String unsafe : List.of(
                source.replace("SET @index_name = 'sample_event_lookup';", ""),
                source.replace("ADD INDEX `sample_event_lookup`", "ADD INDEX `other_index`"),
                source.replace("TABLE_NAME = 'sample_event'", "TABLE_NAME = 'other_table'"),
                source.replace("TABLE_SCHEMA = DATABASE()", "TABLE_SCHEMA = 'other_schema'"),
                source.replace("AND INDEX_NAME", "OR INDEX_NAME"),
                source.replace("INDEX_NAME = @index_name", "INDEX_NAME = @index_name GROUP BY table_name"),
                source.replace("AS msg'", "AS msg FROM sample_event'"),
                source.replace("COUNT(*) = 0", "COUNT(*) > 0"),
                source.replace("DEALLOCATE PREPARE sample_stmt;", ""),
                source.replace("PREPARE sample_stmt FROM", "SELECT 1; PREPARE sample_stmt FROM"),
                source + "SELECT @ddl;")) {
            ConvertedScript converted = migrateSingleScript(unsafe);
            assertThat(converted.report().manualReviewItems()).as(unsafe).isNotEmpty();
            assertThat(converted.sql()).contains("SET @ddl", "PREPARE sample_stmt FROM @ddl")
                    .doesNotContain("EXECUTE IMMEDIATE 'CREATE INDEX");
        }
    }

    private String countGuardedIndexSequence() {
        return """
                SET @index_name = 'sample_event_lookup';
                SET @ddl = (
                    SELECT IF(COUNT(*) = 0,
                        'ALTER TABLE `sample_event` ADD INDEX `sample_event_lookup` (`sample_state`,`sample_id`)',
                        'SELECT ''示例索引 ''''sample_event_lookup'''' 已存在'' AS msg')
                    FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_event' AND INDEX_NAME = @index_name
                );
                PREPARE sample_stmt FROM @ddl;
                EXECUTE sample_stmt;
                DEALLOCATE PREPARE sample_stmt;
                """;
    }

    @Test
    void doesNotExecuteCombinedScriptIndexDdlWhenPrepareSequenceIsIncomplete() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SET @ddl := (
                    SELECT IF(
                        NOT EXISTS (
                            SELECT 1
                            FROM information_schema.STATISTICS
                            WHERE TABLE_SCHEMA = DATABASE()
                              AND TABLE_NAME = 'tenant_gamma_event'
                              AND INDEX_NAME = 'idx_event_state'
                        ),
                        'ALTER TABLE `tenant_gamma_event` ADD INDEX `idx_event_state` (`state`)',
                        'SELECT 1'
                    )
                );
                SELECT @ddl;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isGreaterThan(0);
        assertThat(converted.sql())
                .contains("SET @ddl")
                .contains("ALTER TABLE `tenant_gamma_event` ADD INDEX `idx_event_state`")
                .doesNotContain("EXECUTE IMMEDIATE 'CREATE INDEX");
    }

    @Test
    void preservesQueryBackedScriptVariableSnapshotInAnonymousBlock() throws Exception {
        Path sqlRoot = tempDir.resolve("snapshot/sql/v2");
        Path sqlRootOut = tempDir.resolve("snapshot/sql/v2-dm");
        write(sqlRoot.resolve("seed.sql"), """
                -- Capture the state before any seed insert changes it.
                SET @tenant_entity_exists := (
                    SELECT EXISTS (
                        SELECT 1
                        FROM tenant_entity
                        WHERE entity_code = 'tenant'
                          AND delete_flag = 0
                    )
                );

                INSERT INTO tenant_entity(id, entity_code, delete_flag)
                SELECT 11, 'tenant', 0
                WHERE @tenant_entity_exists = 0
                  AND NOT EXISTS (SELECT 1 FROM tenant_entity WHERE id = 11);

                CREATE TABLE IF NOT EXISTS tenant_tag (
                    id BIGINT PRIMARY KEY,
                    tag_code VARCHAR(100)
                );

                INSERT INTO tenant_tag(id, tag_code)
                SELECT 21, 'active'
                WHERE @tenant_entity_exists = 0
                  AND NOT EXISTS (SELECT 1 FROM tenant_tag WHERE id = 21);

                INSERT INTO unrelated_audit(id) VALUES (31);
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir.resolve("snapshot"),
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "tenant_alpha",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        String output = Files.readString(sqlRootOut.resolve("seed.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(output)
                .contains("-- Capture the state before any seed insert changes it.")
                .contains("dm_tenant_entity_exists BIGINT;")
                .contains("SELECT CASE WHEN COUNT(*) > 0 THEN 1 ELSE 0 END INTO dm_tenant_entity_exists")
                .contains("WHERE dm_tenant_entity_exists = 0")
                .contains("EXECUTE IMMEDIATE ('CREATE TABLE IF NOT EXISTS tenant_tag")
                .contains("INSERT INTO unrelated_audit(id) VALUES (31);")
                .doesNotContain("@tenant_entity_exists")
                .doesNotContain("CREATE OR REPLACE PROCEDURE dm_adapter_snapshot_")
                .doesNotContain("CALL dm_adapter_snapshot_")
                .doesNotContain("DROP PROCEDURE IF EXISTS dm_adapter_snapshot_");
        assertThat(output.indexOf("INTO dm_tenant_entity_exists"))
                .isLessThan(output.indexOf("INSERT INTO tenant_entity"));
        assertThat(report.files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.MYSQL_SCRIPT_USER_VARIABLE_SNAPSHOT_BLOCK_RULE,
                        SqlScriptMigrator.MYSQL_PROCEDURE_USER_VARIABLE_TO_LOCAL_RULE,
                        SqlScriptMigrator.MYSQL_PROCEDURE_DDL_TO_EXECUTE_IMMEDIATE_RULE,
                        SqlScriptMigrator.DM_TRANSIENT_PROCEDURE_TO_ANONYMOUS_BLOCK_RULE
                ));
    }

    @Test
    void convertsBitLiteralsAndAddsNoopToEmptyTransientProcedure() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS add_index_door;
                DELIMITER $$
                CREATE PROCEDURE add_index_door ()
                BEGIN
                    -- reserved for future indexes
                END$$
                DELIMITER ;
                CALL add_index_door ();
                DROP PROCEDURE IF EXISTS add_index_door;

                INSERT INTO system_paramvalue(IsShow) VALUES (b'1');
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("-- reserved for future indexes\n\n    NULL;")
                .contains("INSERT INTO system_paramvalue(IsShow) VALUES (1)")
                .doesNotContain("b'1'");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.DM_EMPTY_PROCEDURE_BODY_NOOP_RULE,
                        MySqlToDmSqlConverter.MYSQL_BIT_LITERAL_RULE,
                        SqlScriptMigrator.DM_TRANSIENT_PROCEDURE_TO_ANONYMOUS_BLOCK_RULE
                ));
    }

    @Test
    void inlinesStableSelectIntoScriptVariablesAcrossTransientProcedure() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SELECT DISTINCT tenant_id INTO @tenantId
                FROM tenant_registry
                ORDER BY tenant_id ASC
                LIMIT 1;
                SELECT MIN(org_id) INTO @orgId
                FROM tenant_org
                WHERE tenant_id = @tenantId;
                DROP PROCEDURE IF EXISTS seed_tenant;
                DELIMITER $$
                CREATE PROCEDURE seed_tenant()
                BEGIN
                    INSERT INTO tenant_audit(tenant_id, org_id)
                    VALUES (@tenantId, @orgId);
                END$$
                DELIMITER ;
                CALL seed_tenant();
                DROP PROCEDURE IF EXISTS seed_tenant;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("query-backed script variable @tenantId was inlined from a stable scalar query")
                .contains("query-backed script variable @orgId was inlined from a stable scalar query")
                .contains("SELECT DISTINCT tenant_id FROM tenant_registry")
                .contains("ORDER BY tenant_id ASC\nLIMIT 1")
                .contains("SELECT MIN(org_id) FROM tenant_org")
                .contains("INSERT INTO tenant_audit(tenant_id, org_id)")
                .doesNotContain("INTO @tenantId")
                .doesNotContain("INTO @orgId")
                .doesNotContain("VALUES (@tenantId, @orgId)")
                .doesNotContain("CREATE OR REPLACE PROCEDURE seed_tenant")
                .doesNotContain("CALL seed_tenant()");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.MYSQL_SCRIPT_QUERY_USER_VARIABLE_INLINE_RULE,
                        SqlScriptMigrator.DM_TRANSIENT_PROCEDURE_TO_ANONYMOUS_BLOCK_RULE
                ));
    }

    @Test
    void inlinesStableSetAndMultiColumnSelectIntoScriptVariables() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SELECT tenant_id, org_id INTO @tenantId, @unusedOrgId
                FROM tenant_registry
                ORDER BY tenant_id ASC
                LIMIT 1;
                SET @orgId = (
                    SELECT MIN(org_id)
                    FROM tenant_org
                    WHERE tenant_id = @tenantId
                );
                SELECT role_id INTO @unusedRoleId
                FROM tenant_role
                WHERE tenant_id = @tenantId
                ORDER BY role_id
                LIMIT 1;
                INSERT INTO tenant_audit(tenant_id, org_id)
                VALUES (@tenantId, @orgId);
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("query-backed script variables @tenantId, @unusedOrgId")
                .contains("query-backed script variable @orgId was inlined")
                .contains("query-backed script variable @unusedRoleId was inlined")
                .contains("SELECT tenant_id FROM tenant_registry")
                .contains("SELECT MIN(org_id)")
                .contains("INSERT INTO tenant_audit(tenant_id, org_id)")
                .doesNotContain("INTO @")
                .doesNotContain("SET @")
                .doesNotContain("VALUES (@");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SCRIPT_QUERY_USER_VARIABLE_INLINE_RULE));
    }

    @Test
    void stopsStableQueryVariableInliningBeforeRoutineReassignment() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SELECT id INTO @typeId
                FROM tenant_type
                WHERE type_code = 'base'
                LIMIT 1;
                INSERT INTO tenant_setting(tenant_id, type_id)
                SELECT tenant_id, @typeId FROM tenant;
                DELIMITER $$
                CREATE PROCEDURE seed_other_type()
                BEGIN
                    SELECT id INTO @typeId
                    FROM tenant_type
                    WHERE type_code = 'other'
                    LIMIT 1;
                    INSERT INTO tenant_other_setting(type_id) VALUES (@typeId);
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT tenant_id, (SELECT id FROM tenant_type")
                .contains("WHERE type_code = 'base'")
                .contains("SELECT id INTO dm_typeId")
                .contains("WHERE type_code = 'other'")
                .contains("VALUES (dm_typeId)")
                .doesNotContain("VALUES ((SELECT id FROM tenant_type");
    }

    @Test
    void keepsSelectIntoScriptVariableWhenItsSourceTableChanges() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SELECT tenant_id INTO @tenantId
                FROM tenant_registry
                ORDER BY tenant_id ASC
                LIMIT 1;
                UPDATE tenant_registry SET active = 1 WHERE tenant_id = @tenantId;
                INSERT INTO tenant_audit(tenant_id) VALUES (@tenantId);
                """);

        assertThat(converted.report().manualReviewSqlCount()).isGreaterThan(0);
        assertThat(converted.sql())
                .contains("INTO @tenantId")
                .contains("UPDATE tenant_registry")
                .contains("VALUES (@tenantId)")
                .doesNotContain("query-backed script variable @tenantId was inlined");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .doesNotContain(SqlScriptMigrator.MYSQL_SCRIPT_QUERY_USER_VARIABLE_INLINE_RULE));
    }

    @Test
    void inlinesScriptExpressionVariablesThroughStableQueriesAndCallArguments() throws Exception {
        String source = """
                SET @parent_name = 'board';
                SET @leaf_name = 'detail';
                SET @parent_id = (SELECT id FROM demo_menu WHERE code = @parent_name LIMIT 1);
                SET @parent_path = (SELECT path FROM demo_menu WHERE id = @parent_id LIMIT 1);
                -- Keep @route_path in comments and strings.
                SET @route_path = CONCAT(COALESCE(NULLIF(@parent_path, ''), CONCAT('/', @parent_name)),
                                         '/', @leaf_name);
                SELECT @route_path AS preview, '@route_path' AS literal_text;
                CALL seed_demo_menu(JSON_OBJECT('route', @route_path, 'parent', @parent_id));
                """;
        ConvertedScript converted = migrateSingleScript(source);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("CONCAT(COALESCE(NULLIF(")
                .contains("SELECT path FROM demo_menu")
                .contains("CONCAT('/', 'board')")
                .contains("'/', 'detail'")
                .contains("CALL seed_demo_menu(JSON_OBJECT('route',")
                .contains("'@route_path' AS literal_text")
                .contains("-- Keep @route_path in comments and strings.")
                .doesNotContain("SET @route_path")
                .doesNotContain("SELECT @route_path")
                .doesNotContain("'route', @route_path");
        assertThat(SqlScriptParser.statements(converted.sql())).hasSize(7);
        assertThat(Files.readString(tempDir.resolve("sql/v2/procedure.sql"))).isEqualTo(source);
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains("MYSQL_SCRIPT_EXPRESSION_USER_VARIABLE_INLINE"));
    }

    @Test
    void freezesScriptExpressionDependenciesBeforeReassignment() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SET @base = 'old';
                SET @saved := CONCAT(@base, '/', IFNULL(NULL, 'fallback'));
                SET @base = 'new';
                SET @saved_copy = COALESCE(NULLIF(@SAVED, ''), 'empty');
                SET @saved = CONCAT(@base, '/later');
                SELECT @saved_copy AS previous_value, @saved AS current_value;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        String last = SqlScriptParser.statements(converted.sql()).get(5);
        assertThat(last)
                .contains("CONCAT('old', '/', IFNULL(NULL, 'fallback'))")
                .contains("CONCAT('new', '/later')")
                .doesNotContain("@saved")
                .doesNotContain("@base");
    }

    @Test
    void keepsUnsafeScriptExpressionVariablesForReview() throws Exception {
        for (String expression : List.of(
                "CONCAT(@missing, '/leaf')",
                "CONCAT(@result, '/leaf')",
                "CONCAT(UUID(), '/leaf')",
                "CONCAT(NOW(), '/leaf')",
                "CONCAT(CURRENT_TIMESTAMP, '/leaf')",
                "CONCAT(unknown_function(), '/leaf')",
                "CONCAT((SELECT UUID() FROM demo_menu LIMIT 1), '/leaf')",
                "CONCAT((SELECT path FROM demo_menu), '/leaf')"
        )) {
            ConvertedScript converted = migrateSingleScript(
                    "SET @result = " + expression + ";\nSELECT @result;\n");
            assertThat(converted.report().manualReviewSqlCount()).as(expression).isPositive();
            assertThat(converted.sql()).contains("SET @result").contains("SELECT @result");
        }
    }

    @Test
    void keepsScriptExpressionQueriesWhenSourcesChangeOrCallsIntervene() throws Exception {
        for (String barrier : List.of(
                "UPDATE demo_menu SET path = '/changed' WHERE id = 1;",
                "CALL refresh_menu();",
                "CALL consume_route(@route_path);"
        )) {
            ConvertedScript converted = migrateSingleScript("""
                    SET @parent = (SELECT path FROM demo_menu WHERE id = 1 LIMIT 1);
                    SET @route_path = CONCAT(@parent, '/leaf');
                    %s
                    SELECT @route_path;
                    """.formatted(barrier));
            assertThat(converted.report().manualReviewSqlCount()).as(barrier).isPositive();
            assertThat(converted.sql()).contains("SET @route_path").contains("SELECT @route_path");
        }
    }

    @Test
    void keepsScriptExpressionAssignmentWhenReassignedUsingItsPreviousValue() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SET @result = CONCAT('base', '/first');
                SET @result = CONCAT(@result, '/next');
                SELECT @result;
                """);
        assertThat(converted.report().manualReviewSqlCount()).isPositive();
        assertThat(converted.sql()).contains("SET @result").contains("SELECT @result");
    }

    @Test
    void keepsScriptExpressionVariablesAcrossUnknownCallsAndRoutineScopes() throws Exception {
        for (String uses : List.of(
                "CALL change_session_variables(); SELECT @result;",
                "CREATE PROCEDURE later_use() BEGIN SELECT @result; END;",
                "BEGIN SELECT @result; END;"
        )) {
            ConvertedScript converted = migrateSingleScript(
                    "SET @result = CONCAT('base', '/leaf');\n" + uses);
            assertThat(converted.report().manualReviewSqlCount()).as(uses).isPositive();
            assertThat(converted.sql()).contains("SET @result");
        }
    }

    @Test
    void keepsScriptExpressionVariablesWhenDependenciesCrossUnknownCalls() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SET @base = 'before';
                CALL change_session_variables();
                SET @result = CONCAT(@base, '/leaf');
                SELECT @result;
                """);
        assertThat(converted.report().manualReviewSqlCount()).isPositive();
        assertThat(converted.sql()).contains("SET @result").contains("SELECT @result");
    }

    @Test
    void inlinesQueryVariablesAcrossKnownScriptProcedureCalls() throws Exception {
        String source = """
                SET @enterprise_id = (SELECT MIN(enterprise_id) FROM organization);
                SET @organization_id = (SELECT MIN(id) FROM organization WHERE enterprise_id = @enterprise_id);
                SELECT MIN(id) INTO @role_id FROM role_registry WHERE enterprise_id = @enterprise_id;
                DROP PROCEDURE IF EXISTS seed_module;
                DELIMITER $$
                CREATE PROCEDURE seed_module()
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM module_menu WHERE id = 1) THEN
                        -- CALL unknown_proc(); UPDATE organization; SET @enterprise_id = 0;
                        INSERT INTO module_menu(id, enterprise_id, organization_id, note)
                        VALUES (1, @enterprise_id, @organization_id, 'CALL unknown_proc(); UPDATE organization;');
                    END IF;
                END$$
                DELIMITER ;
                CALL seed_module();
                DROP PROCEDURE IF EXISTS seed_module;
                DROP PROCEDURE IF EXISTS seed_permission;
                DELIMITER $$
                CREATE PROCEDURE seed_permission()
                BEGIN
                    INSERT INTO role_permission(role_id, enterprise_id, organization_id, note, created_at)
                    VALUES (@role_id, @enterprise_id, @organization_id, CONCAT_WS('/', 'a', 'b'), NOW());
                END$$
                DELIMITER ;
                CALL seed_permission();
                DROP PROCEDURE IF EXISTS seed_permission;
                """;
        ConvertedScript converted = migrateSingleScript(source);
        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT MIN(enterprise_id) FROM organization")
                .contains("SELECT MIN(id) FROM role_registry")
                .contains("'CALL unknown_proc(); UPDATE organization;'")
                .contains("INSERT INTO module_menu")
                .contains("INSERT INTO role_permission")
                .doesNotContain("SET @enterprise_id = (SELECT")
                .doesNotContain("INTO @role_id")
                .doesNotContain("VALUES (@role_id");
        assertThat(Files.readString(tempDir.resolve("sql/v2/procedure.sql"))).isEqualTo(source);
    }

    @Test
    void inlinesQueryVariablesAcrossCallsWithoutParentheses() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SELECT MIN(id) INTO @templateId FROM template_registry;
                DELIMITER $$
                CREATE PROCEDURE seed_fields() BEGIN INSERT INTO fields(id) VALUES (1); END$$
                DELIMITER ;
                CALL seed_fields;
                INSERT INTO fields(id) VALUES (@templateId);
                """);
        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).contains("SELECT MIN(id) FROM template_registry")
                .doesNotContain("VALUES (@templateId)");
    }

    @Test
    void inlinesQueryVariablesAcrossStaticDdlAndUnrelatedVariableAssignments() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SELECT MIN(id) INTO @templateId FROM template_registry;
                DELIMITER $$
                CREATE PROCEDURE add_fields()
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                        WHERE table_schema = DATABASE() AND table_name = 'fields' AND column_name = 'note') THEN
                        ALTER TABLE fields ADD COLUMN note VARCHAR(80);
                    END IF;
                    CREATE TABLE IF NOT EXISTS field_audit(id INT, parent_id INT,
                        KEY idx_parent(parent_id), FOREIGN KEY(parent_id) REFERENCES fields(id));
                    CREATE INDEX idx_field_note ON fields(note);
                    UPDATE fields a, fields b SET a.note = b.note WHERE a.id = b.id;
                    SET @fieldType = (SELECT MIN(id) FROM field_type);
                    INSERT INTO fields(id) VALUES (@fieldType);
                END$$
                DELIMITER ;
                CALL add_fields;
                INSERT INTO fields(id) VALUES (@templateId);
                """);
        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).contains("SELECT MIN(id) FROM template_registry")
                .doesNotContain("VALUES (@templateId)");
    }

    @Test
    void inlinesQueryVariablesAcrossNestedCallsWithInputParameters() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE seed_leaf(IN item_id INT)
                BEGIN
                    INSERT INTO fields(id) VALUES (item_id);
                END$$
                CREATE PROCEDURE seed_wrapper()
                BEGIN
                    CALL seed_leaf(1);
                END$$
                DELIMITER ;
                SET @templateId = (SELECT MIN(id) FROM template_registry);
                CALL seed_wrapper();
                CALL seed_leaf(2);
                INSERT INTO fields(id) VALUES (@templateId);
                """);
        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).doesNotContain("VALUES (@templateId)");
    }

    @Test
    void doesNotInlineQueryVariableUsedAsTheLastCallOutputArgument() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE read_tenant(OUT result INT) BEGIN SET result = 2; END$$
                DELIMITER ;
                SET @tenant = (SELECT MIN(id) FROM organization);
                CALL read_tenant(@tenant);
                """);
        assertThat(converted.report().manualReviewSqlCount()).isPositive();
        assertThat(converted.sql()).contains("CALL read_tenant(@tenant)");
        assertThat(converted.report().manualReviewItems()).anySatisfy(item ->
                assertThat(item.reason()).contains("OUT/INOUT"));
    }

    @Test
    void checksQueryVariableSourcesUntilTheRoutineIsActuallyCalled() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE change_org() BEGIN UPDATE organization SET id = 2; END$$
                DELIMITER ;
                SET @tenant = (SELECT MIN(id) FROM organization);
                DELIMITER $$
                CREATE PROCEDURE seed_menu() BEGIN INSERT INTO menu(id) VALUES (@tenant); END$$
                DELIMITER ;
                CALL change_org();
                CALL seed_menu();
                """);
        assertThat(converted.report().manualReviewSqlCount()).isPositive();
        assertThat(converted.sql()).contains("SET @tenant").contains("VALUES (@tenant)");
        assertThat(converted.report().manualReviewItems()).anySatisfy(item ->
                assertThat(item.reason()).contains("change_org", "查询来源表"));
    }

    @Test
    void doesNotRestoreDroppedExternalDefinitionsInTheNextFile() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlOut = tempDir.resolve("sql/v2-dm");
        Path shared = tempDir.resolve("shared.sql");
        write(shared, "CREATE PROCEDURE shared_seed() BEGIN SELECT 1; END;\n/\n");
        write(sqlRoot.resolve("01.sql"), "DROP PROCEDURE shared_seed;");
        write(sqlRoot.resolve("02.sql"), """
                SET @tenant = (SELECT MIN(id) FROM organization);
                CALL shared_seed();
                SELECT @tenant;
                """);
        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir, sqlRoot, sqlOut, false, "", "", List.of(), DmValidationEnvironment.batchSilent(),
                DamengTargetCapabilities.unknown(), null, SqlRewriteConfig.empty(), List.of(shared)));
        assertThat(report.manualReviewSqlCount()).isPositive();
        assertThat(Files.readString(sqlOut.resolve("02.sql"))).contains("SELECT @tenant");
    }

    @Test
    void inlinesQueryVariablesAcrossCallsWithMissingExternalDefinitions() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SET @templateId = (SELECT MIN(id) FROM template_registry);
                CALL external_seed();
                INSERT INTO fields(id) VALUES (@templateId);
                """);
        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("CALL external_seed()")
                .contains("SELECT MIN(id) FROM template_registry")
                .doesNotContain("VALUES (@templateId)");
    }

    @Test
    void inlinesQueryVariablesUsedByLocalProceduresWithMissingNestedDefinitions() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SET @tenant = (SELECT MIN(id) FROM organization);
                DELIMITER $$
                CREATE PROCEDURE seed_menu()
                BEGIN
                    INSERT INTO menu(id) VALUES (@tenant);
                    CALL external_seed();
                END$$
                DELIMITER ;
                CALL seed_menu();
                """);
        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("CALL external_seed()")
                .contains("SELECT MIN(id) FROM organization")
                .doesNotContain("VALUES (@tenant)");
    }

    @Test
    void retainsKnownProcedureEffectsAfterCallsWithMissingExternalDefinitions() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE change_org()
                BEGIN
                    UPDATE organization SET id = 2;
                END$$
                DELIMITER ;
                SET @tenant = (SELECT MIN(id) FROM organization);
                CALL external_seed();
                CALL change_org();
                SELECT @tenant;
                """);
        assertThat(converted.report().manualReviewSqlCount()).isPositive();
        assertThat(converted.sql()).contains("SET @tenant").contains("SELECT @tenant");
        assertThat(converted.report().manualReviewItems()).anySatisfy(item ->
                assertThat(item.reason()).contains("change_org", "查询来源表"));
    }

    @Test
    void keepsKnownUnsafeEffectsFromProceduresWithMissingNestedDefinitions() throws Exception {
        for (String unsafeStatement : List.of(
                "UPDATE organization SET id = 2;",
                "SET @tenant = 2;"
        )) {
            ConvertedScript converted = migrateSingleScript("""
                    DELIMITER $$
                    CREATE PROCEDURE change_tenant()
                    BEGIN
                        %s
                        CALL external_seed();
                    END$$
                    DELIMITER ;
                    SET @tenant = (SELECT MIN(id) FROM organization);
                    CALL change_tenant();
                    SELECT @tenant;
                    """.formatted(unsafeStatement));
            assertThat(converted.report().manualReviewSqlCount()).as(unsafeStatement).isPositive();
            assertThat(converted.sql()).contains("SET @tenant").contains("SELECT @tenant");
        }
    }

    @Test
    void preservesExpressionDependenciesAcrossKnownScriptProcedureCalls() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE seed_unrelated()
                BEGIN
                    INSERT INTO menu_a(id) VALUES (1);
                END$$
                DELIMITER ;
                SET @base = 'parent';
                SET @parent = (SELECT path FROM menu_source WHERE id = 1 LIMIT 1);
                CALL seed_unrelated();
                SET @route = CONCAT(COALESCE(@parent, @base), '/leaf');
                CALL seed_unrelated();
                SELECT @route;
                """);
        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT path FROM menu_source")
                .contains("'parent'")
                .doesNotContain("SET @route")
                .doesNotContain("SELECT @route");
    }

    @Test
    void keepsQueryVariablesWhenKnownScriptProcedureCallsHaveUnsafeEffects() throws Exception {
        for (String body : List.of(
                "UPDATE tenant SET id = 2 WHERE id = 1;",
                "UPDATE /* comment */ tenant SET id = 2 WHERE id = 1;",
                "UPDATE audit a JOIN tenant t ON a.id = t.id SET t.id = 2;",
                "DELETE t FROM tenant t JOIN audit a ON a.id = t.id;",
                "SET @tenant_id = 2;",
                "SET NAMES utf8;",
                "SELECT 2 INTO @unused, @tenant_id;",
                "SELECT @tenant_id := 2;",
                "CALL local_effect();",
                "PREPARE stmt FROM 'UPDATE tenant SET id = 2'; EXECUTE stmt;",
                "INSERT INTO audit(id) VALUES (unknown_function());"
        )) {
            ConvertedScript converted = migrateSingleScript("""
                    DELIMITER $$
                    CREATE PROCEDURE local_effect()
                    BEGIN
                        %s
                    END$$
                    DELIMITER ;
                    SET @tenant_id = (SELECT MIN(id) FROM tenant);
                    CALL local_effect();
                    SELECT @tenant_id;
                    """.formatted(body));
            assertThat(converted.report().manualReviewSqlCount()).as(body).isPositive();
            assertThat(converted.sql()).contains("SET @tenant_id").contains("SELECT @tenant_id");
        }
    }

    @Test
    void keepsQueryVariablesWhenKnownScriptProcedureCallDefinitionIsNotInScope() throws Exception {
        for (String beforeCall : List.of(
                "DROP PROCEDURE IF EXISTS seed_local;",
                "DROP PROCEDURE seed_local;"
        )) {
            ConvertedScript converted = migrateSingleScript("""
                    DELIMITER $$
                    CREATE PROCEDURE seed_local() BEGIN INSERT INTO audit(id) VALUES (1); END$$
                    DELIMITER ;
                    SET @tenant_id = (SELECT MIN(id) FROM tenant);
                    %s
                    CALL seed_local();
                    SELECT @tenant_id;
                    """.formatted(beforeCall));
            assertThat(converted.report().manualReviewSqlCount()).as(beforeCall).isPositive();
            assertThat(converted.sql()).contains("SET @tenant_id").contains("SELECT @tenant_id");
        }
        ConvertedScript forward = migrateSingleScript("""
                SET @tenant_id = (SELECT MIN(id) FROM tenant);
                CALL seed_local();
                SELECT @tenant_id;
                DELIMITER $$
                CREATE PROCEDURE seed_local() BEGIN INSERT INTO audit(id) VALUES (1); END$$
                DELIMITER ;
                """);
        assertThat(forward.report().manualReviewSqlCount()).isPositive();
        assertThat(forward.sql()).contains("SET @tenant_id").contains("SELECT @tenant_id");
    }

    @Test
    void treatsCallsWithoutDefinitionsInTheCurrentSchemaAsExternal() throws Exception {
        for (String call : List.of("CALL beta.seed_local();", "CALL seed_local();")) {
            ConvertedScript converted = migrateSingleScript("""
                    DELIMITER $$
                    CREATE PROCEDURE alpha.seed_local() BEGIN INSERT INTO audit(id) VALUES (1); END$$
                    DELIMITER ;
                    SET @tenant_id = (SELECT MIN(id) FROM tenant);
                    %s
                    SELECT @tenant_id;
                    """.formatted(call));
            assertThat(converted.report().manualReviewSqlCount()).as(call).isZero();
            assertThat(converted.sql()).doesNotContain("SET @tenant_id").doesNotContain("SELECT @tenant_id");
        }
    }

    @Test
    void usesCurrentDefinitionForKnownScriptProcedureCalls() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE seed_local() BEGIN CALL external_effect(); END$$
                DELIMITER ;
                DROP PROCEDURE IF EXISTS seed_local;
                DELIMITER $$
                CREATE PROCEDURE seed_local() BEGIN INSERT INTO audit(id) VALUES (1); END$$
                DELIMITER ;
                SET @tenant_id = (SELECT MIN(id) FROM tenant);
                CALL seed_local();
                SELECT @tenant_id;
                """);
        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).doesNotContain("SET @tenant_id").doesNotContain("SELECT @tenant_id");
    }

    @Test
    void inlinesSetQueryBackedScriptVariableAcrossStoredRoutine() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SET @tenant_id := (
                    SELECT MIN(id) FROM tenant
                );
                CREATE PROCEDURE seed_tenant()
                BEGIN
                    INSERT INTO tenant_audit(tenant_id) VALUES (@tenant_id);
                END;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("query-backed script variable @tenant_id was inlined")
                .contains("VALUES ((SELECT MIN(id) FROM tenant))")
                .doesNotContain("SET @tenant_id");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SCRIPT_QUERY_USER_VARIABLE_INLINE_RULE)
                        .doesNotContain(SqlScriptMigrator.MYSQL_SCRIPT_USER_VARIABLE_SNAPSHOT_BLOCK_RULE));
    }

    @Test
    void doesNotExecuteMysqlScriptIndexDdlWhenPrepareSequenceIsIncomplete() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260523.sql"), """
                SET @idx_sample_exists = (
                    SELECT COUNT(*)
                    FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE()
                      AND TABLE_NAME = 'sample_account'
                      AND INDEX_NAME = 'idx_sample_account_name'
                );
                SET @idx_sample_sql = IF(
                    @idx_sample_exists = 0,
                    'ALTER TABLE `sample_account` ADD INDEX `idx_sample_account_name` (`account_name`)',
                    'SELECT 1'
                );
                SELECT @idx_sample_sql;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-incomplete",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("20260523.sql"));
        assertThat(report.manualReviewSqlCount()).isGreaterThan(0);
        assertThat(converted)
                .contains("@idx_sample_exists")
                .contains("@idx_sample_sql")
                .doesNotContain("FROM ALL_INDEXES")
                .doesNotContain("EXECUTE IMMEDIATE");
    }

    @Test
    void convertsMysqlBackslashEscapedSingleQuotesInsideSqlStringLiterals() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260521.sql"), """
                insert into ns_report_field_design(fieldExpression, canalFieldExpression)
                values ('charge.IsCheck=\\'审核通过\\'', 'charge.IsCheck=\\'审核通过\\'');
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-report",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("20260521.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("values ('charge.IsCheck=''审核通过'''")
                .contains("'charge.IsCheck=''审核通过''')")
                .doesNotContain("\\'审核通过\\'");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SQL_STRING_JSON_ESCAPE_TO_DM_RULE));
    }

    @Test
    void normalizesDropProcedureAndTemporaryTableSyntax() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205_system.sql"), "\uFEFF" + """
                -- file starts with UTF-8 BOM
                DROP PROCEDURE
                IF
                    EXISTS `already_safe_proc`;
                DROP PROCEDURE `missing_proc`;
                DROP PROCEDURE IF EXISTS IF EXISTS duplicated_proc;
                create TEMPORARY table if not exists tmp_enterprise_orgid
                SELECT enterprise_id, organization_id FROM ns_system_organization;
                alter table tmp_enterprise_orgid add index idx_1(enterprise_id, organization_id);
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("20260205_system.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .doesNotContain("\uFEFF")
                .doesNotContain("IF EXISTS IF")
                .contains("DROP PROCEDURE IF EXISTS already_safe_proc")
                .contains("DROP PROCEDURE IF EXISTS missing_proc")
                .contains("DROP PROCEDURE IF EXISTS duplicated_proc")
                .containsIgnoringCase("CREATE TABLE IF NOT EXISTS tmp_enterprise_orgid AS SELECT enterprise_id, organization_id FROM ns_system_organization")
                .contains("-- DM_ADAPTER: ignored MySQL temporary table index DDL")
                .doesNotContain("TEMPORARY")
                .doesNotContain("add index");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.MYSQL_DROP_PROCEDURE_IF_EXISTS_RULE,
                        SqlScriptMigrator.MYSQL_TEMPORARY_TABLE_AS_SELECT_RULE,
                        SqlScriptMigrator.MYSQL_TEMPORARY_INDEX_NOOP_RULE
                ));
    }

    @Test
    void readsUtf16LittleEndianSqlScriptAndWritesUtf8Output() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        Path source = sqlRoot.resolve("20260813_system.sql");
        Files.createDirectories(source.getParent());
        byte[] content = """
                update ns_core_menu
                set menu_menusubname = 'budgetParameterSetting'
                where id = 1;
                """.getBytes(StandardCharsets.UTF_16LE);
        byte[] withBom = new byte[content.length + 2];
        withBom[0] = (byte) 0xFF;
        withBom[1] = (byte) 0xFE;
        System.arraycopy(content, 0, withBom, 2, content.length);
        Files.write(source, withBom);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-budget",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        byte[] output = Files.readAllBytes(sqlRootOut.resolve("20260813_system.sql"));
        assertThat(report.validationFailureCount()).isZero();
        assertThat(output[0]).isEqualTo((byte) 'u');
        assertThat(new String(output, StandardCharsets.UTF_8))
                .contains("update ns_core_menu")
                .contains("menu_menusubname = 'budgetParameterSetting'")
                .doesNotContain("\u0000");
    }

    @ParameterizedTest
    @CsvSource({
            "GB2312, 中文测试：用户名称和部门信息，迁移成功。, false",
            "GBK, 中文测试：用户名称和部门信息，迁移成功。, false",
            "GB18030, 中文测试：用户名称和部门信息，迁移成功。𠮷😀, false",
            "Big5, 中文測試：使用者名稱和部門資訊，遷移成功。, false",
            "UTF-8, 中文测试𠮷😀, false",
            "UTF-8, 中文测试𠮷😀, true",
            "UTF-16LE, 中文测试𠮷😀, false",
            "UTF-16LE, 中文测试𠮷😀, true",
            "UTF-16BE, 中文测试𠮷😀, false",
            "UTF-16BE, 中文测试𠮷😀, true",
            "UTF-32LE, 中文测试𠮷😀, false",
            "UTF-32LE, 中文测试𠮷😀, true",
            "UTF-32BE, 中文测试𠮷😀, false",
            "UTF-32BE, 中文测试𠮷😀, true",
            "windows-1252, café déjà vu – résumé, false",
            "Shift_JIS, 日本語の文字コードを正しく読み込みます。, false"
    })
    void migratesEncodedSqlWithoutChangingTextAndWritesUtf8(
            String encoding, String value, boolean bom
    ) throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        Path source = sqlRoot.resolve("中文脚本.sql");
        Files.createDirectories(sqlRoot);
        String sql = "UPDATE sample_menu SET name = '" + value + "' WHERE id = 1;\r\n";
        byte[] original = (bom ? "\uFEFF" + sql : sql).getBytes(Charset.forName(encoding));
        Files.write(source, original);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir, sqlRoot, sqlRootOut, false, "sample-bill", "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(report.files()).singleElement().satisfies(file ->
                assertThat(file.statementCount()).isEqualTo(1));
        assertThat(Files.readString(sqlRootOut.resolve(source.getFileName()), StandardCharsets.UTF_8))
                .isEqualTo(sql.replace("\r\n", "\n"));
        assertThat(Files.readAllBytes(source)).isEqualTo(original);
    }

    @Test
    void keepsExistingDropProcedureIfExistsWhenSplitByCrLf() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205.sql"), """
                /* add parameter */
                DROP PROCEDURE
                IF
                    EXISTS `pro_AddColumn`;
                """
                .replace("\n", "\r\n"));

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("20260205.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .doesNotContain("IF EXISTS \nIF")
                .doesNotContain("IF EXISTS \r\nIF")
                .contains("DROP PROCEDURE IF EXISTS pro_AddColumn");
    }

    @Test
    void keepsUnsafeProcedureSqlForManualReview() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE unsafe_proc()
                BEGIN
                    PREPARE stmt FROM 'select 1';
                    EXECUTE stmt;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason()).contains("dynamic SQL"));
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("PREPARE stmt FROM 'select 1'")
                .contains("EXECUTE stmt");
    }

    @Test
    void marksUnsafeIntegerArithmeticScriptSqlForManualReviewAndSkipsValidation() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        RecordingValidator validator = new RecordingValidator();
        write(sqlRoot.resolve("arithmetic.sql"), """
                select '10'/4 from dual;
                """);

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.validationSuccessCount()).isZero();
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> {
                    assertThat(item.reason()).contains("整数算术表达式风险");
                    assertThat(item.originalSql()).contains("'10'/4");
                    assertThat(item.convertedSql()).contains("'10'/4");
                });
        assertThat(Files.readString(sqlRootOut.resolve("arithmetic.sql")))
                .contains("select '10'/4 from dual;");
        assertThat(validator.files)
                .singleElement()
                .satisfies(file -> assertThat(file.manualReviewStatementIndexes()).containsExactly(1));
    }

    @Test
    void reportsOriginalDanglingInsertValuesCommaForManualReviewAndSkipsDependentCall() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        RecordingValidator validator = new RecordingValidator();
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE insert_report_seed()
                BEGIN
                    IF 1 = 1 THEN
                        INSERT INTO ns_report_rule_param(menu_id, param_code)
                        VALUES ('report-demo', 'precinctId'),
                    END IF;
                END$$
                DELIMITER ;
                CALL insert_report_seed();
                """);

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-report",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(2);
        assertThat(report.manualReviewItems())
                .extracting(SqlScriptManualReviewItem::reason)
                .anySatisfy(reason -> assertThat(reason)
                        .contains("原始 SQL 语法缺陷")
                        .contains("最后一个值元组后面仍然是逗号"))
                .anySatisfy(reason -> assertThat(reason)
                        .contains("依赖需要人工确认的存储过程 `insert_report_seed`"));
        assertThat(validator.files)
                .singleElement()
                .satisfies(file -> {
                    assertThat(file.manualReviewStatementIndexes()).containsExactlyInAnyOrder(1, 2);
                    assertThat(file.statements()).hasSize(2);
                });
        assertThat(report.validationSuccessCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("VALUES ('report-demo', 'precinctId'),")
                .contains("CALL insert_report_seed()");
    }

    @Test
    void reportsAmbiguousUpdateAndAssignmentAsOriginalSql() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE update_target_flags()
                BEGIN
                    IF EXISTS (SELECT 1 FROM target_targetitem WHERE id = 83) THEN
                        UPDATE target_targetitem
                        SET isDivision = 0 AND isClassTarget = 1
                        WHERE id = 83;
                    END IF;
                END$$
                DELIMITER ;
                CALL update_target_flags();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(2);
        assertThat(converted.report().manualReviewItems())
                .extracting(SqlScriptManualReviewItem::reason)
                .anySatisfy(reason -> assertThat(reason)
                        .contains("原始 SQL 语义歧义")
                        .contains("AND")
                        .contains("逗号"))
                .anySatisfy(reason -> assertThat(reason)
                        .contains("依赖需要人工确认的存储过程 `update_target_flags`"));
        assertThat(converted.sql())
                .contains("SET isDivision = 0 AND isClassTarget = 1")
                .contains("CALL update_target_flags()");
    }

    @Test
    void acceptsAndConditionsInsideUpdateCaseExpression() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE update_invoice_use_status()
                BEGIN
                    UPDATE ns_finance_invoice
                    SET invoiceUseStatus = CASE
                        WHEN usedTotalAmount = 0 THEN '0'
                        WHEN usedTotalAmount > 0 AND usedTotalAmount < totalPriceAndTax THEN '1'
                        WHEN usedTotalAmount > 0 AND usedTotalAmount = totalPriceAndTax THEN '2'
                        ELSE invoiceUseStatus
                    END
                    WHERE businessType = 'INPUT' AND deleteFlag = 0;
                END$$
                DELIMITER ;
                CALL update_invoice_use_status();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("WHEN usedTotalAmount > 0 AND usedTotalAmount = totalPriceAndTax THEN '2'")
                .doesNotContain("原始 SQL 语义歧义");
    }

    @Test
    void reportsOriginalProcedureWithMissingEndIfAndSkipsDependentCall() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        RecordingValidator validator = new RecordingValidator();
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE create_budget_view()
                BEGIN
                    IF NOT EXISTS (
                        SELECT 1 FROM information_schema.views
                        WHERE table_schema = database()
                          AND table_name = 'ns_budget_view'
                    ) THEN
                        CREATE VIEW ns_budget_view AS
                        SELECT IF(state = 1, '启用', '停用') AS state_name
                        FROM ns_budget;
                END$$
                DELIMITER ;
                CALL create_budget_view();
                """);

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-budget",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(2);
        assertThat(report.manualReviewItems())
                .extracting(SqlScriptManualReviewItem::reason)
                .anySatisfy(reason -> assertThat(reason)
                        .contains("原始 SQL 语法缺陷")
                        .contains("IF ... THEN 与 END IF 数量不匹配")
                        .contains("IF=1，END IF=0"))
                .anySatisfy(reason -> assertThat(reason)
                        .contains("依赖需要人工确认的存储过程 `create_budget_view`"));
        assertThat(validator.files)
                .singleElement()
                .satisfies(file -> assertThat(file.manualReviewStatementIndexes())
                        .containsExactlyInAnyOrder(1, 2));
        assertThat(report.validationSuccessCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("CREATE PROCEDURE create_budget_view()")
                .contains("SELECT IF(state = 1, '启用', '停用')")
                .doesNotContain("CREATE OR REPLACE PROCEDURE create_budget_view()");
    }

    @Test
    void convertsBalancedProcedureIfWhoseParenthesizedSubqueryIsFollowedByComparison() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        RecordingValidator validator = new RecordingValidator();
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE insert_log_match_data()
                BEGIN
                    IF (SELECT COUNT(0) FROM ns_quality_log_match) = 0 THEN
                        INSERT INTO ns_quality_log_match(table_name) VALUES ('schedule');
                    END IF;
                    IF (SELECT COUNT(0) FROM ns_quality_log_match WHERE table_name = 'cycle') != 0 THEN
                        UPDATE ns_quality_log_match SET table_name = 'updated'
                        WHERE table_name = 'cycle';
                    END IF;
                END$$
                DELIMITER ;
                CALL insert_log_match_data();
                """);

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-quality",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE insert_log_match_data()")
                .contains("IF (SELECT COUNT(0) FROM ns_quality_log_match) = 0 THEN")
                .contains("IF (SELECT COUNT(0) FROM ns_quality_log_match WHERE TABLE_NAME = 'cycle') != 0 THEN")
                .contains("CALL insert_log_match_data()");
        assertThat(validator.files)
                .singleElement()
                .satisfies(file -> assertThat(file.manualReviewStatementIndexes()).isEmpty());
    }

    @Test
    void clearsManualProcedureDependencyAfterSuccessfulRecreation() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        RecordingValidator validator = new RecordingValidator();
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE recreate_demo()
                BEGIN
                    INSERT INTO ns_demo(id) VALUES (1),
                END$$
                DELIMITER ;
                CALL recreate_demo();
                DROP PROCEDURE IF EXISTS recreate_demo;
                DELIMITER $$
                CREATE PROCEDURE recreate_demo()
                BEGIN
                    INSERT INTO ns_demo(id) VALUES (1);
                END$$
                DELIMITER ;
                CALL recreate_demo();
                """);

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(2);
        assertThat(report.manualReviewItems())
                .extracting(SqlScriptManualReviewItem::statementIndex)
                .containsExactly(1, 2);
        assertThat(validator.files)
                .singleElement()
                .satisfies(file -> {
                    assertThat(file.manualReviewStatementIndexes()).containsExactlyInAnyOrder(1, 2);
                    assertThat(file.statements().get(4)).contains("CALL recreate_demo()");
                });
    }

    @Test
    void reportsSuspiciousLengthModifyWhenCheckOnlyComparesTargetLengthWithoutTypeGuard() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE modify_details()
                BEGIN
                    IF NOT EXISTS(
                        SELECT CHARACTER_MAXIMUM_LENGTH
                        FROM information_schema.COLUMNS
                        WHERE table_schema = database()
                          AND table_name = 'ns_payment_order_log'
                          AND column_name = 'details'
                          AND CHARACTER_MAXIMUM_LENGTH = 1000
                    ) THEN
                        alter table `ns_payment_order_log` MODIFY COLUMN `details` varchar(1000) DEFAULT NULL COMMENT '关于行为的描述';
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason())
                        .contains("可疑字段长度修改")
                        .contains("varchar(1000)")
                        .contains("DATA_TYPE/column_type")
                        .contains("CHARACTER_MAXIMUM_LENGTH 小于目标长度"));
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("CREATE PROCEDURE modify_details()")
                .contains("CHARACTER_MAXIMUM_LENGTH = 1000")
                .doesNotContain("CREATE OR REPLACE PROCEDURE modify_details() AS");
    }

    @Test
    void keepsLengthExtensionWhenTypeAndLessThanGuardArePresent() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE modify_details()
                BEGIN
                    IF EXISTS(
                        SELECT 1
                        FROM information_schema.COLUMNS
                        WHERE table_schema = database()
                          AND table_name = 'ns_payment_order_log'
                          AND column_name = 'details'
                          AND LOWER(DATA_TYPE) IN ('char', 'varchar')
                          AND CHARACTER_MAXIMUM_LENGTH < 1000
                    ) THEN
                        alter table `ns_payment_order_log` MODIFY COLUMN `details` varchar(1000) DEFAULT NULL COMMENT '关于行为的描述';
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("CREATE OR REPLACE PROCEDURE modify_details() AS")
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID);")
                .contains("LOWER(DATA_TYPE) IN ('char', 'varchar')")
                .contains("CHAR_LENGTH < 1000")
                .contains("EXECUTE IMMEDIATE 'alter table `ns_payment_order_log` MODIFY `details` VARCHAR(1000 CHAR) NULL DEFAULT NULL'");
    }

    @Test
    void convertsMysqlProcedureParametersLabelsDeclarationsAndTemporaryDdl() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc(IN `input_json` JSON, out `row_count` int)
                label_exit:BEGIN
                    DECLARE v_index INT DEFAULT 0;
                    DECLARE v_code, v_name varchar(64);
                    IF input_json IS NULL THEN
                        LEAVE label_exit;
                    END IF;
                    DROP TEMPORARY TABLE IF EXISTS tmp_demo_a,tmp_demo_b;
                    CREATE TEMPORARY TABLE IF NOT EXISTS tmp_demo_a SELECT 1 AS id;
                    ALTER TABLE tmp_demo_a ADD COLUMN extra_name varchar(20);
                    CREATE TEMPORARY TABLE IF NOT EXISTS tmp_demo_b SELECT * FROM tmp_demo_a;
                    CREATE INDEX tmp_demo_idx ON tmp_demo_a(id);
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS tmp_demo_a "
                        + "(id BIGINT, extra_name VARCHAR(200)) ON COMMIT PRESERVE ROWS;")
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS tmp_demo_b "
                        + "(id BIGINT, extra_name VARCHAR(200)) ON COMMIT PRESERVE ROWS;")
                .contains("CREATE OR REPLACE PROCEDURE demo_proc(input_json IN JSON, row_count OUT int) AS")
                .doesNotContain("`input_json`")
                .doesNotContain("`row_count`")
                .contains("""
                            v_index INT := 0;
                            v_code varchar(64);
                            v_name varchar(64);
                        BEGIN
                        """)
                .contains("RETURN;")
                .contains("DELETE FROM tmp_demo_a;")
                .contains("DELETE FROM tmp_demo_b;")
                .contains("INSERT INTO tmp_demo_a (id) SELECT 1 AS id;")
                .contains("INSERT INTO tmp_demo_b (id, extra_name) SELECT id, extra_name FROM tmp_demo_a;")
                .doesNotContain("NULL;")
                .doesNotContain("temporary table index DDL")
                .doesNotContain("tmp_demo_idx")
                .doesNotContain("DROP TABLE IF EXISTS tmp_demo_a;")
                .doesNotContain("DROP TABLE IF EXISTS tmp_demo_b;")
                .doesNotContain("label_exit:BEGIN")
                .doesNotContain("LEAVE label_exit")
                .doesNotContain("CREATE TEMPORARY TABLE")
                .doesNotContain("DM_ADAPTER_GTT_DDL_BASE64")
                .doesNotContain("ADD COLUMN extra_name")
                .doesNotContain("EXECUTE IMMEDIATE 'DROP TABLE IF EXISTS tmp_demo_a'")
                .doesNotContain("EXECUTE IMMEDIATE 'CREATE TABLE tmp_demo_a");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_TEMP_TABLE_COMPILE_PLACEHOLDER_RULE));
    }

    @Test
    void convertsExplicitNonTmpProcedureTemporaryTablesToDmLocalTables() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE calculate_formula(IN targetId BIGINT)
                BEGIN
                    DROP TABLE IF EXISTS temp_target, spilt_target;
                    CREATE TEMPORARY TABLE IF NOT EXISTS temp_target (
                        id BIGINT(0) NOT NULL AUTO_INCREMENT,
                        targetId BIGINT,
                        PRIMARY KEY (`id`) USING BTREE
                    );
                    CREATE TEMPORARY TABLE IF NOT EXISTS spilt_target (
                        id BIGINT(0) NOT NULL AUTO_INCREMENT,
                        targetId VARCHAR(10),
                        PRIMARY KEY (`id`) USING BTREE
                    );
                    INSERT INTO temp_target(targetId) VALUES (targetId);
                    INSERT INTO spilt_target(targetId)
                    SELECT targetId FROM temp_target;
                    TRUNCATE TABLE spilt_target;
                    DROP TABLE temp_target;
                    DROP TABLE spilt_target;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS temp_target")
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS spilt_target")
                .contains("ON COMMIT PRESERVE ROWS")
                .contains("CREATE OR REPLACE TRIGGER DM_ADAPTER_GTT_AI_temp_target_")
                .contains("CREATE OR REPLACE TRIGGER DM_ADAPTER_GTT_AI_spilt_target_")
                .contains("WHEN (NEW.id IS NULL)")
                .contains("SELECT COALESCE(MAX(id), 0) + 1 INTO dm_adapter_next_id")
                .contains(":NEW.id := dm_adapter_next_id")
                .doesNotContain("IDENTITY")
                .doesNotContain("PRIMARY KEY")
                .contains("INSERT INTO temp_target(targetId) VALUES (targetId)")
                .contains("INSERT INTO spilt_target(targetId)")
                .contains("SELECT targetId FROM temp_target")
                .contains("DELETE FROM spilt_target")
                .contains("NULL /* DM_ADAPTER: local temporary tables start empty and are released ")
                .contains("DELETE FROM temp_target")
                .doesNotContain("CREATE TEMPORARY TABLE")
                .doesNotContain("EXECUTE IMMEDIATE 'CREATE TABLE")
                .doesNotContain("CAST(targetId AS VARCHAR")
                .doesNotContain("#temp_target");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_LOCAL_TEMPORARY_TABLE_TO_DM_RULE));
    }

    @Test
    void addsAsForProcedureLocalTemporaryTableCreatedFromSelect() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE initialize_config(IN business_type INT)
                BEGIN
                    CREATE TEMPORARY TABLE temp_config
                    SELECT e.id AS enterprise_id, business_type AS business_type
                    FROM ns_enterprise e;
                    INSERT INTO ns_config(enterprise_id, business_type)
                    SELECT enterprise_id, business_type FROM temp_config;
                    DROP TABLE temp_config;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS temp_config")
                .contains("DELETE FROM temp_config")
                .contains("INSERT INTO temp_config (enterprise_id, business_type) SELECT")
                .contains("FROM ns_enterprise e")
                .doesNotContain("#temp_config")
                .doesNotContain("CREATE TABLE temp_config\n                    SELECT");
    }

    @Test
    void unwrapsParenthesizedProcedureLocalTemporaryTableCreatedFromSelect() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE initialize_daily_sum()
                BEGIN
                    CREATE TEMPORARY TABLE daily_sum_bak AS (
                        SELECT precinct_id, SUM(paid_amount) AS paid_amount
                        FROM charge_paid
                        GROUP BY precinct_id
                    );
                    INSERT INTO daily_sum(precinct_id, paid_amount)
                    SELECT precinct_id, paid_amount FROM daily_sum_bak;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS daily_sum_bak")
                .contains("DELETE FROM daily_sum_bak")
                .contains("INSERT INTO daily_sum_bak (precinct_id, paid_amount) SELECT")
                .contains("FROM charge_paid")
                .doesNotContain("CREATE TABLE daily_sum_bak AS (")
                .doesNotContain("EXECUTE IMMEDIATE 'CREATE TABLE daily_sum_bak");
    }

    @Test
    void usesSessionScopedGlobalTemporaryTableForCrossProcedureReferences() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE populate_shared_temp()
                BEGIN
                    CREATE TEMPORARY TABLE temp_shared (
                        id BIGINT NOT NULL AUTO_INCREMENT,
                        value_code VARCHAR(20),
                        PRIMARY KEY (id)
                    );
                    INSERT INTO temp_shared(value_code) VALUES ('A');
                END$$
                CREATE PROCEDURE consume_shared_temp(OUT row_count INT)
                BEGIN
                    SELECT COUNT(*) INTO row_count FROM temp_shared;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS temp_shared")
                .contains("ON COMMIT PRESERVE ROWS")
                .contains("CREATE OR REPLACE TRIGGER DM_ADAPTER_GTT_AI_temp_shared_")
                .contains("WHEN (NEW.id IS NULL)")
                .contains("DELETE FROM temp_shared")
                .contains("FROM temp_shared")
                .doesNotContain("#temp_shared")
                .doesNotContain("CREATE TEMPORARY TABLE temp_shared")
                .doesNotContain("IDENTITY")
                .doesNotContain("DM_ADAPTER_GTT_DDL_BASE64");
    }

    @Test
    void opensCursorDynamicallyAfterItsLocalTemporaryTableHasBeenCreated() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE initialize_enterprises()
                BEGIN
                    DECLARE enterprise_id BIGINT;
                    DECLARE finished INT DEFAULT 0;
                    DECLARE ENTERPRISE CURSOR FOR
                        SELECT enterprise_id FROM temp_enterprise_ids;
                    DECLARE CONTINUE HANDLER FOR NOT FOUND SET finished = 1;

                    CREATE TEMPORARY TABLE IF NOT EXISTS temp_enterprise_ids (
                        enterprise_id BIGINT(20)
                    );
                    INSERT INTO temp_enterprise_ids(enterprise_id) VALUES (1);
                    OPEN ENTERPRISE;
                    enterprise_loop: LOOP
                        FETCH ENTERPRISE INTO enterprise_id;
                        IF finished = 1 THEN
                            LEAVE enterprise_loop;
                        END IF;
                    END LOOP;
                    CLOSE ENTERPRISE;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("ENTERPRISE CURSOR;")
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS temp_enterprise_ids")
                .contains("ON COMMIT PRESERVE ROWS")
                .contains("OPEN ENTERPRISE FOR SELECT enterprise_id FROM temp_enterprise_ids;")
                .doesNotContain("ENTERPRISE CURSOR FOR")
                .doesNotContain("OPEN ENTERPRISE;")
                .doesNotContain("#temp_enterprise_ids")
                .doesNotContain("DM_ADAPTER_GTT_DDL_BASE64")
                .containsOnlyOnce("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS temp_enterprise_ids");
    }

    @Test
    void removesInlineCommentsFromMysqlProcedureParameterListBeforeReorderingModes() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE add_dictionary_item(
                    IN class_code VARCHAR(100),
                    IN item_name VARCHAR(100), -- 名称，必填
                    IN item_value VARCHAR(100), /* 值（必填） */
                    IN item_code VARCHAR(100),  -- 编码，非必填
                    IN order_index INT
                )
                BEGIN
                    SELECT item_value;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("add_dictionary_item(class_code IN VARCHAR(100), item_name IN VARCHAR(100),")
                .contains("item_value IN VARCHAR(100), item_code IN VARCHAR(100), order_index IN INT)")
                .doesNotContain("名称，必填")
                .doesNotContain("值（必填）")
                .doesNotContain("编码，非必填");
        assertThat(converted.report().files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_ROUTINE_PARAMETER_COMMENT_REMOVAL_RULE));
    }

    @Test
    void treatsProcedureDropWithoutTemporaryKeywordAsLocalTempInitializationNoop() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE social_detail()
                BEGIN
                    DROP TABLE IF EXISTS salaywell_social_temp;
                    -- 创建中间表
                    CREATE TEMPORARY TABLE salayWell_social_Temp (
                        systemUserId BIGINT,
                        money DECIMAL(18, 4)
                    );
                    INSERT INTO salayWell_social_Temp(systemUserId, money) VALUES (1, 2);
                    SELECT systemUserId, money FROM salayWell_social_Temp;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("NULL /* DM_ADAPTER: local temporary tables start empty and are released ")
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS salayWell_social_Temp")
                .contains("ON COMMIT PRESERVE ROWS")
                .contains("DELETE FROM salayWell_social_Temp")
                .contains("INSERT INTO salayWell_social_Temp(systemUserId, money)")
                .contains("FROM salayWell_social_Temp")
                .doesNotContain("DROP TABLE IF EXISTS salayWell_social_Temp")
                .doesNotContain("DM_ADAPTER_GTT_DDL_BASE64");
        assertThat(converted.sql().indexOf("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS salayWell_social_Temp"))
                .isLessThan(converted.sql().indexOf("CREATE OR REPLACE PROCEDURE social_detail"));
        assertThat(converted.sql().indexOf("-- 创建中间表"))
                .isLessThan(converted.sql().indexOf("INSERT INTO salayWell_social_Temp"));
    }

    @Test
    void convertsVariadicProcedureConcatToSequentialBinaryCalls() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE build_dynamic_sql(IN endDate DATE, IN userIds VARCHAR(8000))
                BEGIN
                    DECLARE dm_sql VARCHAR(4000);
                    SET dm_sql = CONCAT('prefix-', endDate, '-users-', userIds, '-suffix');
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("dm_sql := 'prefix-';")
                .contains("dm_sql := CONCAT(dm_sql, endDate);")
                .contains("dm_sql := CONCAT(dm_sql, '-users-');")
                .contains("dm_sql := CONCAT(dm_sql, userIds);")
                .contains("dm_sql := CONCAT(dm_sql, '-suffix');");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_VARIADIC_CONCAT_TO_DM_RULE));
    }

    @Test
    void preservesPriorTargetValueWhenVariadicConcatReferencesItAfterPrefix() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE build_dynamic_sql()
                BEGIN
                    DECLARE dm_sql VARCHAR(4000);
                    SET dm_sql = 'dynamic-columns';
                    SET dm_sql = CONCAT('SELECT ', dm_sql, ' FROM demo');
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("dm_sql := CONCAT(dm_sql, ' FROM demo');")
                .contains("dm_sql := CONCAT('SELECT ', dm_sql);")
                .doesNotContain("dm_sql := 'SELECT ';\n")
                .doesNotContain("dm_sql := CONCAT(dm_sql, dm_sql);");
        assertThat(converted.sql().indexOf("dm_sql := CONCAT(dm_sql, ' FROM demo');"))
                .isLessThan(converted.sql().indexOf("dm_sql := CONCAT('SELECT ', dm_sql);"));
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_VARIADIC_CONCAT_TO_DM_RULE));
    }

    @Test
    void countsSimpleProcedureExistsDirectlyAndKeepsComplexExistsWrapped() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE build_report(IN enterpriseId BIGINT)
                BEGIN
                    DECLARE dm_sql VARCHAR(4000);
                    IF NOT EXISTS (
                        SELECT 1
                        FROM ns_setting_of_reporting_items
                        WHERE deleteFlag = 0 AND enterpriseId = enterpriseId
                    ) THEN
                        RETURN;
                    END IF;
                    IF EXISTS (
                        SELECT 1
                        FROM ns_setting_of_reporting_items
                        GROUP BY enterpriseId
                        HAVING COUNT(*) > 1
                    ) THEN
                        SET dm_sql = CONCAT('SELECT ', dm_sql, ' FROM ns_reporting_management_item');
                    END IF;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT COUNT(*) INTO dm_adapter_exists FROM ns_setting_of_reporting_items "
                        + "WHERE deleteFlag = 0 AND enterpriseId = enterpriseId;")
                .doesNotContain("SELECT COUNT(*) INTO dm_adapter_exists FROM ns_setting_of_reporting_items\n")
                .contains("SELECT COUNT(*) INTO dm_adapter_exists_2 FROM (\n"
                        + "SELECT 1\n"
                        + "        FROM ns_setting_of_reporting_items\n"
                        + "        GROUP BY enterpriseId\n"
                        + "        HAVING COUNT(*) > 1\n"
                        + ") dm_adapter_exists_check;")
                .contains("dm_sql := CONCAT(dm_sql, ' FROM ns_reporting_management_item');")
                .contains("dm_sql := CONCAT('SELECT ', dm_sql);");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.MYSQL_PROCEDURE_IF_EXISTS_TO_COUNT_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_VARIADIC_CONCAT_TO_DM_RULE
                        ));
    }

    @Test
    void convertsAggregateCountHavingExistsWithoutNestedDamengAggregate() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sync_budget_data()
                BEGIN
                    IF NOT EXISTS (
                        SELECT COUNT(*) FROM ns_budget_main_data HAVING COUNT(*) > 1
                    ) THEN
                        INSERT INTO ns_budget_main_data(id) VALUES (1);
                    END IF;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT CASE WHEN COUNT(*) > 1 THEN 1 ELSE 0 END INTO dm_adapter_exists "
                        + "FROM ns_budget_main_data;")
                .contains("IF dm_adapter_exists = 0 THEN")
                .doesNotContain("FROM (\nSELECT COUNT(*)")
                .doesNotContain("dm_adapter_exists_check");
    }

    @Test
    void removesPositiveMysqlLimitFromProcedureExistsBeforeCounting() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE init_settlement_company_relate()
                BEGIN
                    IF EXISTS (SELECT 1 FROM ns_contract_tob_settlement LIMIT 1) THEN
                        IF NOT EXISTS (SELECT 1 FROM ns_settlement_company_relate LIMIT 1) THEN
                            INSERT INTO ns_settlement_company_relate(id) VALUES (1);
                        END IF;
                    END IF;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT COUNT(*) INTO dm_adapter_exists FROM ns_contract_tob_settlement;")
                .contains("SELECT COUNT(*) INTO dm_adapter_exists_2 FROM ns_settlement_company_relate;")
                .contains("IF dm_adapter_exists > 0 THEN")
                .contains("IF dm_adapter_exists_2 = 0 THEN")
                .doesNotContain("LIMIT 1")
                .doesNotContain("dm_adapter_exists_check");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_IF_EXISTS_TO_COUNT_RULE));
    }

    @Test
    void preservesProcedureConcatLineBreaksWithoutMultilineStringLiterals() throws Exception {
        String source = """
                DELIMITER $$
                CREATE PROCEDURE build_dynamic_sql(IN endDate DATE, IN userIds VARCHAR(8000))
                BEGIN
                    DECLARE dm_sql VARCHAR(4000);
                    SET dm_sql = CONCAT('prefix-
                line-', endDate, '-users-', userIds);
                END$$
                DELIMITER ;
                """.replace("\n", "\r\n");

        ConvertedScript converted = migrateSingleScript(source);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("dm_sql := 'prefix-';")
                .contains("dm_sql := CONCAT(dm_sql, CHR(13));")
                .contains("dm_sql := CONCAT(dm_sql, CHR(10));")
                .contains("dm_sql := CONCAT(dm_sql, 'line-');")
                .contains("CHR(13)")
                .contains("CHR(10)")
                .doesNotContain("'prefix-\r\nline-'");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_VARIADIC_CONCAT_TO_DM_RULE));
    }

    @Test
    void dynamicallyExecutesPermanentTableDmlAfterTruncateWithLocalTemporarySource() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE daily_result(id BIGINT, amount DECIMAL(18, 2));
                DELIMITER $$
                CREATE PROCEDURE rebuild_daily_result()
                BEGIN
                    CREATE TEMPORARY TABLE daily_result_bak AS
                    SELECT id, amount FROM source_result;
                    TRUNCATE TABLE daily_result;
                    INSERT INTO daily_result(id, amount)
                    SELECT id, amount FROM daily_result_bak;
                    DROP TABLE daily_result_bak;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewItems()).isEmpty();
        assertThat(converted.sql())
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS daily_result_bak")
                .contains("ON COMMIT PRESERVE ROWS")
                .contains("DELETE FROM daily_result_bak")
                .contains("INSERT INTO daily_result_bak (id, amount) SELECT id, amount FROM source_result")
                .contains("EXECUTE IMMEDIATE 'TRUNCATE TABLE daily_result'")
                .contains("EXECUTE IMMEDIATE ('INSERT INTO daily_result(id, amount)")
                .contains("' || CHR(10) || '    SELECT id, amount FROM daily_result_bak'")
                .doesNotContain("#daily_result_bak");
    }

    @Test
    void keepsExplainedNoopWhenOmittedTemporaryIndexWouldEmptyNestedBlock() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc(IN create_index int)
                BEGIN
                    CREATE TEMPORARY TABLE IF NOT EXISTS tmp_demo (id bigint);
                    IF create_index = 1 THEN
                        ALTER TABLE tmp_demo ADD INDEX idx_demo_id (id);
                    END IF;
                    SELECT COUNT(*) FROM tmp_demo;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("IF create_index = 1 THEN")
                .contains("NULL /* DM_ADAPTER: omitted MySQL temporary table index DDL */;")
                .contains("END IF;")
                .doesNotContain("ADD INDEX idx_demo_id");
    }

    @Test
    void qualifiesProcedureGroupByColumnsWhenJoinMakesNamesAmbiguous() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc()
                BEGIN
                    INSERT INTO tmp_enterprise_orgid_insert
                    SELECT DISTINCT x2.enterprise_id, x2.organization_id
                    FROM tmp_enterprise_orgid_2 x2
                    LEFT JOIN ns_core_resourcefield b
                      ON b.ENTERPRISE_ID = x2.enterprise_id
                     AND b.ORGANIZATION_ID = x2.organization_id
                    WHERE b.id IS NULL
                    GROUP BY ENTERPRISE_ID,ORGANIZATION_ID;

                    SELECT enterprise_id, organization_id
                    FROM tmp_enterprise_orgid
                    GROUP BY enterprise_id, organization_id;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(converted)
                .contains("INSERT INTO tmp_enterprise_orgid_insert (enterprise_id, organization_id)")
                .contains("GROUP BY x2.ENTERPRISE_ID,x2.ORGANIZATION_ID;")
                .contains("GROUP BY enterprise_id, organization_id;");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_GROUP_BY_ALIAS_RULE));
    }

    @Test
    void qualifiesNestedProcedureCtasGroupByColumnsWhenJoinMakesNamesAmbiguous() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE demo_proc()
                BEGIN
                    CREATE TEMPORARY TABLE tmp_area AS (
                        SELECT a.DataSource, a.PrecinctName, SUM(a.ChargeArea) ChargeArea
                        FROM (
                            SELECT f.DataSource, f.PrecinctName, f.HouseName, MAX(f.ChargeArea) ChargeArea
                            FROM dw_charge f
                            LEFT JOIN dim_limit d ON d.PrecinctName = f.PrecinctName
                            GROUP BY PrecinctName, HouseName
                        ) a
                        LEFT JOIN dim_area area ON area.PrecinctName = a.PrecinctName
                        GROUP BY DataSource, PrecinctName
                    );
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("GROUP BY f.PrecinctName, f.HouseName")
                .contains("GROUP BY a.DataSource, a.PrecinctName");
    }

    @Test
    void addsSysTimeToProcedureAuditInsertSelectWhenMissing() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc()
                BEGIN
                    INSERT INTO `ns_core_resourcefield` (`ID`,`NAME`,`SY_CREATETIME`)
                    SELECT x.id, x.name, now()
                    FROM tmp_form_field_insert x;

                    INSERT INTO ns_core_resourcetable (ID, NAME, SY_CREATETIME)
                    SELECT x.id, x.name, now()
                    FROM tmp_resource_table x;

                    INSERT INTO sample_already_done (ID, SY_CREATETIME, sys_time)
                    SELECT x.id, now(), now()
                    FROM tmp_done x;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(converted)
                .contains("INSERT INTO `ns_core_resourcefield` (`ID`,`NAME`,`SY_CREATETIME`,`sys_time`)")
                .contains(", now() FROM tmp_form_field_insert")
                .contains("INSERT INTO ns_core_resourcetable (ID, NAME, SY_CREATETIME)\n    SELECT x.id, x.name, now()")
                .contains("INSERT INTO sample_already_done (ID, SY_CREATETIME, sys_time)");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_MISSING_SYS_TIME_RULE));
    }

    @Test
    void convertsMysqlProcedureUserVariablesToLocalVariables() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc(IN input_json JSON)
                BEGIN
                    SET @has_menu_ver = (
                        SELECT COUNT(1)
                        FROM information_schema.COLUMNS
                        WHERE table_schema = database()
                          AND table_name = 'ns_menu_version'
                    );
                    SET @new_form_data = '{"name":"demo"}';
                    SELECT ROLEID INTO @roleId FROM ns_core_role ORDER BY id ASC LIMIT 1;
                    IF @has_menu_ver > 0 AND @roleId IS NOT NULL THEN
                        INSERT INTO ns_core_form(form_content, role_id) VALUES(@new_form_data, @roleId);
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE demo_proc(input_json IN JSON) AS")
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID);")
                .contains("dm_has_menu_ver BIGINT;")
                .contains("dm_new_form_data VARCHAR(4000);")
                .contains("dm_roleId VARCHAR(4000);")
                .contains("dm_has_menu_ver := (")
                .contains("dm_new_form_data := '{\"name\":\"demo\"}';")
                .contains("SELECT ROLEID INTO dm_roleId FROM ns_core_role ORDER BY id ASC LIMIT 1;")
                .contains("IF dm_has_menu_ver > 0 AND dm_roleId IS NOT NULL THEN")
                .contains("VALUES(dm_new_form_data, dm_roleId)")
                .doesNotContain("@has_menu_ver")
                .doesNotContain("@new_form_data")
                .doesNotContain("@roleId");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.MYSQL_PROCEDURE_USER_VARIABLE_TO_LOCAL_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_LOCAL_SET_TO_ASSIGNMENT_RULE
                        ));
    }

    @Test
    void convertsUserVariablesInLabeledMysqlProcedureBody() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                CREATE TABLE ns_report_template (
                    templateBuinessType VARCHAR(100),
                    sort BIGINT,
                    useSelfDesign BIGINT,
                    reportName VARCHAR(100)
                );
                CREATE PROCEDURE `addAll_ns_report_management_20240314`(
                    IN reportName VARCHAR(9999),
                    IN treeCode VARCHAR(9999)
                )
                tag_leave_ns_report_management:
                BEGIN
                    SELECT templateBuinessType INTO @templateBuinessType
                    FROM ns_report_template WHERE id = treeCode;
                    SELECT sort INTO @sort
                    FROM ns_report_template ORDER BY sort DESC LIMIT 1;
                    SET @useSelfDesign = 0;
                    IF reportName <> '' THEN
                        SET @useSelfDesign = 1;
                    END IF;
                    IF EXISTS (SELECT 1 FROM ns_report_management WHERE reportName = reportName) THEN
                        LEAVE tag_leave_ns_report_management;
                    END IF;
                    INSERT INTO ns_report_template(templateBuinessType, sort, useSelfDesign)
                    VALUES (@templateBuinessType, @sort, @useSelfDesign);
                END;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-datacenter",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE addAll_ns_report_management_20240314")
                .contains("dm_templateBuinessType VARCHAR(4000);")
                .contains("dm_sort VARCHAR(4000);")
                .contains("dm_useSelfDesign BIGINT;")
                .contains("SELECT `templateBuinessType` INTO dm_templateBuinessType")
                .contains("VALUES (dm_templateBuinessType, dm_sort, dm_useSelfDesign)")
                .doesNotContain("@templateBuinessType")
                .doesNotContain("@sort")
                .doesNotContain("@useSelfDesign")
                .doesNotContain("tag_leave_ns_report_management:");
    }

    @Test
    void treatsMysqlProcedureUserVariableNamesAsCaseInsensitive() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                CREATE TABLE ns_core_dictionary (
                    ENTERPRISE_ID BIGINT,
                    ORGANIZATION_ID BIGINT
                );
                CREATE PROCEDURE initQualityDictionaryData()
                BEGIN
                    SET @enterpriseId = 0;
                    SET @organizationId = 0;
                    INSERT INTO ns_core_dictionary(ENTERPRISE_ID, ORGANIZATION_ID)
                    VALUES (@enterpriseID, @organizationID);
                END;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-quality",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("dm_enterpriseId BIGINT;")
                .contains("dm_organizationId BIGINT;")
                .contains("dm_enterpriseId := 0;")
                .contains("dm_organizationId := 0;")
                .contains("VALUES (dm_enterpriseId, dm_organizationId)")
                .doesNotContain("dm_enterpriseID_2")
                .doesNotContain("dm_organizationID_2")
                .doesNotContain("@enterprise")
                .doesNotContain("@organization");
    }

    @Test
    void keepsUnassignedProcedureSessionVariablesForManualReview() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                CREATE TABLE ns_dorm_param_type (
                    enterpriseID BIGINT,
                    organizationID BIGINT,
                    paramTypeID BIGINT
                );
                CREATE PROCEDURE updateDormCheckData()
                BEGIN
                    INSERT INTO ns_dorm_param_type(enterpriseID, organizationID, paramTypeID)
                    VALUES (@enterpriseID, @organizationID, 1);
                END;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-dorm",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        String executable = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).contains("MySQL user variables"));
        assertThat(executable)
                .contains("VALUES (@enterpriseID, @organizationID, 1)")
                .doesNotContain("dm_enterpriseID")
                .doesNotContain("dm_organizationID");
    }

    @Test
    void convertsNonAsciiMysqlProcedureUserVariablesToStableAsciiLocals() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc()
                BEGIN
                    SELECT MAX(`order`) + 1 FROM demo_attribute into @排序id;
                    INSERT INTO demo_attribute(id, display_order) VALUES('demo', @排序id);
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-portrait",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("dm_u6392_u5e8f_id BIGINT;")
                .contains("SELECT MAX(`order`) + 1 INTO dm_u6392_u5e8f_id FROM demo_attribute;")
                .contains("VALUES('demo', dm_u6392_u5e8f_id)")
                .doesNotContain("@排序id")
                .doesNotContain("dm_排序id")
                .doesNotContain("\"into\"");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_TRAILING_SELECT_INTO_TO_DM_RULE));
    }

    @Test
    void convertsMysqlOnUpdateTimestampInsideProcedureDdl() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc()
                BEGIN
                    ALTER TABLE demo_attribute
                        ADD COLUMN update_time datetime DEFAULT CURRENT_TIMESTAMP
                        ON UPDATE CURRENT_TIMESTAMP;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-portrait",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .containsIgnoringCase("ON UPDATE NOW()")
                .doesNotContainIgnoringCase("ON UPDATE CURRENT_TIMESTAMP");
    }

    @Test
    void usesClobForDynamicDmlAccumulatorUserVariablesInsideProcedure() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_insert_demo(IN input_json JSON)
                BEGIN
                    SET @v_insert_sql = 'INSERT INTO tmp_demo(id, name) VALUES';
                    SET @v_insert_sql = CONCAT(@v_insert_sql, '(''1'', ''demo'')');
                    PREPARE stmt FROM @v_insert_sql;
                    EXECUTE stmt;
                    DEALLOCATE PREPARE stmt;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("dm_v_insert_sql CLOB;")
                .contains("dm_v_insert_sql := 'INSERT INTO tmp_demo(id, name) VALUES';")
                .contains("dm_v_insert_sql := CONCAT(dm_v_insert_sql, '(''1'', ''demo'')');")
                .contains("EXECUTE IMMEDIATE dm_v_insert_sql;")
                .doesNotContain("@v_insert_sql")
                .doesNotContain("PREPARE stmt");
    }

    @Test
    void convertsExactMysqlCursorNotFoundHandlerLoopToDamengLoop() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE add_hrParameter(IN p_key varchar(9999))
                BEGIN
                    DECLARE etrId BIGINT (20);
                    DECLARE STOP INT DEFAULT 0;
                    DECLARE ENTERPRISE CURSOR FOR SELECT DISTINCT ENTERPRISE_ID FROM `sample-system`.`ns_system_organization`;
                    DECLARE CONTINUE HANDLER FOR SQLSTATE '02000'SET STOP=1;
                    OPEN ENTERPRISE;
                    -- initialize the first cursor row
                    FETCH ENTERPRISE INTO etrId;
                    /* continue until the cursor is exhausted */
                    WHILE STOP<> 1 DO
                        SELECT count(1) INTO @count FROM ns_hr_parameter_setting WHERE paramKey = p_key;
                        IF @count < 1 THEN
                            INSERT INTO ns_hr_parameter_setting(enterpriseId, paramKey) VALUES (etrId, p_key);
                        END IF;
                        FETCH ENTERPRISE INTO etrId;
                    END WHILE;
                    CLOSE ENTERPRISE;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-hr",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("etrId BIGINT;")
                .contains("ENTERPRISE CURSOR FOR SELECT DISTINCT ENTERPRISE_ID FROM `sample-system`.`ns_system_organization`;")
                .contains("""
                            OPEN ENTERPRISE;
                            LOOP
                                FETCH ENTERPRISE INTO etrId;
                                EXIT WHEN ENTERPRISE%NOTFOUND;
                        """)
                .contains("SELECT count(1) INTO dm_count FROM ns_hr_parameter_setting WHERE paramKey = p_key;")
                .contains("IF dm_count < 1 THEN")
                .contains("END LOOP;")
                .contains("CLOSE ENTERPRISE;")
                .doesNotContain("DECLARE CONTINUE HANDLER")
                .doesNotContain("WHILE STOP")
                .doesNotContain("STOP INT")
                .doesNotContain("@count");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_CURSOR_HANDLER_TO_LOOP_RULE));
    }

    @Test
    void convertsNullSentinelCursorLoopAndPreservesOptionalSelectIntoSemantics() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE init_enums()
                BEGIN
                    DECLARE siteId BIGINT;
                    DECLARE enumId BIGINT;
                    DECLARE site_cursor CURSOR FOR SELECT id FROM ns_site WHERE deleted = 0;
                    DECLARE CONTINUE HANDLER FOR NOT FOUND SET siteId = NULL;
                    OPEN site_cursor;
                    -- initialize the cursor
                    FETCH site_cursor INTO siteId;
                    -- iterate through every site
                    main_loop: LOOP
                        IF siteId IS NULL THEN
                            LEAVE main_loop;
                        END IF;
                        SET enumId = NULL;
                        SELECT id INTO enumId
                        FROM ns_enums
                        WHERE site_id = siteId AND enum_code = 'companyType'
                        LIMIT 1;
                        IF enumId IS NOT NULL THEN
                            INSERT INTO ns_enum_log(enum_id) VALUES (enumId);
                        END IF;
                        FETCH site_cursor INTO siteId;
                    END LOOP main_loop;
                    CLOSE site_cursor;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-association",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("site_cursor CURSOR FOR SELECT id FROM ns_site WHERE deleted = 0;")
                .contains("FETCH site_cursor INTO siteId;")
                .contains("EXIT WHEN site_cursor%NOTFOUND;")
                .contains("enumId := (SELECT id FROM ns_enums")
                .contains("WHERE site_id = siteId AND enum_code = 'companyType'")
                .contains("LIMIT 1);")
                .doesNotContain("DECLARE CONTINUE HANDLER")
                .doesNotContain("main_loop")
                .doesNotContain("IF siteId IS NULL")
                .doesNotContain("SELECT id INTO enumId");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.MYSQL_PROCEDURE_CURSOR_HANDLER_TO_LOOP_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_LOCAL_SET_TO_ASSIGNMENT_RULE
                        ));
    }

    @Test
    void keepsNullSentinelHandlerWhenOptionalSelectIntoIsNotNullInitialized() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE unsafe_null_sentinel()
                BEGIN
                    DECLARE siteId BIGINT;
                    DECLARE enumId BIGINT;
                    DECLARE site_cursor CURSOR FOR SELECT id FROM ns_site;
                    DECLARE CONTINUE HANDLER FOR NOT FOUND SET siteId = NULL;
                    OPEN site_cursor;
                    FETCH site_cursor INTO siteId;
                    main_loop: LOOP
                        IF siteId IS NULL THEN
                            LEAVE main_loop;
                        END IF;
                        SELECT id INTO enumId FROM ns_enums WHERE site_id = siteId LIMIT 1;
                        FETCH site_cursor INTO siteId;
                    END LOOP main_loop;
                    CLOSE site_cursor;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-association",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason()).contains("HANDLER"));
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("DECLARE CONTINUE HANDLER FOR NOT FOUND SET siteId = NULL")
                .doesNotContain("site_cursor%NOTFOUND");
    }

    @Test
    void movesMysqlProcedureDeclarationsAfterLeadingComments() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE initializeInspectItemNum()
                BEGIN
                    -- keep comment before declarations
                    DECLARE itemId3 bigint;
                    DECLARE STOP3 INT DEFAULT 0;
                    DECLARE ITEM3 CURSOR FOR SELECT id FROM ns_equip_inspect_item;
                    DECLARE CONTINUE HANDLER FOR NOT FOUND SET STOP3=1;
                    OPEN ITEM3;
                    FETCH ITEM3 INTO itemId3;
                    WHILE STOP3<> 1 DO
                        INSERT INTO ns_equip_inspect_item_num(itemId) VALUES(itemId3);
                        FETCH ITEM3 INTO itemId3;
                    END WHILE;
                    CLOSE ITEM3;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-equip",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("""
                        CREATE OR REPLACE PROCEDURE initializeInspectItemNum() AS
                            itemId3 bigint;
                            ITEM3 CURSOR FOR SELECT id FROM ns_equip_inspect_item;
                        BEGIN
                            -- keep comment before declarations
                        """)
                .contains("EXIT WHEN ITEM3%NOTFOUND;")
                .doesNotContain("BEGIN\n    -- keep comment before declarations\n    DECLARE")
                .doesNotContain("DECLARE CONTINUE HANDLER")
                .doesNotContain("STOP3");
    }

    @Test
    void convertsMysqlAlterChangeWithSameColumnNameInsideProcedureDdl() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE updatePrecinctColumns()
                BEGIN
                    IF EXISTS (
                        SELECT NULL FROM INFORMATION_SCHEMA.COLUMNS
                        WHERE table_name = 'ns_equip_inspect_template'
                          AND table_schema = 'sample-equip'
                          AND column_name = 'precinctID'
                    ) THEN
                        alter table ns_equip_inspect_template change precinctID precinctID text NOT NULL COMMENT '项目id集合';
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-equip",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE ns_equip_inspect_template MODIFY precinctID CLOB NOT NULL'")
                .doesNotContain(" change precinctID precinctID ")
                .doesNotContain(" COMMENT ");
    }

    @Test
    void renamesReservedObjectCursorInsideProcedure() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE insertVirtualRoom()
                BEGIN
                    DECLARE house_id1 BIGINT (32);
                    DECLARE STOP INT DEFAULT 0;
                    DECLARE object CURSOR FOR SELECT house_id FROM owner_house_precinct_info;
                    DECLARE CONTINUE HANDLER FOR SQLSTATE '02000'SET STOP=1;
                    OPEN object;
                    FETCH object INTO house_id1;
                    WHILE STOP = 0 DO
                        INSERT INTO ns_equip_room(precinctid) VALUES (house_id1);
                        FETCH object INTO house_id1;
                    END WHILE;
                    CLOSE object;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-equip",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("dm_object_cursor CURSOR FOR SELECT house_id FROM owner_house_precinct_info;")
                .contains("OPEN dm_object_cursor;")
                .contains("FETCH dm_object_cursor INTO house_id1;")
                .contains("EXIT WHEN dm_object_cursor%NOTFOUND;")
                .contains("CLOSE dm_object_cursor;")
                .doesNotContain(" object CURSOR")
                .doesNotContain("OPEN object")
                .doesNotContain("FETCH object")
                .doesNotContain("CLOSE object");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_RESERVED_CURSOR_RENAME_RULE));
    }

    @Test
    void keepsZeroFlagCursorHandlerWhenSelectIntoCanTriggerIt() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE unsafe_optional_lookup()
                BEGIN
                    DECLARE siteId BIGINT;
                    DECLARE enumId BIGINT;
                    DECLARE done INT DEFAULT 0;
                    DECLARE site_cursor CURSOR FOR SELECT id FROM ns_site;
                    DECLARE CONTINUE HANDLER FOR NOT FOUND SET done = 1;
                    OPEN site_cursor;
                    FETCH site_cursor INTO siteId;
                    WHILE done = 0 DO
                        SELECT id INTO enumId FROM ns_enums WHERE site_id = siteId LIMIT 1;
                        FETCH site_cursor INTO siteId;
                    END WHILE;
                    CLOSE site_cursor;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-association",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason())
                        .contains("原始 SQL 逻辑缺陷")
                        .contains("SELECT ... INTO")
                        .contains("提前结束 WHILE"));
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("DECLARE CONTINUE HANDLER FOR NOT FOUND SET done = 1")
                .contains("WHILE done = 0 DO")
                .doesNotContain("site_cursor%NOTFOUND");
    }

    @Test
    void convertsZeroFlagCursorHandlerWhenAggregateSelectIntoAlwaysReturnsOneRow() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE safe_count_lookup()
                BEGIN
                    DECLARE siteId BIGINT;
                    DECLARE enumCount BIGINT;
                    DECLARE done INT DEFAULT 0;
                    DECLARE site_cursor CURSOR FOR SELECT id FROM ns_site;
                    DECLARE CONTINUE HANDLER FOR NOT FOUND SET done = 1;
                    OPEN site_cursor;
                    FETCH site_cursor INTO siteId;
                    WHILE done = 0 DO
                        SELECT COUNT(*) INTO enumCount FROM ns_enums WHERE site_id = siteId;
                        FETCH site_cursor INTO siteId;
                    END WHILE;
                    CLOSE site_cursor;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-association",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("EXIT WHEN site_cursor%NOTFOUND;")
                .contains("SELECT COUNT(*) INTO enumCount")
                .doesNotContain("DECLARE CONTINUE HANDLER")
                .doesNotContain("WHILE done = 0");
    }

    @Test
    void doesNotMistakeInsertIntoAfterExistsQueryForSelectInto() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE initialize_component()
                BEGIN
                    DECLARE siteId BIGINT;
                    DECLARE done INT DEFAULT 0;
                    DECLARE site_cursor CURSOR FOR SELECT id FROM ns_site;
                    DECLARE CONTINUE HANDLER FOR NOT FOUND SET done = 1;
                    OPEN site_cursor;
                    FETCH site_cursor INTO siteId;
                    WHILE done = 0 DO
                        IF NOT EXISTS (
                            SELECT 1 FROM ns_component
                            WHERE site_id = siteId AND component_code = 'home'
                        ) THEN
                            INSERT INTO ns_component(site_id, component_code)
                            VALUES (siteId, 'home');
                        END IF;
                        FETCH site_cursor INTO siteId;
                    END WHILE;
                    CLOSE site_cursor;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-association",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("EXIT WHEN site_cursor%NOTFOUND;")
                .contains("INSERT INTO ns_component(site_id, component_code)")
                .doesNotContain("DECLARE CONTINUE HANDLER")
                .doesNotContain("WHILE done = 0");
    }

    @Test
    void classifiesUpsertAsOriginalKeyConflictWhenInsertOmitsEveryKnownUniqueKey() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("upsert.sql"), """
                CREATE TABLE `ns_base_settings` (
                    `id` BIGINT NOT NULL AUTO_INCREMENT,
                    `siteId` BIGINT NOT NULL,
                    `cfgGroup` VARCHAR(64) NOT NULL,
                    `cfgValue` VARCHAR(255),
                    PRIMARY KEY (`id`),
                    KEY `idx_site_group` (`siteId`, `cfgGroup`)
                );

                INSERT INTO `ns_base_settings` (`siteId`, `cfgGroup`, `cfgValue`)
                VALUES (1, 'system', 'enabled')
                ON DUPLICATE KEY UPDATE `cfgValue` = VALUES(`cfgValue`);
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-association",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason())
                        .contains("原始 SQL/键元数据冲突")
                        .contains("`ns_base_settings`")
                        .contains("不包含任何完整冲突键")
                        .contains("不能猜测 keyColumns"));
        assertThat(Files.readString(sqlRootOut.resolve("upsert.sql")))
                .contains("ON DUPLICATE KEY UPDATE");
    }

    @Test
    void classifiesProcedureUpsertAsOriginalKeyConflictWhenOnlyMatchingIndexIsNonUnique() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(tempDir.resolve("sql/00_Create_Association.sql"), """
                CREATE TABLE IF NOT EXISTS `ns_base_settings` (
                    `id` BIGINT NOT NULL AUTO_INCREMENT,
                    `siteId` BIGINT NOT NULL,
                    `cfgGroup` VARCHAR(64) NOT NULL,
                    `cfgValue` VARCHAR(255),
                    PRIMARY KEY (`id`),
                    KEY `index_site_id` (`siteId`, `cfgGroup`)
                );
                """);
        write(sqlRoot.resolve("20260618.sql"), """
                DELIMITER $$
                CREATE PROCEDURE init_site_information(IN targetSiteId BIGINT)
                BEGIN
                    INSERT INTO ns_base_settings
                        (cfgValue, cfgGroup, siteId)
                    VALUES
                        ('enabled', 'COMPANY_USER_EXCEL_MODEL', targetSiteId)
                    ON DUPLICATE KEY UPDATE cfgValue = VALUES(cfgValue);
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-association",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason())
                        .contains("原始 SQL/键元数据冲突")
                        .contains("`ns_base_settings`")
                        .contains("不包含任何完整冲突键"));
        assertThat(Files.readString(sqlRootOut.resolve("20260618.sql")))
                .contains("ON DUPLICATE KEY UPDATE cfgValue = VALUES(cfgValue)");
    }

    @Test
    void convertsConfiguredInsertSelectUpsertInsideProcedureUsingItsOwnTargetTable() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260910.sql"), """
                DELIMITER $$
                CREATE PROCEDURE addOrUpdate_button()
                BEGIN
                    INSERT INTO tmp_aoub_enterprise (enterprise_id, organization_id)
                    SELECT enterprise_id, MIN(organization_id)
                    FROM ns_system_organization
                    GROUP BY enterprise_id;

                    INSERT INTO ns_core_resourcebutton (
                        ENTERPRISE_ID,
                        ORGANIZATION_ID,
                        JE_CORE_RESOURCEBUTTON_ID,
                        RESOURCEBUTTON_FUNCINFO_ID,
                        RESOURCEBUTTON_NAME
                    )
                    SELECT eo.enterprise_id,
                           eo.organization_id,
                           v_button_id,
                           v_func_id,
                           v_button_name
                    FROM tmp_aoub_enterprise eo
                    WHERE NOT EXISTS (
                        SELECT 1
                        FROM ns_core_resourcebutton rb
                        WHERE rb.ENTERPRISE_ID = eo.enterprise_id
                          AND rb.JE_CORE_RESOURCEBUTTON_ID = v_button_id
                          AND rb.RESOURCEBUTTON_FUNCINFO_ID = v_func_id
                    )
                    ON DUPLICATE KEY UPDATE
                        ID = ns_core_resourcebutton.ID;

                    UPDATE ns_core_resourcebutton
                    SET RESOURCEBUTTON_NAME = v_button_name
                    WHERE JE_CORE_RESOURCEBUTTON_ID = v_button_id
                      AND RESOURCEBUTTON_FUNCINFO_ID = v_func_id;
                END$$
                DELIMITER ;
                """);
        SqlRewriteConfig rewriteConfig = new SqlRewriteConfig(
                Map.of("ns_core_resourcebutton", List.of(
                        "ENTERPRISE_ID",
                        "JE_CORE_RESOURCEBUTTON_ID",
                        "RESOURCEBUTTON_FUNCINFO_ID"
                )),
                Map.of()
        );

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-system",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null,
                        rewriteConfig
                )
        );

        String converted = Files.readString(sqlRootOut.resolve("20260910.sql"));
        assertThat(report.manualReviewSqlCount())
                .as("manual review items: %s", report.manualReviewItems())
                .isZero();
        assertThat(converted)
                .contains(
                        "INSERT INTO tmp_aoub_enterprise (enterprise_id, organization_id)",
                        "FOR dm_source IN (",
                        "MERGE INTO ns_core_resourcebutton t",
                        "ON (t.ENTERPRISE_ID = s.ENTERPRISE_ID "
                                + "AND t.JE_CORE_RESOURCEBUTTON_ID = s.JE_CORE_RESOURCEBUTTON_ID "
                                + "AND t.RESOURCEBUTTON_FUNCINFO_ID = s.RESOURCEBUTTON_FUNCINFO_ID)",
                        "UPDATE ns_core_resourcebutton"
                )
                .doesNotContain("WHEN MATCHED")
                .doesNotContainIgnoringCase("ON DUPLICATE KEY UPDATE");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules()).contains(
                        MySqlToDmSqlConverter
                                .MYSQL_INSERT_SELECT_ON_DUPLICATE_KEY_UPDATE_TO_DM_CURSOR_MERGE_RULE
                ));
    }

    @Test
    void convertsCompleteSystem20260910FixtureWithoutManualReview() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        Path fixture = Path.of(Objects.requireNonNull(
                getClass().getResource("/fixtures/sql/20260910-insert-select-upsert.sql")
        ).toURI());
        write(sqlRoot.resolve("20260910.sql"), Files.readString(fixture));
        SqlRewriteConfig rewriteConfig = new SqlRewriteConfig(
                Map.of("ns_core_resourcebutton", List.of(
                        "ENTERPRISE_ID",
                        "JE_CORE_RESOURCEBUTTON_ID",
                        "RESOURCEBUTTON_FUNCINFO_ID"
                )),
                Map.of()
        );

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-system",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null,
                        rewriteConfig
                )
        );

        String converted = Files.readString(sqlRootOut.resolve("20260910.sql"));
        assertThat(report.manualReviewSqlCount())
                .as("manual review items: %s", report.manualReviewItems())
                .isZero();
        assertThat(converted)
                .contains(
                        "CREATE OR REPLACE PROCEDURE addOrUpdate_button",
                        "MERGE INTO ns_core_resourcebutton t",
                        "ON (t.ENTERPRISE_ID = s.ENTERPRISE_ID "
                                + "AND t.JE_CORE_RESOURCEBUTTON_ID = s.JE_CORE_RESOURCEBUTTON_ID "
                                + "AND t.RESOURCEBUTTON_FUNCINFO_ID = s.RESOURCEBUTTON_FUNCINFO_ID)",
                        "update ns_core_resourcebutton rb",
                        "INSERT INTO ns_core_permission",
                        "INSERT INTO ns_core_role_perm",
                        "EXCEPTION",
                        "WHEN OTHERS THEN",
                        "RAISE;"
                )
                .doesNotContain("WHEN MATCHED")
                .doesNotContain("DECLARE EXIT HANDLER", "RESIGNAL")
                .doesNotContainIgnoringCase("ON DUPLICATE KEY UPDATE");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules()).contains(
                        MySqlToDmSqlConverter
                                .MYSQL_INSERT_SELECT_ON_DUPLICATE_KEY_UPDATE_TO_DM_CURSOR_MERGE_RULE
                ));
    }

    @Test
    void addsColumnListForInsertValuesWhenTableDefinitionIsKnown() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                CREATE TABLE IF NOT EXISTS `ns_equip_help_topic` (
                    `help_topic_id` int(10) UNSIGNED NOT NULL,
                    PRIMARY KEY (`help_topic_id`) USING BTREE
                ) ENGINE = InnoDB;

                DELIMITER $$
                CREATE PROCEDURE `insert_Init_ns_equip_help_topic` ()
                BEGIN
                    SET @i:=0;
                    WHILE @i<2000 DO
                        insert into `ns_equip_help_topic` VALUES(@i);
                        SET @i:=@i+1;
                    END WHILE;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-equip",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("insert into `ns_equip_help_topic` (help_topic_id) VALUES(dm_i);")
                .doesNotContain("insert into `ns_equip_help_topic` VALUES(dm_i);");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_INSERT_VALUES_COLUMN_LIST_RULE));
    }

    @Test
    void omitsNullAutoIncrementColumnForInsertValuesWhenTableDefinitionIsKnown() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE IF NOT EXISTS `sample_canal_config_item` (
                    `id` INT NOT NULL AUTO_INCREMENT,
                    `sourceTableName` VARCHAR(255) NOT NULL,
                    `sourceDatabase` VARCHAR(255) NOT NULL,
                    PRIMARY KEY (`id`)
                ) ENGINE = InnoDB;

                DELIMITER $$
                CREATE PROCEDURE addAll_sample_canal_config_item()
                BEGIN
                    INSERT INTO `sample_canal_config_item` VALUES (NULL, 'sample_table', 'Sample');
                    SET @configId = LAST_INSERT_ID();
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("INSERT INTO `sample_canal_config_item` (sourceTableName, sourceDatabase) VALUES ('sample_table', 'Sample');")
                .doesNotContain("INSERT INTO `sample_canal_config_item` (id, sourceTableName, sourceDatabase)");
        assertThat(converted.report().files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_INSERT_NULL_IDENTITY_VALUES_COLUMN_LIST_RULE));
    }

    @Test
    void omitsNullAutoIncrementColumnAfterScriptAlterTableAddColumn() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE sample_canal_config_field (
                    id INT NOT NULL AUTO_INCREMENT,
                    configId INT NOT NULL,
                    fieldName VARCHAR(255) NOT NULL,
                    PRIMARY KEY (id)
                );

                DELIMITER $$
                CREATE PROCEDURE add_sample_canal_config_field_column()
                BEGIN
                    ALTER TABLE sample_canal_config_field ADD COLUMN deleteFlag TINYINT DEFAULT 0;
                END$$
                DELIMITER ;

                DELIMITER $$
                CREATE PROCEDURE add_sample_canal_config_field()
                BEGIN
                    INSERT INTO sample_canal_config_field VALUES (NULL, 100, 'sampleName', 0);
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("INSERT INTO sample_canal_config_field (configId, fieldName, deleteFlag) VALUES (100, 'sampleName', 0);")
                .doesNotContain("sample_canal_config_field (id, configId, fieldName, deleteFlag)")
                .doesNotContain("INSERT INTO sample_canal_config_field VALUES (NULL");
        assertThat(converted.report().files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_INSERT_NULL_IDENTITY_VALUES_COLUMN_LIST_RULE));
    }

    @Test
    void omitsDefaultIdentityColumnForMultiRowInsertValues() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE sample_identity (
                    id BIGINT IDENTITY(1,1),
                    code VARCHAR(32),
                    name VARCHAR(64)
                );

                INSERT INTO sample_identity VALUES (DEFAULT, 'A', 'Alpha'), (default, 'B', 'Beta');
                """);

        assertThat(converted.sql())
                .contains("INSERT INTO sample_identity (code, name) VALUES ('A', 'Alpha'), ('B', 'Beta');")
                .doesNotContain("id, code, name");
        assertThat(converted.report().files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_INSERT_NULL_IDENTITY_VALUES_COLUMN_LIST_RULE));
    }

    @Test
    void wrapsExplicitIdentityValuesWithIdentityInsert() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE sample_identity (
                    id BIGINT IDENTITY(1,1),
                    code VARCHAR(32)
                );

                INSERT INTO sample_identity VALUES (7, 'A');
                """);

        assertThat(converted.sql())
                .contains("dm_adapter_identity_insert_enabled INT := 0")
                .contains("EXECUTE IMMEDIATE 'SET IDENTITY_INSERT sample_identity ON';")
                .contains("IF SQLCODE <> -2717 THEN")
                .contains("INSERT INTO sample_identity (id, code) VALUES (7, 'A');")
                .contains("EXECUTE IMMEDIATE 'SET IDENTITY_INSERT sample_identity OFF';")
                .contains("WHEN OTHERS THEN")
                .contains("RAISE;")
                .doesNotContain("INSERT INTO sample_identity VALUES (7, 'A');")
                .doesNotContain("sample_identity (code) VALUES");
        assertThat(converted.report().files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_INSERT_EXPLICIT_IDENTITY_VALUES_COLUMN_LIST_RULE)
                        .doesNotContain(SqlScriptMigrator.MYSQL_INSERT_NULL_IDENTITY_VALUES_COLUMN_LIST_RULE)
                        .doesNotContain(SqlScriptMigrator.MYSQL_INSERT_VALUES_COLUMN_LIST_RULE));
    }

    @Test
    void convertsLargeExplicitIdentitySeedProcedureWithinTimeLimit() throws Exception {
        int rowCount = 2_000;
        StringBuilder inserts = new StringBuilder();
        for (int row = 1; row <= rowCount; row++) {
            inserts.append("    INSERT INTO sample_identity_seed VALUES (")
                    .append(row)
                    .append(", 'CODE_")
                    .append(row)
                    .append("');\n");
        }
        String script = """
                CREATE TABLE sample_identity_seed (
                    id BIGINT IDENTITY(1,1),
                    code VARCHAR(32)
                );

                DELIMITER $$
                CREATE PROCEDURE seed_sample_identity()
                BEGIN
                %sEND$$
                DELIMITER ;
                """.formatted(inserts);

        ConvertedScript converted = assertTimeout(
                Duration.ofSeconds(15),
                () -> migrateSingleScript(script)
        );

        String identityInsertOn =
                "EXECUTE IMMEDIATE 'SET IDENTITY_INSERT sample_identity_seed ON';";
        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("INSERT INTO sample_identity_seed (id, code) VALUES (1, 'CODE_1');")
                .contains("INSERT INTO sample_identity_seed (id, code) VALUES (2000, 'CODE_2000');");
        assertThat(converted.sql().split(Pattern.quote(identityInsertOn), -1).length - 1)
                .isEqualTo(rowCount);
        assertThat(converted.report().files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_INSERT_EXPLICIT_IDENTITY_VALUES_COLUMN_LIST_RULE));
    }

    @Test
    void flagsBareInsertMissingAnAddedTableColumnBeforeIdentityRewrite() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE sample_seed_item (
                    id INT NOT NULL AUTO_INCREMENT,
                    code VARCHAR(32) NOT NULL,
                    name VARCHAR(64) NOT NULL,
                    PRIMARY KEY (id)
                );

                ALTER TABLE sample_seed_item ADD COLUMN deleteFlag TINYINT DEFAULT 0;

                DELIMITER $$
                CREATE PROCEDURE add_sample_seed_item()
                BEGIN
                    INSERT INTO sample_seed_item VALUES (2, 'A', 'Alpha');
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(1);
        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).startsWith(SqlScriptSourceSyntaxInspector.INSERT_VALUE_COUNT_CODE));
        assertThat(converted.sql())
                .contains("INSERT INTO sample_seed_item VALUES (2, 'A', 'Alpha');")
                .doesNotContain("dm_adapter_identity_insert_enabled")
                .doesNotContain("SET IDENTITY_INSERT sample_seed_item ON");
    }

    @Test
    void wrapsExplicitIdentityColumnListUsingDefinitionOutsideVersionDirectory() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(tempDir.resolve("sql/00_Create_View.sql"), """
                CREATE TABLE sample_view_node (
                    code VARCHAR(32),
                    id BIGINT NOT NULL AUTO_INCREMENT,
                    name VARCHAR(64),
                    PRIMARY KEY (id)
                );
                """);
        write(sqlRoot.resolve("20260205.sql"), """
                INSERT INTO sample_view_node (id, code, name) VALUES (8, 'A', 'Alpha');
                """);

        SqlScriptMigrationReport report = migrateScriptRoot(sqlRoot, sqlRootOut);
        String converted = Files.readString(sqlRootOut.resolve("20260205.sql"));

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("EXECUTE IMMEDIATE 'SET IDENTITY_INSERT sample_view_node ON';")
                .contains("INSERT INTO sample_view_node (id, code, name) VALUES (8, 'A', 'Alpha');")
                .contains("EXECUTE IMMEDIATE 'SET IDENTITY_INSERT sample_view_node OFF';")
                .contains("WHEN OTHERS THEN")
                .contains("RAISE;");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_INSERT_EXPLICIT_IDENTITY_VALUES_COLUMN_LIST_RULE));
    }

    @Test
    void removesGeneratedIdentityFromExistingColumnList() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE sample_identity (
                    code VARCHAR(32),
                    id BIGINT IDENTITY(1,1),
                    name VARCHAR(64)
                );

                INSERT INTO sample_identity (code, id, name)
                VALUES ('A', NULL, 'Alpha'), ('B', DEFAULT, 'Beta');
                """);

        assertThat(converted.sql())
                .contains("INSERT INTO sample_identity (code, name)\nVALUES ('A', 'Alpha'), ('B', 'Beta');")
                .doesNotContain("IDENTITY_INSERT sample_identity");
        assertThat(converted.report().files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_INSERT_NULL_IDENTITY_VALUES_COLUMN_LIST_RULE));
    }

    @Test
    void usesReplaceNullForMixedGeneratedAndExplicitIdentityValues() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE sample_identity (
                    code VARCHAR(32),
                    id BIGINT IDENTITY(1,1),
                    name VARCHAR(64)
                );

                INSERT INTO sample_identity (code, id, name)
                VALUES ('A', NULL, 'Alpha'), ('B', 7, 'Beta'), ('C', DEFAULT, 'Gamma');
                """);

        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE 'SET IDENTITY_INSERT sample_identity ON WITH REPLACE NULL';")
                .contains("VALUES ('A', NULL, 'Alpha'), ('B', 7, 'Beta'), ('C', NULL, 'Gamma');")
                .contains("EXECUTE IMMEDIATE 'SET IDENTITY_INSERT sample_identity OFF';")
                .contains("WHEN OTHERS THEN")
                .contains("RAISE;");
    }

    @Test
    void handlesIdentityColumnOutsideFirstPositionForImplicitValues() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE sample_identity (
                    code VARCHAR(32),
                    id BIGINT IDENTITY(1,1),
                    name VARCHAR(64)
                );

                INSERT INTO sample_identity VALUES ('A', 9, 'Alpha');
                """);

        assertThat(converted.sql())
                .contains("INSERT INTO sample_identity (code, id, name) VALUES ('A', 9, 'Alpha');")
                .contains("EXECUTE IMMEDIATE 'SET IDENTITY_INSERT sample_identity ON';")
                .contains("EXECUTE IMMEDIATE 'SET IDENTITY_INSERT sample_identity OFF';");
    }

    @Test
    void keepsNullFirstValueWhenFirstColumnIsNotIdentity() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE sample_plain (
                    id BIGINT NOT NULL,
                    code VARCHAR(32)
                );

                INSERT INTO sample_plain VALUES (NULL, 'A');
                """);

        assertThat(converted.sql())
                .contains("INSERT INTO sample_plain (id, code) VALUES (NULL, 'A');");
        assertThat(converted.report().files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_INSERT_VALUES_COLUMN_LIST_RULE)
                        .doesNotContain(SqlScriptMigrator.MYSQL_INSERT_NULL_IDENTITY_VALUES_COLUMN_LIST_RULE));
    }

    @Test
    void keepsExistingInsertColumnListForIdentityTable() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE sample_identity (
                    id BIGINT IDENTITY(1,1),
                    code VARCHAR(32)
                );

                INSERT INTO sample_identity (code) VALUES ('A');
                """);

        assertThat(converted.sql())
                .contains("INSERT INTO sample_identity (code) VALUES ('A');")
                .doesNotContain("sample_identity (id, code)");
        assertThat(converted.report().files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .doesNotContain(SqlScriptMigrator.MYSQL_INSERT_NULL_IDENTITY_VALUES_COLUMN_LIST_RULE)
                        .doesNotContain(SqlScriptMigrator.MYSQL_INSERT_VALUES_COLUMN_LIST_RULE));
    }

    @Test
    void placesProcedureUserVariableDeclarationsBeforeCursorDeclarations() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE updateQualityData()
                BEGIN
                    DECLARE etrId BIGINT (20);
                    DECLARE STOP INT DEFAULT 0;
                    DECLARE ENTERPRISE CURSOR FOR SELECT DISTINCT enterpriseID FROM ns_quality_param_value;
                    DECLARE CONTINUE HANDLER FOR SQLSTATE '02000'SET STOP=1;
                    SET @adminUserID = 1;
                    OPEN ENTERPRISE;
                    FETCH ENTERPRISE INTO etrId;
                    WHILE STOP<> 1 DO
                        INSERT INTO ns_quality_param_value(enterpriseID, createUserID) VALUES(etrId, @adminUserID);
                        FETCH ENTERPRISE INTO etrId;
                    END WHILE;
                    CLOSE ENTERPRISE;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-quality",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .containsSubsequence(
                        "dm_adminUserID BIGINT;",
                        "ENTERPRISE CURSOR FOR SELECT DISTINCT enterpriseID FROM ns_quality_param_value;"
                )
                .contains("dm_adminUserID := 1;")
                .contains("EXIT WHEN ENTERPRISE%NOTFOUND;")
                .doesNotContain("DECLARE CONTINUE HANDLER");
    }

    @Test
    void convertsMysqlNotFoundHandlerLabelLoopsToDamengCursorLoops() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE init_equip_records()
                BEGIN
                    DECLARE etrId_outer BIGINT;
                    DECLARE recId_inner BIGINT;
                    DECLARE done INT DEFAULT FALSE;
                    DECLARE edone INT DEFAULT FALSE;
                    DECLARE _outerForEach CURSOR FOR SELECT DISTINCT ENTERPRISE_ID FROM `sample-system`.ns_system_organization;
                    DECLARE CONTINUE HANDLER FOR NOT FOUND SET done = TRUE;
                    OPEN _outerForEach;
                    read_loop:
                    LOOP
                        FETCH _outerForEach INTO etrId_outer;
                        IF done = TRUE THEN
                            LEAVE read_loop;
                        END IF;
                        BEGIN
                            DECLARE _innerForEach CURSOR FOR SELECT id FROM ns_equip_custom_record WHERE enterprise_id = etrId_outer;
                            DECLARE CONTINUE HANDLER FOR NOT FOUND SET edone = TRUE;
                            OPEN _innerForEach;
                            inner_loop:
                            LOOP
                                FETCH _innerForEach INTO recId_inner;
                                IF edone=1 THEN
                                    LEAVE inner_loop;
                                END IF;
                                UPDATE ns_equip_custom_record SET enterprise_id = etrId_outer WHERE id = recId_inner;
                            END LOOP;
                            CLOSE _innerForEach;
                            SET edone = FALSE;
                        END;
                    END LOOP;
                    CLOSE _outerForEach;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-equip",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE init_equip_records() AS")
                .contains("_outerForEach CURSOR FOR SELECT DISTINCT ENTERPRISE_ID FROM `sample-system`.ns_system_organization;")
                .contains("EXIT WHEN _outerForEach%NOTFOUND;")
                .contains("DECLARE\n")
                .contains("_innerForEach CURSOR FOR SELECT id FROM ns_equip_custom_record WHERE enterprise_id = etrId_outer;")
                .contains("BEGIN")
                .contains("OPEN _innerForEach;")
                .contains("EXIT WHEN _innerForEach%NOTFOUND;")
                .doesNotContain("DECLARE CONTINUE HANDLER")
                .doesNotContain("done INT")
                .doesNotContain("edone INT")
                .doesNotContain("LEAVE read_loop")
                .doesNotContain("LEAVE inner_loop")
                .doesNotContain("SET edone");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_CURSOR_HANDLER_TO_LOOP_RULE));
    }

    @Test
    void convertsMysqlNotFoundHandlerLabelLoopWithElseBodyToDamengCursorLoop() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE updateCustomRecordAllData()
                BEGIN
                    DECLARE etrId_outer BIGINT (20);
                    DECLARE recId_inner BIGINT (20);
                    DECLARE done INT DEFAULT FALSE;
                    DECLARE edone INT DEFAULT FALSE;
                    DECLARE _outerForEach CURSOR FOR SELECT DISTINCT ENTERPRISE_ID FROM `sample-system`.ns_system_organization;
                    DECLARE CONTINUE HANDLER FOR NOT FOUND SET done = TRUE;
                    OPEN _outerForEach;
                    read_loop:
                    LOOP
                        FETCH _outerForEach INTO etrId_outer;
                        IF done THEN
                            LEAVE read_loop;
                        END IF;
                        BEGIN
                            DECLARE _innerForEach CURSOR FOR SELECT id FROM ns_equip_custom_record WHERE enterpriseID = 0;
                            DECLARE CONTINUE HANDLER FOR NOT FOUND SET edone = 1;
                            OPEN _innerForEach;
                            inner_loop:
                            LOOP
                                FETCH _innerForEach INTO recId_inner;
                                IF edone THEN
                                    LEAVE inner_loop;
                                ELSE
                                    SELECT customerTypeid INTO @typeId FROM ns_equip_custom_record WHERE id = recId_inner;
                                    SELECT customerCode INTO @typeCode FROM ns_equip_custom_record WHERE id = recId_inner;
                                    IF NOT EXISTS (
                                        SELECT 1 FROM ns_equip_custom_record
                                        WHERE customerTypeid = @typeId AND customerCode = @typeCode and enterpriseID = etrId_outer
                                    ) THEN
                                        INSERT INTO ns_equip_custom_record(enterpriseID, customerTypeid, customerCode)
                                        SELECT etrId_outer, customerTypeid, customerCode
                                        FROM ns_equip_custom_record
                                        WHERE customerTypeid = @typeId AND customerCode = @typeCode AND enterpriseID = 0 LIMIT 1;
                                    END IF;
                                END IF;
                            END LOOP;
                            CLOSE _innerForEach;
                            SET edone = FALSE;
                        END;
                    END LOOP;
                    CLOSE _outerForEach;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-equip",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE updateCustomRecordAllData() AS")
                .contains("dm_typeId VARCHAR(4000);")
                .contains("dm_typeCode VARCHAR(4000);")
                .contains("EXIT WHEN _outerForEach%NOTFOUND;")
                .contains("EXIT WHEN _innerForEach%NOTFOUND;")
                .contains("SELECT customerTypeid INTO dm_typeId")
                .contains("SELECT customerCode INTO dm_typeCode")
                .contains("WHERE customerTypeid = dm_typeId AND customerCode = dm_typeCode")
                .doesNotContain("DECLARE CONTINUE HANDLER")
                .doesNotContain("IF done THEN")
                .doesNotContain("IF edone THEN")
                .doesNotContain("LEAVE read_loop")
                .doesNotContain("LEAVE inner_loop")
                .doesNotContain("SET edone")
                .doesNotContain("@typeId")
                .doesNotContain("@typeCode");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.MYSQL_PROCEDURE_CURSOR_HANDLER_TO_LOOP_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_USER_VARIABLE_TO_LOCAL_RULE
                        ));
    }

    @Test
    void leavesCursorHandlerForManualReviewWhenFlagHasBusinessUse() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE unsafe_cursor_flag()
                BEGIN
                    DECLARE recId BIGINT;
                    DECLARE done INT DEFAULT FALSE;
                    DECLARE c1 CURSOR FOR SELECT id FROM ns_demo;
                    DECLARE CONTINUE HANDLER FOR NOT FOUND SET done = TRUE;
                    OPEN c1;
                    read_loop:
                    LOOP
                        FETCH c1 INTO recId;
                        IF done THEN
                            LEAVE read_loop;
                        END IF;
                        INSERT INTO ns_demo_log(id) VALUES (recId);
                    END LOOP;
                    CLOSE c1;
                    IF done THEN
                        INSERT INTO ns_demo_log(id) VALUES (-1);
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-equip",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason()).contains("HANDLER"));
    }

    @Test
    void convertsMysqlDeleteAliasStarInsideProcedure() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE cleanup_role_perm()
                BEGIN
                    delete x.* from ns_core_role_perm x USE index(ns_core_role_perm_idx)
                    where x.perid in (select perid from ns_core_permission where funcid = 'demo');
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("DELETE FROM ns_core_role_perm x")
                .contains("where x.perid in")
                .doesNotContain("delete x.* from")
                .doesNotContain("USE index");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_DELETE_ALIAS_STAR_RULE));
    }

    @Test
    void convertsMysqlDeleteInnerJoinInsideProcedureToCorrelatedExists() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE cleanup_role_perm()
                BEGIN
                    DELETE FROM ns_core_role_perm x INNER JOIN (
                        SELECT perid
                        FROM ns_core_permission
                        WHERE funcid = 'demo'
                    ) p ON p.perid = x.perid
                    WHERE (enterprise_id, organization_id) IN (
                        SELECT enterprise_id, organization_id FROM tmp_enterprise_orgid
                    );
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("DELETE FROM ns_core_role_perm x")
                .contains("WHERE EXISTS (")
                .contains("FROM (")
                .contains("SELECT perid")
                .contains(") p")
                .contains("WHERE p.perid = x.perid")
                .contains("AND ((enterprise_id, organization_id) IN (")
                .doesNotContainIgnoringCase("INNER JOIN");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_DELETE_JOIN_TO_EXISTS_RULE));
    }

    @Test
    void convertsSimpleMysqlFunctionUserVariablesToDamengLocals() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("function.sql"), """
                DELIMITER $$
                CREATE FUNCTION get_number (param varchar(50))
                RETURNS varchar(30)
                READS SQL DATA
                BEGIN
                    SET @temp_length=0;
                    SET @temp_str='';
                    SET @temp_length=CHAR_LENGTH(param);
                    WHILE @temp_length > 0 DO
                        IF (ASCII(mid(param,@temp_length,1))>47 and ASCII(mid(param,@temp_length,1))<58 )THEN
                            SET @temp_str = concat(@temp_str,mid(param,@temp_length,1));
                        END IF;
                        SET @temp_length = @temp_length - 1;
                    END WHILE;
                    RETURN REVERSE(@temp_str);
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-warehouse",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("function.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE FUNCTION get_number (param varchar(50))")
                .contains("RETURN varchar(30)")
                .contains("dm_temp_length BIGINT;")
                .contains("dm_temp_str VARCHAR(4000);")
                .contains("dm_temp_length := 0;")
                .contains("dm_temp_str := '';")
                .contains("WHILE dm_temp_length > 0 LOOP")
                .contains("END LOOP;")
                .contains("RETURN REVERSE(dm_temp_str);")
                .doesNotContain("RETURNS")
                .doesNotContain("READS SQL DATA")
                .doesNotContain("@temp");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.MYSQL_CREATE_FUNCTION_TO_DM_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_USER_VARIABLE_TO_LOCAL_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_LOCAL_SET_TO_ASSIGNMENT_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_CONTROL_FLOW_TO_DM_RULE
                        ));
    }

    @Test
    void leavesComplexMysqlHandlersForManualReview() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc()
                BEGIN
                    DECLARE CONTINUE HANDLER FOR SQLEXCEPTION SET @failed = 1;
                    INSERT INTO demo(id) VALUES (1);
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-hr",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason()).contains("HANDLER"));
    }

    @Test
    void removesLineCommentsInsideCallArgumentsOnly() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                -- keep this leading comment
                call addOrUpdate_menu_leaf('menu-id', -- PPPP_jeCoreMenuId
                    '菜单名称',
                    '-- keep string literal',
                    /* keep block comment */ 'icon-id');
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("-- keep this leading comment")
                .contains("'-- keep string literal'")
                .contains("/* keep block comment */ 'icon-id'")
                .doesNotContain("PPPP_jeCoreMenuId");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_CALL_ARGUMENT_LINE_COMMENT_REMOVAL_RULE));
    }

    @Test
    void convertsKnownLongClobCallArgumentsToAnonymousBlock() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String longJson = "{\"payload\":\"" + "A".repeat(3500) + "\",\"resourcecolumnValue\":\"\\\\\\\"1\\\\\\\"\"}";
        write(sqlRoot.resolve("procedure.sql"), """
                CALL addAll_ns_report_management_20240314(
                    '报表', '', '8020', 'demo.ureport.xml', '0', 'menu-id', 5,
                    '%s',
                    'short content');
                """.formatted(longJson));
        RecordingValidator validator = new RecordingValidator();

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("DECLARE")
                .contains("dm_adapter_clob_arg_8 CLOB;")
                .contains("dm_adapter_clob_arg_8 := TO_CLOB('{\"payload\":\"")
                .contains("dm_adapter_clob_arg_8 := dm_adapter_clob_arg_8 || TO_CLOB('")
                .contains("\\\"1\\\"")
                .doesNotContain("\\\\\\\"1\\\\\\\"")
                .contains("CALL addAll_ns_report_management_20240314('报表', '', '8020', 'demo.ureport.xml', '0', 'menu-id', 5, dm_adapter_clob_arg_8, 'short content');")
                .contains("END;\n/");
        assertThat(validator.files)
                .singleElement()
                .satisfies(file -> assertThat(file.statements()).hasSize(1));
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.DM_LONG_CLOB_CALL_ARGUMENT_BLOCK_RULE));
    }

    @Test
    void doesNotSplitLongClobLiteralAfterAnUnpairedBackslash() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String longValue = "A".repeat(899) + "\\\\" + "\"" + "B" + "C".repeat(2600);
        write(sqlRoot.resolve("procedure.sql"), """
                CALL addAll_ns_report_management_20240314(
                    '报表', '', '8020', 'demo.ureport.xml', '0', 'menu-id', 5,
                    '%s', '');
                """.formatted(longValue));

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .doesNotContain("A".repeat(899) + "\\');")
                .contains("A".repeat(899) + "');")
                .contains("TO_CLOB('\\\"B");
    }

    @Test
    void keepsUnknownLongCallStringArgumentsForManualReview() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String longJson = "[{\"id\":\"" + "A".repeat(3500) + "\"}]";
        write(sqlRoot.resolve("procedure.sql"), """
                CALL unknown_business_procedure('%s');
                """.formatted(longJson));

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(converted)
                .doesNotContain("DECLARE")
                .doesNotContain("TO_CLOB(")
                .contains(longJson);
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason()).contains("超过 3000 字节"));
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .doesNotContain(SqlScriptMigrator.DM_LONG_CLOB_CALL_ARGUMENT_BLOCK_RULE));
    }

    @Test
    void convertsLongExecuteImmediateLiteralsToVarcharVariablesInTheirBranches() throws Exception {
        String firstPayload = "A".repeat(4_200);
        String secondPayload = "中".repeat(1_500);
        String firstDynamicSql = "CREATE TABLE demo_dynamic_a AS SELECT ''"
                + firstPayload + "'' AS payload FROM dual";
        String secondDynamicSql = "CREATE TABLE demo_dynamic_b AS SELECT ''"
                + secondPayload + "'' AS payload FROM dual";
        ConvertedScript converted = migrateSingleScript("""
                /* Sample dynamic SQL. */
                CREATE OR REPLACE PROCEDURE demo_long_dynamic_sql() AS
                BEGIN
                    IF 1 = 1 THEN
                        EXECUTE IMMEDIATE '%s';
                    ELSE
                        EXECUTE IMMEDIATE '%s';
                    END IF;
                END;
                /
                CALL demo_long_dynamic_sql();
                """.formatted(firstDynamicSql, secondDynamicSql));

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .startsWith("/* Sample dynamic SQL. */\nCREATE OR REPLACE PROCEDURE")
                .contains("dm_adapter_dynamic_sql_1 VARCHAR(32767);")
                .contains("dm_adapter_dynamic_sql_2 VARCHAR(32767);")
                .contains("IF 1 = 1 THEN\n        dm_adapter_dynamic_sql_1 := '")
                .contains("EXECUTE IMMEDIATE dm_adapter_dynamic_sql_1;")
                .contains("ELSE\n        dm_adapter_dynamic_sql_2 := '")
                .contains("EXECUTE IMMEDIATE dm_adapter_dynamic_sql_2;")
                .doesNotContain(firstPayload)
                .doesNotContain(secondPayload);
        assertThat(decodedVarcharAssignmentValue(converted.sql(), "dm_adapter_dynamic_sql_1"))
                .isEqualTo(firstDynamicSql.replace("''", "'"));
        assertThat(decodedVarcharAssignmentValue(converted.sql(), "dm_adapter_dynamic_sql_2"))
                .isEqualTo(secondDynamicSql.replace("''", "'"));
        assertThat(converted.sql().lines()
                .mapToInt(line -> line.getBytes(StandardCharsets.UTF_8).length)
                .max()
                .orElse(0)).isLessThan(2_048);
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.DM_PROCEDURE_LONG_DYNAMIC_SQL_TO_VARCHAR_VARIABLE_RULE
                ));
    }

    @Test
    void keepsExecuteImmediateLiteralOverVarcharLimitForManualReview() throws Exception {
        String payload = "X".repeat(33_000);
        ConvertedScript converted = migrateSingleScript("""
                CREATE OR REPLACE PROCEDURE demo_oversized_dynamic_sql() AS
                BEGIN
                    EXECUTE IMMEDIATE 'CREATE TABLE demo_dynamic AS SELECT ''%s'' AS payload FROM dual';
                END;
                /
                CALL demo_oversized_dynamic_sql();
                """.formatted(payload));

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(2);
        assertThat(converted.report().manualReviewItems())
                .anySatisfy(item -> assertThat(item.reason())
                        .contains("EXECUTE IMMEDIATE")
                        .contains("32767"))
                .anySatisfy(item -> assertThat(item.reason())
                        .contains("依赖需要人工确认的存储过程"));
        assertThat(converted.sql())
                .contains(payload)
                .doesNotContain("dm_adapter_dynamic_sql_1 VARCHAR(32767)");
    }

    @Test
    void convertsSafeLongLiteralsInsideProcedureToClobVariables() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String assignedValue = "表单🙂 O'Reilly C:\\archive\\2026 " + "中".repeat(1_100);
        String callValue = "[{\"id\":\"" + "调用参数".repeat(900) + "\"}]";
        String updateValue = "更新内容" + "U".repeat(3_100);
        String insertSelectValue = "插入投影" + "I".repeat(3_100);
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_long_literals()
                BEGIN
                    SET @new_form_data = '%s';
                    CALL batch_insert_ns_core_tablecolumn('%s');
                    IF 1 = 1 THEN
                        UPDATE demo_form SET form_content = '%s' WHERE id = 1;
                    END IF;
                    INSERT INTO demo_archive(id, payload)
                    SELECT 1, '%s' FROM dual;
                END$$
                DELIMITER ;
                CALL demo_long_literals();
                """.formatted(
                assignedValue.replace("'", "''"),
                callValue,
                updateValue,
                insertSelectValue
        ));

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-system",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("dm_new_form_data CLOB;")
                .contains("dm_new_form_data := TO_CLOB('")
                .contains("dm_new_form_data := dm_new_form_data || TO_CLOB('")
                .contains("CALL batch_insert_ns_core_tablecolumn(dm_adapter_clob_value_")
                .contains("UPDATE demo_form SET form_content = dm_adapter_clob_value_")
                .contains("SELECT 1, dm_adapter_clob_value_")
                .contains("CALL demo_long_literals()")
                .doesNotContain(callValue)
                .doesNotContain(updateValue)
                .doesNotContain(insertSelectValue);
        assertThat(decodedClobAssignmentValue(converted, "dm_new_form_data"))
                .isEqualTo(assignedValue);
        assertThat(converted.lines()
                .mapToInt(line -> line.getBytes(StandardCharsets.UTF_8).length)
                .max()
                .orElse(0)).isLessThan(2_048);
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.DM_PROCEDURE_LONG_LITERAL_TO_CLOB_VARIABLE_RULE));

        Matcher callVariable = Pattern.compile(
                "CALL batch_insert_ns_core_tablecolumn\\((dm_adapter_clob_value_[A-Za-z0-9_]+)\\)"
        ).matcher(converted);
        assertThat(callVariable.find()).isTrue();
        assertThat(decodedClobAssignmentValue(converted, callVariable.group(1))).isEqualTo(callValue);
    }

    @Test
    void preservesLeadingCommentWhenSplittingLongProcedureClobLiteral() throws Exception {
        String payload = "{\r\n  \"sample\": \"O'Reilly 🙂 " + "中".repeat(1_100) + "\"\r\n}";
        ConvertedScript converted = migrateSingleScript("""
                -- Sample configuration.
                DELIMITER $$
                CREATE PROCEDURE sample_seed()
                BEGIN
                    SET @payload = '%s';
                    INSERT INTO sample_config(id, payload) VALUES (1, @payload);
                END$$
                DELIMITER ;
                CALL sample_seed();
                """.formatted(payload.replace("'", "''")));

        assertThat(converted.report().manualReviewItems()).isEmpty();
        assertThat(converted.sql())
                .startsWith("-- Sample configuration.\nCREATE OR REPLACE PROCEDURE")
                .contains("dm_payload CLOB;")
                .contains("INSERT INTO sample_config(id, payload) VALUES (1, dm_payload)")
                .contains("CALL sample_seed()")
                .doesNotContain(payload);
        assertThat(decodedClobAssignmentValue(converted.sql(), "dm_payload")).isEqualTo(payload);
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.DM_PROCEDURE_LONG_LITERAL_TO_CLOB_VARIABLE_RULE
                ));
    }

    @Test
    void keepsUnknownLongCallInsideProcedureForManualReview() throws Exception {
        String longValue = "未知参数" + "X".repeat(3_100);
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE demo_unknown_call()
                BEGIN
                    CALL unknown_business_procedure('%s');
                END$$
                DELIMITER ;
                CALL demo_unknown_call();
                """.formatted(longValue));

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(2);
        assertThat(converted.report().manualReviewItems())
                .anySatisfy(item -> assertThat(item.reason()).contains("已知大字段 CALL 参数"))
                .anySatisfy(item -> assertThat(item.reason()).contains("依赖需要人工确认的存储过程"));
        assertThat(converted.sql())
                .contains(longValue)
                .doesNotContain("dm_adapter_clob_value_");
    }

    @Test
    void fileManualReviewCountUsesSourceItemsInsteadOfExpandedProcedureStatements() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        RecordingValidator validator = new RecordingValidator();
        String longMarker = "M".repeat(3_100);
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_manual_count()
                BEGIN
                    CREATE TEMPORARY TABLE tmp_demo (id BIGINT NOT NULL);
                    INSERT INTO tmp_demo(id)
                    SELECT id FROM source_demo WHERE marker = '%s';
                END$$
                DELIMITER ;
                """.formatted(longMarker));

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems()).hasSize(1);
        assertThat(report.files()).singleElement().satisfies(file ->
                assertThat(file.manualReviewStatementCount()).isEqualTo(1)
        );
        assertThat(validator.files).singleElement().satisfies(file ->
                assertThat(file.manualReviewStatementIndexes()).hasSizeGreaterThan(1)
        );
    }

    @Test
    void convertsVeryLongUpdateValueToDisqlCompatibleClobBlockWithoutChangingContent() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String value = "中文🙂 O'Reilly C:\\archive\\2026 " + "表单内容-ABCDE".repeat(18_000);
        write(sqlRoot.resolve("20260312_system.sql"), """
                UPDATE ns_core_form
                   SET form_content = '%s'
                 WHERE form_code = 'contractParameterSettings';
                """.formatted(value.replace("'", "''")));

        SqlScriptMigrationReport dryRunReport = migrator(new FailingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        true,
                        "sample-system",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );
        assertThat(sqlRootOut.resolve("20260312_system.sql")).doesNotExist();

        RecordingValidator validator = new RecordingValidator();
        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("20260312_system.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("DECLARE")
                .contains("dm_adapter_clob_value_1 CLOB;")
                .contains("dm_adapter_clob_value_1 := TO_CLOB('")
                .contains("dm_adapter_clob_value_1 := dm_adapter_clob_value_1 || TO_CLOB('")
                .contains("SET form_content = dm_adapter_clob_value_1")
                .contains("END;\n/");
        assertThat(decodedClobAssignmentValue(converted, "dm_adapter_clob_value_1")).isEqualTo(value);
        assertThat(converted.lines()
                .mapToInt(line -> line.getBytes(StandardCharsets.UTF_8).length)
                .max()
                .orElse(0)).isLessThan(2_048);
        assertThat(SqlScriptParser.statements(converted)).hasSize(1);
        assertThat(validator.files)
                .singleElement()
                .satisfies(file -> assertThat(file.statements()).hasSize(1));
        assertThat(dryRunReport.files().get(0).appliedRules())
                .containsExactlyElementsOf(report.files().get(0).appliedRules());
        assertThat(dryRunReport.files().get(0).convertedStatementCount())
                .isEqualTo(report.files().get(0).convertedStatementCount());
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.DM_DISQL_LONG_DML_LITERAL_TO_CLOB_BLOCK_RULE));
    }

    @Test
    void convertsLongInsertAndMergeDirectValuesToClobBlocks() throws Exception {
        String insertValue1 = "插入值🙂'\\A" + "x".repeat(3_200);
        String insertValue2 = "第二行\\B" + "y".repeat(3_200);
        String mergeUpdateValue = "合并更新" + "u".repeat(3_200);
        String mergeInsertValue = "合并插入" + "i".repeat(3_200);

        ConvertedScript converted = migrateSingleScript("""
                INSERT INTO demo(id, payload) VALUES
                    (1, '%s'),
                    (2, '%s');
                MERGE INTO demo target
                USING (SELECT 1 id FROM dual) source
                   ON (target.id = source.id)
                WHEN MATCHED THEN UPDATE SET target.payload = '%s'
                WHEN NOT MATCHED THEN INSERT (id, payload) VALUES (source.id, '%s');
                """.formatted(
                insertValue1.replace("'", "''"),
                insertValue2.replace("'", "''"),
                mergeUpdateValue,
                mergeInsertValue
        ));

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(SqlScriptParser.statements(converted.sql())).hasSize(2);
        assertThat(converted.sql())
                .contains("(1, dm_adapter_clob_value_1)")
                .contains("(2, dm_adapter_clob_value_2)")
                .contains("UPDATE SET target.payload = dm_adapter_clob_value_1")
                .contains("VALUES (source.id, dm_adapter_clob_value_2)");
        List<String> blocks = SqlScriptParser.statements(converted.sql());
        assertThat(decodedClobAssignmentValue(blocks.get(0), "dm_adapter_clob_value_1"))
                .isEqualTo(insertValue1);
        assertThat(decodedClobAssignmentValue(blocks.get(0), "dm_adapter_clob_value_2"))
                .isEqualTo(insertValue2);
        assertThat(decodedClobAssignmentValue(blocks.get(1), "dm_adapter_clob_value_1"))
                .isEqualTo(mergeUpdateValue);
        assertThat(decodedClobAssignmentValue(blocks.get(1), "dm_adapter_clob_value_2"))
                .isEqualTo(mergeInsertValue);
    }

    @Test
    void keepsThresholdValueAndRequiresManualReviewForUnsafeLongLiteralPosition() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String thresholdValue = "a".repeat(3_000);
        String unsafeValue = "b".repeat(3_001);
        write(sqlRoot.resolve("safe.sql"),
                "UPDATE demo SET payload = '" + thresholdValue + "' WHERE id = 1;\n");
        write(sqlRoot.resolve("unsafe.sql"),
                "UPDATE demo SET payload = 'short' WHERE marker = '" + unsafeValue + "';\n");

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(Files.readString(sqlRootOut.resolve("safe.sql")))
                .contains(thresholdValue)
                .doesNotContain("dm_adapter_clob_value_");
        assertThat(Files.readString(sqlRootOut.resolve("unsafe.sql")))
                .contains(unsafeValue)
                .doesNotContain("DECLARE")
                .doesNotContain("TO_CLOB(");
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason())
                        .contains("UPDATE SET")
                        .contains("INSERT VALUES")
                        .contains("MERGE"));
    }

    @Test
    void convertsTopLevelLongInsertSelectProjectionsWithoutChangingContent() throws Exception {
        String value = "中文🙂 O'Reilly C:\\archive\\2026\r\n" + "json-value".repeat(420);
        for (String select : List.of(
                "SELECT 1, '%s' WHERE NOT EXISTS (SELECT 1 FROM demo WHERE id = 1)",
                "SELECT ALL 1, '%s' AS payload FROM dual WHERE NOT EXISTS (SELECT 1 FROM demo WHERE id = 1)",
                "SELECT 1, /* FROM, WHERE */ '%s' `payload` WHERE NOT EXISTS (SELECT 1 FROM demo WHERE id = 1)",
                "SELECT source.id, '%s' FROM demo_source source WHERE source.active = 1"
        )) {
            String source = "INSERT INTO demo(id, payload)\n"
                    + select.formatted(value.replace("'", "''")) + ";\n";
            ConvertedScript converted = migrateSingleScript(source);
            assertThat(converted.report().manualReviewSqlCount()).as(select).isZero();
            assertThat(decodedClobAssignmentValue(converted.sql(), "dm_adapter_clob_value_1"))
                    .isEqualTo(value);
            assertThat(converted.sql())
                    .contains("dm_adapter_clob_value_1 CLOB;")
                    .contains("INSERT INTO demo(id, payload)")
                    .contains(select.contains("WHERE NOT EXISTS")
                            ? "WHERE NOT EXISTS (SELECT 1 FROM demo WHERE id = 1)"
                            : "WHERE source.active = 1");
            assertThat(Files.readString(tempDir.resolve("sql/v2/procedure.sql"))).isEqualTo(source);
            assertThat(SqlScriptParser.statements(converted.sql())).hasSize(1);
            assertThat(converted.sql().lines().mapToInt(line -> line.getBytes(StandardCharsets.UTF_8).length).max()
                    .orElse(0)).isLessThan(2_048);
        }
    }

    @Test
    void convertsMultipleLongInsertSelectValuesAndKeepsAliases() throws Exception {
        String first = "A".repeat(3_001);
        String last = "末列".repeat(1_001);
        ConvertedScript converted = migrateSingleScript("""
                INSERT INTO demo(first_value, last_value)
                SELECT '%s' AS first_value, '%s' last_value FROM dual;
                """.formatted(first, last));
        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(decodedClobAssignmentValue(converted.sql(), "dm_adapter_clob_value_1")).isEqualTo(first);
        assertThat(decodedClobAssignmentValue(converted.sql(), "dm_adapter_clob_value_2")).isEqualTo(last);
        assertThat(converted.sql())
                .contains("dm_adapter_clob_value_1 AS first_value")
                .contains("dm_adapter_clob_value_2 last_value FROM dual");
    }

    @Test
    void keepsUnsafeTopLevelLongInsertSelectShapesForReview() throws Exception {
        String value = "X".repeat(3_001);
        for (String select : List.of(
                "SELECT 1, 'short' FROM demo_source WHERE marker = '%s'",
                "SELECT 1, CONCAT('%s', 'suffix') FROM dual",
                "SELECT 1, (SELECT '%s' FROM dual) FROM dual",
                "SELECT DISTINCT 1, '%s' FROM dual",
                "SELECT 1, '%s' FROM dual ORDER BY 2",
                "SELECT 1, '%s' FROM dual GROUP BY 1",
                "SELECT 1, '%s' FROM dual UNION ALL SELECT 2, 'short' FROM dual",
                "SELECT 1, '%s' FROM dual RETURNING id"
        )) {
            ConvertedScript converted = migrateSingleScript("INSERT INTO demo(id, payload) "
                    + select.formatted(value) + ";\n");
            assertThat(converted.report().manualReviewSqlCount()).as(select).isPositive();
            assertThat(converted.sql()).contains(value).doesNotContain("dm_adapter_clob_value_");
        }
    }

    @Test
    void convertsTopLevelLongInsertSelectOnlyAboveThresholdAndWithoutDryRunWrites() throws Exception {
        Path root = tempDir.resolve("sql/v2");
        Path output = tempDir.resolve("sql/v2-dm");
        String small = "x".repeat(3_000);
        String large = "y".repeat(3_001);
        String source = "INSERT INTO demo(payload) SELECT '" + small + "';\n"
                + "INSERT INTO demo(payload) SELECT '" + large + "';\n";
        write(root.resolve("seed.sql"), source);
        SqlScriptMigrationReport dryRun = migrator(new FailingValidator()).migrate(
                new SqlScriptMigrationRequest(tempDir, root, output, true, "", "",
                        DmValidationEnvironment.batchSilent()));
        assertThat(dryRun.manualReviewSqlCount()).isZero();
        assertThat(output).doesNotExist();
        RecordingValidator validator = new RecordingValidator();
        SqlScriptMigrationReport written = migrator(validator).migrate(
                new SqlScriptMigrationRequest(tempDir, root, output, false, "", "",
                        DmValidationEnvironment.from(Map.of())));
        assertThat(written.manualReviewSqlCount()).isZero();
        assertThat(written.files().get(0).appliedRules()).containsExactlyElementsOf(dryRun.files().get(0).appliedRules());
        assertThat(validator.files).singleElement().satisfies(file -> assertThat(file.statements()).hasSize(2));
        List<String> statements = SqlScriptParser.statements(Files.readString(output.resolve("seed.sql")));
        assertThat(statements.get(0)).contains(small).doesNotContain("DECLARE");
        assertThat(decodedClobAssignmentValue(statements.get(1), "dm_adapter_clob_value_1")).isEqualTo(large);
        assertThat(Files.readString(root.resolve("seed.sql"))).isEqualTo(source);
    }

    @Test
    void requiresManualReviewForLongLiteralsInReturningDdlAndExistingBlock() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String value = "内容" + "z".repeat(3_100);
        write(sqlRoot.resolve("returning.sql"),
                "UPDATE demo SET payload = '" + value + "' RETURNING id;\n");
        write(sqlRoot.resolve("ddl.sql"),
                "COMMENT ON TABLE demo IS '" + value + "';\n");
        write(sqlRoot.resolve("block.sql"), """
                BEGIN
                    UPDATE demo SET payload = '%s';
                END;
                /
                """.formatted(value));

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        assertThat(report.manualReviewSqlCount()).isEqualTo(3);
        assertThat(report.manualReviewItems())
                .anySatisfy(item -> assertThat(item.reason()).contains("RETURNING"))
                .allSatisfy(item -> assertThat(item.convertedSql())
                        .doesNotContain("dm_adapter_clob_value_"));
        assertThat(Files.readString(sqlRootOut.resolve("ddl.sql"))).contains(value);
        assertThat(Files.readString(sqlRootOut.resolve("block.sql"))).contains(value);
    }

    @Test
    void convertsNestedMysqlBeginLabelsInsideProcedure() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE report_procedure(IN salaryMonth DATE)
                BEGIN
                  report_procedure: BEGIN
                    IF salaryMonth IS NULL THEN
                        LEAVE report_procedure;
                    END IF;
                  END report_procedure;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-hr",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE report_procedure(salaryMonth IN DATE) AS")
                .contains("RETURN;")
                .doesNotContain("report_procedure: BEGIN")
                .doesNotContain("LEAVE report_procedure")
                .doesNotContain("END report_procedure");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_LOCAL_LABEL_TO_RETURN_RULE));
    }

    @Test
    void convertsMysqlWhileLoopLabelsAndControlTransfers() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE loop_demo()
                BEGIN
                    DECLARE i INT DEFAULT 0;
                    my_loop: WHILE i < 3 DO
                        SET i = i + 1;
                        IF i = 1 THEN
                            ITERATE my_loop;
                        END IF;
                        IF i = 2 THEN
                            LEAVE my_loop;
                        END IF;
                    END WHILE my_loop;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("<<my_loop>>")
                .contains("WHILE i < 3 LOOP")
                .contains("CONTINUE my_loop;")
                .contains("EXIT my_loop;")
                .contains("END LOOP my_loop;")
                .doesNotContain("my_loop:");
    }

    @Test
    void convertsClobEmptyStringChecksInsideProcedureToLobLengthChecks() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE update_report(IN payload LONGTEXT, IN title VARCHAR(100))
                BEGIN
                    DECLARE localContent TEXT DEFAULT '';
                    IF payload <> '' THEN
                        SET localContent = payload;
                    END IF;
                    IF localContent != '' THEN
                        SET localContent = CONCAT(localContent, 'x');
                    END IF;
                    IF title <> '' THEN
                        SET title = CONCAT(title, 'x');
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-hr",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("payload IS NOT NULL AND DBMS_LOB.GETLENGTH(payload) > 0")
                .contains("localContent IS NOT NULL AND DBMS_LOB.GETLENGTH(localContent) > 0")
                .contains("dm_title VARCHAR(100);")
                .contains("dm_title := title;")
                .contains("IF dm_title <> '' THEN")
                .contains("localContent := payload;")
                .contains("localContent := CONCAT(localContent, 'x');")
                .contains("dm_title := CONCAT(dm_title, 'x');");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.DM_PROCEDURE_CLOB_EMPTY_STRING_CHECK_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_ASSIGNED_IN_PARAM_TO_LOCAL_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_LOCAL_SET_TO_ASSIGNMENT_RULE
                        ));
    }

    @Test
    void convertsMysqlProcedureAddUniqueIndexDdlToCreateUniqueIndex() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE add_unique_index()
                BEGIN
                    IF NOT EXISTS (
                        SELECT INDEX_NAME FROM information_schema.STATISTICS
                        WHERE table_schema = database()
                          AND table_name = 'sample_table'
                          AND index_name = 'uk_user_date'
                    ) THEN
                        ALTER TABLE sample_table ADD UNIQUE INDEX uk_user_date (userId, workDate);
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-hr",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("FROM ALL_IND_COLUMNS C")
                .contains("AND EXISTS (")
                .contains("I.UNIQUENESS = 'UNIQUE'")
                .contains(") = 2")
                .contains("C.COLUMN_POSITION = 1")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('userId')")
                .contains("C.COLUMN_POSITION = 2")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('workDate')")
                .contains("EXECUTE IMMEDIATE 'CREATE UNIQUE INDEX sample_table_uk_user_date ON sample_table (userId, workDate)'")
                .doesNotContain("INDEX_NAME = 'sample_table_uk_user_date'")
                .doesNotContain("ADD UNIQUE INDEX");
    }

    @Test
    void convertsGuardedMysqlOnlineAddIndexWithoutLosingDefinitionCheck() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_add_index()
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_event'
                          AND INDEX_NAME = 'idx_event') THEN
                        ALTER TABLE sample_event ADD INDEX idx_event (tenant_id, kind, state, created_at DESC),
                            ALGORITHM=INPLACE,
                            LOCK=NONE;
                    END IF;
                END$$
                DELIMITER ;
                CALL sample_add_index();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX sample_event_idx_event"
                        + " ON sample_event (tenant_id, kind, state, created_at DESC) ONLINE'")
                .contains("FROM ALL_IND_COLUMNS C", "C.COLUMN_POSITION = 4", "UPPER(C.DESCEND) = 'DESC'")
                .doesNotContain("ADD INDEX", "ALGORITHM=", "LOCK=NONE", "INDEX_NAME = 'sample_event_idx_event'");
    }

    @Test
    void preservesMysqlIndexOptionsWithoutAnEquivalentOnlineConversion() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                ALTER TABLE sample_event ADD INDEX idx_event (tenant_id), ALGORITHM=COPY, LOCK=SHARED;
                ALTER TABLE sample_event ADD INDEX idx_x (kind), ADD INDEX idx_y (state), ALGORITHM=INPLACE, LOCK=NONE;
                """);

        assertThat(converted.report().manualReviewItems()).hasSize(2).allSatisfy(item ->
                assertThat(item.reason()).contains("ALGORITHM 或 LOCK"));
        assertThat(converted.sql()).contains("ALGORITHM=COPY, LOCK=SHARED",
                "ADD INDEX idx_y (state), ALGORITHM=INPLACE, LOCK=NONE").doesNotContain("CREATE INDEX");
    }

    @Test
    void convertsMysqlProcedureAddIndexUsingBtreeDdlToCreateIndex() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE add_card_id_index()
                BEGIN
                    IF NOT EXISTS (
                        SELECT INDEX_NAME FROM information_schema.STATISTICS
                        WHERE table_schema = database()
                          AND table_name = 'owner_car_month_card_info'
                          AND index_name = 'idx_card_id'
                    ) THEN
                        ALTER TABLE `owner_car_month_card_info` ADD INDEX `idx_card_id` (`card_id`) USING BTREE;
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-owner",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("FROM ALL_IND_COLUMNS C")
                .contains("AND EXISTS (")
                .contains("I.UNIQUENESS = 'NONUNIQUE'")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('card_id')")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX owner_car_month_card_info_idx_card_id ON `owner_car_month_card_info` (`card_id`)'")
                .doesNotContain("INDEX_NAME = 'owner_car_month_card_info_idx_card_id'")
                .doesNotContain("ADD INDEX")
                .doesNotContainIgnoringCase("USING BTREE");
    }

    @Test
    void replacesAlreadySchemaScopedProcedureIndexNameGuardWithDefinitionGuard() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE add_status_index()
                BEGIN
                    IF NOT EXISTS (
                        SELECT INDEX_NAME
                        FROM information_schema.STATISTICS
                        WHERE table_schema = database()
                          AND table_name = 'demo'
                          AND index_name = 'demo_idx_status'
                    ) THEN
                        ALTER TABLE demo ADD INDEX demo_idx_status (status DESC);
                    END IF;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("I.UNIQUENESS = 'NONUNIQUE'")
                .contains(") = 1")
                .contains("AND EXISTS (")
                .contains("C.COLUMN_POSITION = 1")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('status')")
                .contains("UPPER(C.DESCEND) = 'DESC'")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX demo_idx_status ON demo (status DESC)'")
                .doesNotContain("INDEX_NAME = 'demo_idx_status'");
    }

    @Test
    void splitsOneMultiIndexNameGuardIntoIndependentDefinitionGuards() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE add_demo_indexes()
                BEGIN
                    IF NOT EXISTS (
                        SELECT INDEX_NAME
                        FROM information_schema.STATISTICS
                        WHERE table_schema = database()
                          AND table_name = 'demo'
                          AND index_name IN ('idx_code', 'idx_tenant')
                    ) THEN
                        ALTER TABLE demo ADD INDEX idx_code (code);
                        ALTER TABLE demo ADD INDEX idx_tenant (tenant_id DESC);
                    END IF;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("UPPER(C.COLUMN_NAME) = UPPER('code')")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('tenant_id')")
                .containsOnlyOnce("EXECUTE IMMEDIATE 'CREATE INDEX demo_idx_code ON demo (code)'")
                .containsOnlyOnce("EXECUTE IMMEDIATE 'CREATE INDEX demo_idx_tenant ON demo (tenant_id DESC)'")
                .contains("UPPER(C.DESCEND) = 'DESC'")
                .doesNotContainIgnoringCase("INDEX_NAME IN ('idx_code', 'idx_tenant')");
    }

    @Test
    void normalizesStandaloneMysqlIndexDdlAndPreservesQuotedTextColumnInsideProcedure() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE repair_message_indexes()
                BEGIN
                    DROP INDEX idx_old ON ns_message;
                    CREATE INDEX `idx_enter_org_seq`
                        ON `ns_message` (`enterpriseId`, `organizationId`, `seqNumber`) USING BTREE;
                    CREATE INDEX idx_content
                        ON ns_message (`content`(255));
                    ALTER TABLE ns_message MODIFY COLUMN `text` longtext COMMENT 'text stays an identifier';
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-opinion",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("SELECT COUNT(*) INTO dm_adapter_drop_index_exists")
                .contains("FROM ALL_INDEXES")
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID);")
                .contains("OWNER = dm_adapter_schema")
                .contains("UPPER(INDEX_NAME) = UPPER('ns_message_idx_old')")
                .contains("IF dm_adapter_drop_index_exists > 0 THEN")
                .contains("EXECUTE IMMEDIATE 'DROP INDEX ns_message_idx_old'")
                .contains("EXECUTE IMMEDIATE ('CREATE INDEX ns_message_idx_enter_org_seq")
                .contains("ON `ns_message` (`enterpriseId`, `organizationId`, `seqNumber`)'")
                .contains("EXECUTE IMMEDIATE ('CREATE INDEX ns_message_idx_content")
                .contains("ON ns_message (CAST(SUBSTR(`content`, 1, 255) AS VARCHAR(255)))'")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE ns_message MODIFY `text` CLOB NULL'")
                .doesNotContain("MODIFY `CLOB`")
                .doesNotContainIgnoringCase("USING BTREE");
    }

    @Test
    void convertsMysqlPrefixIndexToDamengFunctionIndex() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE add_prefix_index()
                BEGIN
                    IF NOT EXISTS (
                        SELECT 1 FROM information_schema.statistics
                        WHERE table_schema = database()
                          AND table_name = 'sample_dictionaryitem'
                          AND index_name = 'idx_item_code'
                    ) THEN
                        ALTER TABLE sample_dictionaryitem
                            ADD INDEX idx_item_code (dictionary_id, item_code(254));
                    END IF;
                END$$
                DELIMITER ;
                CALL add_prefix_index();
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewItems()).isEmpty();
        assertThat(report.validationSuccessCount()).isEqualTo(2);
        assertThat(report.validationFailureCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE add_prefix_index() AS")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX sample_dictionaryitem_idx_item_code"
                        + " ON sample_dictionaryitem (dictionary_id,"
                        + " CAST(SUBSTR(item_code, 1, 254) AS VARCHAR(254)))'")
                .doesNotContain("ADD INDEX")
                .doesNotContain("item_code(254)");
    }

    @Test
    void convertsMysqlPrefixIndexWhenColumnTypeGuardLimitsItToVarcharColumns() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE add_prefix_index()
                BEGIN
                    IF NOT EXISTS (
                        SELECT 1 FROM information_schema.statistics
                        WHERE table_schema = database()
                          AND table_name = 'sample_dictionaryitem'
                          AND index_name = 'idx_item_code'
                    ) AND EXISTS (
                        SELECT 1 FROM information_schema.columns
                        WHERE table_schema = database()
                          AND table_name = 'sample_dictionaryitem'
                          AND column_name = 'item_code'
                          AND data_type IN ('char', 'varchar')
                    ) THEN
                        ALTER TABLE sample_dictionaryitem
                            ADD INDEX idx_item_code (dictionary_id, item_code(254));
                    END IF;
                END$$
                DELIMITER ;
                CALL add_prefix_index();
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewItems()).isEmpty();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE add_prefix_index() AS")
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID);")
                .contains("dm_adapter_exists INT;")
                .contains("dm_adapter_exists_2 INT;")
                .contains("ALL_IND_COLUMNS")
                .contains("ALL_TAB_COLUMNS")
                .contains("UPPER(DATA_TYPE) IN ('CHAR', 'VARCHAR')")
                .contains("IF dm_adapter_exists = 0 AND dm_adapter_exists_2 > 0 THEN")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX sample_dictionaryitem_idx_item_code"
                        + " ON sample_dictionaryitem (dictionary_id,"
                        + " CAST(SUBSTR(item_code, 1, 254) AS VARCHAR(254)))'")
                .doesNotContain("information_schema")
                .doesNotContain("item_code(254)");
    }

    @Test
    void convertsSimpleMysqlDateEndTriggersToDamengSyntax() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("trigger.sql"), """
                DROP TRIGGER IF EXISTS trg_card_end_date_insert;
                DELIMITER //
                CREATE TRIGGER trg_card_end_date_insert
                    BEFORE INSERT ON owner_car_month_card_info
                    FOR EACH ROW
                BEGIN
                    IF NEW.card_end_date IS NOT NULL THEN
                        SET NEW.card_end_date = CONCAT(DATE(NEW.card_end_date), ' 23:59:59');
                    END IF;
                END //
                DELIMITER ;

                DROP TRIGGER IF EXISTS trg_card_end_date_update;
                DELIMITER //
                CREATE TRIGGER trg_card_end_date_update
                    BEFORE UPDATE ON owner_car_month_card_info
                    FOR EACH ROW
                BEGIN
                    IF NEW.card_end_date IS NOT NULL THEN
                        SET NEW.card_end_date = CONCAT(DATE(NEW.card_end_date), ' 23:59:59');
                    END IF;
                END //
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-owner",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("trigger.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE TRIGGER trg_card_end_date_insert")
                .contains("CREATE OR REPLACE TRIGGER trg_card_end_date_update")
                .contains("IF :NEW.card_end_date IS NOT NULL THEN")
                .contains(":NEW.card_end_date := TO_TIMESTAMP(TO_CHAR(:NEW.card_end_date, 'YYYY-MM-DD') || ' 23:59:59', 'YYYY-MM-DD HH24:MI:SS');")
                .contains("\n/")
                .doesNotContain("SET NEW.card_end_date")
                .doesNotContain("CONCAT(DATE(NEW.card_end_date)");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SIMPLE_DATE_END_TRIGGER_TO_DM_RULE));
    }

    @Test
    void convertsSimpleMysqlRowHistoryTriggersToDamengSyntax() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("trigger-history.sql"), """
                DROP TRIGGER IF EXISTS after_update_projectStatusValue;
                DELIMITER $$
                CREATE TRIGGER after_update_projectStatusValue AFTER UPDATE ON ns_plan_project FOR EACH ROW
                BEGIN
                    if (Old.projectStatusValue != new.projectStatusValue) then
                        insert into ns_plan_projectStatusChangeHistory(enterpriseId,organizationId,projectId,oldProjectStatus,newProjectStatus) VALUES(Old.enterpriseId,Old.organizationId,Old.projectVersionId,Old.projectStatusValue,new.projectStatusValue);
                    end if;
                END $$
                DELIMITER ;

                DROP TRIGGER IF EXISTS after_insert_projectStatusValue;
                DELIMITER $$
                CREATE TRIGGER after_insert_projectStatusValue AFTER INSERT ON ns_plan_project FOR EACH ROW
                BEGIN
                    if (new.projectVersionId = 0) then
                        insert into ns_plan_projectStatusChangeHistory(enterpriseId,organizationId,projectId,oldProjectStatus,newProjectStatus) VALUES(new.enterpriseId,new.organizationId,new.id,0,new.projectStatusValue);
                    else
                        insert into ns_plan_projectStatusChangeHistory(enterpriseId,organizationId,projectId,oldProjectStatus,newProjectStatus) VALUES(new.enterpriseId,new.organizationId,new.projectVersionId,0,new.projectStatusValue);
                    end if;
                END $$
                DELIMITER ;

                DROP TRIGGER IF EXISTS after_update_signStatusValue;
                DELIMITER $$
                CREATE TRIGGER after_update_signStatusValue AFTER UPDATE ON ns_plan_project FOR EACH ROW
                BEGIN
                    if (Old.signStatusValue != new.signStatusValue) then insert into ns_plan_signStatusChangeHistory(enterpriseId,organizationId,projectId,oldSignStatus,newSignStatus) VALUES(Old.enterpriseId,Old.organizationId,Old.projectVersionId,Old.signStatusValue,new.signStatusValue); end if;
                END $$
                DELIMITER ;

                DROP TRIGGER IF EXISTS after_insert_signStatusValue;
                DELIMITER $$
                CREATE TRIGGER after_insert_signStatusValue AFTER INSERT ON ns_plan_project FOR EACH ROW
                BEGIN
                    if (new.projectVersionId = 0) then
                        insert into ns_plan_signStatusChangeHistory(enterpriseId,organizationId,projectId,oldSignStatus,newSignStatus) VALUES(new.enterpriseId,new.organizationId,new.id,0,new.signStatusValue);
                    else
                        insert into ns_plan_signStatusChangeHistory(enterpriseId,organizationId,projectId,oldSignStatus,newSignStatus) VALUES(new.enterpriseId,new.organizationId,new.projectVersionId,0,new.signStatusValue);
                    end if;
                END $$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-owner",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("trigger-history.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE TRIGGER after_update_projectStatusValue")
                .contains("CREATE OR REPLACE TRIGGER after_insert_projectStatusValue")
                .contains("CREATE OR REPLACE TRIGGER after_update_signStatusValue")
                .contains("CREATE OR REPLACE TRIGGER after_insert_signStatusValue")
                .contains("if (:OLD.projectStatusValue <> :NEW.projectStatusValue) then")
                .contains("if (:OLD.signStatusValue <> :NEW.signStatusValue) then")
                .contains("if (:NEW.projectVersionId = 0) then")
                .contains("VALUES(:OLD.enterpriseId,:OLD.organizationId,:OLD.projectVersionId")
                .contains("VALUES(:NEW.enterpriseId,:NEW.organizationId,:NEW.id")
                .contains("\n/")
                .doesNotContain("DELIMITER", " != ");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SIMPLE_ROW_HISTORY_TRIGGER_TO_DM_RULE));
    }

    @Test
    void preservesTriggerCommentsAndLiteralsAndKeepsConvertedTriggerIdempotent() throws Exception {
        Path firstRoot = tempDir.resolve("first/v2");
        Path firstOutput = tempDir.resolve("first/v2-dm");
        write(firstRoot.resolve("trigger.sql"), """
                DELIMITER //
                CREATE TRIGGER audit_status_update AFTER UPDATE ON source_table FOR EACH ROW
                BEGIN
                    IF OLD.status != NEW.status THEN
                        /* OLD.comment != NEW.comment */
                        INSERT INTO audit_table(message, old_status, new_status)
                        VALUES('OLD.value != NEW.value', OLD.status, NEW.status);
                    END IF;
                END //
                DELIMITER ;
                """);

        SqlScriptMigrationReport firstReport = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir.resolve("first"),
                        firstRoot,
                        firstOutput,
                        false,
                        "sample-owner",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );
        String firstConverted = Files.readString(firstOutput.resolve("trigger.sql"));
        assertThat(firstReport.manualReviewSqlCount()).isZero();
        assertThat(firstConverted)
                .contains("/* OLD.comment != NEW.comment */")
                .contains("'OLD.value != NEW.value'")
                .contains("IF :OLD.status <> :NEW.status THEN")
                .contains("VALUES('OLD.value != NEW.value', :OLD.status, :NEW.status)")
                .doesNotContain("::OLD", "::NEW");

        Path secondRoot = tempDir.resolve("second/v2");
        Path secondOutput = tempDir.resolve("second/v2-dm");
        write(secondRoot.resolve("trigger.sql"), firstConverted);
        SqlScriptMigrationReport secondReport = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir.resolve("second"),
                        secondRoot,
                        secondOutput,
                        false,
                        "sample-owner",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        assertThat(secondReport.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(secondOutput.resolve("trigger.sql"))).isEqualTo(firstConverted);
    }

    @Test
    void keepsUnsupportedRowTriggersForManualReview() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("unsafe-trigger.sql"), """
                DELIMITER //
                CREATE TRIGGER invalid_insert_history AFTER INSERT ON source_table FOR EACH ROW
                BEGIN
                    IF OLD.status != NEW.status THEN
                        INSERT INTO audit_table(old_status, new_status) VALUES(OLD.status, NEW.status);
                    END IF;
                END //

                CREATE TRIGGER mismatched_history AFTER UPDATE ON source_table FOR EACH ROW
                BEGIN
                    IF OLD.status != NEW.status THEN
                        INSERT INTO audit_table(old_status, new_status) VALUES(NEW.status);
                    END IF;
                END //

                CREATE TRIGGER complex_history AFTER UPDATE ON source_table FOR EACH ROW
                BEGIN
                    DECLARE audit_count INT;
                    IF OLD.status != NEW.status THEN
                        INSERT INTO audit_table(old_status, new_status) VALUES(OLD.status, NEW.status);
                    END IF;
                END //
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-owner",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("unsafe-trigger.sql"));
        assertThat(report.manualReviewSqlCount()).isEqualTo(3);
        assertThat(report.manualReviewItems()).hasSize(3);
        assertThat(report.manualReviewItems().get(0).reason()).contains("Trigger syntax differs");
        assertThat(report.manualReviewItems().get(1).reason()).contains("ORIGINAL_SQL_INSERT_VALUE_COUNT");
        assertThat(report.manualReviewItems().get(2).reason()).contains("Trigger syntax differs");
        assertThat(converted)
                .contains("CREATE TRIGGER invalid_insert_history")
                .contains("CREATE TRIGGER mismatched_history")
                .contains("CREATE TRIGGER complex_history")
                .doesNotContain("CREATE OR REPLACE TRIGGER");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .doesNotContain(SqlScriptMigrator.MYSQL_SIMPLE_ROW_HISTORY_TRIGGER_TO_DM_RULE));
    }

    @Test
    void synchronizesLegacyAndScopedNamesInsideMultiIndexAlterGuard() throws Exception {
        SqlScriptMigrator subject = migrator(new RecordingValidator());
        Method method = SqlScriptMigrator.class.getDeclaredMethod(
                "synchronizeSchemaScopedIndexNames",
                String.class
        );
        method.setAccessible(true);
        String converted = (String) method.invoke(subject, """
                IF EXISTS (
                    SELECT 1
                    FROM information_schema.statistics s
                    WHERE s.TABLE_SCHEMA = DATABASE()
                      AND s.TABLE_NAME = 'sample_table'
                      AND s.INDEX_NAME = 'uk_user_date'
                      AND s.NON_UNIQUE = 0
                    GROUP BY s.TABLE_SCHEMA, s.TABLE_NAME, s.INDEX_NAME
                    HAVING GROUP_CONCAT(s.COLUMN_NAME ORDER BY s.SEQ_IN_INDEX SEPARATOR ',') = 'user_id'
                ) THEN
                    ALTER TABLE sample_table
                        DROP INDEX uk_user_date,
                        ADD UNIQUE KEY uk_user_date (user_id, work_date);
                END IF;
                """);

        assertThat(converted)
                .contains("UPPER(s.INDEX_NAME) IN (UPPER('uk_user_date'), UPPER('sample_table_uk_user_date'))");
    }

    @Test
    void convertsSingleMysqlProcedureAlterTableDropIndexToDamengGuard() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE drop_old_index()
                BEGIN
                    IF EXISTS (
                        SELECT INDEX_NAME
                        FROM information_schema.statistics
                        WHERE table_schema = DATABASE()
                          AND table_name = 'ns_my_backlog'
                          AND index_name = 'idx_category'
                    ) THEN
                        ALTER TABLE ns_my_backlog DROP INDEX idx_category;
                    END IF;
                END;
                /
                CALL drop_old_index();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("FROM ALL_CONSTRAINTS")
                .contains("UPPER(CONSTRAINT_NAME) = UPPER('idx_category')")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE ns_my_backlog DROP CONSTRAINT idx_category'")
                .contains("UPPER(INDEX_NAME) = UPPER('ns_my_backlog_idx_category')")
                .contains("EXECUTE IMMEDIATE 'DROP INDEX idx_category'")
                .contains("EXECUTE IMMEDIATE 'DROP INDEX ns_my_backlog_idx_category'")
                .doesNotContain("EXECUTE IMMEDIATE 'ALTER TABLE ns_my_backlog DROP INDEX idx_category'");
    }

    @Test
    void convertsMysqlProcedureDropAndAddUniqueIndexAlterToSeparateDamengIndexDdl() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE fix_unique_index()
                BEGIN
                    IF EXISTS (
                        SELECT 1
                          FROM information_schema.statistics s
                         WHERE s.TABLE_SCHEMA = DATABASE()
                           AND s.TABLE_NAME = 'sample_table'
                           AND s.INDEX_NAME = 'uk_user_date'
                           AND s.NON_UNIQUE = 0
                         GROUP BY s.TABLE_SCHEMA, s.TABLE_NAME, s.INDEX_NAME
                        HAVING GROUP_CONCAT(s.COLUMN_NAME ORDER BY s.SEQ_IN_INDEX SEPARATOR ',') = 'user_id'
                    ) THEN
                        ALTER TABLE sample_table
                            DROP INDEX uk_user_date,
                            ADD UNIQUE KEY uk_user_date (user_id, work_date);
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("FROM ALL_INDEXES I")
                .contains("JOIN ALL_IND_COLUMNS C")
                .contains("C.COLUMN_POSITION AS SEQ_IN_INDEX")
                .contains("CASE WHEN I.UNIQUENESS = 'UNIQUE' THEN 0 ELSE 1 END AS NON_UNIQUE")
                .contains("HAVING LISTAGG(s.COLUMN_NAME, ',') WITHIN GROUP (ORDER BY s.SEQ_IN_INDEX) = 'user_id'")
                .contains("UPPER(s.INDEX_NAME) IN (UPPER('uk_user_date'), UPPER('sample_table_uk_user_date'))")
                .contains("FROM ALL_CONSTRAINTS")
                .contains("UPPER(CONSTRAINT_NAME) = UPPER('uk_user_date')")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE sample_table DROP CONSTRAINT uk_user_date';")
                .contains("EXECUTE IMMEDIATE 'DROP INDEX uk_user_date';")
                .contains("UPPER(CONSTRAINT_NAME) = UPPER('sample_table_uk_user_date')")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE sample_table DROP CONSTRAINT sample_table_uk_user_date';")
                .contains("EXECUTE IMMEDIATE 'DROP INDEX sample_table_uk_user_date';")
                .contains("EXECUTE IMMEDIATE 'CREATE UNIQUE INDEX sample_table_uk_user_date ON sample_table (user_id, work_date)'")
                .doesNotContain("DROP INDEX uk_user_date,")
                .doesNotContain("ADD UNIQUE KEY");
    }

    @Test
    void renamesProcedureWhenProcedureNameConflictsWithTableReference() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                DROP PROCEDURE IF EXISTS sample_dictionary_item$$
                CREATE PROCEDURE sample_dictionary_item()
                BEGIN
                    IF NOT EXISTS (
                        SELECT 1 FROM sample_dictionary_item WHERE code = 'nation'
                    ) THEN
                        INSERT INTO sample_dictionary_item(code, name) VALUES ('nation', 'Nation');
                    END IF;
                END$$
                CALL sample_dictionary_item()$$
                DROP PROCEDURE IF EXISTS sample_dictionary_item$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("DECLARE")
                .contains("FROM sample_dictionary_item")
                .contains("INSERT INTO sample_dictionary_item")
                .doesNotContain("CREATE OR REPLACE PROCEDURE")
                .doesNotContain("CALL dm_adapter_proc_sample_dictionary_item")
                .doesNotContain("DROP PROCEDURE IF EXISTS");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.MYSQL_PROCEDURE_OBJECT_NAME_CONFLICT_RENAME_RULE,
                                SqlScriptMigrator.DM_TRANSIENT_PROCEDURE_TO_ANONYMOUS_BLOCK_RULE
                        ));
    }

    @Test
    void narrowsSystemMetadataScalarIdSubqueriesToDeterministicValue() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE ns_salary_query_UPDATE_SQL()
                BEGIN
                    INSERT INTO ns_core_form(resource_id, func_id)
                    SELECT (SELECT id from ns_core_resourcetable where JE_CORE_RESOURCETABLE_ID='r'
                                AND (enterprise_id, organization_id) in ((t.enterprise_id,t.organization_id))),
                           (SELECT `id` from `ns_core_funcinfo` where JE_CORE_FUNCINFO_ID='f'
                                AND (enterprise_id, organization_id) in ((t.enterprise_id,t.organization_id)))
                    FROM tmp_enterprise_orgid t
                    WHERE t.id IN (SELECT id from ns_core_funcinfo where enabled = 1);
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("(SELECT min(id) from ns_core_resourcetable where JE_CORE_RESOURCETABLE_ID='r'")
                .contains("(SELECT min(id) from `ns_core_funcinfo` where JE_CORE_FUNCINFO_ID='f'")
                .contains("IN (SELECT id from ns_core_funcinfo where enabled = 1)");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SYSTEM_METADATA_SCALAR_ID_TO_MIN_RULE));
    }

    @Test
    void convertsMysqlDynamicPrepareSignalAndMysqlNumericDdlTypesInsideProcedure() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc(IN p_payload longtext, OUT p_result mediumtext)
                BEGIN
                    DECLARE current_length INT DEFAULT 0;
                    DECLARE note TEXT;
                    SET SESSION group_concat_max_len=102400;
                    SET @sql = NULL;
                    IF current_length IS NULL THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'missing column';
                    END IF;
                    SET @sql = CONCAT('select 1');
                    PREPARE stmt FROM @sql;
                    EXECUTE stmt;
                    DEALLOCATE PREPARE stmt;
                    ALTER TABLE ns_workclass_set MODIFY `day` double(18, 4) NULL DEFAULT NULL;
                    SET p_result = p_payload;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-hr",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE demo_proc(p_payload IN CLOB, p_result OUT CLOB) AS")
                .contains("current_length INT := 0;")
                .contains("note CLOB;")
                .contains("NULL;")
                .contains("dm_sql VARCHAR(4000);")
                .contains("dm_sql := NULL;")
                .contains("dm_sql := 'select 1';")
                .contains("RAISE_APPLICATION_ERROR(-20000, 'missing column');")
                .contains("EXECUTE IMMEDIATE dm_sql;")
                .contains("p_result := p_payload;")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE ns_workclass_set MODIFY `day` DECIMAL(18, 4) NULL DEFAULT NULL';")
                .doesNotContain("group_concat_max_len")
                .doesNotContain("PREPARE stmt")
                .doesNotContain("SIGNAL SQLSTATE")
                .doesNotContain("@sql");
    }

    @Test
    void convertsProcedureDdlWithLocalVariablesToDynamicSqlExpression() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc(IN p_code varchar(64))
                label_exit:BEGIN
                    DECLARE enterpriseId bigint(20);
                    DECLARE `stop` int DEFAULT 0;
                    DECLARE enterprise_cursor CURSOR FOR SELECT 1;
                    DECLARE CONTINUE HANDLER FOR SQLSTATE '02000' SET `stop`=1;
                    SET @resource_code = p_code;
                    CREATE TEMPORARY TABLE IF NOT EXISTS tmp_demo
                    SELECT id
                    FROM ns_core_resourcebutton
                    WHERE RESOURCEBUTTON_CODE = @resource_code
                      AND RESOURCEBUTTON_FUNCINFO_ID = p_code;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("enterpriseId bigint;")
                .contains("stop int := 0;")
                .doesNotContain("DECLARE enterprise_cursor CURSOR")
                .doesNotContain("DECLARE CONTINUE HANDLER")
                .contains("dm_resource_code VARCHAR(4000);")
                .contains("dm_resource_code := p_code;")
                .contains("INSERT INTO tmp_demo (id) SELECT id")
                .contains("RESOURCEBUTTON_CODE = dm_resource_code")
                .contains("RESOURCEBUTTON_FUNCINFO_ID = p_code")
                .doesNotContain("EXECUTE IMMEDIATE 'CREATE TABLE tmp_demo");
    }

    @Test
    void castsJsonTextAssignmentWhenLocalProcedureVariableNeedsNativeType() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("json-numeric-variable.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_json_numeric(IN payload JSON)
                BEGIN
                    DECLARE v_order int;
                    DECLARE v_timestamp timestamp;
                    DECLARE v_date date;
                    DECLARE v_name varchar(255);
                    SET v_order = JSON_UNQUOTE(JSON_EXTRACT(payload, '$[0].syOrderindex'));
                    SET v_timestamp = JSON_UNQUOTE(JSON_EXTRACT(payload, '$[0].timestamp'));
                    SET v_date = JSON_UNQUOTE(JSON_EXTRACT(payload, '$[0].date'));
                    SET v_name = JSON_UNQUOTE(JSON_EXTRACT(payload, '$[0].name'));
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("json-numeric-variable.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("v_order int;")
                .contains("v_order := TO_NUMBER(NULLIF(NULLIF(TRIM(CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$[0].syOrderindex')) AS VARCHAR(4000))), ''), 'null'));")
                .contains("v_timestamp timestamp;")
                .contains("v_timestamp := TO_TIMESTAMP(NULLIF(NULLIF(TRIM(CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$[0].timestamp')) AS VARCHAR(4000))), ''), 'null'));")
                .contains("v_date date;")
                .contains("v_date := TO_DATE(NULLIF(NULLIF(TRIM(CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$[0].date')) AS VARCHAR(4000))), ''), 'null'));")
                .contains("v_name varchar(255);")
                .contains("v_name := CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$[0].name')) AS VARCHAR(4000));");
    }

    @Test
    void keepsJsonScalarVersionTextAsVarcharBeforeUnsignedCast() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_version(IN p_items JSON)
                BEGIN
                    DECLARE v_item LONGTEXT;
                    DECLARE v_version_text TEXT;
                    DECLARE v_confirm_text TEXT;
                    DECLARE v_version INT;
                    DECLARE v_confirm INT;
                    SET v_item = JSON_EXTRACT(p_items, '$[0]');
                    SET v_version_text = NULLIF(JSON_UNQUOTE(JSON_EXTRACT(v_item, '$.ver')), 'null');
                    IF v_version_text IS NULL THEN
                        SET v_version = 2;
                    ELSE
                        IF v_version_text NOT REGEXP '^[0-9]+$' OR CHAR_LENGTH(v_version_text) > 10
                            OR CAST(v_version_text AS UNSIGNED) > 2147483647 THEN
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'invalid version';
                        END IF;
                        SET v_version = CAST(v_version_text AS UNSIGNED);
                    END IF;
                    SET v_confirm_text = NULLIF(JSON_UNQUOTE(JSON_EXTRACT(v_item, '$.confirm')), 'null');
                    IF v_confirm_text IS NOT NULL AND v_confirm_text NOT IN ('0', '1') THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'invalid confirmation';
                    END IF;
                    SET v_confirm = COALESCE(CAST(v_confirm_text AS UNSIGNED), 0);
                    SELECT v_version AS sample_version, v_confirm AS sample_confirm;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("p_items IN JSON", "v_item CLOB;", "v_version_text VARCHAR(4000);", "v_confirm_text VARCHAR(4000);")
                .contains("v_version_text := NULLIF(CAST(JSON_UNQUOTE(JSON_EXTRACT(v_item, '$.ver')) AS VARCHAR(4000)), 'null');")
                .contains("v_version := 2;", "CAST(v_version_text AS BIGINT) > 2147483647",
                        "v_version := CAST(v_version_text AS BIGINT);", "v_confirm_text NOT IN ('0', '1')",
                        "v_confirm := COALESCE(CAST(v_confirm_text AS BIGINT), 0);")
                .doesNotContain("v_version_text CLOB");
    }

    @Test
    void preservesJsonScalarLocalWithAnotherWriteForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_version(IN p_items JSON, IN p_override LONGTEXT)
                BEGIN
                    DECLARE v_version_text TEXT;
                    DECLARE v_version INT;
                    SET v_version_text = NULLIF(JSON_UNQUOTE(JSON_EXTRACT(p_items, '$.ver')), 'null');
                    IF p_override IS NOT NULL THEN
                        SET v_version_text = p_override;
                    END IF;
                    SET v_version = CAST(v_version_text AS UNSIGNED);
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).contains("JSON 标量 CLOB 局部变量"));
        assertThat(converted.sql()).contains("DECLARE v_version_text TEXT;")
                .contains("SET v_version_text = p_override;")
                .doesNotContain("v_version_text VARCHAR(4000)");
    }

    @Test
    void formatsProcedureJsonSetTimestampValuesForDamengJsonSerialization() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("json-timestamp.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_json_timestamp()
                BEGIN
                    DECLARE dm_log_json varchar(4000);
                    SET dm_log_json = JSON_SET(dm_log_json, '$.timestamp', CURRENT_TIMESTAMP(3));
                    SET dm_log_json = JSON_SET(dm_log_json, '$.done', 1, '$.finishedAt', NOW());
                    SET dm_log_json = 'JSON_SET(dm_log_json, ''$.timestamp'', CURRENT_TIMESTAMP(3))';
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("json-timestamp.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("dm_log_json := JSON_SET(dm_log_json, '$.timestamp', TO_CHAR(CURRENT_TIMESTAMP(3), 'YYYY-MM-DD HH24:MI:SS.FF3'));")
                .contains("dm_log_json := JSON_SET(dm_log_json, '$.done', 1, '$.finishedAt', TO_CHAR(NOW(), 'YYYY-MM-DD HH24:MI:SS.FF3'));")
                .contains("dm_log_json := 'JSON_SET(dm_log_json, ''$.timestamp'', CURRENT_TIMESTAMP(3))';");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_JSON_TIMESTAMP_TO_CHAR_RULE));
    }

    @Test
    void convertsMysqlQuoteCallsInsideProcedureToDmLiteralExpression() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("quote.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_quote()
                BEGIN
                    DECLARE v_name varchar(255);
                    DECLARE v_order int;
                    DECLARE dm_sql varchar(4000);
                    SET v_name = 'a';
                    SET v_order = 1;
                    SET dm_sql = CONCAT('insert into t values (', QUOTE(v_name), ',', QUOTE(v_order), ')');
                    SET dm_sql = 'QUOTE(v_name)';
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("quote.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CASE WHEN v_name IS NULL THEN 'NULL' ELSE '''' || REPLACE(CAST(v_name AS VARCHAR(4000)), '''', '''''') || '''' END")
                .contains("CASE WHEN v_order IS NULL THEN 'NULL' ELSE '''' || REPLACE(CAST(v_order AS VARCHAR(4000)), '''', '''''') || '''' END")
                .contains("dm_sql := 'QUOTE(v_name)';")
                .doesNotContain("QUOTE(v_name),")
                .doesNotContain("QUOTE(v_order)");
    }

    @Test
    void convertsMysqlDateAndTimeFunctionsInsideProcedureForDameng() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("date-time.sql"), """
                DELIMITER $$
                CREATE PROCEDURE fix_card_end_date_to_235959()
                BEGIN
                    UPDATE owner_car_month_card_info
                    SET card_end_date = CONCAT(DATE(card_end_date), ' 23:59:59')
                    WHERE card_end_date IS NOT NULL
                      AND TIME(card_end_date) != '23:59:59';
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-owner",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("date-time.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("card_end_date = TO_TIMESTAMP(TO_CHAR(card_end_date, 'YYYY-MM-DD') || ' 23:59:59', 'YYYY-MM-DD HH24:MI:SS')")
                .contains("TO_CHAR(card_end_date, 'HH24:MI:SS') != '23:59:59'")
                .doesNotContain("CONCAT(DATE(card_end_date)")
                .doesNotContain("TIME(card_end_date)");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_DATE_TIME_TO_DM_RULE));
    }

    @Test
    void collapsesMysqlDoubledJsonQuoteEscapesInsideSqlStrings() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc()
                BEGIN
                    CALL batch_insert('[{"resourcecolumnTactics":"[{\\\\"label\\\\":\\\\"V9\\\\"}]"}]');
                    CALL batch_insert_ns_core_resourcecolumn('[
                {\\\"id\\\":\\\"1\\\",\\\"resourcecolumnTactics\\\":\\\"{\\\\\\\"label\\\\\\\":\\\\\\\"金额\\\\\\\"}\\\"}
                ]');
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("[{\\\"label\\\":\\\"V9\\\"}]")
                .contains("{\"id\":\"1\",\"resourcecolumnTactics\":\"{\\\"label\\\":\\\"金额\\\"}\"}")
                .doesNotContain("[{\\\\\\\"label");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_SQL_STRING_JSON_ESCAPE_TO_DM_RULE));
    }

    @Test
    void convertsResourceColumnBatchMergeToInsertOnly() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_insert_ns_core_resourcecolumn(input_json JSON)
                BEGIN
                    MERGE INTO ns_core_resourcecolumn c
                    USING (
                        SELECT 1 AS ENTERPRISE_ID,
                               2 AS ORGANIZATION_ID,
                               'col-1' AS JE_CORE_RESOURCECOLUMN_ID,
                               'demo' AS RESOURCECOLUMN_NAME
                    ) s
                    ON (c.ENTERPRISE_ID = s.ENTERPRISE_ID
                        AND c.ORGANIZATION_ID = s.ORGANIZATION_ID
                        AND c.JE_CORE_RESOURCECOLUMN_ID = s.JE_CORE_RESOURCECOLUMN_ID)
                    WHEN MATCHED THEN UPDATE SET
                        c.RESOURCECOLUMN_NAME = s.RESOURCECOLUMN_NAME,
                        c.sys_time = CURRENT_TIMESTAMP
                    WHEN NOT MATCHED THEN INSERT (
                        ENTERPRISE_ID, ORGANIZATION_ID, JE_CORE_RESOURCECOLUMN_ID, RESOURCECOLUMN_NAME, sys_time
                    ) VALUES (
                        s.ENTERPRISE_ID, s.ORGANIZATION_ID, s.JE_CORE_RESOURCECOLUMN_ID, s.RESOURCECOLUMN_NAME, CURRENT_TIMESTAMP
                    );
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("MERGE INTO ns_core_resourcecolumn c")
                .contains("WHEN NOT MATCHED THEN INSERT")
                .doesNotContain("WHEN MATCHED THEN UPDATE SET")
                .doesNotContain("c.RESOURCECOLUMN_NAME = s.RESOURCECOLUMN_NAME");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.DM_RESOURCECOLUMN_INSERT_ONLY_MERGE_RULE));
    }

    @Test
    void keepsSelectUserVariableAccumulatorForManualReview() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_proc()
                BEGIN
                    SELECT @rn := @rn + 1 AS row_num, id
                    FROM ns_core_role;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems())
                .singleElement()
                .satisfies(item -> assertThat(item.reason()).contains("@var"));
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("SELECT @rn := @rn + 1 AS row_num")
                .doesNotContain("dm_rn");
    }

    @Test
    void convertsCommonProcedureMetadataChecksToDamengSyntax() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE add_col()
                BEGIN
                    IF NOT EXISTS (
                        SELECT COLUMN_NAME FROM information_schema.COLUMNS
                        WHERE table_schema = (select database()) AND table_name = 'demo' AND column_name = 'code'
                          AND CHARACTER_MAXIMUM_LENGTH < 128
                          AND NUMERIC_SCALE = 0
                    ) THEN
                        alter table demo add code varchar(128) null comment '编码';
                    END IF;
                    IF NOT EXISTS (
                        SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.STATISTICS
                        WHERE table_name = 'demo' AND table_schema = (SELECT DATABASE()) AND INDEX_NAME = 'idx_demo_code'
                    ) THEN
                        ALTER TABLE demo ADD INDEX idx_demo_code (code(32));
                    END IF;
                    IF NOT EXISTS (
                        SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.STATISTICS
                        WHERE table_name = 'demo' AND table_schema = (SELECT DATABASE()) AND INDEX_NAME = 'idx_demo_title'
                    ) THEN
                        CREATE INDEX idx_demo_title ON demo(title(20));
                    END IF;
                    IF NOT EXISTS (
                        SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.STATISTICS
                        WHERE table_name = 'demo' AND table_schema = (SELECT DATABASE()) AND INDEX_NAME = 'amount'
                    ) THEN
                        ALTER TABLE demo ADD INDEX (amount);
                    END IF;
                    IF EXISTS (
                        SELECT COLUMN_NAME FROM information_schema.COLUMNS
                        WHERE table_schema = (select database()) AND table_name = 'demo' AND column_name = 'code'
                          AND is_nullable = 'YES'
                    ) THEN
                        alter table demo modify column code varchar(256) character set utf8mb3 collate utf8mb3_general_ci;
                    END IF;
                    IF EXISTS (
                        SELECT COLUMN_NAME FROM information_schema.COLUMNS
                        WHERE table_schema = (select database()) AND table_name = 'demo' AND column_name = 'amount'
                    ) THEN
                        alter table demo modify column amount decimal(14, 2) null, modify column tax decimal(14, 2) null;
                    END IF;
                    IF EXISTS (
                        SELECT 1 FROM information_schema.`TABLES`
                        WHERE table_schema = database() AND table_name = 'demo'
                    ) THEN
                        SELECT 1;
                    END IF;
                END$$
                DELIMITER ;
                CALL add_col();
                DROP PROCEDURE IF EXISTS add_col;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("ALL_TAB_COLUMNS")
                .contains("ALL_TABLES")
                .contains("FROM ALL_IND_COLUMNS C")
                .contains("FROM ALL_IND_EXPRESSIONS E")
                .contains("CREATE OR REPLACE PROCEDURE add_col() AS")
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID);")
                .contains("I.OWNER = dm_adapter_schema")
                .contains("OWNER = dm_adapter_schema")
                .contains("CALL add_col()")
                .contains(") = 1")
                .contains("UPPER(COLUMN_NAME) = UPPER('code')")
                .contains("NULLABLE = 'YES'")
                .contains("CHAR_LENGTH")
                .contains("DATA_SCALE")
                .contains("dm_adapter_exists INT;")
                .contains("SELECT COUNT(*) INTO dm_adapter_exists FROM (")
                .contains("IF dm_adapter_exists = 0 THEN")
                .contains("IF dm_adapter_exists_5 > 0 THEN")
                .contains("EXECUTE IMMEDIATE 'alter table demo add code VARCHAR(128 CHAR) null'")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX demo_idx_demo_code"
                        + " ON demo (CAST(SUBSTR(code, 1, 32) AS VARCHAR(32)))'")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX demo_idx_demo_title"
                        + " ON demo (CAST(SUBSTR(title, 1, 20) AS VARCHAR(20)))'")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX demo_amount ON demo (amount)'")
                .contains("EXECUTE IMMEDIATE 'alter table demo MODIFY code VARCHAR(256 CHAR) NULL'")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE demo MODIFY amount decimal(14, 2) null';")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE demo MODIFY tax decimal(14, 2) null';")
                .doesNotContain("information_schema")
                .doesNotContain("IS_NULLABLE")
                .doesNotContain("database()")
                .doesNotContain("NUMERIC_SCALE")
                .doesNotContain("INDEX_NAME = 'idx_demo_code'")
                .doesNotContain("code(32)")
                .doesNotContain("title(20)")
                .doesNotContain("IF NOT EXISTS (")
                .doesNotContain("IF EXISTS (")
                .doesNotContain("character set utf8mb3")
                .doesNotContain("collate utf8mb3_general_ci")
                .doesNotContain("comment '编码'");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.MYSQL_CREATE_PROCEDURE_TO_DM_RULE,
                                SqlScriptMigrator.MYSQL_SCRIPT_METADATA_TO_DM_RULE,
                                SqlScriptMigrator.MYSQL_SCRIPT_COMMENT_CLAUSE_REMOVAL_RULE,
                                SqlScriptMigrator.DM_METADATA_IDENTIFIER_CASE_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_IF_EXISTS_TO_COUNT_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_DDL_TO_EXECUTE_IMMEDIATE_RULE
                        ));
    }

    @Test
    void splitsTopLevelMysqlMultiModifyAlterTableForDameng() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                -- adjust target columns
                ALTER TABLE `target_targetitem`
                    MODIFY COLUMN `isDivision` tinyint DEFAULT 0 NULL COMMENT '是否为比例型指标' AFTER `targetItemName`,
                    MODIFY COLUMN `isClassTarget` tinyint DEFAULT 0 NULL COMMENT '是否分类指标' AFTER `isDivision`,
                    MODIFY COLUMN `isFormula` tinyint DEFAULT 0 NULL COMMENT '是否公式指标' AFTER `isClassTarget`,
                    MODIFY COLUMN `sqlContentSingleValue` text NULL COMMENT '单指标SQL' AFTER `isFormula`,
                    MODIFY COLUMN `accessMethod` tinyint DEFAULT 0 NULL COMMENT '取数方式' AFTER `isFormula`;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("-- adjust target columns\nALTER TABLE `target_targetitem` MODIFY `isDivision` tinyint DEFAULT 0 NULL;")
                .contains("ALTER TABLE `target_targetitem` MODIFY `isClassTarget` tinyint DEFAULT 0 NULL;")
                .contains("ALTER TABLE `target_targetitem` MODIFY `isFormula` tinyint DEFAULT 0 NULL;")
                .contains("ALTER TABLE `target_targetitem` MODIFY `sqlContentSingleValue` CLOB NULL;")
                .contains("ALTER TABLE `target_targetitem` MODIFY `accessMethod` tinyint DEFAULT 0 NULL;")
                .doesNotContain("MODIFY COLUMN")
                .doesNotContain(" AFTER ")
                .doesNotContain(" COMMENT ");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_MULTI_MODIFY_ALTER_TABLE_SPLIT_RULE));
    }

    @Test
    void groupsMultipleColumnAddsInsideProcedureDynamicDdl() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS sample_add_columns;
                DELIMITER $$
                CREATE PROCEDURE sample_add_columns()
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = (SELECT DATABASE()) AND TABLE_NAME = 'sample_region'
                          AND COLUMN_NAME = 'sample_area_id') THEN
                        ALTER TABLE sample_region
                            ADD COLUMN sample_area_id BIGINT NULL COMMENT 'sample identifier',
                            ADD COLUMN sample_area_name VARCHAR(100) NULL COMMENT 'sample name',
                            ADD COLUMN sample_note VARCHAR(500) NULL COMMENT 'sample note';
                    END IF;
                END$$
                DELIMITER ;
                CALL sample_add_columns;
                DROP PROCEDURE IF EXISTS sample_add_columns;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).containsSubsequence("IF dm_adapter_exists = 0 THEN",
                "EXECUTE IMMEDIATE 'ALTER TABLE sample_region ADD (sample_area_id BIGINT NULL, "
                        + "sample_area_name VARCHAR(100 CHAR) NULL, sample_note VARCHAR(500 CHAR) NULL)'", "END IF;")
                .doesNotContain("ADD COLUMN", "ADD sample_area_name", "ADD sample_note");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(SqlScriptMigrator.MYSQL_MULTI_ADD_COLUMN_TO_DM_RULE));
    }

    @Test
    void preservesCommasInTypesAndDefaultsWhenGroupingColumnAdds() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_add_columns()
                BEGIN
                    ALTER TABLE sample_receipt ADD amount DECIMAL(12, 2) NOT NULL DEFAULT 0.00,
                        ADD COLUMN note VARCHAR(80) NULL DEFAULT 'sample, text';
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).contains("EXECUTE IMMEDIATE 'ALTER TABLE sample_receipt"
                + " ADD (amount DECIMAL(12, 2) NOT NULL DEFAULT 0.00, note VARCHAR(80 CHAR) NULL DEFAULT ''sample, text'')'");
    }

    @Test
    void splitsAddingOneColumnAndItsIndexInsideTheOriginalProcedureGuard() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_add_column()
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = (SELECT DATABASE()) AND TABLE_NAME = 'sample_log'
                          AND COLUMN_NAME = 'sample_ref') THEN
                        ALTER TABLE sample_log
                            ADD COLUMN sample_ref BIGINT NULL DEFAULT NULL COMMENT 'sample, reference' AFTER sample_content,
                            ADD INDEX idx_ref (sample_ref);
                    END IF;
                END$$
                DELIMITER ;
                CALL sample_add_column();
                """);

        assertThat(converted.report().manualReviewItems()).isEmpty();
        assertThat(converted.sql()).containsSubsequence("IF dm_adapter_exists = 0 THEN",
                        "EXECUTE IMMEDIATE 'ALTER TABLE sample_log ADD sample_ref BIGINT NULL DEFAULT NULL';",
                        "EXECUTE IMMEDIATE 'COMMENT ON COLUMN sample_log.sample_ref IS ''sample, reference''';",
                        "EXECUTE IMMEDIATE 'CREATE INDEX sample_log_idx_ref ON sample_log (sample_ref)';",
                        "END IF;")
                .doesNotContain("ADD INDEX", " AFTER ");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(SqlScriptMigrator.MYSQL_GUARDED_COLUMN_INDEX_ADD_SPLIT_RULE));
    }

    @Test
    void reportsColumnAndIndexAddWhenTheGuardChecksAnotherColumn() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_add_column()
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_log'
                          AND COLUMN_NAME = 'some_other_column') THEN
                        ALTER TABLE sample_log ADD COLUMN sample_ref BIGINT, ADD INDEX idx_ref (sample_ref);
                    END IF;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).contains("ADD COLUMN 和 ADD INDEX"));
        assertThat(converted.sql()).contains("ADD COLUMN sample_ref BIGINT, ADD INDEX idx_ref (sample_ref)")
                .doesNotContain("EXECUTE IMMEDIATE");
    }

    @Test
    void retainsMultipleColumnAddsMixedWithIndexForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_add_columns()
                BEGIN
                    ALTER TABLE sample_receipt ADD COLUMN amount DECIMAL(12, 2),
                        ADD COLUMN note VARCHAR(80), ADD INDEX idx_note (note);
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).contains("多个 ADD COLUMN"));
        assertThat(converted.sql()).contains("ADD COLUMN amount", "ADD COLUMN note", "ADD INDEX idx_note")
                .doesNotContain("EXECUTE IMMEDIATE", "ADD (amount");
    }

    @Test
    void preservesSignalMessageWithLiteralSemicolonAndQuotedText() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_signal()
                BEGIN
                    -- SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'comment; unchanged';
                    SELECT 'SIGNAL SQLSTATE ''45000''; literal text';
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'first; sample ''quoted'' value';
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewItems()).isEmpty();
        assertThat(converted.sql()).contains(
                "RAISE_APPLICATION_ERROR(-20000, 'first; sample ''quoted'' value');",
                "-- SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'comment; unchanged';",
                "'SIGNAL SQLSTATE ''45000''; literal text'"
        );
    }

    @Test
    void retainsSignalWithAdditionalDiagnosticItemsForReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_signal()
                BEGIN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'first; second', MYSQL_ERRNO = 5000;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).contains("SIGNAL SQLSTATE"));
        assertThat(converted.sql()).contains("SET MESSAGE_TEXT = 'first; second', MYSQL_ERRNO = 5000")
                .doesNotContain("RAISE_APPLICATION_ERROR");
    }

    @Test
    void convertsGuardedDatetimeRenameAndAddWithResumeChecks() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS sample_update;
                DELIMITER $$
                CREATE PROCEDURE sample_update()
                BEGIN
                    IF NOT EXISTS (SELECT COLUMN_NAME FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = (SELECT DATABASE()) AND TABLE_NAME = 'sample_records'
                          AND COLUMN_NAME = 'changed_at') THEN
                        ALTER TABLE sample_records
                            CHANGE COLUMN old_created_at created_at DATETIME NULL DEFAULT NULL
                                COMMENT 'Created at' AFTER id,
                            ADD COLUMN changed_at DATETIME NULL COMMENT 'Last change' AFTER created_at;
                    END IF;
                END$$
                DELIMITER ;
                CALL sample_update();
                DROP PROCEDURE IF EXISTS sample_update;
                """);

        assertThat(converted.report().manualReviewItems()).isEmpty();
        assertThat(converted.sql()).containsSubsequence(
                        "Both source and target columns exist",
                        "MODIFY old_created_at DATETIME NULL DEFAULT NULL",
                        "COMMENT ON COLUMN sample_records.old_created_at IS ''Created at''",
                        "RENAME COLUMN old_created_at TO created_at",
                        "NULLABLE = 'Y'", "Cannot resume CHANGE COLUMN",
                        "ALTER TABLE sample_records ADD changed_at DATETIME NULL",
                        "FROM ALL_COL_COMMENTS", "COMMENTS IS NULL",
                        "COMMENT ON COLUMN sample_records.changed_at IS ''Last change''")
                .doesNotContain("ALTER TABLE sample_records CHANGE COLUMN", "CALL sample_update", "AFTER id");
    }

    @Test
    void retainsMixedModifyAndAddWithoutNonNullBackfillRuleForReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_update()
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_records'
                          AND COLUMN_NAME = 'archived') THEN
                        ALTER TABLE sample_records
                            MODIFY COLUMN name VARCHAR(255),
                            ADD COLUMN source_id BIGINT NOT NULL,
                            ADD COLUMN archived INT DEFAULT 0;
                    END IF;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).contains("多个 ADD COLUMN"));
        assertThat(converted.sql()).contains("ADD COLUMN source_id BIGINT NOT NULL")
                .doesNotContain("EXECUTE IMMEDIATE", "ADD (");
    }

    @Test
    void convertsGuardedIntegerColumnChangesWithRenameLast() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS sample_rename_columns;
                DELIMITER $$
                CREATE PROCEDURE sample_rename_columns()
                BEGIN
                    IF EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_receipt'
                          AND COLUMN_NAME = 'sampleOldFlag')
                      AND NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_receipt'
                          AND COLUMN_NAME = 'sampleNewFlag') THEN
                        ALTER TABLE sample_receipt
                            CHANGE COLUMN `sampleOldFlag` `sampleNewFlag` TINYINT(1) DEFAULT '0'
                            COMMENT 'sample flag';
                    END IF;
                    IF EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_receipt'
                          AND COLUMN_NAME = 'sampleOldId')
                      AND NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_receipt'
                          AND COLUMN_NAME = 'sampleNewId') THEN
                        ALTER TABLE sample_receipt
                            CHANGE COLUMN `sampleOldId` `sampleNewId` BIGINT DEFAULT NULL
                            COMMENT 'sample owner''s id';
                    END IF;
                END$$
                DELIMITER ;
                CALL sample_rename_columns();
                DROP PROCEDURE IF EXISTS sample_rename_columns;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).containsSubsequence("DECLARE",
                        "IF dm_adapter_exists > 0 AND dm_adapter_exists_2 = 0 THEN",
                        "MODIFY `sampleOldFlag` TINYINT NULL DEFAULT ''0''",
                        "COMMENT ON COLUMN sample_receipt.`sampleOldFlag` IS ''sample flag''",
                        "RENAME COLUMN `sampleOldFlag` TO `sampleNewFlag`", "END IF;",
                        "IF dm_adapter_exists_3 > 0 AND dm_adapter_exists_4 = 0 THEN",
                        "MODIFY `sampleOldId` BIGINT NULL DEFAULT NULL",
                        "COMMENT ON COLUMN sample_receipt.`sampleOldId` IS ''sample owner''''s id''",
                        "RENAME COLUMN `sampleOldId` TO `sampleNewId`", "END IF;")
                .doesNotContain("CHANGE COLUMN", "CREATE OR REPLACE PROCEDURE", "TINYINT(1)");
    }

    @Test
    void keepsUnguardedAndMismatchedColumnChangesForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                ALTER TABLE sample_receipt CHANGE COLUMN sampleOldId sampleNewId BIGINT DEFAULT NULL COMMENT 'sample';
                DELIMITER $$
                CREATE PROCEDURE sample_rename_columns()
                BEGIN
                    IF EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_receipt'
                          AND COLUMN_NAME = 'sampleOldId')
                      AND NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_receipt'
                          AND COLUMN_NAME = 'sampleOtherId') THEN
                        ALTER TABLE sample_receipt
                            CHANGE COLUMN sampleOldId sampleNewId BIGINT DEFAULT NULL COMMENT 'sample';
                    END IF;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewItems()).hasSize(2).allSatisfy(item ->
                assertThat(item.reason()).contains("CHANGE COLUMN", "存在性检查"));
        assertThat(converted.sql())
                .contains("CHANGE COLUMN sampleOldId sampleNewId BIGINT DEFAULT NULL COMMENT 'sample'")
                .doesNotContain("RENAME COLUMN", "EXECUTE IMMEDIATE");
    }

    @Test
    void makesImplicitMysqlModifyNullabilityExplicitForDameng() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                ALTER TABLE demo
                    MODIFY COLUMN default_value INT DEFAULT 7,
                    MODIFY COLUMN default_null VARCHAR(255) DEFAULT NULL COMMENT 'DEFAULT NULL is not nullability',
                    MODIFY COLUMN no_default TEXT,
                    MODIFY COLUMN explicit_nullable VARCHAR(20) NULL DEFAULT NULL,
                    MODIFY COLUMN required_name VARCHAR(20) NOT NULL DEFAULT 'NULL',
                    MODIFY COLUMN quoted_default VARCHAR(20) DEFAULT 'NULL',
                    MODIFY COLUMN already_explicit VARCHAR(20 CHAR) NULL;
                ALTER TABLE demo
                    CHANGE COLUMN legacy_name legacy_name VARCHAR(50)
                    CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT 'legacy';
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("ALTER TABLE demo MODIFY default_null VARCHAR(255 CHAR) NULL DEFAULT NULL;")
                .contains("ALTER TABLE demo MODIFY default_value INT NULL DEFAULT 7;")
                .contains("ALTER TABLE demo MODIFY no_default CLOB NULL;")
                .contains("ALTER TABLE demo MODIFY explicit_nullable VARCHAR(20 CHAR) NULL DEFAULT NULL;")
                .contains("ALTER TABLE demo MODIFY required_name VARCHAR(20 CHAR) NOT NULL DEFAULT 'NULL';")
                .contains("ALTER TABLE demo MODIFY quoted_default VARCHAR(20 CHAR) NULL DEFAULT 'NULL';")
                .contains("ALTER TABLE demo MODIFY already_explicit VARCHAR(20 CHAR) NULL;")
                .containsPattern("ALTER TABLE demo MODIFY legacy_name VARCHAR\\(50 CHAR\\) NULL\\s+DEFAULT NULL;")
                .doesNotContain("NULL NULL DEFAULT")
                .doesNotContain("MODIFY COLUMN")
                .doesNotContain("CHANGE COLUMN")
                .doesNotContain(" CHARACTER SET ")
                .doesNotContain(" COLLATE ")
                .doesNotContain(" COMMENT ")
                .doesNotContain("CHAR CHAR");
    }

    @Test
    void convertsMysqlStatisticsColumnNullabilityCheckUsingIndexAndColumnMetadata() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE relax_collection_plan_id()
                BEGIN
                    IF EXISTS (
                        SELECT COLUMN_NAME FROM information_schema.STATISTICS
                        WHERE table_schema = DATABASE()
                          AND table_name = 'bcrm_collection'
                          AND column_name = 'collectionPlanId'
                          AND NULLABLE <> 'YES'
                    ) THEN
                        ALTER TABLE bcrm_collection MODIFY COLUMN collectionPlanId BIGINT NULL;
                    END IF;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT I.TABLE_OWNER AS OWNER, I.TABLE_NAME, I.INDEX_NAME")
                .contains("JOIN ALL_IND_COLUMNS C")
                .contains("LEFT JOIN ALL_TAB_COLUMNS TC")
                .contains("CASE WHEN TC.NULLABLE = 'Y' THEN 'YES' ELSE '' END AS NULLABLE")
                .contains("UPPER(COLUMN_NAME) = UPPER('collectionPlanId')")
                .contains("NULLABLE <> 'YES'")
                .doesNotContain("SELECT INDEX_NAME FROM ALL_INDEXES")
                .doesNotContain("information_schema.STATISTICS");
    }

    @Test
    void convertsProcedureViewSchemaAndConstraintMetadataChecksToDamengSyntax() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE rebuild_view_and_constraints()
                BEGIN
                    IF EXISTS(SELECT 1 FROM INFORMATION_SCHEMA.VIEWS WHERE TABLE_NAME = N'v_demo') THEN
                        DROP VIEW v_demo;
                    END IF;
                    IF EXISTS(SELECT 1 FROM INFORMATION_SCHEMA.SCHEMATA WHERE SCHEMA_NAME = 'sample-system') THEN
                        CREATE VIEW v_demo AS SELECT id FROM demo;
                    END IF;
                    IF EXISTS(
                        SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
                        WHERE CONSTRAINT_SCHEMA = DATABASE()
                          AND TABLE_NAME = 'child'
                          AND CONSTRAINT_NAME = 'FK_CHILD'
                          AND CONSTRAINT_TYPE = 'FOREIGN KEY'
                    ) THEN
                        ALTER TABLE child DROP FOREIGN KEY `FK_CHILD`;
                    END IF;
                    IF EXISTS(
                        SELECT NULL FROM INFORMATION_SCHEMA.KEY_COLUMN_USAGE
                        WHERE TABLE_NAME = 'child'
                          AND REFERENCED_TABLE_NAME = 'parent'
                    ) THEN
                        ALTER TABLE child DROP FOREIGN KEY `FK_CHILD_PARENT`;
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE rebuild_view_and_constraints() AS")
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID);")
                .contains("FROM (SELECT OWNER, OWNER AS TABLE_SCHEMA, VIEW_NAME AS TABLE_NAME FROM ALL_VIEWS)")
                .contains("FROM (SELECT USERNAME AS SCHEMA_NAME FROM ALL_USERS)")
                .contains("FROM (SELECT OWNER, OWNER AS CONSTRAINT_SCHEMA, TABLE_NAME, CONSTRAINT_NAME")
                .contains("FROM ALL_CONSTRAINTS)")
                .contains("FROM (SELECT C.OWNER, C.TABLE_NAME, C.CONSTRAINT_NAME, CC.COLUMN_NAME")
                .contains("RC.TABLE_NAME AS REFERENCED_TABLE_NAME")
                .contains("EXECUTE IMMEDIATE 'DROP VIEW v_demo'")
                .contains("EXECUTE IMMEDIATE 'CREATE VIEW v_demo AS SELECT id FROM demo'")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE child DROP CONSTRAINT FK_CHILD'")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE child DROP CONSTRAINT FK_CHILD_PARENT'")
                .doesNotContain("INFORMATION_SCHEMA")
                .doesNotContain("information_schema")
                .doesNotContain("DATABASE()")
                .doesNotContain("database()")
                .doesNotContain("DROP FOREIGN KEY");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.MYSQL_SCRIPT_METADATA_TO_DM_RULE,
                                SqlScriptMigrator.MYSQL_PROCEDURE_DDL_TO_EXECUTE_IMMEDIATE_RULE
                        ));
    }

    @Test
    void normalizesProcedureDynamicDdlIdentifierTypeSpacing() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE fix_meter()
                BEGIN
                    IF EXISTS (
                        SELECT COLUMN_NAME FROM information_schema.COLUMNS
                        WHERE table_schema = database() AND table_name = 'demo' AND column_name = 'unitPrice'
                    ) THEN
                        ALTER TABLE `demo` MODIFY `unitPrice`decimal(20,8) NULL;
                        ALTER TABLE `demo` ADD COLUMN `useProperties`varchar(20) DEFAULT NULL;
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE `demo` MODIFY `unitPrice` decimal(20,8) NULL'")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE `demo` ADD `useProperties` VARCHAR(20 CHAR) DEFAULT NULL'")
                .doesNotContain("`unitPrice`decimal")
                .doesNotContain("`useProperties`varchar");
    }

    @Test
    void mapsMysqlColumnDefaultMetadataToDamengDataDefault() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                DELIMITER $$
                CREATE PROCEDURE clear_default()
                BEGIN
                    IF EXISTS (
                        SELECT COLUMN_NAME FROM information_schema.COLUMNS
                        WHERE table_schema = database()
                          AND table_name = 'demo'
                          AND column_name = 'code'
                          AND column_default IS NOT NULL
                          AND numeric_precision = 20
                    ) THEN
                        ALTER TABLE demo ALTER COLUMN code SET DEFAULT NULL;
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("procedure.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("DATA_DEFAULT IS NOT NULL")
                .contains("DATA_PRECISION = 20")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE demo ALTER COLUMN code SET DEFAULT NULL'")
                .doesNotContain("column_default")
                .doesNotContain("numeric_precision");
    }

    @Test
    void convertsMysqlRepeatWithExitTestAfterItsBody() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_batch(IN p_start INT)
                BEGIN
                    DECLARE v_batch_rows INT;
                    DECLARE v_batches INT DEFAULT 0;
                    SET v_batch_rows = p_start;
                    REPEAT
                        -- UNTIL test END REPEAT;
                        SET v_batch_rows = CASE WHEN v_batch_rows > 0 THEN v_batch_rows - 1 ELSE 0 END;
                        SET v_batches = v_batches + 1;
                    UNTIL v_batch_rows = 0 END REPEAT;
                    SELECT v_batches, 'END REPEAT';
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).containsSubsequence("LOOP", "-- UNTIL test END REPEAT;",
                "v_batch_rows := CASE", "v_batches := v_batches + 1;", "EXIT WHEN v_batch_rows = 0;", "END LOOP;")
                .contains("'END REPEAT'")
                .doesNotContain("UNTIL v_batch_rows = 0 END REPEAT");
    }

    @Test
    void convertsInsertedRowCountInMysqlBatchLoop() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_insert_batches()
                BEGIN
                    DECLARE v_batch_rows INT;
                    REPEAT
                        INSERT INTO sample_target(id, note)
                        SELECT src.id, 'ROW_COUNT()' FROM sample_source src
                        WHERE NOT EXISTS (SELECT 1 FROM sample_target dest WHERE dest.id = src.id)
                        LIMIT 1000;
                        -- ROW_COUNT() is the source expression.
                        SET v_batch_rows = row_count ( );
                    UNTIL v_batch_rows = 0 END REPEAT;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).containsSubsequence("LOOP", "INSERT INTO sample_target", "'ROW_COUNT()'",
                "LIMIT 1000;", "-- ROW_COUNT() is the source expression.", "v_batch_rows := SQL%ROWCOUNT;",
                "EXIT WHEN v_batch_rows = 0;", "END LOOP;");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains("MYSQL_PROCEDURE_INSERT_ROW_COUNT_TO_DM"));
    }

    @Test
    void keepsRowCountOutsideAnAdjacentPlainInsertAssignment() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_conditional_insert(IN p_insert INT)
                BEGIN
                    DECLARE v_rows INT;
                    IF p_insert = 1 THEN
                        INSERT INTO sample_target(id) VALUES (1);
                    END IF;
                    SET v_rows = ROW_COUNT();
                    INSERT INTO sample_target(id) VALUES (2);
                    SET v_rows = ROW_COUNT() + 1;
                END$$
                DELIMITER ;
                SELECT ROW_COUNT();
                """);

        assertThat(converted.sql()).contains("v_rows := ROW_COUNT();", "v_rows := ROW_COUNT() + 1;",
                "SELECT ROW_COUNT();").doesNotContain("SQL%ROWCOUNT");
    }

    @Test
    void preservesRepeatFunctionInProcedureCaseExpression() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_prefix(IN p_include INT)
                BEGIN
                    SELECT CASE WHEN p_include = 1 THEN REPEAT('x', 2) ELSE '' END;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).contains("THEN REPEAT('x', 2)");
    }

    @Test
    void preservesLabeledMysqlRepeatForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE sample_batch()
                BEGIN
                    batch_label: REPEAT
                        ITERATE batch_label;
                    UNTIL 1 = 1 END REPEAT batch_label;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).contains("MySQL REPEAT 循环"));
        assertThat(converted.sql()).contains("batch_label: REPEAT", "ITERATE batch_label;")
                .doesNotContain("EXIT WHEN");
    }

    @Test
    void convertsMysqlProcedureLoopSyntaxAndQuotedRoutineNamesForDameng() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("loop.sql"), """
                DELIMITER $$
                CREATE PROCEDURE `demo_loop`()
                BEGIN
                    DECLARE v_index INT DEFAULT 0;
                    WHILE v_index < 2 DO
                        IF v_index = 0 THEN
                            SET v_index = v_index + 1;
                        ELSEIF v_index = 1 THEN
                            SET v_index = v_index + 1;
                        END IF;
                    END WHILE;
                END$$
                DELIMITER ;
                CALL `demo_loop`();
                DROP PROCEDURE IF EXISTS `demo_loop`;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("loop.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE OR REPLACE PROCEDURE demo_loop() AS")
                .contains("WHILE v_index < 2 LOOP")
                .contains("ELSIF v_index = 1 THEN")
                .contains("END LOOP;")
                .contains("CALL demo_loop()")
                .contains("DROP PROCEDURE IF EXISTS demo_loop")
                .doesNotContain(" DO")
                .doesNotContain("END WHILE")
                .doesNotContain("ELSEIF")
                .doesNotContain("`demo_loop`");
    }

    @Test
    void convertsProcedureUserVariablesAssignedWithColonEquals() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("variables.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_variables()
                BEGIN
                    SET @target_ver := 2;
                    IF @target_ver > 1 THEN
                        SELECT @target_ver;
                    END IF;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("variables.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("dm_target_ver BIGINT;")
                .contains("dm_target_ver := 2;")
                .contains("IF dm_target_ver > 1 THEN")
                .contains("SELECT dm_target_ver;")
                .doesNotContain("@target_ver")
                .doesNotContain("SET dm_target_ver :=");
    }

    @Test
    void convertsTopLevelMysqlModifyColumnAfterClauseForDameng() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("alter.sql"), """
                ALTER TABLE `demo` MODIFY COLUMN `body` mediumtext NULL AFTER `id`;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("alter.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("ALTER TABLE `demo` MODIFY `body` CLOB NULL")
                .doesNotContainIgnoringCase("MODIFY COLUMN")
                .doesNotContainIgnoringCase("AFTER");
    }

    @Test
    void convertsTemporaryInsertIgnoreSelectToMergeWhenKeyColumnsAreKnown() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("insert-ignore.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_insert_ignore()
                BEGIN
                    CREATE TEMPORARY TABLE tmp_demo (
                        id BIGINT NOT NULL,
                        name VARCHAR(100),
                        PRIMARY KEY (id),
                        KEY idx_tmp_demo_name (name)
                    );
                    INSERT IGNORE INTO tmp_demo (id, name)
                    SELECT s.id, s.name AS name
                    FROM source_table s;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("insert-ignore.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS tmp_demo")
                .contains("id BIGINT NOT NULL")
                .contains("name VARCHAR(100)")
                .contains("DELETE FROM tmp_demo /* DM_ADAPTER_TMP_COLUMN tmp_demo id */")
                .contains("MERGE INTO tmp_demo t")
                .contains("SELECT s.id AS id, s.name AS name")
                .contains("ON (t.id = s.id)")
                .contains("WHEN NOT MATCHED THEN INSERT (id, name) VALUES (s.id, s.name)")
                .doesNotContain("name VARCHAR(200)")
                .doesNotContain("INSERT IGNORE")
                .doesNotContain("DROP TABLE IF EXISTS tmp_demo;")
                .doesNotContain("EXECUTE IMMEDIATE 'CREATE TABLE tmp_demo")
                .doesNotContain("KEY idx_tmp_demo_name");
    }

    @Test
    void preservesExplicitTemporaryTableColumnsForCompilePlaceholders() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("temporary-table.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_temp_table()
                BEGIN
                    CREATE TEMPORARY TABLE tmp_menu_copy (
                        source_id BIGINT NOT NULL,
                        enterprise_id BIGINT NOT NULL,
                        organization_id BIGINT NOT NULL,
                        target_ver INT NOT NULL,
                        menu_id VARCHAR(100) NOT NULL,
                        PRIMARY KEY (source_id)
                    );
                    INSERT IGNORE INTO tmp_menu_copy (
                        source_id,
                        enterprise_id,
                        organization_id,
                        target_ver,
                        menu_id
                    )
                    SELECT src.id, src.enterprise_id, src.organization_id, 2, src.menu_id
                    FROM source_menu src;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("temporary-table.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS tmp_menu_copy")
                .contains("source_id BIGINT NOT NULL")
                .contains("enterprise_id BIGINT NOT NULL")
                .contains("organization_id BIGINT NOT NULL")
                .contains("target_ver INT NOT NULL")
                .contains("menu_id VARCHAR(100) NOT NULL")
                .contains("FROM ALL_TAB_COLUMNS C")
                .contains("C.OWNER = SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID)")
                .contains("UPPER(C.TABLE_NAME) = UPPER('tmp_menu_copy')")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('menu_id')")
                .contains("ALTER TABLE tmp_menu_copy MODIFY menu_id VARCHAR(100)")
                .contains("DELETE FROM tmp_menu_copy /* DM_ADAPTER_TMP_COLUMN tmp_menu_copy source_id */")
                .contains("MERGE INTO tmp_menu_copy t")
                .contains("ON (t.source_id = s.source_id)")
                .doesNotContain("ALTER TABLE tmp_menu_copy MODIFY menu_id VARCHAR(100) NULL")
                .doesNotContain("ALTER TABLE tmp_menu_copy MODIFY menu_id VARCHAR(100 CHAR) NULL")
                .doesNotContain("target_ver BIGINT")
                .doesNotContain("menu_id VARCHAR(200)")
                .doesNotContain("roleid VARCHAR(200)");
    }

    @Test
    void preservesStringIdentifierTypesAndConvertsUpdateJoinInsideProcedure() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("resourcecolumn.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_upsert_resourcecolumn()
                BEGIN
                    DROP TABLE IF EXISTS tmp_resourcecolumn;
                    CREATE TEMPORARY TABLE tmp_resourcecolumn (
                        resourcecolumn_id VARCHAR(100) NOT NULL,
                        resourcecolumn_funcinfo_id VARCHAR(100),
                        resourcecolumn_parent_funcinfo_id VARCHAR(50),
                        enterprise_id BIGINT,
                        organization_id BIGINT,
                        resourcecolumn_name VARCHAR(255)
                    );
                    -- Update existing resource columns after inserting missing rows.
                    UPDATE resourcecolumn c
                    INNER JOIN tmp_resourcecolumn tp
                        ON c.resourcecolumn_id = tp.resourcecolumn_id
                       AND c.enterprise_id = tp.enterprise_id
                       AND c.organization_id = tp.organization_id
                    SET c.resourcecolumn_funcinfo_id = tp.resourcecolumn_funcinfo_id,
                        c.resourcecolumn_parent_funcinfo_id = tp.resourcecolumn_parent_funcinfo_id,
                        c.resourcecolumn_name = tp.resourcecolumn_name;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-app",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("resourcecolumn.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(report.files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_UPDATE_JOIN_TO_DM_RULE));
        assertThat(converted)
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS tmp_resourcecolumn")
                .contains("resourcecolumn_id VARCHAR(100)")
                .contains("resourcecolumn_funcinfo_id VARCHAR(100)")
                .contains("resourcecolumn_parent_funcinfo_id VARCHAR(50)")
                .contains("enterprise_id BIGINT")
                .contains("organization_id BIGINT")
                .contains("ALTER TABLE tmp_resourcecolumn MODIFY resourcecolumn_id VARCHAR(100)")
                .contains("update resourcecolumn c set resourcecolumn_funcinfo_id = tp.resourcecolumn_funcinfo_id")
                .contains("from tmp_resourcecolumn tp")
                .contains("c.resourcecolumn_id = tp.resourcecolumn_id")
                .contains("c.enterprise_id = tp.enterprise_id")
                .contains("c.organization_id = tp.organization_id")
                .doesNotContain("resourcecolumn_id BIGINT")
                .doesNotContain("resourcecolumn_funcinfo_id BIGINT")
                .doesNotContain("resourcecolumn_parent_funcinfo_id BIGINT")
                .doesNotContainIgnoringCase("INNER JOIN tmp_resourcecolumn");

        migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-app",
                "",
                DmValidationEnvironment.from(Map.of())
        ));
        assertThat(Files.readString(sqlRootOut.resolve("resourcecolumn.sql"))).isEqualTo(converted);
    }

    @Test
    void infersUnknownIdentifierColumnsAsStringsWhenTemporaryDefinitionIsUnavailable() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("inferred-temporary-table.sql"), """
                DELIMITER $$
                CREATE PROCEDURE use_external_temporary_table()
                BEGIN
                    DELETE FROM tmp_external_items;
                    INSERT INTO tmp_external_items (external_item_id, enterprise_id, organization_id)
                    SELECT source_key, enterprise_id, organization_id
                    FROM source_items;
                END$$
                DELIMITER ;
                """);

        migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-app",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("inferred-temporary-table.sql"));
        assertThat(converted)
                .contains("external_item_id VARCHAR(200)")
                .contains("enterprise_id BIGINT")
                .contains("organization_id BIGINT")
                .doesNotContain("external_item_id BIGINT");
    }

    @Test
    void convertsLongDynamicViewProcedureWithSmallThreadStack() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("view.sql"), """
                DELIMITER $$
                CREATE PROCEDURE create_budget_plan_view()
                BEGIN
                    IF NOT EXISTS(
                        SELECT 1
                        FROM INFORMATION_SCHEMA.VIEWS
                        WHERE TABLE_NAME = N'ns_budget_plan_view'
                          AND TABLE_SCHEMA = DATABASE()
                    )
                    THEN
                        CREATE VIEW ns_budget_plan_view AS
                            SELECT
                                p.id,
                                p.budgetTitle,
                                p.departmentName,
                                p.templateName,
                                p.year,
                                p.remark,
                                p.financeNum,
                                p.tradeName,
                                p.processNum,
                                p.outBpmFlowUrl,
                                p.departmentId,
                                p.organizationShortName,
                                p.auditStatus,
                                p.createUserId,
                                p.createUserName,
                                p.createDateTime,
                                p.updateUserId,
                                p.updateUserName,
                                p.updateDateTime,
                                p.deleteFlag
                            FROM ns_budget_plan p
                            WHERE p.deleteFlag = 0
                            ORDER BY p.id;
                    END IF;
                END$$
                DELIMITER ;
                """);

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(null, () -> {
            try {
                migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-budget",
                        "",
                        DmValidationEnvironment.from(Map.of())
                ));
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        }, "small-stack-sql-converter", 256 * 1024L);

        worker.start();
        worker.join(TimeUnit.SECONDS.toMillis(10));

        assertThat(worker.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
        assertThat(Files.readString(sqlRootOut.resolve("view.sql")))
                .contains("EXECUTE IMMEDIATE ('CREATE VIEW ns_budget_plan_view AS")
                .contains("ORDER BY p.id'");
    }

    @Test
    void infersTemporaryTableColumnsAfterMultilineDistinctWithoutAliases() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("temporary-table-distinct.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_temp_table_distinct()
                BEGIN
                    DROP TEMPORARY TABLE IF EXISTS tmp_module_copy_top_menu;
                    DROP TEMPORARY TABLE IF EXISTS tmp_module_copy_all_menu;

                    CREATE TEMPORARY TABLE tmp_module_copy_top_menu AS
                    SELECT DISTINCT
                        mm.enterprise_id,
                        mm.menu_id
                    FROM ns_core_module_menu mm;

                    CREATE TEMPORARY TABLE tmp_module_copy_all_menu AS
                    SELECT DISTINCT
                        mm.enterprise_id,
                        mm.menu_id
                    FROM ns_core_module_menu mm;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("temporary-table-distinct.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS tmp_module_copy_top_menu"
                        + " (enterprise_id BIGINT, menu_id VARCHAR(200)) ON COMMIT PRESERVE ROWS;")
                .contains("CREATE GLOBAL TEMPORARY TABLE IF NOT EXISTS tmp_module_copy_all_menu"
                        + " (enterprise_id BIGINT, menu_id VARCHAR(200)) ON COMMIT PRESERVE ROWS;")
                .contains("INSERT INTO tmp_module_copy_top_menu (enterprise_id, menu_id) SELECT DISTINCT")
                .contains("INSERT INTO tmp_module_copy_all_menu (enterprise_id, menu_id) SELECT DISTINCT")
                .doesNotContain("organization_id BIGINT")
                .doesNotContain("roleid VARCHAR(200)");
    }

    @Test
    void convertsDynamicTemporaryInsertIgnoreSqlStringToMerge() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("dynamic-insert-ignore.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_dynamic_insert_ignore()
                BEGIN
                    SET @sql_text = '';
                    CREATE TEMPORARY TABLE tmp_demo_dynamic (
                        id BIGINT NOT NULL PRIMARY KEY,
                        name VARCHAR(100)
                    );
                    SET @sql_text = '
                        INSERT IGNORE INTO tmp_demo_dynamic (id, name)
                        SELECT s.id, s.name
                        FROM source_table s';
                    PREPARE stmt FROM @sql_text;
                    EXECUTE stmt;
                    DEALLOCATE PREPARE stmt;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("dynamic-insert-ignore.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("EXECUTE IMMEDIATE dm_sql_text;")
                .contains("MERGE INTO tmp_demo_dynamic t")
                .contains("ON (t.id = s.id)")
                .doesNotContain("INSERT IGNORE")
                .doesNotContain("PREPARE stmt");
        assertThat(report.files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_DYNAMIC_INSERT_IGNORE_TO_MERGE_RULE));
    }

    @Test
    void convertsDynamicPrepareSequenceSeparatedByComments() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE execute_formula()
                BEGIN
                    SET @dynamic_sql = 'SELECT 1 FROM dual';
                    PREPARE formula_stmt FROM @dynamic_sql;
                    -- prepare completed
                    EXECUTE formula_stmt;
                    /* release the MySQL prepared statement */
                    DEALLOCATE PREPARE formula_stmt;
                END;
                /
                CALL execute_formula();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("dm_dynamic_sql VARCHAR(4000)")
                .contains("EXECUTE IMMEDIATE dm_dynamic_sql")
                .doesNotContain("PREPARE formula_stmt")
                .doesNotContain("EXECUTE formula_stmt")
                .doesNotContain("DEALLOCATE PREPARE formula_stmt");
        assertThat(converted.report().files()).singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_DYNAMIC_PREPARE_TO_EXECUTE_IMMEDIATE_RULE));
    }

    @Test
    void convertsProcedureInsertIgnoreIntoBackupTableCreatedLikeSourceWhenIdIsAvailable() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("backup-insert-ignore.sql"), """
                DELIMITER $$
                CREATE PROCEDURE demo_backup_insert_ignore()
                BEGIN
                    CREATE TABLE IF NOT EXISTS ns_demo_bak_20260521 LIKE ns_demo;
                    INSERT IGNORE INTO ns_demo_bak_20260521 (ID, NAME)
                    SELECT d.ID, d.NAME
                    FROM ns_demo d;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("backup-insert-ignore.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(converted)
                .contains("CREATE TABLE IF NOT EXISTS ns_demo_bak_20260521 LIKE ns_demo")
                .contains("MERGE INTO ns_demo_bak_20260521 t")
                .contains("ON (t.ID = s.ID)")
                .contains("dm_adapter_identity_insert_enabled INT := 0")
                .contains("IF SQLCODE <> -2717 THEN")
                .contains("EXECUTE IMMEDIATE 'SET IDENTITY_INSERT ns_demo_bak_20260521 ON'")
                .contains("EXECUTE IMMEDIATE 'SET IDENTITY_INSERT ns_demo_bak_20260521 OFF'")
                .contains("WHEN OTHERS THEN NULL")
                .doesNotContain("INSERT IGNORE");
        assertThat(converted.indexOf("CREATE TABLE IF NOT EXISTS ns_demo_bak_20260521 LIKE ns_demo"))
                .isLessThan(converted.indexOf("CREATE OR REPLACE PROCEDURE demo_backup_insert_ignore"));
        assertThat(converted)
                .contains("EXECUTE IMMEDIATE 'CREATE TABLE IF NOT EXISTS ns_demo_bak_20260521 LIKE ns_demo'");
    }

    @Test
    void marksMalformedLengthComparisonForManualReview() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("length.sql"), """
                DELIMITER $$
                CREATE PROCEDURE bad_length_guard()
                BEGIN
                    IF NOT EXISTS (
                        SELECT CHARACTER_MAXIMUM_LENGTH
                        FROM information_schema.columns
                        WHERE table_schema = database()
                          AND table_name = 'demo'
                          AND column_name = 'name'
                          AND CHARACTER_MAXIMUM_LENGTH>1=200
                    ) THEN
                        ALTER TABLE demo MODIFY COLUMN name varchar(200) NOT NULL DEFAULT '';
                    END IF;
                END$$
                DELIMITER ;
                CALL bad_length_guard();
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-system",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(2);
        assertThat(report.validationSuccessCount()).isZero();
        assertThat(report.validationFailureCount()).isZero();
        assertThat(report.manualReviewItems())
                .extracting(item -> item.reason())
                .anySatisfy(reason -> assertThat(reason).contains("链式比较"))
                .anySatisfy(reason -> assertThat(reason).contains("依赖需要人工确认的存储过程"));
    }

    @Test
    void convertsCreateTableOptionsWhenStatementHasLeadingComments() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("table.sql"), """
                -- business note
                CREATE TABLE IF NOT EXISTS demo_table (
                    `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT 'id',
                    `code` varchar(64) CHARACTER SET utf8 DEFAULT NULL COMMENT 'code',
                    PRIMARY KEY (`id`) USING BTREE,
                    UNIQUE KEY `uk_demo_code` (`code`) USING BTREE,
                    -- supports code-prefix lookup
                    KEY `idx_demo_code` (`code`(16)) USING BTREE COMMENT 'lookup'
                ) ENGINE=InnoDB DEFAULT COLLATE=utf8mb4_0900_ai_ci;
                """);

        RecordingValidator validator = new RecordingValidator();
        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        String converted = Files.readString(sqlRootOut.resolve("table.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(report.validationSuccessCount()).isEqualTo(3);
        assertThat(report.files().get(0).appliedRules())
                .contains(
                        SqlScriptMigrator.MYSQL_CREATE_TABLE_INLINE_INDEX_TO_DM_RULE,
                        SqlScriptMigrator.MYSQL_SCHEMA_SCOPED_INDEX_NAME_RULE,
                        SqlScriptMigrator.MYSQL_PREFIX_INDEX_TO_FUNCTION_INDEX_RULE
                )
                .doesNotContain(SqlScriptMigrator.MYSQL_PROCEDURE_TEMP_TABLE_COMPILE_PLACEHOLDER_RULE);
        assertThat(validator.files).singleElement().satisfies(file -> {
            assertThat(file.statements()).hasSize(3);
            assertThat(file.statements().get(0)).contains("CREATE TABLE IF NOT EXISTS demo_table");
            assertThat(file.statements().get(1))
                    .contains("EXECUTE IMMEDIATE 'CREATE UNIQUE INDEX demo_table_uk_demo_code"
                            + " ON demo_table (`code`)'");
            assertThat(file.statements().get(2))
                    .contains("EXECUTE IMMEDIATE 'CREATE INDEX demo_table_idx_demo_code"
                            + " ON demo_table (CAST(SUBSTR(`code`, 1, 16) AS VARCHAR(16)))'");
        });
        assertThat(converted)
                .startsWith("-- business note")
                .contains("`id` bigint NOT NULL IDENTITY(1,1)")
                .contains("`code` VARCHAR(64 CHAR) DEFAULT NULL")
                .contains("FROM ALL_INDEXES")
                .contains("FROM ALL_IND_COLUMNS C")
                .contains("FROM ALL_IND_EXPRESSIONS E")
                .contains("I.UNIQUENESS = 'UNIQUE'")
                .contains("I.UNIQUENESS = 'NONUNIQUE'")
                .contains("C.COLUMN_POSITION = 1")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('code')")
                .contains("E.COLUMN_POSITION = 1")
                .contains("CAST(SUBSTR(CODE,1,16)ASVARCHAR(16))")
                .doesNotContain("INDEX_NAME = UPPER('demo_table_uk_demo_code')")
                .doesNotContain("INDEX_NAME = UPPER('demo_table_idx_demo_code')")
                .doesNotContain("KEY `idx_demo_code`")
                .doesNotContainIgnoringCase("USING BTREE")
                .doesNotContainIgnoringCase("ENGINE")
                .doesNotContainIgnoringCase("COMMENT");
    }

    @Test
    void guardsInlineIndexesByCompleteEquivalentDefinitionInsteadOfIndexName() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("equivalent-index.sql"), """
                CREATE TABLE IF NOT EXISTS demo_equivalent_index (
                    id BIGINT NOT NULL,
                    tenant_id BIGINT NOT NULL,
                    business_code VARCHAR(64) NOT NULL,
                    UNIQUE KEY old_unique_name (tenant_id DESC, business_code ASC),
                    KEY old_lookup_name (business_code, tenant_id DESC)
                );
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-index",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        String converted = Files.readString(sqlRootOut.resolve("equivalent-index.sql"));
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(report.validationFailureCount()).isZero();
        assertThat(converted)
                .contains("I.OWNER = SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID)")
                .contains("I.TABLE_OWNER = SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID)")
                .contains("I.UNIQUENESS = 'UNIQUE'")
                .contains("I.UNIQUENESS = 'NONUNIQUE'")
                .contains(") = 2")
                .contains("C.COLUMN_POSITION = 1")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('tenant_id')")
                .contains("UPPER(C.DESCEND) = 'DESC'")
                .contains("C.COLUMN_POSITION = 2")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('business_code')")
                .contains("UPPER(C.DESCEND) = 'ASC'")
                .doesNotContain("INDEX_NAME = UPPER('demo_equivalent_index_old_unique_name')")
                .doesNotContain("INDEX_NAME = UPPER('demo_equivalent_index_old_lookup_name')");
    }

    @Test
    void guardsStandaloneCreateAndAlterAddIndexesByCompleteDefinition() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE INDEX idx_code_prefix ON demo_index(code(12) DESC);
                ALTER TABLE demo_index ADD UNIQUE INDEX uk_tenant_code (tenant_id ASC, code DESC);
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("I.UNIQUENESS = 'NONUNIQUE'")
                .contains("I.UNIQUENESS = 'UNIQUE'")
                .contains("FROM ALL_IND_EXPRESSIONS E")
                .contains("E.COLUMN_POSITION = 1")
                .contains("CAST(SUBSTR(CODE,1,12)ASVARCHAR(12))DESC")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('tenant_id')")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('code')")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX demo_index_idx_code_prefix"
                        + " ON demo_index (CAST(SUBSTR(code, 1, 12) AS VARCHAR(12)) DESC)'")
                .contains("EXECUTE IMMEDIATE 'CREATE UNIQUE INDEX demo_index_uk_tenant_code"
                        + " ON demo_index (tenant_id ASC, code DESC)'")
                .doesNotContain("ABS(C.COLUMN_POSITION)");
    }

    @Test
    void retainsCreateTableWithUnsupportedInlineFulltextIndexForManualReview() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String original = """
                CREATE TABLE sample_article (
                    id BIGINT NOT NULL,
                    body TEXT,
                    PRIMARY KEY (id),
                    FULLTEXT KEY ft_article_body (body)
                );
                """;
        write(sqlRoot.resolve("fulltext.sql"), original);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isOne();
        assertThat(report.validationSuccessCount()).isZero();
        assertThat(report.manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).contains("FULLTEXT", "已保留原 SQL"));
        assertThat(Files.readString(sqlRootOut.resolve("fulltext.sql")))
                .contains("FULLTEXT KEY ft_article_body (body)");
        assertThat(Files.readString(sqlRoot.resolve("fulltext.sql"))).isEqualTo(original);
    }

    @Test
    void validationConnectionFailureRedactsConnectionValues() {
        AtomicInteger attempts = new AtomicInteger();
        List<String> progress = new ArrayList<>();
        DmValidationEnvironment environment = DmValidationEnvironment.from(Map.of(
                "DM_SQL_VALIDATION", "true",
                "DM_JDBC_URL", "jdbc:dm://db-host:5236",
                "DM_DB_USERNAME", "APP_USER",
                "DM_DB_PASSWORD", "APP_SECRET"
        ));
        SqlScriptValidator validator = new SqlScriptValidator(
                env -> {
                    attempts.incrementAndGet();
                    throw new SQLException("Cannot connect jdbc:dm://db-host:5236 APP_USER APP_SECRET");
                },
                progress::add,
                3,
                0L
        );

        SqlScriptValidationRun result = validator.validate(List.of(new SqlScriptMigrator.PlannedSqlScriptFile(
                "20260423.sql",
                "20260423.sql",
                "sample-bill",
                false,
                true,
                false,
                1,
                0,
                0,
                Set.of(),
                List.of(),
                List.of("select 1 from dual")
        )), environment);

        assertThat(result.attempted()).isFalse();
        assertThat(attempts).hasValue(3);
        assertThat(progress)
                .anySatisfy(message -> assertThat(message).contains("attempt 1/3", "retrying"))
                .allSatisfy(message -> assertThat(message)
                        .doesNotContain("jdbc:dm://db-host:5236")
                        .doesNotContain("APP_USER")
                        .doesNotContain("APP_SECRET"));
        assertThat(result.status())
                .contains("******")
                .doesNotContain("jdbc:dm://db-host:5236")
                .doesNotContain("APP_USER")
                .doesNotContain("APP_SECRET");
    }

    @Test
    void validationConnectionRetriesTransientFailures() {
        AtomicInteger attempts = new AtomicInteger();
        Statement statement = proxy(Statement.class, (ignored, method, args) ->
                defaultValue(method.getReturnType()));
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));
        SqlScriptValidator validator = new SqlScriptValidator(
                env -> {
                    if (attempts.incrementAndGet() < 3) {
                        throw new SQLException("database is temporarily unavailable");
                    }
                    return connection;
                },
                null,
                3,
                0L
        );

        SqlScriptValidationRun result = validator.validate(
                List.of(plannedValidationFile(
                        "retry.sql",
                        "",
                        List.of("select 1 from dual")
                )),
                validationEnvironment()
        );

        assertThat(attempts).hasValue(3);
        assertThat(result.attempted()).isTrue();
        assertThat(result.failures()).isEmpty();
        assertThat(result.successCount()).isOne();
    }

    @Test
    void stopsCurrentFileAfterDatabaseConnectionIsLostAndRedactsFailure() {
        List<String> executedSql = new ArrayList<>();
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                String sql = (String) args[0];
                executedSql.add(sql);
                if (sql.contains("second")) {
                    throw new SQLException(
                            "网络通信异常 jdbc:dm://db-host:5236 APP_USER APP_SECRET",
                            "08006"
                    );
                }
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));
        DmValidationEnvironment environment = DmValidationEnvironment.from(Map.of(
                "DM_SQL_VALIDATION", "true",
                "DM_JDBC_URL", "jdbc:dm://db-host:5236",
                "DM_DB_USERNAME", "APP_USER",
                "DM_DB_PASSWORD", "APP_SECRET"
        ));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "connection-loss.sql",
                        "",
                        List.of(
                                "select 'first' from dual",
                                "select 'second' from dual",
                                "select 'third' from dual"
                        )
                )),
                environment
        );

        assertThat(result.attempted()).isTrue();
        assertThat(result.successCount()).isOne();
        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("DATABASE_CONNECTION");
            assertThat(failure.statementIndex()).isEqualTo(2);
            assertThat(failure.errorSummary())
                    .contains("网络通信异常", "******")
                    .doesNotContain("jdbc:dm://db-host:5236", "APP_USER", "APP_SECRET");
        });
        assertThat(result.status()).contains("database connection was lost");
        assertThat(executedSql)
                .containsExactly("select 'first' from dual", "select 'second' from dual")
                .doesNotContain("select 'third' from dual");
    }

    @Test
    void stopsRemainingFilesAfterDatabaseConnectionIsLost() {
        List<String> executedSql = new ArrayList<>();
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                String sql = (String) args[0];
                executedSql.add(sql);
                throw new SQLException("connection has been closed", "08003");
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(
                        plannedValidationFile("first.sql", "", List.of("select 1 from dual")),
                        plannedValidationFile("later.sql", "", List.of("select 2 from dual"))
                ),
                validationEnvironment()
        );

        assertThat(result.failures()).singleElement().satisfies(failure ->
                assertThat(failure.category()).isEqualTo("DATABASE_CONNECTION"));
        assertThat(result.fileValidations()).hasSize(1);
        assertThat(executedSql).containsExactly("select 1 from dual");
    }

    @Test
    void continuesAfterOrdinarySqlExecutionFailure() {
        List<String> executedSql = new ArrayList<>();
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                String sql = (String) args[0];
                executedSql.add(sql);
                if (sql.contains("bad")) {
                    throw new SQLException("constraint check failed", "23000");
                }
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "ordinary-failure.sql",
                        "",
                        List.of("select 'bad' from dual", "select 'good' from dual")
                )),
                validationEnvironment()
        );

        assertThat(result.failures()).singleElement().satisfies(failure ->
                assertThat(failure.category()).isEqualTo("SQL_EXECUTION"));
        assertThat(result.successCount()).isOne();
        assertThat(executedSql)
                .containsExactly("select 'bad' from dual", "select 'good' from dual");
    }

    @Test
    void classifiesSchemaPreflightConnectionLossAsDatabaseConnectionFailure() {
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                throw new SQLException("连接已经关闭", "08003");
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "schema-connection-loss.sql",
                        "sample-bill",
                        List.of("select 1 from dual")
                )),
                validationEnvironment()
        );

        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("DATABASE_CONNECTION");
            assertThat(failure.errorSummary())
                    .contains("Dameng database connection was lost")
                    .doesNotContain("Invalid Dameng schema");
        });
    }

    @Test
    void validationSkipsRepeatedSchemaSelectionForEmptyFiles() {
        AtomicInteger schemaSelections = new AtomicInteger();
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")
                    && String.valueOf(args[0]).startsWith("set schema")) {
                schemaSelections.incrementAndGet();
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(
                        plannedValidationFile("empty-one.sql", "sample-bill", List.of()),
                        plannedValidationFile("empty-two.sql", "sample-bill", List.of())
                ),
                validationEnvironment()
        );

        assertThat(result.attempted()).isTrue();
        assertThat(result.successCount()).isZero();
        assertThat(result.failures()).isEmpty();
        assertThat(result.fileValidations()).hasSize(2);
        assertThat(schemaSelections)
                .as("schema preflight should run once; empty files should not select it again")
                .hasValue(1);
    }

    @Test
    void classifiesObjectDefinitionVersionFailuresAndReportsRecentDdl() {
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                String sql = (String) args[0];
                if (sql.startsWith("CALL")) {
                    throw new SQLException(
                            "对象定义[demo]被修改，版本检查失败 -7184: refresh_demo line 8",
                            "42000",
                            -7184
                    );
                }
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "version.sql",
                        "",
                        List.of(
                                "ALTER TABLE demo ADD status INT",
                                "CALL refresh_demo()"
                        )
                )),
                validationEnvironment()
        );

        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("OBJECT_DEFINITION_CHANGED");
            assertThat(failure.errorSummary())
                    .contains("-7184")
                    .contains("最近相关 DDL")
                    .contains("第 1 条 SQL");
        });
    }

    @Test
    void classifiesGeneratedIndexNameWithDifferentDefinitionPrecisely() {
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")
                    && ((String) args[0]).contains("dm_equivalent_indexes")) {
                throw new SQLException("索引[demo_idx_code]已存在");
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "index-conflict.sql",
                        "sample-index",
                        List.of("""
                                DECLARE
                                    dm_existing_count INT;
                                BEGIN
                                    SELECT COUNT(*) INTO dm_existing_count
                                    FROM (SELECT I.INDEX_NAME FROM ALL_INDEXES I) dm_equivalent_indexes;
                                    IF dm_existing_count = 0 THEN
                                        EXECUTE IMMEDIATE 'CREATE INDEX demo_idx_code ON demo (code)';
                                    END IF;
                                END
                                """)
                )),
                validationEnvironment()
        );

        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("INDEX_NAME_DEFINITION_CONFLICT");
            assertThat(failure.errorSummary())
                    .contains("non-equivalent definition")
                    .contains("demo_idx_code");
        });
    }

    @Test
    void classifiesDuplicateColumnDefaultsAsOriginalSql() {
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")
                    && ((String) args[0]).contains("CREATE TABLE")) {
                throw new SQLException("第 3 行, 第 37 列[DEFAULT]附近出现错误: 语法分析出错");
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "duplicate-default.sql",
                        "sample-bill",
                        List.of("""
                                CREATE TABLE demo (
                                    id BIGINT NOT NULL,
                                    status TINYINT DEFAULT NULL DEFAULT '0',
                                    note VARCHAR(64) DEFAULT 'DEFAULT text'
                                )
                                """)
                )),
                validationEnvironment()
        );

        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("ORIGINAL_SQL");
            assertThat(failure.errorSummary())
                    .contains("multiple DEFAULT clauses")
                    .contains("fix the source SQL");
        });
    }

    @Test
    void classifiesContradictoryColumnNullabilityAsOriginalSql() {
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")
                    && ((String) args[0]).contains("CREATE TABLE")) {
                throw new SQLException("第 3 行, 第 65 列[NOT]附近出现错误: 语法分析出错");
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "contradictory-nullability.sql",
                        "sample-city",
                        List.of("""
                                CREATE TABLE ns_city_station_message (
                                    id BIGINT NOT NULL,
                                    createTime datetime(0) NULL DEFAULT CURRENT_TIMESTAMP(0) NOT NULL,
                                    note VARCHAR(64) DEFAULT 'NULL and NOT NULL are text'
                                )
                                """)
                )),
                validationEnvironment()
        );

        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("ORIGINAL_SQL");
            assertThat(failure.errorSummary())
                    .contains("both NULL and NOT NULL")
                    .contains("fix the source SQL");
        });
    }

    @Test
    void classifiesSelectEndWithoutCaseAsOriginalSql() {
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")
                    && ((String) args[0]).contains("CREATE OR REPLACE PROCEDURE")) {
                throw new SQLException("第 7 行, 第 38 列[END]附近出现错误: 语法分析出错");
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "original-procedure.sql",
                        "sample-datacenter",
                        List.of("""
                                CREATE OR REPLACE PROCEDURE check_formula() AS
                                    month_value VARCHAR(10);
                                BEGIN
                                    SELECT DATE_FORMAT(NOW(), '%Y-%m') END INTO month_value;
                                END
                                """)
                )),
                validationEnvironment()
        );

        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("ORIGINAL_SQL");
            assertThat(failure.errorSummary())
                    .contains("END before INTO")
                    .contains("without a matching CASE")
                    .contains("fix the source stored routine");
        });
    }

    @Test
    void classifiesBareInsertValueCountMismatchAsOriginalSql() {
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")
                    && ((String) args[0]).contains("INSERT INTO")) {
                throw new SQLException("第11 行附近出现错误: 列表不匹配");
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "bare-insert.sql",
                        "sample-association",
                        List.of("INSERT INTO ns_site VALUES (1, 'demo')")
                )),
                validationEnvironment()
        );

        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("ORIGINAL_SQL");
            assertThat(failure.errorSummary())
                    .contains("without a target column list")
                    .contains("Fix the source SQL");
        });
    }

    @Test
    void detectsBareInsertValueCountFromConnectedDamengMetadataBeforeExecution() {
        AtomicInteger insertExecutions = new AtomicInteger();
        AtomicInteger resultRows = new AtomicInteger();
        ResultSet resultSet = proxy(ResultSet.class, (ignored, method, args) -> switch (method.getName()) {
            case "next" -> resultRows.getAndIncrement() == 0;
            case "getInt" -> 3;
            default -> defaultValue(method.getReturnType());
        });
        PreparedStatement metadata = proxy(PreparedStatement.class, (ignored, method, args) ->
                method.getName().equals("executeQuery") ? resultSet : defaultValue(method.getReturnType()));
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute") && ((String) args[0]).contains("INSERT INTO")) {
                insertExecutions.incrementAndGet();
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) -> switch (method.getName()) {
            case "createStatement" -> statement;
            case "prepareStatement" -> metadata;
            default -> defaultValue(method.getReturnType());
        });

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "bare-insert-metadata.sql",
                        "sample-site",
                        List.of("INSERT INTO ns_site VALUES (1, 'demo')")
                )),
                validationEnvironment()
        );

        assertThat(insertExecutions).hasValue(0);
        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("ORIGINAL_SQL");
            assertThat(failure.errorSummary())
                    .contains(SqlScriptSourceSyntaxInspector.INSERT_VALUE_COUNT_CODE)
                    .contains("expects 3 value(s)")
                    .contains("contains 2");
        });
    }

    @Test
    void schemaPreflightStopsAllSqlStatementsAndReportsOneRootFailure() {
        AtomicInteger businessStatementCount = new AtomicInteger();
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                String sql = (String) args[0];
                if (sql.startsWith("set schema")) {
                    throw new SQLException("无效的模式名");
                }
                businessStatementCount.incrementAndGet();
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "schema.sql",
                        "missing-schema",
                        List.of("select 1 from dual", "select 2 from dual")
                )),
                validationEnvironment()
        );

        assertThat(result.attempted()).isTrue();
        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("INVALID_SCHEMA");
            assertThat(failure.statementIndex()).isZero();
        });
        assertThat(businessStatementCount).hasValue(0);
    }

    @Test
    void classifiesCallsToFailedRoutineAsBlockedFailures() {
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                String sql = (String) args[0];
                if (!sql.startsWith("set schema")) {
                    throw new SQLException("routine validation failed");
                }
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "routine.sql",
                        "sample-bill",
                        List.of(
                                "CREATE OR REPLACE PROCEDURE demo_proc AS BEGIN NULL; END;",
                                "CALL demo_proc()"
                        )
                )),
                validationEnvironment()
        );

        assertThat(result.failures())
                .extracting(com.github.dmadapter.core.SqlScriptValidationFailure::category)
                .containsExactly("SQL_EXECUTION", "BLOCKED_BY_PRIOR_FAILURE");
        assertThat(result.failures().get(1).errorSummary())
                .contains("Blocked by failed statement 1")
                .contains("DEMO_PROC");
    }

    @Test
    void skipsOnlyManualReviewStatementsAndValidatesRemainingStatements() {
        List<String> executedSql = new ArrayList<>();
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                String sql = (String) args[0];
                if (!sql.startsWith("set schema")) {
                    executedSql.add(sql);
                }
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) ->
                method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType()));
        SqlScriptMigrator.PlannedSqlScriptFile file = new SqlScriptMigrator.PlannedSqlScriptFile(
                "partial-manual.sql",
                "partial-manual.sql",
                "sample-bill",
                false,
                true,
                false,
                2,
                0,
                1,
                Set.of(1),
                List.of(),
                List.of("select 'manual' from dual", "select 'validated' from dual")
        );

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(file),
                validationEnvironment()
        );

        assertThat(result.successCount()).isEqualTo(1);
        assertThat(result.failureCount()).isZero();
        assertThat(result.failures()).noneSatisfy(failure ->
                assertThat(failure.category()).isEqualTo("MANUAL_REVIEW_REQUIRED"));
        assertThat(executedSql).containsExactly("select 'validated' from dual");
    }

    @Test
    void failsValidationWhenCreatedRoutineIsInvalidWithoutJdbcException() {
        AtomicInteger resultSetNextCount = new AtomicInteger();
        ResultSet resultSet = proxy(ResultSet.class, (ignored, method, args) -> switch (method.getName()) {
            case "next" -> resultSetNextCount.getAndIncrement() == 0;
            case "getString" -> "INVALID";
            default -> defaultValue(method.getReturnType());
        });
        List<String> statusQueries = new ArrayList<>();
        PreparedStatement preparedStatement = proxy(PreparedStatement.class, (ignored, method, args) -> {
            if (method.getName().equals("executeQuery")) {
                return resultSet;
            }
            return defaultValue(method.getReturnType());
        });
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                String sql = (String) args[0];
                if (sql.startsWith("CALL")) {
                    throw new SQLException("对象处于无效状态");
                }
                return false;
            }
            if (method.getName().equals("getWarnings")) {
                return new SQLWarning("创建的对象带有编译错误");
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) -> {
            if (method.getName().equals("createStatement")) {
                return statement;
            }
            if (method.getName().equals("prepareStatement")) {
                statusQueries.add((String) args[0]);
                return preparedStatement;
            }
            return defaultValue(method.getReturnType());
        });

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "routine-invalid.sql",
                        "sample-system",
                        List.of(
                                "CREATE OR REPLACE PROCEDURE demo_proc AS BEGIN NULL; END;",
                                "CALL demo_proc()"
                        )
                )),
                validationEnvironment()
        );

        assertThat(result.successCount()).isZero();
        assertThat(result.failures())
                .extracting(com.github.dmadapter.core.SqlScriptValidationFailure::category)
                .containsExactly("INVALID_DATABASE_OBJECT", "BLOCKED_BY_PRIOR_FAILURE");
        assertThat(result.failures().get(0).errorSummary())
                .contains("PROCEDURE demo_proc is INVALID")
                .contains("创建的对象带有编译错误");
        assertThat(statusQueries).singleElement().satisfies(query -> assertThat(query)
                .contains("OWNER = SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID)")
                .doesNotContain("sample-system"));
    }

    @Test
    void recompilesInvalidRoutineToReportAndClassifyConcreteCompileError() {
        AtomicInteger resultSetNextCount = new AtomicInteger();
        ResultSet resultSet = proxy(ResultSet.class, (ignored, method, args) -> switch (method.getName()) {
            case "next" -> resultSetNextCount.getAndIncrement() == 0;
            case "getString" -> "INVALID";
            default -> defaultValue(method.getReturnType());
        });
        PreparedStatement preparedStatement = proxy(PreparedStatement.class, (ignored, method, args) ->
                method.getName().equals("executeQuery")
                        ? resultSet
                        : defaultValue(method.getReturnType()));
        List<String> executedSql = new ArrayList<>();
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                String sql = (String) args[0];
                executedSql.add(sql);
                if (sql.startsWith("ALTER PROCEDURE")) {
                    throw new SQLException("第 7 行附近出现错误: 无效的表或视图名[missing_dictionary]");
                }
                return false;
            }
            if (method.getName().equals("getWarnings")) {
                return new SQLWarning("创建的对象带有编译错误");
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) -> {
            if (method.getName().equals("createStatement")) {
                return statement;
            }
            if (method.getName().equals("prepareStatement")) {
                return preparedStatement;
            }
            return defaultValue(method.getReturnType());
        });

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "routine-compile-error.sql",
                        "sample-system",
                        List.of("CREATE OR REPLACE PROCEDURE demo_proc AS BEGIN NULL; END;")
                )),
                validationEnvironment()
        );

        assertThat(executedSql).contains("ALTER PROCEDURE demo_proc COMPILE");
        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("TEST_SCHEMA_OBJECT");
            assertThat(failure.errorSummary())
                    .contains("Recompile diagnostic")
                    .contains("missing_dictionary");
        });
    }

    @Test
    void classifiesInvalidRoutineVariableDiagnosticAsMissingSchemaObject() {
        AtomicInteger resultSetNextCount = new AtomicInteger();
        ResultSet resultSet = proxy(ResultSet.class, (ignored, method, args) -> switch (method.getName()) {
            case "next" -> resultSetNextCount.getAndIncrement() == 0;
            case "getString" -> "INVALID";
            default -> defaultValue(method.getReturnType());
        });
        PreparedStatement preparedStatement = proxy(PreparedStatement.class, (ignored, method, args) ->
                method.getName().equals("executeQuery")
                        ? resultSet
                        : defaultValue(method.getReturnType()));
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")
                    && ((String) args[0]).startsWith("ALTER PROCEDURE")) {
                throw new SQLException("第 15 行附近出现错误: 无效的变量名[siteId]");
            }
            if (method.getName().equals("getWarnings")) {
                return new SQLWarning("创建的对象带有编译错误");
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) -> {
            if (method.getName().equals("createStatement")) {
                return statement;
            }
            if (method.getName().equals("prepareStatement")) {
                return preparedStatement;
            }
            return defaultValue(method.getReturnType());
        });

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "routine-invalid-variable.sql",
                        "sample-system",
                        List.of("CREATE OR REPLACE PROCEDURE demo_proc AS BEGIN NULL; END;")
                )),
                validationEnvironment()
        );

        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("TEST_SCHEMA_OBJECT");
            assertThat(failure.errorSummary()).contains("无效的变量名[siteId]");
        });
    }

    @Test
    void failsClosedWhenCreatedObjectStatusCannotBeQueried() {
        PreparedStatement preparedStatement = proxy(PreparedStatement.class, (ignored, method, args) -> {
            if (method.getName().equals("executeQuery")) {
                throw new SQLException("无权限查询 ALL_OBJECTS");
            }
            return defaultValue(method.getReturnType());
        });
        Statement statement = proxy(Statement.class, (ignored, method, args) ->
                defaultValue(method.getReturnType()));
        Connection connection = proxy(Connection.class, (ignored, method, args) -> {
            if (method.getName().equals("createStatement")) {
                return statement;
            }
            if (method.getName().equals("prepareStatement")) {
                return preparedStatement;
            }
            return defaultValue(method.getReturnType());
        });

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "routine-status.sql",
                        "sample-system",
                        List.of("CREATE OR REPLACE FUNCTION demo_func RETURN INT AS BEGIN RETURN 1; END;")
                )),
                validationEnvironment()
        );

        assertThat(result.successCount()).isZero();
        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.category()).isEqualTo("OBJECT_STATUS_VALIDATION_FAILED");
            assertThat(failure.errorSummary())
                    .contains("FUNCTION demo_func")
                    .contains("ALL_OBJECTS");
        });
    }

    @Test
    void ignoresRoutineDefinitionsAndCallsInsideCommentsDuringValidation() {
        AtomicInteger statusQueryCount = new AtomicInteger();
        Statement statement = proxy(Statement.class, (ignored, method, args) ->
                defaultValue(method.getReturnType()));
        Connection connection = proxy(Connection.class, (ignored, method, args) -> {
            if (method.getName().equals("createStatement")) {
                return statement;
            }
            if (method.getName().equals("prepareStatement")) {
                statusQueryCount.incrementAndGet();
            }
            return defaultValue(method.getReturnType());
        });

        SqlScriptValidationRun result = new SqlScriptValidator(env -> connection).validate(
                List.of(plannedValidationFile(
                        "commented-routine.sql",
                        "sample-bill",
                        List.of("""
                                /*
                                 * CREATE PROCEDURE ignored_proc()
                                 * BEGIN
                                 *     CALL ignored_dependency();
                                 * END;
                                 */
                                DROP PROCEDURE IF EXISTS active_proc
                                """)
                )),
                validationEnvironment()
        );

        assertThat(result.successCount()).isEqualTo(1);
        assertThat(result.failureCount()).isZero();
        assertThat(statusQueryCount).hasValue(0);
    }

    @Test
    void stopsValidationAtAdapterHardTimeoutWhenJdbcDriverIgnoresInterrupts() {
        String property = "dm.adapter.sqlScriptStatementTimeoutSeconds";
        String previous = System.getProperty(property);
        CountDownLatch releaseStatement = new CountDownLatch(1);
        AtomicInteger businessStatementCount = new AtomicInteger();
        try {
            System.setProperty(property, "1");
            Statement statement = proxy(Statement.class, (ignored, method, args) -> {
                if (method.getName().equals("execute")) {
                    String sql = (String) args[0];
                    if (!sql.startsWith("set schema")) {
                        businessStatementCount.incrementAndGet();
                        while (releaseStatement.getCount() > 0) {
                            try {
                                releaseStatement.await(50, TimeUnit.MILLISECONDS);
                            } catch (InterruptedException ignoredInterrupt) {
                                // Simulate a JDBC driver that ignores thread interruption.
                            }
                        }
                    }
                }
                return defaultValue(method.getReturnType());
            });
            Connection connection = proxy(Connection.class, (ignored, method, args) ->
                    method.getName().equals("createStatement")
                            ? statement
                            : defaultValue(method.getReturnType()));

            SqlScriptValidationRun result = assertTimeout(
                    Duration.ofSeconds(3),
                    () -> new SqlScriptValidator(env -> connection).validate(
                            List.of(plannedValidationFile(
                                    "blocking.sql",
                                    "sample-bill",
                                    List.of("CALL blocking_proc()", "select 1 from dual")
                            )),
                            validationEnvironment()
                    )
            );

            assertThat(result.status()).contains("timed out");
            assertThat(result.successCount()).isZero();
            assertThat(result.failures()).singleElement().satisfies(failure -> {
                assertThat(failure.category()).isEqualTo("VALIDATION_TIMEOUT");
                assertThat(failure.statementIndex()).isEqualTo(1);
                assertThat(failure.errorSummary()).contains("hard timeout of 1 seconds");
            });
            assertThat(businessStatementCount).hasValue(1);
        } finally {
            releaseStatement.countDown();
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    @Test
    void hardTimeoutCoversJdbcStatementInitializationBeforeExecute() {
        String property = "dm.adapter.sqlScriptStatementTimeoutSeconds";
        String previous = System.getProperty(property);
        CountDownLatch releaseInitialization = new CountDownLatch(1);
        AtomicInteger timeoutConfigurationCount = new AtomicInteger();
        AtomicInteger businessStatementCount = new AtomicInteger();
        try {
            System.setProperty(property, "1");
            Statement statement = proxy(Statement.class, (ignored, method, args) -> {
                if (method.getName().equals("setQueryTimeout")
                        && timeoutConfigurationCount.incrementAndGet() == 3) {
                    while (releaseInitialization.getCount() > 0) {
                        try {
                            releaseInitialization.await(50, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException ignoredInterrupt) {
                            // Simulate a driver blocked before execute that ignores interruption.
                        }
                    }
                }
                if (method.getName().equals("execute")) {
                    String sql = (String) args[0];
                    if (!sql.startsWith("set schema")) {
                        businessStatementCount.incrementAndGet();
                    }
                }
                return defaultValue(method.getReturnType());
            });
            Connection connection = proxy(Connection.class, (ignored, method, args) ->
                    method.getName().equals("createStatement")
                            ? statement
                            : defaultValue(method.getReturnType()));

            SqlScriptValidationRun result = assertTimeout(
                    Duration.ofSeconds(3),
                    () -> new SqlScriptValidator(env -> connection).validate(
                            List.of(plannedValidationFile(
                                    "blocking-initialization.sql",
                                    "sample-bill",
                                    List.of("select 1 from dual", "select 2 from dual")
                            )),
                            validationEnvironment()
                    )
            );

            assertThat(result.status()).contains("timed out");
            assertThat(result.successCount()).isZero();
            assertThat(result.failures()).singleElement().satisfies(failure -> {
                assertThat(failure.category()).isEqualTo("VALIDATION_TIMEOUT");
                assertThat(failure.statementIndex()).isEqualTo(1);
                assertThat(failure.errorSummary()).contains("hard timeout of 1 seconds");
            });
            assertThat(timeoutConfigurationCount).hasValue(3);
            assertThat(businessStatementCount).hasValue(0);
        } finally {
            releaseInitialization.countDown();
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    @Test
    void classifiesBlockedSchemaPreflightAsValidationTimeout() throws Exception {
        String property = "dm.adapter.sqlScriptStatementTimeoutSeconds";
        String previous = System.getProperty(property);
        CountDownLatch releaseSchemaSelection = new CountDownLatch(1);
        CountDownLatch schemaSelectionStarted = new CountDownLatch(1);
        CountDownLatch cancellationRequested = new CountDownLatch(1);
        CountDownLatch connectionAbortRequested = new CountDownLatch(1);
        AtomicInteger executedStatementCount = new AtomicInteger();
        try {
            System.setProperty(property, "1");
            Statement statement = proxy(Statement.class, (ignored, method, args) -> {
                if (method.getName().equals("cancel")) {
                    cancellationRequested.countDown();
                }
                if (method.getName().equals("execute")) {
                    executedStatementCount.incrementAndGet();
                }
                if (method.getName().equals("setQueryTimeout")) {
                    schemaSelectionStarted.countDown();
                    while (releaseSchemaSelection.getCount() > 0) {
                        try {
                            releaseSchemaSelection.await(50, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException ignoredInterrupt) {
                            // Simulate a driver blocked while preparing schema selection.
                        }
                    }
                }
                return defaultValue(method.getReturnType());
            });
            Connection connection = proxy(Connection.class, (ignored, method, args) -> {
                if (method.getName().equals("abort")) {
                    connectionAbortRequested.countDown();
                }
                return method.getName().equals("createStatement")
                        ? statement
                        : defaultValue(method.getReturnType());
            });

            // Keep the adapter timeout at one second; allow scheduling and cleanup overhead
            // in the full suite, and interrupt the test if the hard timeout stops working.
            SqlScriptValidationRun result = assertTimeoutPreemptively(
                    Duration.ofSeconds(10),
                    () -> new SqlScriptValidator(env -> connection).validate(
                            List.of(plannedValidationFile(
                                    "schema-timeout.sql",
                                    "sample-bill",
                                    List.of("select 1 from dual")
                            )),
                            validationEnvironment()
                    )
            );

            assertThat(schemaSelectionStarted.getCount()).isZero();
            assertThat(releaseSchemaSelection.getCount()).isEqualTo(1);
            assertThat(executedStatementCount).hasValue(0);
            assertThat(cancellationRequested.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(connectionAbortRequested.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(result.status()).contains("timed out");
            assertThat(result.successCount()).isZero();
            assertThat(result.failures()).singleElement().satisfies(failure -> {
                assertThat(failure.sourceFile()).isEqualTo("(schema-preflight)");
                assertThat(failure.category()).isEqualTo("VALIDATION_TIMEOUT");
                assertThat(failure.errorSummary()).contains("hard timeout of 1 seconds");
            });
        } finally {
            releaseSchemaSelection.countDown();
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    @Test
    void convertsSqlExceptionContinueHandlerToStatementLevelDmBlocks() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE refresh_summary(target_month VARCHAR(10))
                BEGIN
                    DECLARE state_code CHAR(5) DEFAULT '00000';
                    DECLARE error_message TEXT;
                    DECLARE affected_rows INT;
                    DECLARE CONTINUE HANDLER FOR SQLEXCEPTION
                    BEGIN
                        GET DIAGNOSTICS CONDITION 1
                            state_code = RETURNED_SQLSTATE, error_message = MESSAGE_TEXT;
                    END;
                    IF EXISTS (SELECT 1 FROM summary_result WHERE month_no = target_month) THEN
                        DELETE FROM summary_result WHERE month_no = target_month;
                    END IF;
                    INSERT INTO summary_result(month_no, amount)
                    SELECT target_month, SUM(amount)
                    FROM summary_source;
                    IF state_code = '00000' THEN
                        GET DIAGNOSTICS affected_rows = ROW_COUNT;
                        INSERT INTO migration_log(message)
                        VALUES (CONCAT('rows=', affected_rows));
                    ELSE
                        INSERT INTO migration_log(message) VALUES (error_message);
                    END IF;
                END;
                /
                CALL refresh_summary('2026-07');
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("state_code := 'HY000'")
                .contains("error_message := SQLERRM")
                .contains("affected_rows := SQL%ROWCOUNT")
                .contains("EXCEPTION")
                .contains("WHEN OTHERS THEN")
                .doesNotContain("DECLARE CONTINUE HANDLER")
                .doesNotContain("GET DIAGNOSTICS")
                .doesNotContain("RETURNED_SQLSTATE")
                .doesNotContain("MESSAGE_TEXT");
        assertThat(converted.sql().split("WHEN OTHERS THEN", -1).length - 1)
                .isGreaterThanOrEqualTo(5);
        assertThat(converted.report().files()).singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_SQL_EXCEPTION_HANDLER_TO_DM_BLOCK_RULE));
    }

    @Test
    void skipsLargeIgnoredSqlExceptionExitHandlerTextWithinTimeLimit() {
        String ignoredHandler = "x".repeat(150_000)
                + " DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN RESIGNAL; END; "
                + "x".repeat(150_000);
        String procedure = """
                CREATE PROCEDURE large_dynamic_sql()
                BEGIN
                    SET v_sql = '%s';
                    -- DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN RESIGNAL; END;
                    SELECT 1;
                END;
                """.formatted(ignoredHandler);

        String converted = assertTimeoutPreemptively(
                Duration.ofSeconds(3),
                () -> convertMysqlSqlExceptionExitHandler(procedure)
        );

        assertThat(converted).isSameAs(procedure);
    }

    @Test
    void convertsIndentedSqlExceptionExitHandlerAndPreservesItsBody() throws Exception {
        String procedure = """
                CREATE PROCEDURE refresh_summary()
                BEGIN
                    DECLARE EXIT HANDLER FOR SQLEXCEPTION
                    BEGIN
                        INSERT INTO migration_log(message) VALUES ('refresh failed');
                        RESIGNAL;
                    END;
                    INSERT INTO summary_result(id) VALUES (1);
                END;
                """;

        String converted = convertMysqlSqlExceptionExitHandler(procedure);

        assertThat(converted)
                .contains(
                        "INSERT INTO summary_result(id) VALUES (1);",
                        "EXCEPTION\n",
                        "WHEN OTHERS THEN",
                        "INSERT INTO migration_log(message) VALUES ('refresh failed');",
                        "RAISE;"
                )
                .doesNotContain("DECLARE EXIT HANDLER", "RESIGNAL");
    }

    @Test
    void convertsOuterRollbackResignalHandlerAndUnblocksDependentCall() throws Exception {
        String original = """
                DELIMITER $$
                CREATE PROCEDURE apply_change(IN p_fail INT)
                proc: BEGIN
                    DECLARE v_count INT DEFAULT 0;
                    DECLARE EXIT HANDLER FOR SQLEXCEPTION
                    BEGIN
                        -- Preserve the transaction rollback before rethrowing.
                        ROLLBACK;
                        RESIGNAL;
                    END;
                    SELECT COUNT(*) INTO v_count FROM change_rows;
                    IF v_count = 1 THEN
                        START TRANSACTION;
                        UPDATE change_rows SET value = 20 WHERE id = 1;
                        IF p_fail = 1 THEN
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'change failed';
                        END IF;
                        COMMIT;
                    END IF;
                END$$
                DELIMITER ;
                CALL apply_change(0);
                """;

        ConvertedScript converted = migrateSingleScript(original);

        assertThat(converted.report().manualReviewItems()).isEmpty();
        assertThat(converted.sql())
                .contains("EXCEPTION\n", "WHEN OTHERS THEN", "ROLLBACK;\n", "RAISE;",
                        "-- Preserve the transaction rollback before rethrowing.",
                        "RAISE_APPLICATION_ERROR(-20000, 'change failed')", "CALL apply_change(0)")
                .doesNotContain("DECLARE EXIT HANDLER", "RESIGNAL", "proc:");
        assertThat(converted.sql()).contains("COMMIT;\n        START TRANSACTION;\n        UPDATE");
        assertThat(converted.report().files()).flatExtracting(file -> file.appliedRules())
                .contains(SqlScriptMigrator.MYSQL_PROCEDURE_SQL_EXCEPTION_HANDLER_TO_DM_BLOCK_RULE);
        assertThat(Files.readString(tempDir.resolve("sql/v2/procedure.sql"))).isEqualTo(original);
    }

    @Test
    void doesNotDuplicateExplicitCommitBeforeTransactionStart() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE start_again()
                BEGIN
                    COMMIT;
                    -- already explicitly ends the preceding transaction
                    START TRANSACTION;
                    INSERT INTO change_log(message) VALUES ('changed');
                    COMMIT;
                END;
                /
                """);
        assertThat(converted.sql().split("COMMIT;", -1)).hasSize(3);
        assertThat(converted.report().manualReviewItems()).isEmpty();
    }

    @Test
    void preservesCommentsInTransactionStartsAndKeepsOptionsForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE two_transactions()
                BEGIN
                    START /* first transaction */ TRANSACTION;
                    INSERT INTO change_log(message) VALUES ('first');
                    START TRANSACTION;
                    INSERT INTO change_log(message) VALUES ('second');
                    COMMIT;
                END;
                /
                """);
        assertThat(converted.sql()).contains("COMMIT;\n    START /* first transaction */ TRANSACTION;",
                "COMMIT;\n    START TRANSACTION;");
        assertThat(converted.sql().split("COMMIT;", -1)).hasSize(4);
        assertThat(converted.report().manualReviewItems()).isEmpty();

        ConvertedScript withOptions = migrateSingleScript("""
                CREATE PROCEDURE read_only_transaction()
                BEGIN
                    START TRANSACTION READ ONLY;
                    COMMIT;
                END;
                /
                """);
        assertThat(withOptions.report().manualReviewItems()).singleElement()
                .satisfies(item -> assertThat(item.reason()).contains("START TRANSACTION options"));
        assertThat(withOptions.sql()).contains("START TRANSACTION READ ONLY;");
    }

    @Test
    void preservesTransactionKeywordsInsideIgnoredText() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE ignored_transaction()
                BEGIN
                    DECLARE v_message VARCHAR(100);
                    -- START TRANSACTION; ROW_COUNT()
                    SET v_message = 'START TRANSACTION; ROW_COUNT()';
                    INSERT INTO change_log(message) VALUES (v_message);
                END;
                /
                """);
        assertThat(converted.sql()).contains("-- START TRANSACTION; ROW_COUNT()",
                "v_message := 'START TRANSACTION; ROW_COUNT()'");
        assertThat(converted.report().manualReviewItems()).isEmpty();
    }

    @Test
    void keepsNestedAndNontrivialTransactionExitHandlersForManualReview() throws Exception {
        for (String body : List.of("COMMIT;", "ROLLBACK TO SAVEPOINT s1;", "ROLLBACK 'invalid';",
                "ROLLBACK; INSERT INTO change_log VALUES (1);",
                "IF 1 = 1 THEN ROLLBACK; END IF;")) {
            String original = """
                    CREATE PROCEDURE unsafe_handler()
                    BEGIN
                        DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN %s RESIGNAL; END;
                        UPDATE change_rows SET value = 20;
                    END;
                    """.formatted(body);
            assertThat(convertMysqlSqlExceptionExitHandler(original)).isSameAs(original);
        }
        String nested = """
                CREATE PROCEDURE nested_handler()
                BEGIN
                    BEGIN
                        DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN ROLLBACK; RESIGNAL; END;
                        UPDATE change_rows SET value = 20;
                    END;
                    INSERT INTO change_log VALUES (1);
                END;
                """;
        assertThat(convertMysqlSqlExceptionExitHandler(nested)).isSameAs(nested);
        ConvertedScript converted = migrateSingleScript(nested);
        assertThat(converted.report().manualReviewItems()).singleElement()
                .satisfies(item -> assertThat(item.reason()).contains("HANDLER"));
        assertThat(converted.sql()).contains("DECLARE EXIT HANDLER FOR SQLEXCEPTION");
    }

    @Test
    void keepsAmbiguousOrUnsupportedSqlExceptionExitHandlersUnchanged() throws Exception {
        String multipleHandlers = """
                CREATE PROCEDURE multiple_handlers()
                BEGIN
                    DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN RESIGNAL; END;
                    DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN RESIGNAL; END;
                    SELECT 1;
                END;
                """;
        String missingResignal = """
                CREATE PROCEDURE handler_without_resignal()
                BEGIN
                    DECLARE EXIT HANDLER FOR SQLEXCEPTION
                    BEGIN
                        INSERT INTO migration_log(message) VALUES ('failed');
                    END;
                    SELECT 1;
                END;
                """;
        String unsupportedControlFlow = """
                CREATE PROCEDURE handler_with_if()
                BEGIN
                    DECLARE EXIT HANDLER FOR SQLEXCEPTION
                    BEGIN
                        IF retry_count > 0 THEN
                            SET retry_count = retry_count - 1;
                        END IF;
                        RESIGNAL;
                    END;
                    SELECT 1;
                END;
                """;

        assertThat(convertMysqlSqlExceptionExitHandler(multipleHandlers)).isSameAs(multipleHandlers);
        assertThat(convertMysqlSqlExceptionExitHandler(missingResignal)).isSameAs(missingResignal);
        assertThat(convertMysqlSqlExceptionExitHandler(unsupportedControlFlow)).isSameAs(unsupportedControlFlow);
    }

    @Test
    void keepsSqlExceptionContinueHandlerWithProcedureCallForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE refresh_summary()
                BEGIN
                    DECLARE state_code CHAR(5) DEFAULT '00000';
                    DECLARE error_message TEXT;
                    DECLARE CONTINUE HANDLER FOR SQLEXCEPTION
                    BEGIN
                        GET DIAGNOSTICS CONDITION 1
                            state_code = RETURNED_SQLSTATE, error_message = MESSAGE_TEXT;
                    END;
                    CALL refresh_summary_source();
                    INSERT INTO migration_log(message) VALUES (error_message);
                END;
                /
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(1);
        assertThat(converted.report().manualReviewItems()).singleElement()
                .satisfies(item -> assertThat(item.reason()).contains("HANDLER"));
        assertThat(converted.sql())
                .contains("DECLARE CONTINUE HANDLER FOR SQLEXCEPTION")
                .doesNotContain("state_code := 'HY000'");
    }

    @Test
    void sqlScriptValidationTimeoutCanBeOverriddenWithSystemProperty() {
        String property = "dm.adapter.sqlScriptStatementTimeoutSeconds";
        String previous = System.getProperty(property);
        try {
            System.setProperty(property, "45");

            assertThat(SqlScriptValidator.statementTimeoutSeconds()).isEqualTo(45);
        } finally {
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    @Test
    void reportsSqlScriptPlanningAndValidationProgress() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260423.sql"), "select 1 from dual;\n");
        List<String> progress = new ArrayList<>();

        new SqlScriptMigrator(
                new MySqlToDmSqlConverter(),
                new RecordingValidator(),
                progress::add
        ).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-bill",
                "",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(progress)
                .anySatisfy(message -> assertThat(message).contains("Discovered SQL script files: 1"))
                .anySatisfy(message -> assertThat(message).contains("Planning SQL script [1/1]"))
                .anySatisfy(message -> assertThat(message).contains("Planned SQL script [1/1]").contains("elapsedMs="))
                .anySatisfy(message -> assertThat(message).contains("Starting SQL script database validation"))
                .anySatisfy(message -> assertThat(message).contains("SQL script migration completed").contains("elapsedMs="));
    }

    @Test
    void batchSilentModeSkipsDatabaseValidationAndValidationOnlyWarnings() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        Path validationPlan = tempDir.resolve("reports/sql-script-validation-plan.json");
        write(sqlRoot.resolve("20260807_system.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_insert()
                BEGIN
                    CALL addOrUpdate_dictionary();
                END$$
                DELIMITER ;
                """);
        RecordingValidator validator = new RecordingValidator();
        List<String> progress = new ArrayList<>();

        SqlScriptMigrationReport report = new SqlScriptMigrator(
                new MySqlToDmSqlConverter(),
                validator,
                progress::add
        ).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "",
                "",
                List.of(),
                DmValidationEnvironment.batchSilent(),
                DamengTargetCapabilities.unknown(),
                validationPlan
        ));

        assertThat(report.validationAttempted()).isFalse();
        assertThat(report.validationStatus()).isEqualTo(SqlScriptMigrator.BATCH_VALIDATION_STATUS);
        assertThat(report.validationPlan()).isEmpty();
        assertThat(report.validationSuccessCount()).isZero();
        assertThat(report.validationFailureCount()).isZero();
        assertThat(report.warnings()).noneSatisfy(warning -> assertThat(warning)
                .containsAnyOf("System SQL script has no --system-schema", "外部存储过程依赖"));
        assertThat(validator.files).isEmpty();
        assertThat(validationPlan).doesNotExist();
        assertThat(progress).noneSatisfy(message -> assertThat(message)
                .containsAnyOf(
                        "SQL script validation plan written",
                        "Starting SQL script database validation",
                        "SQL script database validation completed"
                ));
    }

    @Test
    void parsesLargeMultilineStatementInLinearTime() {
        StringBuilder sql = new StringBuilder("insert into demo(id, content) values\n");
        int rowCount = 20_000;
        for (int i = 0; i < rowCount; i++) {
            sql.append('(')
                    .append(i)
                    .append(", 'abcdefghijklmnopqrstuvwxyz0123456789abcdefghijklmnopqrstuvwxyz0123456789')")
                    .append(i + 1 == rowCount ? ";\n" : ",\n");
        }

        List<String> statements = assertTimeout(
                Duration.ofSeconds(5),
                () -> SqlScriptParser.statements(sql.toString())
        );

        assertThat(statements).singleElement().asString()
                .startsWith("insert into demo")
                .contains("(19999,");
    }

    @Test
    void rejectsLargeProcedureBeforeRunningConvertedTriggerRegex() {
        String largeProcedure = "CREATE OR REPLACE PROCEDURE demo AS BEGIN\n"
                + "    select 1 from dual;\n".repeat(40_000)
                + "END;";

        assertTimeout(
                Duration.ofSeconds(1),
                () -> assertThat(migrator(new RecordingValidator())
                        .isConvertedSimpleDateEndTrigger(largeProcedure))
                        .isFalse()
        );
    }

    @Test
    void parallelLargeProcedureConversionMatchesSequentialOutput() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        String filler = "    -- parallel conversion filler 012345678901234567890123456789\n".repeat(1_000);
        write(sqlRoot.resolve("procedures.sql"), """
                DELIMITER $$
                CREATE PROCEDURE first_proc()
                BEGIN
                %s
                    SELECT IFNULL(1, 0);
                END$$
                CREATE PROCEDURE second_proc()
                BEGIN
                %s
                    SELECT DATE_ADD(NOW(), INTERVAL 1 DAY);
                END$$
                CREATE PROCEDURE third_proc()
                BEGIN
                %s
                    SELECT 3;
                END$$
                DELIMITER ;
                """.formatted(filler, filler, filler));
        String property = "dm.adapter.sqlScriptConversionThreads";
        String previous = System.getProperty(property);
        try {
            System.setProperty(property, "1");
            SqlScriptMigrationReport sequentialReport = migrateScriptRoot(
                    sqlRoot,
                    tempDir.resolve("sql/sequential")
            );
            System.setProperty(property, "3");
            SqlScriptMigrationReport parallelReport = migrateScriptRoot(
                    sqlRoot,
                    tempDir.resolve("sql/parallel")
            );

            assertThat(Files.readString(tempDir.resolve("sql/parallel/procedures.sql")))
                    .isEqualTo(Files.readString(tempDir.resolve("sql/sequential/procedures.sql")));
            assertThat(parallelReport.files().get(0).convertedStatementCount())
                    .isEqualTo(sequentialReport.files().get(0).convertedStatementCount());
            assertThat(parallelReport.files().get(0).manualReviewStatementCount())
                    .isEqualTo(sequentialReport.files().get(0).manualReviewStatementCount());
        } finally {
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    @Test
    void reportsSlowValidationStatementWithoutLoggingSqlText() {
        String property = "dm.adapter.sqlScriptSlowOperationLogMillis";
        String previous = System.getProperty(property);
        List<String> progress = new CopyOnWriteArrayList<>();
        String sensitiveSql = "select 'SENSITIVE_LITERAL' from dual";
        Statement statement = proxy(Statement.class, (ignored, method, args) -> {
            if (method.getName().equals("execute")) {
                String sql = (String) args[0];
                if (!sql.startsWith("set schema")) {
                    Thread.sleep(80L);
                }
                return true;
            }
            return defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (ignored, method, args) -> {
            if (method.getName().equals("createStatement")) {
                return statement;
            }
            return defaultValue(method.getReturnType());
        });
        DmValidationEnvironment environment = DmValidationEnvironment.from(Map.of(
                "DM_SQL_VALIDATION", "true",
                "DM_JDBC_URL", "jdbc:dm://test-host:5236",
                "DM_DB_USERNAME", "TEST_USER",
                "DM_DB_PASSWORD", "TEST_PASSWORD"
        ));

        try {
            System.setProperty(property, "5");
            SqlScriptValidationRun result = new SqlScriptValidator(env -> connection, progress::add).validate(
                    List.of(new SqlScriptMigrator.PlannedSqlScriptFile(
                            "slow.sql",
                            "slow.sql",
                            "sample-bill",
                            false,
                            true,
                            false,
                            1,
                            0,
                            0,
                            Set.of(),
                            List.of(),
                            List.of(sensitiveSql)
                    )),
                    environment
            );

            assertThat(result.successCount()).isEqualTo(1);
            assertThat(progress)
                    .anySatisfy(message -> assertThat(message)
                            .contains("Slow SQL script statement still running")
                            .contains("file=slow.sql")
                            .contains("statement=1/1")
                            .contains("sqlType=SELECT"));
            assertThat(String.join("\n", progress)).doesNotContain("SENSITIVE_LITERAL");
        } finally {
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    private SqlScriptMigrator migrator(SqlScriptMigrator.Validator validator) {
        return new SqlScriptMigrator(new MySqlToDmSqlConverter(), validator);
    }

    private SqlScriptMigrator.PlannedSqlScriptFile plannedValidationFile(
            String file,
            String schema,
            List<String> statements
    ) {
        return new SqlScriptMigrator.PlannedSqlScriptFile(
                file,
                file,
                schema,
                false,
                true,
                false,
                statements.size(),
                0,
                0,
                Set.of(),
                List.of(),
                statements
        );
    }

    private DmValidationEnvironment validationEnvironment() {
        return DmValidationEnvironment.from(Map.of(
                "DM_SQL_VALIDATION", "true",
                "DM_JDBC_URL", "jdbc:dm://localhost:5236",
                "DM_DB_USERNAME", "SYSDBA",
                "DM_DB_PASSWORD", "SYSDBA"
        ));
    }

    @Test
    void preservesDefaultBaseScriptAndUsesItsRoutineForProcedureDependencyChecks() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("00000000.sql"), "select 'mysql base';\n");
        write(sqlRootOut.resolve("00000000.sql"), """
                CREATE OR REPLACE PROCEDURE log_sql_execution() AS
                BEGIN
                    NULL;
                END;
                /
                """);
        write(sqlRoot.resolve("20260205.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_insert()
                BEGIN
                    CALL log_sql_execution();
                END$$
                DELIMITER ;
                """);
        RecordingValidator validator = new RecordingValidator();

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir, sqlRoot, sqlRootOut, false, "sample-app", "", DmValidationEnvironment.from(Map.of())
        ));

        assertThat(Files.readString(sqlRootOut.resolve("00000000.sql"))).contains("log_sql_execution");
        assertThat(report.scannedFileCount()).isEqualTo(2);
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(validator.files).extracting(SqlScriptMigrator.PlannedSqlScriptFile::sourceDisplay)
                .contains("(output-only) 00000000.sql", "20260205.sql");
    }

    @Test
    void usesPreservedDamengBaseScriptForDependencyChecksDuringDryRun() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("00000000.sql"), "select 'mysql base';\n");
        write(sqlRootOut.resolve("00000000.sql"), """
                CREATE OR REPLACE PROCEDURE batch_insert_ns_core_resourcecolumn(input_json IN JSON) AS
                BEGIN
                    NULL;
                END;
                /
                """);
        write(sqlRoot.resolve("20260205.sql"), """
                DELIMITER $$
                CREATE PROCEDURE seed_resourcecolumn()
                BEGIN
                    CALL batch_insert_ns_core_resourcecolumn('[]');
                END$$
                DELIMITER ;
                """);
        write(sqlRoot.resolve("20260507.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_insert_ns_core_resourcecolumn(IN input_json JSON)
                BEGIN
                    SELECT 1 FROM dual;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new FailingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                true,
                "sample-system",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(report.warnings()).noneSatisfy(warning ->
                assertThat(warning).contains("batch_insert_ns_core_resourcecolumn"));
        assertThat(report.files()).extracting(com.github.dmadapter.core.SqlScriptFileResult::sourceFile)
                .contains("(preserved output) 00000000.sql");
    }

    @Test
    void treatsRoutineDependencyOutsideCurrentQueueAsExternalDependency() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_insert()
                BEGIN
                    CALL log_sql_execution();
                END$$
                DELIMITER ;
                """);
        RecordingValidator validator = new RecordingValidator();

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir, sqlRoot, sqlRootOut, false, "sample-app", "", DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(report.warnings()).noneSatisfy(warning ->
                assertThat(warning).contains("log_sql_execution"));
        assertThat(validator.files).singleElement().satisfies(file ->
                assertThat(file.manualReviewStatementIndexes()).isEmpty());
    }

    @Test
    void warnsAboutExternalProcedureDependenciesWhenDatabaseValidationIsSkipped() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205_system.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_insert()
                BEGIN
                    CALL log_sql_execution();
                    CALL addorupdate_dictionary();
                    CALL log_sql_execution();
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new FailingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                true,
                "sample-app",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(report.warnings()).anySatisfy(warning -> assertThat(warning)
                .contains("schema=sample-system")
                .contains("addorupdate_dictionary")
                .contains("log_sql_execution"));
    }

    @Test
    void warnsAboutExternalProcedureDependenciesWhenValidationConnectionFails() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205_system.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_insert()
                BEGIN
                    CALL log_sql_execution();
                END$$
                DELIMITER ;
                """);
        SqlScriptMigrator.Validator unavailableValidator = (files, environment) ->
                SqlScriptValidationRun.notAttempted(
                        "Dameng SQL script validation connection failed.",
                        List.of("connection unavailable")
                );

        SqlScriptMigrationReport report = migrator(unavailableValidator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-app",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(report.warnings()).anySatisfy(warning -> assertThat(warning)
                .contains("schema=sample-system")
                .contains("log_sql_execution"));
    }

    @Test
    void suppressesWarningsForExternalProceduresThatAreValidInCurrentTarget() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205_system.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_insert()
                BEGIN
                    CALL addOrUpdate_dictionary();
                    CALL SharedSchema.MixedCaseProc();
                END$$
                DELIMITER ;
                """);
        ExternalProcedureStatusValidator validator = new ExternalProcedureStatusValidator(Map.of());

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-app",
                "sample-system",
                validationEnvironment()
        ));

        assertThat(report.warnings()).noneSatisfy(warning ->
                assertThat(warning).contains("外部存储过程依赖"));
        assertThat(validator.dependencies)
                .containsEntry("sample-system", Set.of("addOrUpdate_dictionary"))
                .containsEntry("SharedSchema", Set.of("MixedCaseProc"));
    }

    @Test
    void reportsOnlyExternalProceduresThatAreMissingOrInvalid() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205_system.sql"), """
                DELIMITER $$
                CREATE PROCEDURE batch_insert()
                BEGIN
                    CALL healthy_proc();
                    CALL invalid_proc();
                    CALL missing_proc();
                END$$
                DELIMITER ;
                """);
        ExternalProcedureStatusValidator validator = new ExternalProcedureStatusValidator(Map.of(
                "sample-system",
                Map.of("invalid_proc", "STATUS_INVALID", "missing_proc", "NOT_FOUND")
        ));

        SqlScriptMigrationReport report = migrator(validator).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-app",
                "sample-system",
                validationEnvironment()
        ));

        assertThat(report.warnings()).singleElement().satisfies(warning -> assertThat(warning)
                .contains("外部存储过程依赖在当前达梦目标库不可用")
                .contains("invalid_proc(STATUS_INVALID)")
                .contains("missing_proc(NOT_FOUND)")
                .doesNotContain("healthy_proc")
                .doesNotContain("尚未完成达梦验证"));
    }

    @Test
    void queriesExternalProcedureStatusByCaseInsensitiveOwnerAndName() {
        List<List<String>> queriedKeys = new ArrayList<>();
        AtomicReference<String> schema = new AtomicReference<>();
        AtomicReference<String> procedure = new AtomicReference<>();
        PreparedStatement preparedStatement = proxy(PreparedStatement.class, (ignored, method, args) -> {
            switch (method.getName()) {
                case "setString" -> {
                    if ((int) args[0] == 1) {
                        schema.set((String) args[1]);
                    } else if ((int) args[0] == 2) {
                        procedure.set((String) args[1]);
                    }
                }
                case "executeQuery" -> {
                    queriedKeys.add(List.of(schema.get(), procedure.get()));
                    AtomicInteger next = new AtomicInteger();
                    return proxy(ResultSet.class, (ignoredResultSet, resultMethod, resultArgs) ->
                            switch (resultMethod.getName()) {
                                case "next" -> next.getAndIncrement() == 0;
                                case "getString" -> "VALID";
                                default -> defaultValue(resultMethod.getReturnType());
                            });
                }
                default -> {
                }
            }
            return defaultValue(method.getReturnType());
        });
        List<String> preparedSql = new ArrayList<>();
        Connection connection = proxy(Connection.class, (ignored, method, args) -> {
            if (method.getName().equals("prepareStatement")) {
                preparedSql.add((String) args[0]);
                return preparedStatement;
            }
            return defaultValue(method.getReturnType());
        });

        ExternalProcedureValidationRun result = new SqlScriptValidator(env -> connection)
                .validateExternalProcedures(
                        Map.of(
                                "sample-system", Set.of("addOrUpdate_dictionary"),
                                "Mixed-Schema", Set.of("MixedCaseProc")
                        ),
                        validationEnvironment()
                );

        assertThat(result.attempted()).isTrue();
        assertThat(result.issues()).isEmpty();
        assertThat(queriedKeys)
                .containsExactlyInAnyOrder(
                        List.of("sample-system", "addOrUpdate_dictionary"),
                        List.of("Mixed-Schema", "MixedCaseProc")
                );
        assertThat(preparedSql).singleElement().satisfies(sql -> assertThat(sql)
                .contains("UPPER(OWNER) = UPPER(?)")
                .contains("UPPER(OBJECT_NAME) = UPPER(?)")
                .contains("OBJECT_TYPE = 'PROCEDURE'"));
    }

    @Test
    void recompilesProcedureAfterSafeForwardDependencyInSameFile() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205.sql"), """
                DELIMITER $$
                CREATE PROCEDURE caller_proc()
                BEGIN
                    CALL later_proc();
                END$$
                CREATE PROCEDURE later_proc()
                BEGIN
                    SELECT 1 FROM dual;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir, sqlRoot, sqlRootOut, false, "sample-app", "", DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
        String output = Files.readString(sqlRootOut.resolve("20260205.sql"));
        assertThat(output)
                .contains("CREATE OR REPLACE PROCEDURE caller_proc() AS")
                .contains("CREATE OR REPLACE PROCEDURE later_proc() AS")
                .contains("ALTER PROCEDURE caller_proc COMPILE");
        assertThat(output.indexOf("CREATE OR REPLACE PROCEDURE later_proc() AS"))
                .isLessThan(output.indexOf("ALTER PROCEDURE caller_proc COMPILE"));
        assertThat(report.files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.DM_PROCEDURE_RECOMPILE_AFTER_FORWARD_DEPENDENCY_RULE
                ));
    }

    @Test
    void doesNotUseProcedureDeclaredInAnotherSchemaToSatisfyDependency() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205.sql"), """
                DELIMITER $$
                CREATE PROCEDURE shared_proc()
                BEGIN
                    SELECT 1 FROM dual;
                END$$
                DELIMITER ;
                """);
        write(sqlRoot.resolve("20260205_system.sql"), """
                DELIMITER $$
                CREATE PROCEDURE system_caller()
                BEGIN
                    CALL shared_proc();
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new FailingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                true,
                "sample-app",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(report.warnings()).anySatisfy(warning -> assertThat(warning)
                .contains("schema=sample-system")
                .contains("shared_proc"));
    }

    @Test
    void respectsSchemaQualifiedProcedureDependencyOrdering() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260204.sql"), """
                DELIMITER $$
                CREATE PROCEDURE app_caller()
                BEGIN
                    CALL `sample-system`.`shared_proc`();
                END$$
                DELIMITER ;
                """);
        write(sqlRoot.resolve("20260205_system.sql"), """
                DELIMITER $$
                CREATE PROCEDURE shared_proc()
                BEGIN
                    SELECT 1 FROM dual;
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-app",
                "sample-system",
                DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isEqualTo(1);
        assertThat(report.manualReviewItems()).singleElement().satisfies(item -> assertThat(item.reason())
                .contains("依赖顺序错误")
                .contains("sample-system.shared_proc"));
    }

    @Test
    void allowsRecursiveProcedureCalls() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260205.sql"), """
                DELIMITER $$
                CREATE PROCEDURE recursive_proc()
                BEGIN
                    CALL recursive_proc();
                END$$
                DELIMITER ;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir, sqlRoot, sqlRootOut, false, "sample-app", "", DmValidationEnvironment.from(Map.of())
        ));

        assertThat(report.manualReviewSqlCount()).isZero();
    }

    @Test
    void rewritesQuotedLengthEqualityToSafeExpansionAndKeepsSchemaLocal() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS change_col_ns_contract_bpm_bpmurl;

                CREATE OR REPLACE PROCEDURE change_col_ns_contract_bpm_bpmurl() AS
                    dm_adapter_exists INT;
                BEGIN
                    SELECT COUNT(*) INTO dm_adapter_exists FROM (
                        SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS
                        WHERE OWNER = SYS_CONTEXT('USERENV','CURRENT_SCHEMA')
                          AND TABLE_NAME = 'ns_contract_bpm'
                          AND COLUMN_NAME = 'bpmUrl'
                          AND CHAR_LENGTH = '300'
                    ) dm_adapter_exists_check;
                    IF dm_adapter_exists = 0 THEN
                        EXECUTE IMMEDIATE 'ALTER TABLE ns_contract_bpm MODIFY bpmUrl varchar(300) DEFAULT NULL';
                    END IF;
                END;
                /

                CALL change_col_ns_contract_bpm_bpmurl();
                DROP PROCEDURE IF EXISTS change_col_ns_contract_bpm_bpmurl;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("DECLARE")
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID);")
                .contains("OWNER = dm_adapter_schema")
                .contains("UPPER(TABLE_NAME) = UPPER('ns_contract_bpm')")
                .contains("UPPER(COLUMN_NAME) = UPPER('bpmUrl')")
                .contains("UPPER(DATA_TYPE) IN ('CHAR', 'VARCHAR', 'VARCHAR2') AND CHAR_LENGTH < 300")
                .contains("IF dm_adapter_exists > 0 THEN")
                .doesNotContain("CREATE OR REPLACE PROCEDURE")
                .doesNotContain("CALL change_col_ns_contract_bpm_bpmurl")
                .doesNotContain("DROP PROCEDURE IF EXISTS")
                .doesNotContain("dm_adapter_schema IN VARCHAR")
                .doesNotContain("SYS_CONTEXT")
                .doesNotContain("'sample-app'");
    }

    @Test
    void removesLegacyCurrentSchemaParameterFromLowCodeProcedure() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS change_col_ns_contract_bpm_bpmurl;

                CREATE OR REPLACE PROCEDURE change_col_ns_contract_bpm_bpmurl (
                    dm_adapter_schema IN VARCHAR
                        DEFAULT SYS_CONTEXT('USERENV','CURRENT_SCHEMA')
                ) AS
                    dm_adapter_exists INT;
                BEGIN
                    SELECT COUNT(*) INTO dm_adapter_exists FROM (
                        SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS
                        WHERE OWNER = dm_adapter_schema
                          AND UPPER(TABLE_NAME) = UPPER('ns_contract_bpm')
                          AND UPPER(COLUMN_NAME) = UPPER('bpmUrl')
                          AND CHAR_LENGTH = '300'
                    ) dm_adapter_exists_check;
                    IF dm_adapter_exists = 0 THEN
                        EXECUTE IMMEDIATE
                            'ALTER TABLE ns_contract_bpm MODIFY bpmUrl varchar(300) DEFAULT NULL';
                    END IF;
                END;
                /

                CALL change_col_ns_contract_bpm_bpmurl (
                    SYS_CONTEXT('USERENV','CURRENT_SCHEMA')
                );
                DROP PROCEDURE IF EXISTS change_col_ns_contract_bpm_bpmurl;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("DECLARE")
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID);")
                .doesNotContain("CREATE OR REPLACE PROCEDURE")
                .doesNotContain("CALL change_col_ns_contract_bpm_bpmurl")
                .doesNotContain("DROP PROCEDURE IF EXISTS")
                .doesNotContain("dm_adapter_schema IN VARCHAR")
                .doesNotContain("SYS_CONTEXT")
                .doesNotContain("'sample-app'");
    }

    @Test
    void resolvesMysqlProcedureMetadataSchemaAtRuntimeWithoutEmbeddingCliSchema() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS add_column_organization_no;
                DELIMITER $$
                CREATE PROCEDURE `add_column_organization_no`()
                BEGIN
                    IF NOT EXISTS (
                        SELECT COLUMN_NAME
                        FROM INFORMATION_SCHEMA.COLUMNS
                        WHERE table_name = 'ns_system_organization'
                          AND table_schema = (SELECT DATABASE())
                          AND column_name = 'organization_no'
                    ) THEN
                        ALTER TABLE `ns_system_organization`
                            ADD COLUMN `organization_no` varchar(64) NULL COMMENT '组织编号';
                    END IF;
                END$$
                DELIMITER ;
                CALL `add_column_organization_no`();
                DROP PROCEDURE IF EXISTS add_column_organization_no;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("DECLARE")
                .contains("FROM SYS.SYSOBJECTS T")
                .contains("JOIN SYS.SYSCOLUMNS C ON C.ID = T.ID")
                .contains("T.SCHID = CURRENT_SCHID")
                .contains("T.NAME IN ('ns_system_organization', UPPER('ns_system_organization'))")
                .contains("C.NAME IN ('organization_no', UPPER('organization_no'))")
                .doesNotContain("CREATE OR REPLACE PROCEDURE")
                .doesNotContain("CALL add_column_organization_no")
                .doesNotContain("DROP PROCEDURE IF EXISTS")
                .doesNotContain("INFORMATION_SCHEMA")
                .doesNotContain("ALL_TAB_COLUMNS")
                .doesNotContain("DATABASE()")
                .doesNotContain("SYS_CONTEXT")
                .doesNotContain("dm_adapter_schema")
                .doesNotContain("'sample-app'");
    }

    @Test
    void alwaysUsesExplicitCharacterSemanticsForUtf8mb4Varchar() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("table.sql"), """
                CREATE TABLE demo (
                    id BIGINT,
                    display_name VARCHAR(100)
                ) DEFAULT CHARSET=utf8mb4;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("table.sql")))
                .contains("VARCHAR(100 CHAR)")
                .doesNotContain("VARCHAR(400)");
    }

    @Test
    void byteLengthRewriteDoesNotChangeTypeTextInsideStringLiterals() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("table.sql"), """
                CREATE TABLE demo (
                    display_name VARCHAR(100) DEFAULT 'source VARCHAR(255)'
                ) DEFAULT CHARSET=utf8mb4;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("table.sql")))
                .contains("VARCHAR(100 CHAR)")
                .contains("'source VARCHAR(255)'")
                .doesNotContain("'source VARCHAR(255 CHAR)'");
    }

    @Test
    void alwaysUsesExplicitCharacterSemanticsForUtf8Varchar() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("table.sql"), """
                CREATE TABLE demo (
                    display_name VARCHAR(100)
                ) DEFAULT CHARSET=utf8;
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("table.sql")))
                .contains("VARCHAR(100 CHAR)")
                .doesNotContain("VARCHAR(300)");
    }

    @Test
    void usesExplicitCharacterSemanticsWhenSourceCharsetIsUnknown() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("table.sql"), "CREATE TABLE demo (display_name VARCHAR(100));");

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("table.sql")))
                .contains("VARCHAR(100 CHAR)");
    }

    @Test
    void usesExplicitCharacterSemanticsForMixedUtf8Charsets() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String original = """
                CREATE TABLE demo (
                    legacy_name VARCHAR(100) CHARACTER SET utf8,
                    display_name VARCHAR(100) CHARACTER SET utf8mb4
                ) DEFAULT CHARSET=utf8;
                """;
        write(sqlRoot.resolve("table.sql"), original);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("table.sql")))
                .contains("legacy_name VARCHAR(100 CHAR)")
                .contains("display_name VARCHAR(100 CHAR)");
    }

    @Test
    void usesExplicitCharacterSemanticsForNonUtf8Charset() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String original = """
                CREATE TABLE demo (
                    legacy_name VARCHAR(100) CHARACTER SET 'latin1'
                ) DEFAULT CHARSET='latin1';
                """;
        write(sqlRoot.resolve("table.sql"), original);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("table.sql")))
                .contains("legacy_name VARCHAR(100 CHAR)");
    }

    @Test
    void addsCharacterSemanticsToCharAndDoesNotDuplicateExistingSemantics() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("table.sql"), """
                CREATE TABLE demo (
                    code CHAR(10),
                    display_name VARCHAR(100 CHAR)
                );
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("table.sql")))
                .contains("CHAR(10 CHAR)")
                .contains("VARCHAR(100 CHAR)")
                .doesNotContain("CHAR(10 CHAR CHAR)")
                .doesNotContain("VARCHAR(100 CHAR CHAR)");
    }

    @Test
    void usesCharacterLengthGuardForDynamicDdlWithoutTargetCapabilities() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), """
                CREATE OR REPLACE PROCEDURE change_demo() AS
                    dm_adapter_exists INT;
                BEGIN
                    SELECT COUNT(*) INTO dm_adapter_exists FROM (
                        SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS
                        WHERE OWNER = SYS_CONTEXT('USERENV','CURRENT_SCHEMA')
                          AND TABLE_NAME = 'demo'
                          AND COLUMN_NAME = 'display_name'
                          AND CHAR_LENGTH = '100'
                    ) dm_adapter_exists_check;
                    IF dm_adapter_exists = 0 THEN
                        EXECUTE IMMEDIATE
                            'ALTER TABLE demo MODIFY display_name VARCHAR(100) DEFAULT NULL';
                    END IF;
                END;
                /
                CALL change_demo();
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("procedure.sql")))
                .contains("CHAR_LENGTH < 100")
                .contains("VARCHAR(100 CHAR)")
                .doesNotContain("DATA_LENGTH = 400");
    }

    @Test
    void convertsCustomerNameModifyToExplicitCharacterSemanticsWithoutTargetCapabilities() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260730.sql"), """
                DROP PROCEDURE IF EXISTS pro_AddColumn;
                DELIMITER $$
                CREATE PROCEDURE pro_AddColumn()
                BEGIN
                    IF EXISTS (
                        SELECT 1 FROM information_schema.columns
                        WHERE table_schema = database()
                          AND table_name = 'ns_sr_services_custom_record'
                          AND COLUMN_NAME = 'customer_name'
                          AND COLUMN_TYPE != 'varchar(250)'
                    ) THEN
                        ALTER TABLE `ns_sr_services_custom_record`
                            MODIFY COLUMN `customer_name` varchar(250)
                            CHARACTER SET `utf8mb4` COLLATE `utf8mb4_0900_ai_ci`
                            COMMENT '自定义变量名称';
                    END IF;
                END$$
                DELIMITER ;
                CALL pro_AddColumn;
                DROP PROCEDURE IF EXISTS pro_AddColumn;

                UPDATE ns_sr_services_custom_record
                SET customer_name = '工单信息调整内容(逗号分隔，1:工单分类,2:责任归属,3:维修区域)'
                WHERE customer_code = 'updateServiceInfo';
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("20260730.sql")))
                .contains("MODIFY `customer_name` VARCHAR(250 CHAR)")
                .contains("WHERE customer_code = 'updateServiceInfo'");
    }

    @Test
    void preservesSourceCaseForBacktickAddedColumn() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS add_clo_ns_wms_parameter_setting_paramName;
                CREATE PROCEDURE add_clo_ns_wms_parameter_setting_paramName()
                BEGIN
                    IF NOT EXISTS (
                        SELECT COLUMN_NAME
                        FROM information_schema.COLUMNS
                        WHERE table_schema = database()
                          AND table_name = 'ns_wms_parameter_setting'
                          AND column_name = 'paramName'
                    ) THEN
                        ALTER TABLE ns_wms_parameter_setting
                            ADD COLUMN `paramName` varchar(255) DEFAULT NULL;
                    END IF;
                END;
                /
                CALL add_clo_ns_wms_parameter_setting_paramName();
                DROP PROCEDURE IF EXISTS add_clo_ns_wms_parameter_setting_paramName;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("C.NAME IN ('paramName', UPPER('paramName'))")
                .contains("EXECUTE IMMEDIATE ('ALTER TABLE ns_wms_parameter_setting")
                .contains("ADD `paramName` VARCHAR(255 CHAR) DEFAULT NULL'")
                .doesNotContain("CREATE OR REPLACE PROCEDURE")
                .doesNotContain("CALL add_clo_ns_wms_parameter_setting_paramName")
                .doesNotContain("DROP PROCEDURE IF EXISTS")
                .doesNotContain("dm_adapter_schema IN VARCHAR");
    }

    @Test
    void convertsLengthSensitiveDdlWhenTargetCapabilitiesAreUnknown() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        String original = "CREATE TABLE demo (display_name VARCHAR(100)) DEFAULT CHARSET=utf8mb4;";
        write(sqlRoot.resolve("table.sql"), original);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir,
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "sample-app",
                        "",
                        List.of(),
                        DmValidationEnvironment.from(Map.of()),
                        DamengTargetCapabilities.unknown(),
                        null
                )
        );

        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(Files.readString(sqlRootOut.resolve("table.sql")))
                .contains("VARCHAR(100 CHAR)");
    }

    @Test
    void recompilesLocalProcedureWhenDependencyChangedBeforeCall() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE refresh_demo()
                BEGIN
                    SELECT COUNT(*) FROM demo;
                END;
                /
                ALTER TABLE demo ADD status INT;
                CALL refresh_demo();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("ALTER TABLE demo ADD status INT")
                .contains("ALTER PROCEDURE refresh_demo COMPILE")
                .contains("CALL refresh_demo()");
        assertThat(converted.sql().indexOf("ALTER PROCEDURE refresh_demo COMPILE"))
                .isLessThan(converted.sql().indexOf("CALL refresh_demo()"));
    }

    @Test
    void keepsStaticDependencyBeforeFinalDdlWithoutManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE unsafe_demo()
                BEGIN
                    SELECT COUNT(*) FROM demo;
                    ALTER TABLE demo ADD status INT;
                END;
                /
                CALL unsafe_demo();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT COUNT(*) FROM demo")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE demo ADD status INT'")
                .doesNotContain("EXECUTE IMMEDIATE 'SELECT COUNT(*) FROM demo'");
    }

    @Test
    void rewritesStaticUpdateJoinAfterDynamicDdl() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE change_demo()
                BEGIN
                    ALTER TABLE demo ADD status VARCHAR(20);
                    UPDATE demo
                    INNER JOIN demo_source ON demo.id = demo_source.id
                    SET demo.status = 'ready';
                END;
                /
                CALL change_demo();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE demo ADD status VARCHAR(20 CHAR)'")
                .contains("EXECUTE IMMEDIATE 'update demo")
                .contains("from demo_source where demo.id = demo_source.id")
                .contains("set status = ''ready''")
                .doesNotContain("sample-system.");
        assertThat(converted.report().files()).singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.DM_PROCEDURE_SAME_OBJECT_STATIC_SQL_TO_DYNAMIC_RULE));
    }

    @Test
    void rewritesSelectIntoAndInsertAfterConditionalCreate() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE add_menu_version()
                BEGIN
                    DECLARE dm_adapter_exists INT DEFAULT 0;
                    CREATE TABLE IF NOT EXISTS ns_menu_version (
                        ver INT PRIMARY KEY
                    );
                    SELECT COUNT(*) INTO dm_adapter_exists FROM (
                        SELECT 1 FROM ns_menu_version
                    ) dm_adapter_exists_check;
                    IF dm_adapter_exists = 0 THEN
                        INSERT INTO ns_menu_version(ver) VALUES (1);
                    END IF;
                END;
                /
                CALL add_menu_version();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE ('CREATE TABLE IF NOT EXISTS ns_menu_version")
                .contains("EXECUTE IMMEDIATE ('SELECT COUNT(*) FROM (")
                .contains("SELECT 1 FROM ns_menu_version")
                .contains("') INTO dm_adapter_exists")
                .contains("EXECUTE IMMEDIATE 'INSERT INTO ns_menu_version(ver) VALUES (1)'");
    }

    @Test
    void rewritesDirectSelectIntoAfterDisposableProcedureBecomesAnonymousBlock() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS add_menu_version;
                DELIMITER $$
                CREATE PROCEDURE add_menu_version()
                BEGIN
                    CREATE TABLE IF NOT EXISTS ns_menu_version (
                        ver INT PRIMARY KEY
                    );
                    IF NOT EXISTS (SELECT 1 FROM ns_menu_version) THEN
                        INSERT INTO ns_menu_version(ver) VALUES (1);
                    END IF;
                END$$
                DELIMITER ;
                CALL add_menu_version();
                DROP PROCEDURE IF EXISTS add_menu_version;
                """);

        assertThat(converted.report().manualReviewSqlCount())
                .as("manual=%s%n%s", converted.report().manualReviewItems(), converted.sql())
                .isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE ('CREATE TABLE IF NOT EXISTS ns_menu_version")
                .contains("EXECUTE IMMEDIATE 'SELECT COUNT(*) FROM ns_menu_version' INTO dm_adapter_exists")
                .contains("EXECUTE IMMEDIATE 'INSERT INTO ns_menu_version(ver) VALUES (1)'");
    }

    @Test
    void bindsProcedureInputsWhenRewritingPostDdlDml() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE change_demo(new_status VARCHAR(20), target_id BIGINT)
                BEGIN
                    ALTER TABLE demo ADD status VARCHAR(20);
                    UPDATE demo
                    SET status = new_status
                    WHERE id = target_id OR parent_id = target_id;
                END;
                /
                CALL change_demo('ready', 1);
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE ('UPDATE demo")
                .contains("SET status = ?")
                .contains("WHERE id = ? OR parent_id = ?') USING new_status, target_id, target_id")
                .doesNotContain("SET ? = ?");
    }

    @Test
    void bindsProcedureInputAfterSelectIntoWhenRewritingPostDdlQuery() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE count_demo(new_status VARCHAR(20))
                BEGIN
                    DECLARE matching_count BIGINT;
                    ALTER TABLE demo ADD status VARCHAR(20);
                    SELECT COUNT(*) INTO matching_count
                    FROM demo
                    WHERE status = new_status;
                END;
                /
                CALL count_demo('ready');
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE ('SELECT COUNT(*)")
                .contains("FROM demo")
                .contains("WHERE status = ?') INTO matching_count USING new_status")
                .doesNotContain("INTO ?")
                .doesNotContain("WHERE status = new_status");
    }

    @Test
    void rewritesPostDdlDmlAfterTransientProcedureCollapsesToAnonymousBlock() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS add_demo_columns;
                DELIMITER $$
                CREATE PROCEDURE add_demo_columns()
                BEGIN
                    IF NOT EXISTS (
                        SELECT COLUMN_NAME
                        FROM information_schema.COLUMNS
                        WHERE table_schema = database()
                          AND table_name = 'demo'
                          AND column_name = 'enterprise_id'
                    ) THEN
                        ALTER TABLE demo ADD enterprise_id BIGINT DEFAULT NULL;
                    END IF;
                    IF EXISTS (
                        SELECT COLUMN_NAME
                        FROM information_schema.COLUMNS
                        WHERE table_schema = database()
                          AND table_name = 'demo'
                          AND column_name = 'enterprise_id'
                    ) THEN
                        ALTER TABLE demo MODIFY enterprise_id BIGINT DEFAULT 107;
                        UPDATE demo SET enterprise_id = 107 WHERE enterprise_id IS NULL;
                    END IF;
                END$$
                DELIMITER ;
                CALL add_demo_columns();
                DROP PROCEDURE IF EXISTS add_demo_columns;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE demo ADD enterprise_id BIGINT DEFAULT NULL'")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE demo MODIFY enterprise_id BIGINT NULL DEFAULT 107'")
                .contains("EXECUTE IMMEDIATE 'UPDATE demo SET enterprise_id = 107 WHERE enterprise_id IS NULL'")
                .doesNotContain("CREATE OR REPLACE PROCEDURE add_demo_columns")
                .doesNotContain("CALL add_demo_columns");
        assertThat(converted.report().files())
                .singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.DM_PROCEDURE_SAME_OBJECT_STATIC_SQL_TO_DYNAMIC_RULE));
    }

    @Test
    void rewritesTrailingSelectIntoAfterDynamicDdl() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE count_demo()
                BEGIN
                    DECLARE matching_count BIGINT;
                    CREATE TABLE demo_snapshot AS SELECT id, status FROM demo_source;
                    SELECT COUNT(*)
                    FROM (
                        SELECT status
                        FROM demo_snapshot
                        GROUP BY status
                    ) grouped_status
                    INTO matching_count;
                    DROP TABLE demo_snapshot;
                END;
                /
                CALL count_demo();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE 'CREATE TABLE demo_snapshot AS SELECT id, status FROM demo_source'")
                .contains("EXECUTE IMMEDIATE ('SELECT COUNT(*)")
                .contains("FROM demo_snapshot")
                .contains("GROUP BY status")
                .contains(") grouped_status') INTO matching_count")
                .doesNotContain("grouped_status\n    INTO matching_count");
    }

    @Test
    void rewritesMultilineTrailingSelectIntoWithNestedFromQuery() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE count_demo()
                BEGIN
                    DECLARE matching_count BIGINT;
                    SELECT COUNT(*)
                    FROM (
                        SELECT status
                        FROM demo_snapshot
                        GROUP BY status
                    ) grouped_status
                    INTO matching_count;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT COUNT(*) INTO matching_count FROM (\n"
                        + "        SELECT status")
                .doesNotContain("grouped_status\n    INTO matching_count");
    }

    @Test
    void rewritesMultilineTrailingSelectIntoAfterMysqlUserVariableConversion() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE count_precincts(IN yearMonth VARCHAR(10))
                BEGIN
                    SET @nrows = 0;
                    SET @trows = 0;
                    SELECT COUNT(1)
                    FROM (
                        SELECT precinctname
                        FROM dws_chargepaid_month_sum
                        WHERE paidYearMonth = yearMonth
                        GROUP BY data_source, precinctname
                    ) t
                    INTO @nrows;
                    SELECT COUNT(1) FROM dim_org_precinct WHERE deleteFlag = 0 INTO @trows;
                    IF @nrows <> @trows THEN
                        INSERT INTO dim_log_view(operationContent) VALUES ('mismatch');
                    END IF;
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT COUNT(1) INTO dm_nrows FROM (\n"
                        + "        SELECT precinctname")
                .contains("SELECT COUNT(1) INTO dm_trows FROM dim_org_precinct")
                .doesNotContain("t\n    INTO dm_nrows")
                .doesNotContain("@nrows")
                .doesNotContain("@trows");
    }

    @Test
    void splitsProcedureDropPrimaryKeyAndAddIndexAlterIntoDamengStatements() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE drop_demo_id()
                BEGIN
                    ALTER TABLE demo_target
                        DROP PRIMARY KEY,
                        ADD INDEX index_target_id (id);
                END$$
                DELIMITER ;
                CALL drop_demo_id();
                DROP PROCEDURE IF EXISTS drop_demo_id;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE demo_target DROP PRIMARY KEY'")
                .contains("EXECUTE IMMEDIATE 'CREATE INDEX demo_target_index_target_id ON demo_target (id)'")
                .doesNotContain("DROP PRIMARY KEY,")
                .doesNotContain("ADD INDEX index_target_id");
    }

    @Test
    void collapsesMysqlIdentityRemovalSequenceWhenTheColumnIsImmediatelyDropped() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE drop_demo_id()
                BEGIN
                    IF EXISTS (SELECT 1 FROM information_schema.columns
                               WHERE table_schema = DATABASE()
                                 AND table_name = 'demo_target'
                                 AND column_name = 'id') THEN
                        ALTER TABLE `demo_target`
                            DROP PRIMARY KEY,
                            ADD INDEX `index_target_id` (`id`);
                        ALTER TABLE `demo_target`
                            MODIFY `id` BIGINT NOT NULL;
                        ALTER TABLE `demo_target`
                            DROP COLUMN `id`;
                    END IF;
                END$$
                DELIMITER ;
                CALL drop_demo_id();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE ('ALTER TABLE `demo_target`")
                .contains("DROP COLUMN `id`'")
                .doesNotContain("DROP PRIMARY KEY")
                .doesNotContain("CREATE INDEX demo_target_index_target_id")
                .doesNotContain("MODIFY id BIGINT NOT NULL");
    }

    @Test
    void bindsBatchQueriesAndUpdateAfterGuardedDdlOutsideWhileLoop() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS sample_backfill;
                DELIMITER $$
                CREATE PROCEDURE sample_backfill()
                BEGIN
                    DECLARE last_id BIGINT DEFAULT 0;
                    DECLARE max_id BIGINT DEFAULT 0;
                    DECLARE batch_end_id BIGINT;
                    IF EXISTS (SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_amount'
                          AND COLUMN_NAME = 'source_amount') THEN
                        IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sample_amount'
                              AND COLUMN_NAME = 'target_amount') THEN
                            ALTER TABLE sample_amount ADD COLUMN target_amount DECIMAL(12,2) DEFAULT NULL
                                COMMENT '样例金额' AFTER source_amount;
                        END IF;
                        SELECT COALESCE(MAX(id), 0) INTO max_id FROM sample_amount;
                        amount_batches: WHILE last_id < max_id DO
                            SELECT MAX(batch_ids.id) INTO batch_end_id
                            FROM (SELECT id FROM sample_amount
                                  WHERE id > last_id AND id <= max_id ORDER BY id LIMIT 1000) AS batch_ids;
                            IF batch_end_id IS NULL THEN
                                LEAVE amount_batches;
                            END IF;
                            UPDATE sample_amount SET target_amount = source_amount
                            WHERE id > last_id AND id <= batch_end_id
                              AND target_amount IS NULL AND source_amount IS NOT NULL;
                            SET last_id = batch_end_id;
                        END WHILE amount_batches;
                    END IF;
                END$$
                DELIMITER ;
                CALL sample_backfill();
                DROP PROCEDURE IF EXISTS sample_backfill;
                """);

        assertThat(converted.report().manualReviewItems()).isEmpty();
        assertThat(converted.sql()).containsSubsequence(
                "EXECUTE IMMEDIATE", "ALTER TABLE sample_amount", "ADD target_amount DECIMAL(12,2) DEFAULT NULL",
                "COMMENT ON COLUMN sample_amount.target_amount", "样例金额", "END IF;",
                "EXECUTE IMMEDIATE 'SELECT COALESCE(MAX(id), 0) FROM sample_amount' INTO max_id;",
                "<<amount_batches>>", "WHILE last_id < max_id LOOP",
                "WHERE id > ? AND id <= ? ORDER BY id LIMIT 1000",
                "INTO batch_end_id USING last_id, max_id", "EXIT amount_batches;",
                "UPDATE sample_amount SET target_amount = source_amount", "WHERE id > ? AND id <= ?",
                "AND target_amount IS NULL AND source_amount IS NOT NULL",
                "USING last_id, batch_end_id", "last_id := batch_end_id;", "END LOOP amount_batches;");
    }

    @Test
    void keepsLoopWithSameObjectDdlForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE change_demo()
                BEGIN
                    WHILE 1 = 0 DO
                        ALTER TABLE demo ADD status INT;
                        UPDATE demo SET status = 1;
                    END WHILE;
                END;
                /
                CALL change_demo();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(2);
        assertThat(converted.report().manualReviewItems())
                .extracting(SqlScriptManualReviewItem::reason)
                .anySatisfy(reason -> assertThat(reason).contains("循环"));
    }

    @Test
    void recompilesReaderAfterCallingRoutineThatChangesItsDependency() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE read_demo()
                BEGIN
                    SELECT COUNT(*) FROM demo;
                END;
                /
                CREATE PROCEDURE change_demo()
                BEGIN
                    EXECUTE IMMEDIATE 'ALTER TABLE demo ADD status INT';
                END;
                /
                CALL change_demo();
                CALL read_demo();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("CALL change_demo()")
                .contains("ALTER PROCEDURE read_demo COMPILE")
                .contains("CALL read_demo()");
        assertThat(converted.sql().indexOf("CALL change_demo()"))
                .isLessThan(converted.sql().indexOf("ALTER PROCEDURE read_demo COMPILE"));
        assertThat(converted.sql().indexOf("ALTER PROCEDURE read_demo COMPILE"))
                .isLessThan(converted.sql().indexOf("CALL read_demo()"));
    }

    @Test
    void marksUnresolvedDynamicDdlRoutineForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE change_unknown(table_name VARCHAR)
                BEGIN
                    EXECUTE IMMEDIATE 'ALTER TABLE ' || table_name || ' ADD status INT';
                END;
                /
                CALL change_unknown('demo');
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(2);
        assertThat(converted.report().manualReviewItems())
                .extracting(SqlScriptManualReviewItem::reason)
                .anySatisfy(reason -> assertThat(reason).contains("动态 DDL 对象名无法静态解析"));
    }

    @Test
    void collapsesSingleUseDisposableProcedureIntoAnonymousBlock() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                /* demo_table 添加 status 字段 */
                DROP PROCEDURE IF EXISTS add_demo_status;
                DELIMITER $$
                CREATE PROCEDURE add_demo_status()
                BEGIN
                    IF NOT EXISTS (
                        SELECT COLUMN_NAME
                        FROM information_schema.COLUMNS
                        WHERE table_schema = (select database())
                          AND table_name = 'demo_table'
                          AND column_name = 'status'
                    ) THEN
                        ALTER TABLE demo_table ADD status varchar(20) DEFAULT NULL;
                    END IF;
                END$$
                DELIMITER ;
                CALL add_demo_status();
                DROP PROCEDURE IF EXISTS add_demo_status;
                SELECT 1 FROM dual;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("/* demo_table 添加 status 字段 */")
                .contains("DECLARE")
                .contains("FROM SYS.SYSOBJECTS T")
                .contains("JOIN SYS.SYSCOLUMNS C ON C.ID = T.ID")
                .contains("T.SCHID = CURRENT_SCHID")
                .contains("T.NAME IN ('demo_table', UPPER('demo_table'))")
                .contains("C.NAME IN ('status', UPPER('status'))")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE demo_table ADD status VARCHAR(20 CHAR) DEFAULT NULL'")
                .contains("SELECT 1 FROM dual")
                .doesNotContain("ALL_TAB_COLUMNS")
                .doesNotContain("dm_adapter_schema")
                .doesNotContain("CREATE OR REPLACE PROCEDURE add_demo_status")
                .doesNotContain("CALL add_demo_status")
                .doesNotContain("DROP PROCEDURE IF EXISTS add_demo_status");
        assertThat(SqlScriptParser.statements(converted.sql())).hasSize(2);
        assertThat(converted.report().files()).singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .contains(
                                SqlScriptMigrator.DM_CURRENT_SCHEMA_COLUMN_GUARD_TO_SYSTEM_DICTIONARY_RULE,
                                SqlScriptMigrator.DM_TRANSIENT_PROCEDURE_TO_ANONYMOUS_BLOCK_RULE
                        ));
    }

    @Test
    void convertsColumnCommentAndClobCharsetMetadataGuards() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS update_demo;
                DELIMITER $$
                CREATE PROCEDURE update_demo()
                BEGIN
                    IF EXISTS (
                        SELECT 1
                        FROM information_schema.COLUMNS
                        WHERE table_schema = (select database())
                          AND table_name = 'demo'
                          AND column_name = 'status'
                          AND COLUMN_COMMENT = '状态'
                    ) THEN
                        ALTER TABLE demo MODIFY COLUMN status tinyint DEFAULT 0 COMMENT '新状态';
                    END IF;
                    IF NOT EXISTS (
                        SELECT COLUMN_NAME
                        FROM information_schema.COLUMNS
                        WHERE table_schema = (select database())
                          AND table_name = 'demo'
                          AND column_name = 'content'
                          AND CHARACTER_SET_NAME = 'utf8mb4'
                          AND COLLATION_NAME = 'utf8mb4_unicode_ci'
                    ) THEN
                        ALTER TABLE demo MODIFY COLUMN content longtext CHARACTER SET utf8mb4
                            COLLATE utf8mb4_unicode_ci;
                    END IF;
                END$$
                DELIMITER ;
                CALL update_demo();
                DROP PROCEDURE IF EXISTS update_demo;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("FROM ALL_TAB_COLUMNS C")
                .contains("JOIN ALL_COL_COMMENTS CC")
                .contains("CC.COMMENTS = '状态'")
                .contains("UPPER(DATA_TYPE) = 'CLOB'")
                .contains("MODIFY content CLOB")
                .doesNotContain("COLUMN_COMMENT =")
                .doesNotContain("CHARACTER_SET_NAME")
                .doesNotContain("COLLATION_NAME");
    }

    @Test
    void convertsGuardedLongtextFromEarlierBigintDefinitionWithOneMetadataRead() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("001.sql"), """
                CREATE TABLE IF NOT EXISTS `sample_amount` (id BIGINT PRIMARY KEY,
                    `sample_value` BIGINT NOT NULL DEFAULT '0' COMMENT '旧值');
                CREATE TABLE IF NOT EXISTS sample_text (id BIGINT PRIMARY KEY,
                    sample_value VARCHAR(64) NOT NULL);
                """);
        write(sqlRoot.resolve("002.sql"), guardedLongtextChange("sample_amount", "sample_upgrade")
                + guardedLongtextChange("sample_text", "sample_text_upgrade"));

        var report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir, sqlRoot, sqlRootOut, false, "", "", DmValidationEnvironment.from(Map.of())));

        assertThat(report.manualReviewItems()).isEmpty();
        assertThat(SqlScriptParser.statements(Files.readString(sqlRootOut.resolve("002.sql"))))
                .hasSize(2).satisfiesExactly(bigint -> {
                    assertThat(bigint).containsSubsequence("SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID)",
                            "FROM ALL_TAB_COLUMNS", "OWNER = dm_adapter_schema",
                            "IF dm_adapter_column_type = 'BIGINT' THEN",
                            "MODIFY sample_value VARCHAR(32 CHAR) NULL DEFAULT NULL",
                            "COMMENT ON COLUMN sample_amount.sample_value IS ''样例值''",
                            "MODIFY sample_value CLOB NULL")
                            .contains("VARCHAR_BRIDGE", "'CLOB'", "RAISE_APPLICATION_ERROR");
                    assertThat(bigint.split("FROM ALL_TAB_COLUMNS", -1)).hasSize(2);
                }, varchar -> assertThat(varchar).contains("MODIFY sample_value CLOB NULL")
                        .doesNotContain("VARCHAR_BRIDGE", "VARCHAR(32 CHAR) NULL DEFAULT NULL"));
    }

    static String guardedLongtextChange(String table, String procedure) {
        return """
                DROP PROCEDURE IF EXISTS %2$s;
                DELIMITER $$
                CREATE PROCEDURE %2$s()
                BEGIN
                    -- 样例迁移，跳过已扩容列。
                    IF NOT EXISTS (
                        SELECT 1 FROM information_schema.COLUMNS
                        WHERE table_schema = DATABASE()
                          AND table_name = '%1$s'
                          AND column_name = 'sample_value'
                          AND data_type = 'longtext'
                    ) THEN
                        ALTER TABLE %1$s
                            MODIFY COLUMN sample_value LONGTEXT NULL COMMENT '样例值';
                    END IF;
                END$$
                DELIMITER ;
                CALL %2$s();
                DROP PROCEDURE IF EXISTS %2$s;
                """.formatted(table, procedure);
    }

    @Test
    void usesRuntimeSchemaAndDamengTypeInLiteralLongtextMetadataGuard() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS alter_interface_call_details_columns;
                DELIMITER $$
                CREATE PROCEDURE alter_interface_call_details_columns()
                BEGIN
                    IF NOT EXISTS (
                        SELECT 1 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = 'sample-app'
                          AND TABLE_NAME = 'ns_interface_call_details'
                          AND COLUMN_NAME = 'bizRequestHeader'
                          AND DATA_TYPE = 'longtext'
                    ) THEN
                        ALTER TABLE `sample-app`.`ns_interface_call_details`
                            MODIFY COLUMN `bizRequestHeader` longtext NULL;
                    END IF;
                END$$
                DELIMITER ;
                CALL alter_interface_call_details_columns();
                DROP PROCEDURE IF EXISTS alter_interface_call_details_columns;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID)")
                .contains("OWNER = dm_adapter_schema")
                .contains("UPPER(DATA_TYPE) = 'CLOB'")
                .contains("ALTER TABLE `ns_interface_call_details`")
                .contains("MODIFY `bizRequestHeader` CLOB NULL")
                .doesNotContain("OWNER = 'sample-app'")
                .doesNotContain("`sample-app`.`ns_interface_call_details`")
                .doesNotContain("DATA_TYPE = 'longtext'");
    }

    @Test
    void inlinesCurrentSchemaScriptVariableInsideRoutineAndConvertsCommentLikeGuard() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SET @db_name = DATABASE();
                DROP PROCEDURE IF EXISTS inspect_client_type;
                DELIMITER $$
                CREATE PROCEDURE inspect_client_type()
                BEGIN
                    IF EXISTS (
                        SELECT 1
                        FROM information_schema.COLUMNS
                        WHERE table_schema = @db_name
                          AND table_name = 'demo'
                          AND column_name = 'clientType'
                          AND COLUMN_COMMENT NOT LIKE '%H5%'
                    ) THEN
                        ALTER TABLE demo MODIFY COLUMN clientType varchar(20) NOT NULL;
                    END IF;
                END$$
                DELIMITER ;
                CALL inspect_client_type();
                DROP PROCEDURE IF EXISTS inspect_client_type;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("FROM ALL_TAB_COLUMNS C")
                .contains("JOIN ALL_COL_COMMENTS CC")
                .contains("CC.COMMENTS NOT LIKE '%H5%'")
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID)")
                .contains("C.OWNER = dm_adapter_schema")
                .doesNotContain("dm_db_name")
                .doesNotContain("COLUMN_COMMENT");
    }

    @Test
    void convertsMultipleColumnCommentPredicatesInOneMetadataGuard() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SET @db_name = (SELECT DATABASE());
                DROP PROCEDURE IF EXISTS update_business_type;
                DELIMITER $$
                CREATE PROCEDURE update_business_type()
                BEGIN
                    IF EXISTS (
                        SELECT 1
                        FROM information_schema.columns
                        WHERE table_schema = @db_name
                          AND table_name = 'demo'
                          AND column_name = 'businessType'
                          AND COLUMN_COMMENT LIKE '%ARTICLE%'
                          AND COLUMN_COMMENT NOT LIKE '%LEAD_GENERATION%'
                    ) THEN
                        ALTER TABLE demo MODIFY COLUMN `businessType` varchar(50) DEFAULT NULL;
                    END IF;
                END$$
                DELIMITER ;
                CALL update_business_type();
                DROP PROCEDURE IF EXISTS update_business_type;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("JOIN ALL_COL_COMMENTS CC")
                .contains("CC.COMMENTS LIKE '%ARTICLE%'")
                .contains("CC.COMMENTS NOT LIKE '%LEAD_GENERATION%'")
                .doesNotContain("COLUMN_COMMENT");
    }

    @Test
    void quotesKnownMixedCaseColumnsInProcedureStaticSql() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE ns_component (
                    `id` BIGINT NOT NULL AUTO_INCREMENT,
                    `siteId` BIGINT,
                    `componentCode` VARCHAR(50),
                    `componentId` BIGINT,
                    `deleteFlag` INT,
                    PRIMARY KEY (`id`)
                );
                DELIMITER $$
                CREATE PROCEDURE inspect_component()
                BEGIN
                    DECLARE matched INT DEFAULT 0;
                    DECLARE bannerComponentId BIGINT;
                    SELECT COUNT(*) INTO matched
                    FROM ns_component
                    WHERE siteId = 1 AND componentCode = 'home' AND deleteFlag = 0;
                    SET bannerComponentId = LAST_INSERT_ID();
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("WHERE `siteId` = 1 AND `componentCode` = 'home' AND `deleteFlag` = 0")
                .contains("SELECT COUNT(*) INTO matched")
                .contains("bannerComponentId BIGINT")
                .contains("bannerComponentId := LAST_INSERT_ID()")
                .doesNotContain("banner `componentId`")
                .doesNotContain("WHERE siteId =");
    }

    @Test
    void renamesProcedureVariableThatConflictsWithAggregateFunction() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS deal_history;
                DELIMITER $$
                CREATE PROCEDURE deal_history()
                BEGIN
                    DECLARE count INT;
                    SELECT COUNT(1) INTO count FROM ns_contract_archive WHERE contractFee IS NULL;
                    IF count > 0 THEN
                        UPDATE ns_contract_archive SET contractFee = 0 WHERE contractFee IS NULL;
                    END IF;
                END$$
                DELIMITER ;
                CALL deal_history();
                DROP PROCEDURE IF EXISTS deal_history;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.report().files())
                .anySatisfy(file -> assertThat(file.appliedRules())
                        .contains(SqlScriptMigrator.MYSQL_PROCEDURE_FUNCTION_NAME_VARIABLE_RENAME_RULE));
        assertThat(converted.sql())
                .contains("dm_adapter_local_count INT")
                .contains("SELECT COUNT(1) INTO dm_adapter_local_count")
                .contains("IF dm_adapter_local_count > 0 THEN")
                .doesNotContain("INTO count")
                .doesNotContain("IF count > 0");
    }

    @Test
    void quotesBareMixedCaseColumnsWhenTheSameExternalColumnsAreExplicitlyQuoted() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DELIMITER $$
                CREATE PROCEDURE inspect_external_component()
                BEGIN
                    DECLARE matched INT DEFAULT 0;
                    SELECT COUNT(*) INTO matched
                    FROM external_component
                    WHERE siteId = 1 AND componentCode = 'home' AND deleteFlag = 0;
                    INSERT INTO external_component (`siteId`, `componentCode`, `deleteFlag`)
                    VALUES (1, 'home', 0);
                END$$
                DELIMITER ;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("WHERE `siteId` = 1 AND `componentCode` = 'home' AND `deleteFlag` = 0")
                .contains("INSERT INTO external_component (`siteId`, `componentCode`, `deleteFlag`)");
    }

    @Test
    void flagsColumnsAddedOnlyByARepeatedCreateTableIfNotExistsAcrossScriptFiles() throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("20260101.sql"), """
                CREATE TABLE IF NOT EXISTS ns_component (
                    `id` BIGINT NOT NULL AUTO_INCREMENT,
                    `componentCode` VARCHAR(50),
                    PRIMARY KEY (`id`)
                );
                """);
        write(sqlRoot.resolve("20260102.sql"), """
                CREATE TABLE IF NOT EXISTS ns_component (
                    `id` BIGINT NOT NULL AUTO_INCREMENT,
                    `siteId` BIGINT,
                    `componentCode` VARCHAR(50),
                    PRIMARY KEY (`id`)
                );
                DELIMITER $$
                CREATE PROCEDURE seed_component()
                BEGIN
                    INSERT INTO ns_component (`siteId`, `componentCode`) VALUES (1, 'home');
                END$$
                DELIMITER ;
                CALL seed_component;
                """);

        SqlScriptMigrationReport report = migrateScriptRoot(sqlRoot, sqlRootOut);

        assertThat(report.manualReviewSqlCount()).isEqualTo(3);
        assertThat(report.manualReviewItems())
                .extracting(SqlScriptManualReviewItem::reason)
                .anySatisfy(reason -> assertThat(reason)
                        .contains("CREATE TABLE IF NOT EXISTS")
                        .contains("siteId")
                        .contains("ALTER TABLE ADD COLUMN"))
                .anySatisfy(reason -> assertThat(reason)
                        .contains("运行时不会存在")
                        .contains("siteId"))
                .anySatisfy(reason -> assertThat(reason)
                        .contains("依赖需要人工确认的存储过程 `seed_component`"));
    }

    @Test
    void preservesInlineIndexesForCreateTableInsideProcedureAndRemovesDefaultCharset() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS create_demo;
                DELIMITER $$
                CREATE PROCEDURE create_demo()
                BEGIN
                    IF NOT EXISTS (
                        SELECT 1 FROM information_schema.tables
                        WHERE table_schema = DATABASE() AND table_name = 'demo'
                    ) THEN
                        CREATE TABLE demo (
                            `id` BIGINT NOT NULL AUTO_INCREMENT,
                            `status` INT NOT NULL DEFAULT 0,
                            PRIMARY KEY (`id`) USING BTREE,
                            KEY `idx_status` (`status`) USING BTREE
                        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 ROW_FORMAT=DYNAMIC;
                    END IF;
                END$$
                DELIMITER ;
                CALL create_demo();
                DROP PROCEDURE IF EXISTS create_demo;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE ('CREATE TABLE demo")
                .contains("dm_equivalent_indexes")
                .contains("CREATE INDEX demo_idx_status ON demo (`status`)")
                .doesNotContainIgnoringCase("CHARSET")
                .doesNotContainIgnoringCase("ROW_FORMAT")
                .doesNotContain("DEFAULT ';" );
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.MYSQL_CREATE_TABLE_INLINE_INDEX_TO_DM_RULE,
                        SqlScriptMigrator.MYSQL_PROCEDURE_DDL_TO_EXECUTE_IMMEDIATE_RULE
                ));
    }

    @Test
    void recognizesDamengVirtualColumnIndexesWithExpandedDependencyColumns() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE IF NOT EXISTS charge_standard (
                    enterprise_id BIGINT,
                    delete_flag BIGINT,
                    house_id BIGINT,
                    path VARCHAR(100),
                    full_path VARCHAR(200) GENERATED ALWAYS AS (CONCAT(path, house_id, '/')) STORED,
                    KEY idx_full_path (enterprise_id, delete_flag, full_path)
                );
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("JOIN ALL_TAB_COLS T")
                .contains("SELECT C.COLUMN_POSITION")
                .contains("SELECT E.COLUMN_POSITION")
                .contains("DM_LOGICAL_INDEX_COLUMNS")
                .contains("dm_indexable_column_count")
                .contains("UPPER(DATA_TYPE) NOT IN "
                        + "('BLOB', 'CLOB', 'IMAGE', 'LONGVARCHAR', 'LONGVARBINARY')")
                .contains("C.COLUMN_POSITION < 0")
                .contains("UPPER(T.VIRTUAL_COLUMN) = 'YES'")
                .contains("E.COLUMN_POSITION = 3")
                .contains("T.DATA_DEFAULT")
                .contains("UPPER(C.COLUMN_NAME) = UPPER('full_path')")
                .contains("CREATE INDEX charge_standard_idx_full_path ON charge_standard "
                        + "(enterprise_id, delete_flag, full_path)");
    }

    @Test
    void removesMysqlOnlyCharsetPredicateWhenGuardHasNoTargetTypeChange() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS inspect_demo;
                DELIMITER $$
                CREATE PROCEDURE inspect_demo()
                BEGIN
                    DECLARE matched int DEFAULT 0;
                    IF EXISTS (
                        SELECT COLUMN_NAME
                        FROM information_schema.COLUMNS
                        WHERE table_schema = (select database())
                          AND table_name = 'demo'
                          AND column_name = 'content'
                          AND CHARACTER_SET_NAME = 'utf8mb4'
                          AND COLLATION_NAME = 'utf8mb4_unicode_ci'
                    ) THEN
                        SET matched = 1;
                    END IF;
                END$$
                DELIMITER ;
                CALL inspect_demo();
                DROP PROCEDURE IF EXISTS inspect_demo;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("FROM ALL_TAB_COLUMNS")
                .contains("AND 1 = 1")
                .doesNotContain("CHARACTER_SET_NAME")
                .doesNotContain("COLLATION_NAME");
    }

    @Test
    void trimsIndexGuardLiteralBeforeSynchronizingSchemaScopedName() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS add_demo_index;
                DELIMITER $$
                CREATE PROCEDURE add_demo_index()
                BEGIN
                    IF NOT EXISTS (
                        SELECT INDEX_NAME
                        FROM information_schema.statistics
                        WHERE table_schema = (select database())
                          AND table_name = 'demo'
                          AND index_name = 'idx_status '
                    ) THEN
                        ALTER TABLE demo ADD INDEX idx_status (status) USING BTREE;
                    END IF;
                END$$
                DELIMITER ;
                CALL add_demo_index();
                DROP PROCEDURE IF EXISTS add_demo_index;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("CREATE INDEX demo_idx_status ON demo (status)")
                .containsOnlyOnce("dm_equivalent_indexes")
                .doesNotContain("dm_existing_count")
                .doesNotContain("'idx_status '")
                .doesNotContain("INDEX_NAME) = UPPER('idx_status')");
    }

    @Test
    void currentSchemaColumnGuardDoesNotEmbedConfiguredSchema() throws Exception {
        String script = """
                DROP PROCEDURE IF EXISTS add_demo_status;
                CREATE PROCEDURE add_demo_status()
                BEGIN
                    IF NOT EXISTS (
                        SELECT COLUMN_NAME
                        FROM information_schema.COLUMNS
                        WHERE table_schema = (select database())
                          AND table_name = 'demo_table'
                          AND column_name = 'status'
                    ) THEN
                        ALTER TABLE demo_table ADD status int;
                    END IF;
                END;
                /
                CALL add_demo_status();
                DROP PROCEDURE IF EXISTS add_demo_status;
                """;
        List<String> outputs = new ArrayList<>();
        for (String schema : List.of("tenant_alpha", "tenant_beta")) {
            Path projectRoot = tempDir.resolve(schema);
            Path sqlRoot = projectRoot.resolve("sql/v2");
            Path sqlRootOut = projectRoot.resolve("sql/v2-dm");
            write(sqlRoot.resolve("procedure.sql"), script);
            migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                    projectRoot,
                    sqlRoot,
                    sqlRootOut,
                    false,
                    schema,
                    "",
                    DmValidationEnvironment.from(Map.of())
            ));
            outputs.add(Files.readString(sqlRootOut.resolve("procedure.sql")));
        }

        assertThat(outputs).hasSize(2);
        assertThat(outputs.get(0)).isEqualTo(outputs.get(1));
        assertThat(outputs).allSatisfy(output -> assertThat(output)
                .contains("T.SCHID = CURRENT_SCHID")
                .contains("T.NAME IN ('demo_table', UPPER('demo_table'))")
                .contains("C.NAME IN ('status', UPPER('status'))")
                .doesNotContain("tenant_alpha")
                .doesNotContain("tenant_beta")
                .doesNotContain("ALL_TAB_COLUMNS"));
    }

    @Test
    void removesOnlyExplicitlyConfiguredSourceSchemaQualifiersWithoutEmbeddingSchema() throws Exception {
        List<String> outputs = new ArrayList<>();
        for (String schema : List.of("tenant_alpha", "tenant_beta")) {
            Path projectRoot = tempDir.resolve("qualified-" + schema);
            Path sqlRoot = projectRoot.resolve("sql/v2");
            Path sqlRootOut = projectRoot.resolve("sql/v2-dm");
            write(sqlRoot.resolve("procedure.sql"), """
                    DELIMITER $$
                    CREATE PROCEDURE seed_demo()
                    BEGIN
                        INSERT INTO `%1$s`.`demo`(`id`, `status`) VALUES (1, 'ready');
                        UPDATE `%1$s`.`demo` SET status = 'done' WHERE id = 1;
                        INSERT INTO audit_log(demo_id)
                        SELECT d.id FROM `%1$s`.`demo` d WHERE d.status = 'done';
                    END$$
                    DELIMITER ;
                    CALL seed_demo();
                    """.formatted(schema));

            SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                    new SqlScriptMigrationRequest(
                            projectRoot,
                            sqlRoot,
                            sqlRootOut,
                            false,
                            schema,
                            "",
                            DmValidationEnvironment.from(Map.of())
                    )
            );
            assertThat(report.manualReviewSqlCount()).isZero();
            assertThat(report.files()).singleElement().satisfies(file ->
                    assertThat(file.appliedRules())
                            .contains(SqlScriptMigrator.MYSQL_TARGET_SCHEMA_QUALIFIER_REMOVAL_RULE));
            outputs.add(Files.readString(sqlRootOut.resolve("procedure.sql")));
        }

        assertThat(outputs).hasSize(2);
        assertThat(outputs.get(0)).isEqualTo(outputs.get(1));
        assertThat(outputs).allSatisfy(output -> assertThat(output)
                .contains("INSERT INTO `demo`(`id`, `status`)")
                .contains("UPDATE `demo` SET status = 'done'")
                .contains("SELECT d.id FROM `demo` d")
                .doesNotContain("tenant_alpha")
                .doesNotContain("tenant_beta"));
    }

    @Test
    void convertsCompleteSqlPayloadStoredInInsertStringLiteral() throws Exception {
        Path sqlRoot = tempDir.resolve("embedded/sql/v2");
        Path sqlRootOut = tempDir.resolve("embedded/sql/v2-dm");
        write(sqlRoot.resolve("rules.sql"), """
                INSERT INTO tenant_rule (rule_id, rule_sql)
                SELECT 1,
                       'SELECT event_id FROM `tenant_alpha`.`tenant_event` WHERE created_at >= DATE_SUB(CURDATE(), INTERVAL 30 DAY)'
                WHERE NOT EXISTS (
                    SELECT 1 FROM tenant_rule WHERE rule_id = 1
                );
                """);

        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(
                new SqlScriptMigrationRequest(
                        tempDir.resolve("embedded"),
                        sqlRoot,
                        sqlRootOut,
                        false,
                        "tenant_alpha",
                        "",
                        DmValidationEnvironment.from(Map.of())
                )
        );

        String output = Files.readString(sqlRootOut.resolve("rules.sql"));
        assertThat(output)
                .contains("'SELECT event_id FROM `tenant_event` "
                        + "WHERE created_at >= DATEADD(DAY, -30, CURDATE())'")
                .doesNotContain("tenant_alpha")
                .doesNotContain("DATE_SUB");
        assertThat(report.manualReviewSqlCount()).isZero();
        assertThat(report.files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.MYSQL_EMBEDDED_SQL_LITERAL_TO_DM_RULE,
                        SqlScriptMigrator.MYSQL_TARGET_SCHEMA_QUALIFIER_REMOVAL_RULE,
                            MySqlToDmSqlConverter.MYSQL_DATE_SUB_INTERVAL_RULE
                ));
    }

    @Test
    void convertsCompleteSqlPayloadStoredByProcedureDml() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE seed_rule_sql()
                BEGIN
                    INSERT INTO tenant_rule (rule_id, rule_sql)
                    SELECT 1,
                           'SELECT DATE_ADD(created_at, INTERVAL 1 MONTH), DATE_SUB(CURDATE(), INTERVAL 30 DAY) FROM tenant_event'
                    WHERE NOT EXISTS (
                        SELECT 1 FROM tenant_rule WHERE rule_id = 1
                    );
                END;
                /
                CALL seed_rule_sql();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("SELECT DATEADD(MONTH, 1, created_at), "
                        + "DATEADD(DAY, -30, CURDATE()) FROM tenant_event")
                .doesNotContain("DATE_ADD")
                .doesNotContain("DATE_SUB");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.MYSQL_EMBEDDED_SQL_LITERAL_TO_DM_RULE,
                        MySqlToDmSqlConverter.MYSQL_DATE_ADD_INTERVAL_RULE,
                        MySqlToDmSqlConverter.MYSQL_DATE_SUB_INTERVAL_RULE
                ));
    }

    @Test
    void leavesOrdinaryProcedureStringThatMentionsDateAddUnchanged() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE seed_rule_description()
                BEGIN
                    INSERT INTO tenant_rule (rule_id, rule_sql)
                    SELECT 1, 'DATE_ADD(...) is documented here';
                END;
                /
                CALL seed_rule_description();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql()).contains("'DATE_ADD(...) is documented here'");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .doesNotContain(SqlScriptMigrator.MYSQL_EMBEDDED_SQL_LITERAL_TO_DM_RULE));
    }

    @Test
    void preservesJavascriptPayloadThatContainsSqlWordsAsOrdinaryData() throws Exception {
        String original = """
                INSERT INTO ns_custom_functions (func_name, func_code)
                VALUES ('pad', 'function pad(n) { return n < 10 ? "0" + n : "" + n; } // SELECT DATE_ADD');
                """;
        ConvertedScript converted = migrateSingleScript(original);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("'function pad(n) { return n < 10 ? \"0\" + n : \"\" + n; } // SELECT DATE_ADD'")
                .doesNotContain("FROM DUAL")
                .doesNotContain("WHERE NOT EXISTS");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .doesNotContain(SqlScriptMigrator.MYSQL_EMBEDDED_SQL_LITERAL_TO_DM_RULE));
        assertThat(Files.readString(tempDir.resolve("sql/v2/procedure.sql"))).isEqualTo(original);
    }

    @Test
    void keepsUnsafeSqlPayloadStoredByProcedureDmlForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE seed_unsafe_rule_sql()
                BEGIN
                    INSERT INTO tenant_rule (rule_id, rule_sql)
                    SELECT 2, 'SELECT YEARWEEK(created_at, 3) FROM tenant_event';
                END;
                /
                CALL seed_unsafe_rule_sql();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(2);
        assertThat(converted.report().manualReviewItems())
                .anySatisfy(item -> assertThat(item.reason())
                        .contains("作为字段值保存的 SQL 文本需要人工确认")
                        .contains("YEARWEEK"))
                .anySatisfy(item -> assertThat(item.reason())
                        .contains("依赖需要人工确认的存储过程"));
        assertThat(converted.sql()).contains("SELECT YEARWEEK(created_at, 3) FROM tenant_event");
    }

    @Test
    void keepsUnsafeEmbeddedSqlPayloadForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                INSERT INTO tenant_rule (rule_id, rule_sql)
                SELECT 2,
                       'SELECT TIMESTAMPDIFF(SECOND, started_at, finished_at)/60 FROM tenant_event'
                WHERE NOT EXISTS (
                    SELECT 1 FROM tenant_rule WHERE rule_id = 2
                );
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(1);
        assertThat(converted.sql())
                .contains("TIMESTAMPDIFF(SECOND, started_at, finished_at)/60");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules())
                        .doesNotContain(SqlScriptMigrator.MYSQL_EMBEDDED_SQL_LITERAL_TO_DM_RULE));
    }

    @Test
    void keepsProcedureObjectWhenItIsCalledMoreThanOnce() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS refresh_demo;
                DELIMITER $$
                CREATE PROCEDURE refresh_demo()
                BEGIN
                    UPDATE demo_table SET status = 1;
                END$$
                DELIMITER ;
                CALL refresh_demo();
                CALL refresh_demo();
                DROP PROCEDURE IF EXISTS refresh_demo;
                """);

        assertThat(converted.sql())
                .contains("CREATE OR REPLACE PROCEDURE refresh_demo() AS")
                .contains("CALL refresh_demo()")
                .contains("DROP PROCEDURE IF EXISTS refresh_demo");
        assertThat(converted.report().files()).singleElement()
                .satisfies(file -> assertThat(file.appliedRules())
                        .doesNotContain(SqlScriptMigrator.DM_TRANSIENT_PROCEDURE_TO_ANONYMOUS_BLOCK_RULE));
    }

    @Test
    void collapsesIndependentLifecyclesThatReuseTheSameProcedureName() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS add_demo_column;
                CREATE PROCEDURE add_demo_column()
                BEGIN
                    ALTER TABLE first_demo ADD status int;
                END;
                /
                CALL add_demo_column();
                DROP PROCEDURE IF EXISTS add_demo_column;

                DROP PROCEDURE IF EXISTS add_demo_column;
                CREATE PROCEDURE add_demo_column()
                BEGIN
                    ALTER TABLE second_demo ADD status int;
                END;
                /
                CALL add_demo_column();
                DROP PROCEDURE IF EXISTS add_demo_column;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE first_demo ADD status int'")
                .contains("EXECUTE IMMEDIATE 'ALTER TABLE second_demo ADD status int'")
                .doesNotContain("CREATE OR REPLACE PROCEDURE")
                .doesNotContain("CALL add_demo_column")
                .doesNotContain("DROP PROCEDURE IF EXISTS");
        assertThat(SqlScriptParser.statements(converted.sql()))
                .hasSize(2)
                .allSatisfy(statement -> assertThat(statement).startsWith("BEGIN"));
    }

    @Test
    void keepsDatabaseSuffixInProcedureNamesWhileConvertingStandaloneDatabaseFunction() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                DROP PROCEDURE IF EXISTS `ns_user_baseinfo_UPDATE_SQL_resignationDatabase`;
                CREATE PROCEDURE `ns_user_baseinfo_UPDATE_SQL_resignationDatabase`()
                BEGIN
                    SELECT DATABASE();
                END;
                /
                CALL ns_user_baseinfo_UPDATE_SQL_resignationDatabase();
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("DROP PROCEDURE IF EXISTS ns_user_baseinfo_UPDATE_SQL_resignationDatabase")
                .contains("CREATE OR REPLACE PROCEDURE ns_user_baseinfo_UPDATE_SQL_resignationDatabase() AS")
                .contains("dm_adapter_schema VARCHAR(128) := SF_GET_SCHEMA_NAME_BY_ID(CURRENT_SCHID);")
                .contains("SELECT dm_adapter_schema;")
                .contains("CALL ns_user_baseinfo_UPDATE_SQL_resignationDatabase()")
                .doesNotContain("resignationSF_GET_SCHEMA_NAME_BY_ID");
    }

    @Test
    void encodesPhysicalLineBreaksInLongProcedureLiteralsWithoutChangingTheValue() throws Exception {
        String value = "A".repeat(899) + "\r\n" + "B".repeat(900) + "\n"
                + "第三行\r第四行🙂 O'Reilly C:\\archive\\2026 " + "长文本".repeat(700);
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE demo_multiline_clob()
                BEGIN
                    SET @payload = '%s';
                    INSERT INTO demo_payload(id, payload) VALUES (1, @payload);
                END;
                /
                CALL demo_multiline_clob();
                """.formatted(value.replace("'", "''")));

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("CHR(13)")
                .contains("CHR(10)")
                .doesNotContain("'" + "A".repeat(899) + "\r\n");
        assertThat(SqlScriptParser.statements(converted.sql())).allSatisfy(statement ->
                assertThat(GeneratedSqlStaticInspector.manualReviewReason(statement)).isEmpty());
        assertThat(decodedClobAssignmentValue(converted.sql(), "dm_payload")).isEqualTo(value);
    }

    @Test
    void projectsStatisticsSubPartNullnessFromDamengIndexExpressions() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SELECT s.COLUMN_NAME
                FROM information_schema.statistics s
                WHERE s.TABLE_SCHEMA = DATABASE()
                  AND s.TABLE_NAME = 'demo'
                  AND s.SUB_PART IS NULL;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("FROM ALL_IND_EXPRESSIONS E")
                .contains("E.COLUMN_POSITION = ABS(C.COLUMN_POSITION)")
                .contains("THEN 1 ELSE NULL END AS SUB_PART")
                .containsIgnoringCase("s.SUB_PART IS NULL");
    }

    @Test
    void rejectsStatisticsSubPartConcreteLengthUsage() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                SELECT SUB_PART
                FROM information_schema.statistics
                WHERE TABLE_NAME = 'demo' AND SUB_PART = 16;
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(1);
        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).startsWith(
                        "MYSQL_INFORMATION_SCHEMA_STATISTICS_SUB_PART_UNSUPPORTED"
                ));
        assertThat(converted.sql()).contains("information_schema.statistics");
    }

    @Test
    void rewritesConstantMultiCharacterTrimAssignmentWithRepeatedRemovalLoops() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE clean_configuration()
                BEGIN
                    DECLARE inspectType VARCHAR(4000);
                    SET inspectType = TRIM(BOTH '\\n\\r\\t ' FROM inspectType);
                END;
                /
                """);

        assertThat(converted.report().manualReviewSqlCount()).isZero();
        assertThat(converted.sql())
                .contains("inspectType := inspectType;")
                .contains("CHR(10) || CHR(13) || CHR(9) || ' '")
                .contains("SUBSTR(inspectType, 1, LENGTH(")
                .contains("SUBSTR(inspectType, LENGTH(inspectType) - LENGTH(")
                .contains("END LOOP;");
        assertThat(converted.report().files()).singleElement().satisfies(file ->
                assertThat(file.appliedRules()).contains(
                        SqlScriptMigrator.MYSQL_PROCEDURE_MULTI_CHARACTER_TRIM_TO_DM_RULE
                ));
    }

    @Test
    void keepsDynamicMultiCharacterTrimForManualReview() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE PROCEDURE clean_configuration()
                BEGIN
                    DECLARE inspectType VARCHAR(4000);
                    DECLARE trimToken VARCHAR(20);
                    SET inspectType = TRIM(BOTH trimToken FROM inspectType);
                END;
                /
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(1);
        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).startsWith("MYSQL_PROCEDURE_MULTI_CHARACTER_TRIM_UNSUPPORTED"));
        assertThat(converted.sql()).contains("TRIM(BOTH trimToken FROM inspectType)");
    }

    @Test
    void blocksOriginalDdlDefectsBeforeConversion() throws Exception {
        ConvertedScript converted = migrateSingleScript("""
                CREATE TABLE invalid_default (
                    id BIGINT,
                    status INT DEFAULT 0 DEFAULT 1
                );
                """);

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(1);
        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).startsWith(SqlScriptSourceSyntaxInspector.DUPLICATE_DEFAULT_CODE));
        assertThat(converted.sql()).contains("DEFAULT 0 DEFAULT 1");
    }

    @Test
    void staticGateDoesNotRepairAnUnclosedSourceLiteral() throws Exception {
        ConvertedScript converted = migrateSingleScript("SELECT 'broken\nvalue");

        assertThat(converted.report().manualReviewSqlCount()).isEqualTo(1);
        assertThat(converted.report().manualReviewItems()).singleElement().satisfies(item ->
                assertThat(item.reason()).startsWith("DM_OUTPUT_STATIC_GATE:"));
        assertThat(converted.sql()).contains("'broken\nvalue");
    }

    private String decodedClobAssignmentValue(String sql, String variableName) {
        StringBuilder value = new StringBuilder();
        String marker = variableName + " := ";
        for (String line : sql.lines().toList()) {
            int assignment = line.indexOf(marker);
            int toClob = line.indexOf("TO_CLOB(", assignment < 0 ? 0 : assignment);
            if (assignment < 0 || toClob < 0) {
                continue;
            }
            int literalStart = toClob + "TO_CLOB(".length();
            int literalEnd = line.lastIndexOf(");");
            assertThat(literalEnd).isGreaterThan(literalStart);
            value.append(decodedDmTextExpression(line.substring(literalStart, literalEnd)));
        }
        return value.toString();
    }

    private String decodedVarcharAssignmentValue(String sql, String variableName) {
        StringBuilder value = new StringBuilder();
        Pattern assignmentPattern = Pattern.compile(
                Pattern.quote(variableName)
                        + " := (?:"
                        + Pattern.quote(variableName)
                        + " \\|\\| )?('(?:''|[^'])*');"
        );
        for (String line : sql.lines().toList()) {
            Matcher matcher = assignmentPattern.matcher(line);
            if (matcher.find()) {
                value.append(decodedDmSqlLiteral(matcher.group(1)));
            }
        }
        return value.toString();
    }

    private String decodedDmSqlLiteral(String literal) {
        assertThat(literal).startsWith("'").endsWith("'");
        return literal.substring(1, literal.length() - 1).replace("''", "'");
    }

    private String decodedDmTextExpression(String expression) {
        String stripped = expression.strip();
        while (stripped.startsWith("(") && stripped.endsWith(")")) {
            stripped = stripped.substring(1, stripped.length() - 1).strip();
        }
        StringBuilder value = new StringBuilder();
        Matcher part = Pattern.compile("'(?:''|[^'])*'|CHR\\(\\d+\\)").matcher(stripped);
        while (part.find()) {
            String token = part.group();
            if (token.startsWith("CHR(")) {
                value.appendCodePoint(Integer.parseInt(token.substring(4, token.length() - 1)));
            } else {
                value.append(decodedDmSqlLiteral(token));
            }
        }
        return value.toString();
    }

    private ConvertedScript migrateSingleScript(String content) throws Exception {
        Path sqlRoot = tempDir.resolve("sql/v2");
        Path sqlRootOut = tempDir.resolve("sql/v2-dm");
        write(sqlRoot.resolve("procedure.sql"), content);
        SqlScriptMigrationReport report = migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-app",
                "",
                DmValidationEnvironment.from(Map.of())
        ));
        return new ConvertedScript(report, Files.readString(sqlRootOut.resolve("procedure.sql")));
    }

    private String convertMysqlSqlExceptionExitHandler(String sql) throws Exception {
        SqlScriptMigrator subject = migrator(new RecordingValidator());
        Method method = SqlScriptMigrator.class.getDeclaredMethod(
                "convertMysqlSqlExceptionExitHandler",
                String.class
        );
        method.setAccessible(true);
        return (String) method.invoke(subject, sql);
    }

    private SqlScriptMigrationReport migrateScriptRoot(Path sqlRoot, Path sqlRootOut) throws Exception {
        return migrator(new RecordingValidator()).migrate(new SqlScriptMigrationRequest(
                tempDir,
                sqlRoot,
                sqlRootOut,
                false,
                "sample-app",
                "",
                DmValidationEnvironment.from(Map.of())
        ));
    }

    private void write(Path path, String content) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return '\0';
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0F;
        }
        return 0D;
    }

    private record ConvertedScript(SqlScriptMigrationReport report, String sql) {
    }

    private static final class RecordingValidator implements SqlScriptMigrator.Validator {
        private final List<SqlScriptMigrator.PlannedSqlScriptFile> files = new ArrayList<>();

        @Override
        public SqlScriptValidationRun validate(
                List<SqlScriptMigrator.PlannedSqlScriptFile> files,
                DmValidationEnvironment environment
        ) {
            this.files.addAll(files);
            List<SqlScriptFileValidation> fileValidations = files.stream()
                    .map(file -> new SqlScriptFileValidation(file.outputDisplay(), executableStatementCount(file), List.of()))
                    .toList();
            int successCount = fileValidations.stream().mapToInt(SqlScriptFileValidation::successCount).sum();
            return new SqlScriptValidationRun(
                    true,
                    "ok",
                    successCount,
                    0,
                    fileValidations,
                    List.of(),
                    List.of()
            );
        }

        private int executableStatementCount(SqlScriptMigrator.PlannedSqlScriptFile file) {
            int count = 0;
            for (int i = 0; i < file.statements().size(); i++) {
                int statementIndex = i + 1;
                if (file.manualReviewStatementIndexes().contains(statementIndex)) {
                    continue;
                }
                if (SqlScriptParser.executable(file.statements().get(i))) {
                    count++;
                }
            }
            return count;
        }
    }

    private static final class ExternalProcedureStatusValidator
            implements SqlScriptMigrator.Validator, SqlScriptMigrator.ExternalProcedureValidator {
        private final Map<String, Map<String, String>> issues;
        private Map<String, Set<String>> dependencies = Map.of();

        private ExternalProcedureStatusValidator(Map<String, Map<String, String>> issues) {
            this.issues = issues;
        }

        @Override
        public SqlScriptValidationRun validate(
                List<SqlScriptMigrator.PlannedSqlScriptFile> files,
                DmValidationEnvironment environment
        ) {
            return new RecordingValidator().validate(files, environment);
        }

        @Override
        public ExternalProcedureValidationRun validateExternalProcedures(
                Map<String, Set<String>> externalDependencies,
                DmValidationEnvironment environment
        ) {
            this.dependencies = externalDependencies;
            return ExternalProcedureValidationRun.complete(issues);
        }
    }

    private static final class FailingValidator implements SqlScriptMigrator.Validator {
        @Override
        public SqlScriptValidationRun validate(
                List<SqlScriptMigrator.PlannedSqlScriptFile> files,
                DmValidationEnvironment environment
        ) {
            throw new AssertionError("dry-run must not execute SQL script validation");
        }
    }
}
