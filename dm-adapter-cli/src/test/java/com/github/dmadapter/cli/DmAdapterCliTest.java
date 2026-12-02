package com.github.dmadapter.cli;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DmAdapterCliTest {
    @TempDir
    Path tempDir;

    private int execute(String... args) {
        List<String> actualArgs = new ArrayList<>(List.of(args));
        if (!actualArgs.contains("--report-dir")) {
            actualArgs.add("--report-dir");
            actualArgs.add(tempDir.resolve(".dm-adapter").toString());
        }
        return new CommandLine(new DmAdapterCli()).execute(actualArgs.toArray(String[]::new));
    }

    @Test
    void exposesValidateSqlCommand() {
        int exitCode = new CommandLine(new DmAdapterCli()).execute("validate-sql", "--help");

        assertThat(exitCode).isZero();
    }

    @Test
    void sqlDecodingFailureShowsFileEncodingAndReasonInLogAndSummary() throws Exception {
        writeDemoProject();
        Path source = writeFile("sql/v2/损坏的脚本.sql", "");
        Files.write(source, new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, (byte) 0xC3});
        PrintStream originalErr = System.err;
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int exitCode;
        try (PrintStream capturedErr = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
            System.setErr(capturedErr);
            exitCode = execute(
                    "migrate", "--project", tempDir.toString(), "--sql-scripts-only",
                    "--sql-root", "sql/v2", "--sql-root-out", "sql/v2-dm"
            );
        } finally {
            System.setErr(originalErr);
        }

        assertThat(exitCode).isEqualTo(1);
        assertThat(stderr.toString(StandardCharsets.UTF_8))
                .contains("读取 SQL 文件失败", source.toString(), "UTF-8", "MalformedInputException");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-summary.md")))
                .contains("读取 SQL 文件失败", "损坏的脚本.sql", "UTF-8", "MalformedInputException");
        assertThat(tempDir.resolve("sql/v2-dm/损坏的脚本.sql")).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sqlMigrationHandlesMixedEncodingsAndHonorsDryRun(boolean dryRun) throws Exception {
        writeDemoProject();
        List<String> encodings = List.of("GBK", "GB18030", "Big5", "UTF-8", "UTF-16BE", "UTF-32LE");
        String sql = "UPDATE sample_menu SET name = '中文姓名' WHERE id = 1;\n";
        for (String encoding : encodings) {
            Path file = writeFile("sql/v2/" + encoding + ".sql", "");
            Files.writeString(file, sql, Charset.forName(encoding));
        }
        List<String> args = new ArrayList<>(List.of(
                "migrate", "--project", tempDir.toString(), "--sql-scripts-only",
                "--sql-root", "sql/v2", "--sql-root-out", "sql/v2-dm"
        ));
        if (dryRun) {
            args.add("--dry-run");
        }

        assertThat(execute(args.toArray(String[]::new))).isZero();

        for (String encoding : encodings) {
            assertThat(Files.readAllBytes(tempDir.resolve("sql/v2/" + encoding + ".sql")))
                    .isEqualTo(sql.getBytes(Charset.forName(encoding)));
            Path output = tempDir.resolve("sql/v2-dm/" + encoding + ".sql");
            if (dryRun) {
                assertThat(output).doesNotExist();
            } else {
                assertThat(Files.readAllBytes(output)).isEqualTo(sql.getBytes(StandardCharsets.UTF_8));
            }
        }
        if (!dryRun) {
            assertThat(tempDir.resolve(".dm-adapter/sql-script-validation-plan.json")).exists();
        }
    }

    @Test
    void exposesBatchCommandHelpWithoutRequiringConfig() {
        int exitCode = new CommandLine(new DmAdapterCli()).execute("batch", "--help");

        assertThat(exitCode).isZero();
    }

    @Test
    void doesNotExposeRemovedTargetLengthSemanticsOption() {
        CommandLine migrate = new CommandLine(new DmAdapterCli()).getSubcommands().get("migrate");

        assertThat(migrate.getCommandSpec().findOption("--target-length-semantics")).isNull();
    }

    @Test
    void sqlScriptMigrationWritesStrictValidationPlan() throws Exception {
        writeDemoProject();
        writeFile("sql/v2/demo.sql", "SELECT 1 FROM dual;\n");

        int exitCode = execute(
                "migrate",
                "--project",
                tempDir.toString(),
                "--sql-scripts-only",
                "--sql-root",
                "sql/v2",
                "--sql-root-out",
                "sql/v2-dm",
                "--schema",
                "sample-system"
        );

        Path plan = tempDir.resolve(".dm-adapter/sql-script-validation-plan.json");
        assertThat(exitCode).isZero();
        assertThat(plan).exists();
        assertThat(Files.readString(plan))
                .contains("\"formatVersion\" : 2")
                .contains("\"disposition\" : \"EXECUTE\"")
                .contains("\"sha256\"")
                .doesNotContain("SELECT 1 FROM dual");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-sql-script-report.md")))
                .contains("严格验证清单");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-summary.json")))
                .contains("\"overallStatus\" : \"PASSED\"")
                .contains("\"status\" : \"SKIPPED\"")
                .contains("--sql-scripts-only 模式未执行 Maven、Mapper 和应用文件迁移。")
                .contains("--sql-scripts-only 模式未请求 Mapper 数据库验证。")
                .doesNotContain("\"status\" : \"RUNNING\"");
    }

    @Test
    void sqlScriptsOnlyUsesConfiguredTableKeysForInsertSelectUpsert() throws Exception {
        writeDemoProject();
        writeFile("sql/v2/upsert.sql", """
                INSERT INTO sample_target(id, name)
                SELECT source_id, source_name
                FROM sample_source
                ON DUPLICATE KEY UPDATE name = VALUES(name);
                """);
        Path rewriteConfig = tempDir.resolve("script-rewrite.yml");
        Files.writeString(rewriteConfig, """
                upsertKeys:
                  tables:
                    "sample_target":
                      keyColumns: [id]
                  methods: {}
                """);

        int exitCode = execute(
                "migrate",
                "--project",
                tempDir.toString(),
                "--sql-scripts-only",
                "--sql-root",
                "sql/v2",
                "--sql-root-out",
                "sql/v2-dm",
                "--rewrite-config",
                rewriteConfig.toString()
        );

        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve("sql/v2-dm/upsert.sql")))
                .contains("FOR dm_source IN (")
                .contains("MERGE INTO sample_target t")
                .contains("ON (t.id = s.id)")
                .doesNotContainIgnoringCase("ON DUPLICATE KEY UPDATE");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-sql-script-report.md")))
                .contains("需人工确认 SQL 数：`0`");
    }

    @Test
    void migrateDryRunWritesReportWithoutChangingProjectFiles() throws Exception {
        writeDemoProject();
        String pomBefore = Files.readString(tempDir.resolve("pom.xml"));

        int exitCode = execute("migrate", "--project", tempDir.toString(), "--dry-run");

        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve("pom.xml"))).isEqualTo(pomBefore);
        assertThat(Files.exists(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml"))).isFalse();
        assertThat(Files.exists(tempDir.resolve(".dm-adapter/dm-adapter-report.json"))).isTrue();
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-summary.json")))
                .contains("\"schemaVersion\" : 1")
                .contains("\"migration\"")
                .contains("\"sqlScriptValidation\"")
                .contains("\"mapperValidation\"")
                .contains("\"overallStatus\"");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-summary.md")))
                .contains("dm-adapter 项目摘要")
                .contains("人工确认降噪");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.md")))
                .contains("自动转换的 SQL")
                .contains("需人工确认的 SQL");

        int reportExitCode = execute("report", "--project", tempDir.toString());

        assertThat(reportExitCode).isZero();
    }

    @Test
    void migrateDryRunAcceptsSqlScriptOptionsAndWritesSeparateReport() throws Exception {
        writeDemoProject();
        writeFile("sql/v2/20260423_system.sql", "select \"SYSTEM\" from dual;\n");

        int exitCode = execute(
                "migrate",
                "--project",
                tempDir.toString(),
                "--dry-run",
                "--schema",
                "sample-bill",
                "--system_schema",
                "sample-system",
                "--sql-root",
                "sql/v2",
                "--sql-root-out",
                "sql/v2-dm"
        );

        Path sqlScriptReport = tempDir.resolve(".dm-adapter/dm-adapter-sql-script-report.md");
        assertThat(exitCode).isZero();
        assertThat(Files.exists(tempDir.resolve("sql/v2-dm"))).isFalse();
        assertThat(Files.exists(tempDir.resolve(".dm-adapter/dm-adapter-report.md"))).isTrue();
        assertThat(Files.exists(sqlScriptReport)).isTrue();
        assertThat(Files.readString(sqlScriptReport))
                .contains("达梦 SQL 脚本转换报告")
                .contains("20260423_system.sql")
                .contains("sample-system")
                .contains("dry-run 模式；已跳过 SQL 脚本试执行。");
    }

    @Test
    void scanWritesScanReport() throws Exception {
        writeDemoProject();

        int exitCode = execute("scan", "--project", tempDir.toString());

        assertThat(exitCode).isZero();
        assertThat(Files.exists(tempDir.resolve(".dm-adapter/dm-adapter-scan-report.json"))).isTrue();
    }

    @Test
    void scanWritesOnlyToExplicitExternalWorkspace() throws Exception {
        writeDemoProject();
        Path workspace = tempDir.resolve("tool-work/sample-hr-rest");

        int exitCode = execute(
                "scan",
                "--project",
                tempDir.toString(),
                "--report-dir",
                workspace.toString()
        );

        assertThat(exitCode).isZero();
        assertThat(workspace.resolve("dm-adapter-scan-report.json")).exists();
        assertThat(tempDir.resolve(".dm-adapter")).doesNotExist();
    }

    @Test
    void migrateAddsDmDriverToRootPomWithoutGeneratingApplicationDmConfig() throws Exception {
        writeDemoProject();

        int exitCode = execute("migrate", "--project", tempDir.toString());

        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve("pom.xml")))
                .contains("<artifactId>DmJdbcDriver18</artifactId>");
        assertThat(Files.exists(tempDir.resolve("src/main/resources/application-dm.yml"))).isFalse();
        assertThat(Files.exists(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml"))).isTrue();
    }

    @Test
    void migratePreservesMapperJdbcTypeAndNumericLiteralWhenDamengValidationIsDisabled() throws Exception {
        writeDemoProject();
        Files.writeString(tempDir.resolve("src/main/resources/mapper/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.UserMapper">
                    <resultMap id="UserResultMap" type="map">
                        <id property="id" column="id" jdbcType="BIGINT"/>
                        <result property="assignedUserids" column="assigned_userids" jdbcType="VARCHAR"/>
                    </resultMap>
                    <select id="selectPending" resultMap="UserResultMap">
                        select id, assigned_userids
                        from sample_assignment a
                        where a.assigned_userids = 0
                    </select>
                </mapper>
                """);

        int exitCode = execute("migrate", "--project", tempDir.toString());

        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml")))
                .contains("a.assigned_userids = 0")
                .contains("jdbcType=\"BIGINT\"")
                .contains("jdbcType=\"VARCHAR\"")
                .doesNotContain("a.assigned_userids = '0'");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.md")))
                .doesNotContain("jdbcType alignment")
                .doesNotContain("unambiguous MyBatis resultMap jdbcType metadata");
    }

    @Test
    void migrateExtractsMybatisAnnotationSqlToMapperDmXml() throws Exception {
        writeDemoProject();
        writeFile("src/main/java/com/example/AnnotationMapper.java", """
                package com.example;

                import org.apache.ibatis.annotations.Select;

                public interface AnnotationMapper {
                    @Select("select NOW() from dual limit 1")
                    String selectNow();
                }
                """);

        int exitCode = execute("migrate", "--project", tempDir.toString());

        String mapperDm = Files.readString(tempDir.resolve("src/main/resources/mapper-dm/AnnotationMapper.xml"));
        assertThat(exitCode).isZero();
        assertThat(mapperDm)
                .contains("<mapper namespace=\"com.example.AnnotationMapper\">")
                .contains("<select id=\"selectNow\" resultType=\"java.lang.String\">")
                .contains("NOW()")
                .contains("limit 1");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.md")))
                .contains("已将 MyBatis 注解 SQL 提取到 mapper-dm XML")
                .contains("规则 `MYSQL_TEMPORARY_TABLE_AS_SELECT_TO_DM, "
                        + "MYBATIS_DYNAMIC_TEMPORARY_TABLE_BIND_SELECT_TO_INSERT`");
    }

    @Test
    void migratePrintsMapperStructureWarnings() throws Exception {
        writeDemoProject();
        Files.writeString(tempDir.resolve("src/main/resources/mapper/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.UserMapper">
                    <select resultType="string">
                        select NOW() from dual
                    </select>
                </mapper>
                """);
        PrintStream originalOut = System.out;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();

        int exitCode;
        try (PrintStream capturedOut = new PrintStream(stdout, true, StandardCharsets.UTF_8)) {
            System.setOut(capturedOut);
            exitCode = execute("migrate", "--project", tempDir.toString());
        } finally {
            System.setOut(originalOut);
        }

        assertThat(exitCode).isZero();
        String output = stdout.toString(StandardCharsets.UTF_8);
        assertThat(output)
                .contains("Warnings:")
                .contains("Mapper XML statement <select> is missing required id attribute")
                .contains("text-preserving rewrite");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.md")))
                .contains("(missing id: <select>)")
                .contains("missing required id attribute");
    }

    @Test
    void migrateAddsDmDriverToSpringBootModulePomInsteadOfProjectRoot() throws Exception {
        writeMultiModuleProjectWithIndependentRootPom();
        String rootPomBefore = Files.readString(tempDir.resolve("pom.xml"));

        int exitCode = execute("migrate", "--project", tempDir.toString());

        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve("pom.xml"))).isEqualTo(rootPomBefore);
        assertThat(Files.readString(tempDir.resolve("sample-system-rest/pom.xml")))
                .contains("<artifactId>DmJdbcDriver18</artifactId>");
        assertThat(Files.readString(tempDir.resolve("sample-system-base/pom.xml")))
                .doesNotContain("DmJdbcDriver");
        assertThat(Files.exists(tempDir.resolve("sample-system-base/src/main/resources/mapper-dm/UserMapper.xml"))).isTrue();
        assertThat(Files.exists(tempDir.resolve("src/main/resources/application-dm.yml"))).isFalse();
        assertThat(Files.exists(tempDir.resolve("sample-system-rest/src/main/resources/application-dm.yml"))).isFalse();
    }

    @Test
    void migrateGeneratesValidationTestWhenValidationOptionsArePresent() throws Exception {
        writeMultiModuleProjectWithIndependentRootPom();

        int exitCode = execute(
                "migrate",
                "--project",
                tempDir.toString(),
                "--app-module",
                "sample-system-rest",
                "--schema",
                "sample-system"
        );

        Path config = tempDir.resolve(".dm-adapter/sql-validation.yml");
        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve("sample-system-rest/pom.xml")))
                .contains("<artifactId>DmJdbcDriver18</artifactId>");
        assertThat(Files.exists(tempDir.resolve("sample-system-base/src/main/resources/mapper-dm/UserMapper.xml"))).isTrue();
        assertThat(Files.exists(tempDir.resolve("sample-system-rest/src/test/java/com/example/DmSqlValidationTest.java"))).isTrue();
        assertThat(Files.readString(config))
                .contains("schema: \"sample-system\"")
                .contains("sample-system-base/src/main/resources/mapper-dm/**/*.xml")
                .doesNotContain("sample-system-base/src/main/resources/mapper/**/*.xml");
    }

    @Test
    void migrateDryRunRejectsValidationTestGeneration() throws Exception {
        writeDemoProject();

        int exitCode = execute(
                "migrate",
                "--project",
                tempDir.toString(),
                "--dry-run",
                "--generate-validation-test"
        );

        assertThat(exitCode).isEqualTo(1);
        assertThat(Files.exists(tempDir.resolve(".dm-adapter/sql-validation.yml"))).isFalse();
        assertThat(Files.exists(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml"))).isFalse();
    }

    @Test
    void migrateKeepsAesPasswordSqlAndDoesNotReportSecrets() throws Exception {
        writeDemoProject();
        Files.writeString(tempDir.resolve("src/main/resources/mapper/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.UserMapper">
                    <select id="selectPassword">
                        select AES_DECRYPT(FROM_BASE64(user_password), 'REAL_SECRET') from user
                    </select>
                    <update id="updatePassword">
                        update user
                        set user_password = TO_BASE64(AES_ENCRYPT(#{userPassword, jdbcType=VARCHAR}, 'REAL_SECRET'))
                        where user_id = #{userId}
                    </update>
                </mapper>
                """);

        int exitCode = execute("migrate", "--project", tempDir.toString());

        assertThat(exitCode).isZero();
        String migratedMapper = Files.readString(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml"));
        assertThat(migratedMapper)
                .contains("AES_DECRYPT(FROM_BASE64(user_password), 'REAL_SECRET')")
                .contains("TO_BASE64(AES_ENCRYPT(#{userPassword, jdbcType=VARCHAR}, 'REAL_SECRET'))")
                .doesNotContain("SF_DECRYPT_TO_CHAR")
                .doesNotContain("SF_ENCRYPT_CHAR");
        String markdown = Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.md"));
        String json = Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.json"));
        assertThat(markdown)
                .doesNotContain("AES128_ECB")
                .doesNotContain("RESET_REQUIRED")
                .doesNotContain("REAL_SECRET");
        assertThat(json)
                .doesNotContain("REAL_SECRET");
    }

    @Test
    void migrateWritesRewriteConfigTemplateForUnconfiguredUpsertAndInsertIgnore() throws Exception {
        writeDemoProject();
        Files.writeString(tempDir.resolve("src/main/resources/mapper/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.UserMapper">
                    <insert id="updateExtend">
                        INSERT INTO user_extend (user_id, key_name)
                        VALUES (#{userId}, #{keyName})
                        ON DUPLICATE KEY UPDATE key_name = VALUES(key_name)
                    </insert>
                    <insert id="insertRolePerm">
                        insert ignore into role_perm (role_id, perm_id)
                        values (#{roleId}, #{permId})
                    </insert>
                </mapper>
                """);

        int exitCode = execute("migrate", "--project", tempDir.toString());

        Path rewriteConfig = tempDir.resolve(".dm-adapter/sql-rewrite.yml");
        assertThat(exitCode).isZero();
        assertThat(Files.exists(rewriteConfig)).isTrue();
        assertThat(Files.readString(rewriteConfig))
                .contains("upsertKeys:")
                .contains("\"user_extend\":")
                .contains("\"role_perm\":")
                .contains("\"com.example.UserMapper.updateExtend\":")
                .contains("\"com.example.UserMapper.insertRolePerm\":")
                .contains("keyColumns: []");
        assertThat(Files.readString(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml")))
                .contains("ON DUPLICATE KEY UPDATE")
                .contains("insert ignore into role_perm")
                .doesNotContain("MERGE INTO");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.md")))
                .contains("由于无法从 --project、--sql-root 或达梦获取权威的主键/唯一键元数据")
                .contains("INSERT IGNORE 需要配置 keyColumns");
    }

    @Test
    void migrateInfersUpsertKeyColumnsFromProjectDdl() throws Exception {
        writeDemoProject();
        Files.writeString(tempDir.resolve("src/main/resources/mapper/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.UserMapper">
                    <insert id="updateExtend">
                        INSERT INTO user_extend (user_id, key_name)
                        VALUES (#{userId}, #{keyName})
                        ON DUPLICATE KEY UPDATE key_name = VALUES(key_name)
                    </insert>
                </mapper>
                """);
        writeFile("sql/schema.sql", """
                CREATE TABLE IF NOT EXISTS `user_extend` (
                  `id` bigint NOT NULL AUTO_INCREMENT,
                  `user_id` bigint NOT NULL,
                  `key_name` varchar(64) DEFAULT NULL,
                  PRIMARY KEY (`id`),
                  UNIQUE KEY `uk_user_extend_user` (`user_id`)
                ) ENGINE=InnoDB;
                """);

        int exitCode = execute("migrate", "--project", tempDir.toString());

        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/sql-rewrite.yml")))
                .contains("\"user_extend\":")
                .contains("\"com.example.UserMapper.updateExtend\":")
                .contains("keyColumns: [\"user_id\"]");
        assertThat(Files.readString(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml")))
                .contains("MERGE INTO user_extend t")
                .contains("ON (t.user_id = s.user_id)")
                .doesNotContain("ON DUPLICATE KEY UPDATE");
    }

    @Test
    void migrateFiltersMixedHavingAliasOnGroupedRowsWithoutKeyMetadata() throws Exception {
        writeDemoProject();
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="com.example.UserMapper">
                    <select id="summarize">
                        SELECT p.id, GROUP_CONCAT(c.label) AS labels
                        <choose>
                            <when test="detail">, p.created_at AS display_date</when>
                            <otherwise>, p.updated_at AS display_date</otherwise>
                        </choose>
                        , CASE WHEN p.total - IFNULL(SUM(c.amount), 0) = 0 THEN 2
                               WHEN p.total &gt; IFNULL(SUM(c.amount), 0) THEN 3 ELSE 0 END AS sample_status
                        FROM sample_parent p LEFT JOIN sample_child c ON p.id = c.parent_id
                        WHERE p.active = 1
                        GROUP BY p.id
                        <if test="statuses != null">
                            HAVING sample_status IN
                            <foreach collection="statuses" item="status" open="(" separator="," close=")">
                                #{status}
                            </foreach>
                        </if>
                        ORDER BY LENGTH(p.id) DESC, p.id
                    </select>
                </mapper>
                """;
        writeFile("src/main/resources/mapper/UserMapper.xml", xml);
        assertThat(execute("migrate", "--project", tempDir.toString())).isZero();

        assertThat(Files.readString(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml")))
                .containsSubsequence("SELECT dm_adapter_grouped.*", "FROM (", "LISTAGG",
                        "<choose>", "GROUP BY p.id", ") dm_adapter_grouped",
                        "<if test=\"statuses != null\">", "WHERE dm_adapter_grouped.sample_status IN",
                        "#{status}", "ORDER BY LENGTH(dm_adapter_grouped.id) DESC, dm_adapter_grouped.id")
                .doesNotContain("GROUP BY p.id,", "HAVING sample_status IN");
        assertThat(Files.readString(tempDir.resolve("src/main/resources/mapper/UserMapper.xml"))).isEqualTo(xml);
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.md")))
                .doesNotContain("mixes aggregate output with non-aggregate column references");
    }

    @Test
    void migrateKeepsDamengNativeSingleTargetDynamicUpdateJoin() throws Exception {
        writeDemoProject();
        Files.writeString(tempDir.resolve("src/main/resources/mapper/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.UserMapper">
                    <update id="updateOrganizationNames">
                        update sample_user user_row
                        left join sample_organization organization
                            on user_row.organization_id = organization.id
                        set user_row.organization_name = organization.name,
                            user_row.update_time = now()
                        where organization.id in
                        <foreach collection="ids" item="id" open="(" separator="," close=")">
                            #{id}
                        </foreach>
                    </update>
                </mapper>
                """);
        writeFile("sql/schema.sql", """
                CREATE TABLE `sample_organization` (
                  `id` bigint NOT NULL,
                  `name` varchar(100) DEFAULT NULL,
                  PRIMARY KEY (`id`)
                );
                """);

        int exitCode = execute("migrate", "--project", tempDir.toString());

        assertThat(exitCode).isZero();
        assertThat(tempDir.resolve(".dm-adapter/sql-rewrite.yml")).doesNotExist();
        assertThat(Files.readString(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml")))
                .contains("left join sample_organization organization")
                .contains("set user_row.organization_name = organization.name")
                .doesNotContain("SELECT organization.name FROM sample_organization organization");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.md")))
                .doesNotContain("MySQL UPDATE JOIN continues across dynamic MyBatis XML elements")
                .doesNotContain("MySQL outer/cross UPDATE JOIN could not be converted safely");
    }

    @Test
    void migrateReadsExternalSqlRootForOriginalUpsertConflictKeyDiagnosis() throws Exception {
        Path projectRoot = tempDir.resolve("service/01_Java/sample-service");
        writeDemoProject(projectRoot);
        Files.writeString(projectRoot.resolve("src/main/resources/mapper/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.ScoreRuleMapper">
                    <insert id="insertOrUpdateBatch">
                        INSERT INTO sample_score_rule (rule_id, score)
                        VALUES
                        <foreach collection="entities" item="entity" separator=",">
                            (#{entity.ruleId}, #{entity.score})
                        </foreach>
                        ON DUPLICATE KEY UPDATE score = VALUES(score)
                    </insert>
                </mapper>
                """);
        Path sqlRoot = tempDir.resolve("service/sql/v2");
        Files.createDirectories(sqlRoot);
        Files.writeString(sqlRoot.resolve("schema.sql"), """
                CREATE TABLE IF NOT EXISTS `sample_score_rule` (
                  `id` bigint NOT NULL AUTO_INCREMENT,
                  `rule_id` bigint NOT NULL,
                  `score` decimal(10, 2) NOT NULL,
                  PRIMARY KEY (`id`),
                  INDEX `idx_sample_score_rule_rule` (`rule_id`)
                ) ENGINE=InnoDB;
                """);

        int exitCode = execute(
                "migrate",
                "--project",
                projectRoot.toString(),
                "--sql-root",
                sqlRoot.toString(),
                "--sql-root-out",
                tempDir.resolve("service/sql/v2-dm").toString()
        );

        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/sql-rewrite.yml")))
                .contains("\"com.example.ScoreRuleMapper.insertOrUpdateBatch\": "
                        + "\"ORIGINAL_SQL_NO_USABLE_CONFLICT_KEY\"")
                .doesNotContain("\"com.example.ScoreRuleMapper.insertOrUpdateBatch\": "
                        + "\"KEY_METADATA_UNAVAILABLE\"");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.md")))
                .contains("原始 ON DUPLICATE KEY UPDATE")
                .contains("UPDATE 分支按现有写法无法触发")
                .doesNotContain("Original ON DUPLICATE KEY UPDATE")
                .doesNotContain("ON DUPLICATE KEY UPDATE requires configured keyColumns");
    }

    @Test
    void migrateConvertsInsertIgnoreToInsertWhenDdlOnlyKeyIsAutoGenerated() throws Exception {
        writeDemoProject();
        Files.writeString(tempDir.resolve("src/main/resources/mapper/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.BankFileMapper">
                    <insert id="insert" useGeneratedKeys="true" keyProperty="id">
                        INSERT IGNORE INTO ns_bank_file
                        <trim prefix="(" suffix=")" suffixOverrides=",">
                            <if test="fileId != null">fileId,</if>
                            <if test="fileName != null">fileName,</if>
                        </trim>
                        <trim prefix="VALUES (" suffix=")" suffixOverrides=",">
                            <if test="fileId != null">#{fileId},</if>
                            <if test="fileName != null">#{fileName},</if>
                        </trim>
                    </insert>
                </mapper>
                """);
        writeFile("sql/schema.sql", """
                CREATE TABLE IF NOT EXISTS `ns_bank_file` (
                  `id` bigint NOT NULL AUTO_INCREMENT,
                  `fileId` bigint DEFAULT NULL,
                  `fileName` varchar(200) DEFAULT NULL,
                  PRIMARY KEY (`id`)
                ) ENGINE=InnoDB;
                """);

        int exitCode = execute("migrate", "--project", tempDir.toString());

        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/sql-rewrite.yml")))
                .contains("\"com.example.BankFileMapper.insert\": \"INSERT_IGNORE_AS_PLAIN_INSERT\"");
        assertThat(Files.readString(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml")))
                .contains("INSERT INTO ns_bank_file")
                .doesNotContain("INSERT IGNORE")
                .doesNotContain("MERGE INTO");
    }

    @Test
    void migratesMixedTrimInsertIgnoreWithAnOmittedIntegralPrimaryKey() throws Exception {
        writeDemoProject();
        Path source = writeFile("src/main/resources/mapper/UserMapper.xml", """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.SampleMapper">
                    <update id="insertSelective" parameterType="map">
                        INSERT IGNORE INTO sample_detail
                        <trim prefix="(" suffix=")" suffixOverrides=",">
                            sample_label, sample_owner,
                            <if test="id != null">sample_id,</if>
                            <if test="status != null">sample_status,</if>
                        </trim>
                        <trim prefix="VALUES (" suffix=")" suffixOverrides=",">
                            #{label,jdbcType=VARCHAR}, #{owner,jdbcType=VARCHAR},
                            <if test="id != null">#{id},</if>
                            <if test="status != null">#{status,jdbcType=INTEGER},</if>
                        </trim>
                    </update>
                </mapper>
                """);
        String sourceXml = Files.readString(source);
        writeFile("sql/schema.sql", """
                CREATE TABLE sample_detail (
                    sample_id BIGINT(20) NOT NULL COMMENT 'sample identifier',
                    sample_label VARCHAR(50), sample_owner VARCHAR(50), sample_status INT DEFAULT 8,
                    PRIMARY KEY (sample_id)
                ) ENGINE=InnoDB;
                """);

        assertThat(execute("migrate", "--project", tempDir.toString())).isZero();
        Path output = tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml");
        assertThat(Files.readString(source)).isEqualTo(sourceXml);
        assertThat(Files.readString(output)).contains("WHEN DUP_VAL_ON_INDEX THEN NULL")
                .doesNotContainIgnoringCase("INSERT IGNORE");
        Configuration configuration = new Configuration();
        try (var input = Files.newInputStream(output)) {
            new XMLMapperBuilder(input, configuration, output.toString(), configuration.getSqlFragments()).parse();
        }
        var statement = configuration.getMappedStatement("com.example.SampleMapper.insertSelective");
        var present = statement.getBoundSql(Map.of("id", 17L, "label", "item", "owner", "sample", "status", 1));
        assertThat(present.getSql().replaceAll("\\s+", " "))
                .matches("(?is).*INSERT INTO sample_detail\\s*\\(\\s*sample_label,\\s*sample_owner,\\s*sample_id,"
                        + "\\s*sample_status\\s*\\)\\s*VALUES\\s*\\(\\s*\\?,\\s*\\?,\\s*\\?,\\s*\\?\\s*\\).*");
        assertThat(present.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                .containsExactly("label", "owner", "id", "status");
        var omitted = statement.getBoundSql(Map.of("label", "item", "owner", "sample"));
        assertThat(omitted.getSql().replaceAll("\\s+", " "))
                .matches("(?is).*\\(\\s*sample_label,\\s*sample_owner,\\s*sample_id\\s*\\)"
                        + "\\s*VALUES\\s*\\(\\s*\\?,\\s*\\?,\\s*0\\s*\\).*");
        assertThat(omitted.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                .containsExactly("label", "owner");
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/dm-adapter-report.md")))
                .doesNotContain("INSERT IGNORE 需要配置 keyColumns");
    }

    @Test
    void migratesGroupedTrimInsertIgnoreWithMysqlAndDamengPrimaryKeyMetadata() throws Exception {
        writeDemoProject();
        Path source = writeFile("src/main/resources/mapper/UserMapper.xml", """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.SampleMapper">
                    <update id="insertSelective" parameterType="map">
                        INSERT IGNORE INTO sample_detail
                        <trim prefix="(" suffix=")" suffixOverrides=",">
                            sample_label,
                            <if test="id != null">sample_id,</if>
                            <if test="amount != null">sample_amount, sample_fee, sample_net,</if>
                            <if test="status != null">sample_status,</if>
                        </trim>
                        <trim prefix="VALUES (" suffix=")" suffixOverrides=",">
                            #{label,jdbcType=VARCHAR},
                            <if test="id != null">#{id},</if>
                            <if test="amount != null">#{amount}, #{fee,jdbcType=DECIMAL}, #{net,jdbcType=DECIMAL},</if>
                            <if test="status != null">#{status,jdbcType=INTEGER},</if>
                        </trim>
                    </update>
                </mapper>
                """);
        String sourceXml = Files.readString(source);
        writeFile("sql/init/mysql/schema.sql", """
                CREATE TABLE sample_detail (
                    sample_id BIGINT NOT NULL,
                    sample_label VARCHAR(50),
                    sample_amount DECIMAL(12,2), sample_fee DECIMAL(12,2), sample_net DECIMAL(12,2),
                    sample_status INT DEFAULT 8,
                    PRIMARY KEY (sample_id)
                );
                """);
        writeFile("sql/init/dm/schema.sql", """
                CREATE TABLE "sample_schema"."sample_detail" (
                    "sample_id" BIGINT NOT NULL,
                    "sample_label" VARCHAR(50 CHAR),
                    "sample_amount" DECIMAL(12,2), "sample_fee" DECIMAL(12,2), "sample_net" DECIMAL(12,2),
                    "sample_status" INT DEFAULT 8,
                    NOT CLUSTER PRIMARY KEY("sample_id")
                );
                """);
        Path rewriteConfig = writeFile("rewrite.yml", """
                upsertKeys:
                  tables:
                    sample_detail:
                      keyColumns: [sample_id]
                """);

        assertThat(execute("migrate", "--project", tempDir.toString(), "--rewrite-config", rewriteConfig.toString()))
                .isZero();
        assertThat(Files.readString(source)).isEqualTo(sourceXml);
        Path output = tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml");
        assertThat(Files.readString(output))
                .contains("WHEN DUP_VAL_ON_INDEX THEN NULL", "<if test=\"amount != null\">sample_amount, sample_fee, sample_net,</if>")
                .contains("<if test=\"amount != null\">#{amount}, #{fee,jdbcType=DECIMAL}, #{net,jdbcType=DECIMAL},</if>")
                .doesNotContainIgnoringCase("INSERT IGNORE");

        Configuration configuration = new Configuration();
        try (var input = Files.newInputStream(output)) {
            new XMLMapperBuilder(input, configuration, output.toString(), configuration.getSqlFragments()).parse();
        }
        var statement = configuration.getMappedStatement("com.example.SampleMapper.insertSelective");
        var present = statement.getBoundSql(Map.of("id", 17L, "label", "item", "amount", 7, "fee", 2, "net", 5, "status", 1));
        assertThat(present.getSql().replaceAll("\\s+", " "))
                .matches("(?is).*\\(\\s*sample_label,\\s*sample_id,\\s*sample_amount,\\s*sample_fee,"
                        + "\\s*sample_net,\\s*sample_status\\s*\\)\\s*VALUES\\s*\\(\\s*\\?,\\s*\\?,\\s*\\?,\\s*\\?,\\s*\\?,\\s*\\?\\s*\\).*");
        assertThat(present.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                .containsExactly("label", "id", "amount", "fee", "net", "status");
        var omitted = statement.getBoundSql(Map.of("label", "item", "status", 1));
        assertThat(omitted.getSql().replaceAll("\\s+", " "))
                .matches("(?is).*\\(\\s*sample_label,\\s*sample_id,\\s*sample_status\\s*\\)"
                        + "\\s*VALUES\\s*\\(\\s*\\?,\\s*0,\\s*\\?\\s*\\).*");
        assertThat(omitted.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                .containsExactly("label", "status");
    }

    @Test
    void migrateUsesExplicitRewriteConfigForUpsertMerge() throws Exception {
        writeDemoProject();
        Files.writeString(tempDir.resolve("src/main/resources/mapper/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.UserMapper">
                    <insert id="updateExtend">
                        INSERT INTO user_extend (user_id, key_name)
                        VALUES (#{userId}, #{keyName})
                        ON DUPLICATE KEY UPDATE key_name = VALUES(key_name)
                    </insert>
                </mapper>
                """);
        Path rewriteConfig = tempDir.resolve("rewrite.yml");
        Files.writeString(rewriteConfig, """
                upsertKeys:
                  tables:
                    user_extend:
                      keyColumns: [user_id]
                  methods:
                """);

        int exitCode = execute(
                "migrate",
                "--project",
                tempDir.toString(),
                "--rewrite-config",
                rewriteConfig.toString()
        );

        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve("src/main/resources/mapper-dm/UserMapper.xml")))
                .contains("MERGE INTO user_extend t")
                .contains("ON (t.user_id = s.user_id)")
                .contains("WHEN MATCHED THEN UPDATE SET t.key_name = s.key_name")
                .doesNotContain("ON DUPLICATE KEY UPDATE");
        assertThat(Files.exists(tempDir.resolve(".dm-adapter/sql-rewrite.yml"))).isFalse();
    }

    @Test
    void generateValidationTestWritesConfigAndMyBatisJdbcTest() throws Exception {
        writeDemoProject();
        Path mapper = tempDir.resolve("src/main/resources/mapper/UserMapper.xml");
        Files.writeString(mapper, "\uFEFF" + Files.readString(mapper));
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString(),
                "--schema",
                "sample-system"
        );

        Path config = tempDir.resolve(".dm-adapter/sql-validation.yml");
        Path test = tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java");
        String generatedTestSource = Files.readString(test);
        assertThat(exitCode).isZero();
        assertThat(Files.readString(config))
                .contains("schema: \"sample-system\"")
                .contains("datasource:")
                .contains("url: ${DM_JDBC_URL}")
                .contains("mapperXmlLocations:")
                .contains("src/main/resources/mapper/**/*.xml")
                .contains("usageFilterEnabled: true")
                .contains("usageClassDirectories:")
                .contains("methods:")
                .contains("includedMethods:")
                .contains("excludedMethods:")
                .contains("com.example.UserMapper.selectUsers")
                .contains("com.example.UserMapper.selectByDate")
                .contains("com.example.UserMapper.updateByLevel")
                .contains("com.example.UserMapper.dayClosingByIds")
                .contains("com.example.UserMapper.getBatchOpenBillChargeItem")
                .contains("com.example.UserMapper.selectApprovalStateByPaymentIds")
                .contains("com.example.UserMapper.deleteByLogical")
                .contains("com.example.UserMapper.listPageWithScopedCollections")
                .contains("com.example.UserMapper.dynamicUpdateBatchCreateTemp");
        assertThat(generatedTestSource)
                .contains("package com.example;")
                .contains("public class DmSqlValidationTest")
                .contains("public static void main(String[] args) throws Exception")
                .contains("private static void fail(String message)")
                .doesNotContain("org.junit")
                .contains("SqlSessionFactory")
                .contains("PooledDataSource")
                .contains("setPoolMaximumActiveConnections(1)")
                .contains("setPoolPingEnabled(true)")
                .contains("setPoolPingQuery(\"SELECT 1\")")
                .contains("dm.sql.validation.connectionAttempts")
                .contains("dm.sql.validation.statementTimeoutSeconds")
                .contains("Integer.getInteger(\"dm.sql.validation.statementTimeoutSeconds\", 120)")
                .contains("setDefaultStatementTimeout(MAPPER_STATEMENT_TIMEOUT_SECONDS)")
                .contains("Mapper statement timeout: ")
                .contains("future.get(MAPPER_STATEMENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)")
                .contains("thread.setDaemon(true)")
                .contains("connection.abort(Runnable::run)")
                .contains("Stopping mapper validation after hard statement timeout")
                .contains("break mapperLoop")
                .contains("Database connection attempt ")
                .contains("sleepBeforeConnectionRetry")
                .contains("from SYS.SYSOBJECTS o")
                .contains("join SYS.SYSCOLUMNS c on c.ID = o.ID")
                .contains("o.SCHID = CURRENT_SCHID()")
                .contains("metadata.readTableColumns(connection, tableNames)")
                .contains("addDuplicateMappedStatementRecords(records, sqlSessionFactory.getConfiguration())")
                .contains("Original mapper XML defines duplicate statement id")
                .contains("public void addMappedStatement(MappedStatement mappedStatement)")
                .contains("duplicateMappedStatementIds.add(mappedStatement.getId())")
                .contains("summary.append(\" <- caused by \")")
                .contains("validationSchemaFailure(sqlSessionFactory, config)")
                .contains("Invalid Dameng schema(s)")
                .contains("No mapper statements were executed")
                .contains("writeReports(adapterDir, records, usageFilterReport, \"PARTIAL\")")
                .contains("checkpointReports(adapterDir, records, usageFilterReport)")
                .contains("StandardCopyOption.ATOMIC_MOVE")
                .contains("runStatus")
                .contains("[dm-sql-validation]")
                .contains("LOG_TIMESTAMP_FORMATTER")
                .contains("logProgress(index, total, record")
                .contains("达梦 SQL 验证报告")
                .contains("失败分类汇总")
                .contains("失败模式汇总")
                .contains("库表对象缺失热点")
                .contains("缺失表/视图")
                .contains("缺失字段")
                .contains("schemaIssueCounts")
                .contains("无效的表名")
                .contains("schemaObjectHotspots")
                .contains("missingTablesOrViews")
                .contains("建议后续处理")
                .contains("重新执行 dm-adapter migrate，然后再次运行本验证测试")
                .doesNotContain("Suggested Next Actions")
                .doesNotContain("Failure Categories")
                .doesNotContain("Failure Patterns")
                .doesNotContain("Schema Object Hotspots")
                .contains("使用情况过滤器")
                .contains("usageFilter")
                .contains("MapperUsageIndex")
                .contains("scanClassFile")
                .contains("MemberRef")
                .contains("No project class references mapper method")
                .contains("parameterSource")
                .contains("parameterSummary")
                .contains("parametersSummary")
                .contains("valueSummary")
                .doesNotContain("UnpooledDataSource")
                .contains("isSensitiveName")
                .contains("configuredPojoType")
                .contains("__class")
                .contains("REWRITE_CONFIG_PATH")
                .contains("validationArgs")
                .contains("configuredValueIncompatibleWithColumn")
                .contains("int placeholderDepth = 0")
                .contains("text.charAt(i + 1) == '{'")
                .contains("if (configuredValueIncompatibleWithColumn(\n"
                        + "                            field.getName(),\n"
                        + "                            configured,\n"
                        + "                            statement")
                .contains("c.LENGTH$ as column_length")
                .contains("defaultColumnLength")
                .contains("primaryDmlTable")
                .contains("isBlank(existing.tableName())")
                .contains("validationIgnores")
                .contains("validationIgnores.missingTables")
                .contains("validationIgnores.missingColumns")
                .contains("validationIgnores.missingSchemas")
                .contains("validationIgnores.notNullColumns")
                .doesNotContain("typeMismatchMethods")
                .contains("writeValidationArgsSuggestions")
                .contains("writeMissingTableIgnoreSuggestions")
                .contains("skipIgnoredMissingTable")
                .contains("skipIgnoredMissingColumn")
                .contains("skipIgnoredMissingSchema")
                .contains("skipIgnoredNotNullColumn")
                .contains("skipValidationTestDataIssue")
                .contains("validation-test-data")
                .contains("唯一性约束")
                .contains("TooManyResultsException")
                .contains("ignored-missing-table")
                .contains("ignored-missing-column")
                .contains("ignored-missing-schema")
                .contains("ignored-not-null-column")
                .contains("isEmptyDynamicSqlFailure")
                .contains("动态 SQL 未生成")
                .contains("existingMissingTableIgnoreEntries")
                .contains("existingMissingColumnIgnoreEntries")
                .contains("#    - ")
                .contains("MethodArgumentConfig")
                .contains("configuredNamedParameters")
                .contains("configuredParameterMap")
                .contains("mergeConfiguredParameterMap")
                .contains("configuredParameterMap(mapperMethod.statement, configuredArgs.params)")
                .contains("configuredArgs.args.size() == 1")
                .contains("Map.class.isAssignableFrom(parameterTypes[0])")
                .contains("configuredArgs.args.get(i)")
                .contains("effectiveParameterName")
                .contains("configuredCollectionElementDefault")
                .contains("mergeConfiguredCollectionElementMap")
                .contains("coerceConfiguredValueToDefaultType")
                .contains("isGeneratedPlaceholderValue")
                .contains("metadata.addDynamicIdentifierName(expression)")
                .contains("String defaultText = String.valueOf(existingDefault).trim()")
                .contains("java.sql.Timestamp.valueOf(\"2024-01-01 00:00:00\")")
                .contains("convertConfiguredValue")
                .contains("suggestedArgumentConfig")
                .contains("Object value = parameters.args[0];\n"
                        + "            if (value == null) {\n"
                        + "                return null;\n"
                        + "            }")
                .contains("Updated validation args in")
                .contains("参数")
                .contains("\\\"parameterSummary\\\"")
                .contains("\"unused\"")
                .contains("usageFilterEnabled")
                .contains("includedMethods")
                .contains("TEST_DATA_OR_SCHEMA")
                .contains("METHOD_ARGS_OR_BINDING")
                .contains("无法解析的成员访问表达式")
                .contains("summary")
                .contains("failurePattern")
                .contains("failurePatterns")
                .contains("INSERT_FOREACH_MISSING_VALUES")
                .contains("containsAnyPattern")
                .contains("resolveParameterVariants")
                .contains("setBranchParameterVariants")
                .contains("SetBranchParameterVariant")
                .contains("BranchCollector")
                .contains("dynamicIdentifierMetadata")
                .contains("DEFAULT_COLLECTION_PARAMETER_NAMES")
                .contains("\"primarykeylist\"")
                .contains("\"removeitemids\"")
                .contains("\"orders\"")
                .contains("\"ordernos\"")
                .contains("\"monthlist\"")
                .contains("metadata.addCollectionParameterName(collection, nonEmptyCollection)")
                .contains("metadata.addNonEmptyCollectionParameterName(collection)")
                .contains("shouldUseNonEmptyForeachCollection")
                .contains("followsInOperator")
                .contains("collectionParameterNames")
                .contains("nonEmptyCollectionParameter")
                .contains("defaultCollectionParameter")
                .contains("defaultMapCollectionParameter")
                .contains("defaultMapParameterValue")
                .contains("valueAtPath")
                .contains("collectionParameter")
                .contains("mapCollectionParameter")
                .contains("addMapCollectionParameterName")
                .contains("defaultNestedForeachCollectionValue")
                .contains("NestedCollection")
                .contains("loadColumnMetadata")
                .contains("DbColumnMetadata")
                .contains("import java.sql.SQLException;")
                .contains("referencedTableNames(mapperMethods)")
                .contains("Loading database column metadata for ")
                .contains("METADATA_QUERY_TIMEOUT_SECONDS")
                .contains("catalogNames.add(tableName.toUpperCase(Locale.ROOT))")
                .contains("o.NAME in (")
                .doesNotContain("upper(table_name) = upper(?)")
                .doesNotContain("getColumns(null, schemaPattern, \"%\", \"%\")")
                .contains("inOperatorColumnReference")
                .contains("collectionColumnType")
                .contains("collectionElementColumnType")
                .contains("addCollectionDefaultColumnReference")
                .contains("defaultCollectionElementForColumnType")
                .contains("defaultSqlFragmentForColumnType")
                .contains("defaultSqlLiteralString")
                .contains("putDefaultParameterValue")
                .contains("isNumericSqlFragmentName")
                .contains("addValueColumnReferences")
                .contains("addDmlColumnReferences")
                .contains("addInsertColumnReferences")
                .contains("addStructuredInsertColumnReferences")
                .contains("addStructuredInsertPlaceholderColumnReferences")
                .contains("structuredInsertColumns")
                .contains("structuredInsertPlaceholderExpressions")
                .contains("structuredInsertForeachValues")
                .contains("structuredInsertValueExpressions")
                .contains("placeholderExpressions")
                .contains("hasAncestor")
                .contains("InsertForeachValues")
                .contains("collectionElementColumnReferences")
                .contains("onlyCollectionElementColumnReferences")
                .contains("onlyCollectionElementColumnReferenceEntry")
                .contains("addUpdateColumnReferences")
                .contains("metadata.addDefaultColumnReference")
                .contains("metadata.addValueExpressionName")
                .contains("defaultColumnType")
                .contains("defaultTypedColumnValue")
                .contains("defaultValueForColumnType")
                .contains("isDateTimeColumnType")
                .contains("defaultStringDateTimeForColumnType")
                .contains("mapParameterValue")
                .contains("defaultValueForDirectParameter")
                .contains("isDeletionFlagName")
                .contains("isNumericParameterName")
                .contains("isIdLikeParameterName")
                .contains("isDateLikeParameterName")
                .contains("if (isDateLikeParameterName(normalized))")
                .contains("return \"2024-01-01 00:00:00\";")
                .contains("isNumericTextParameterName")
                .contains("isCompactEnumStringName")
                .contains("normalizedName.endsWith(\"method\")")
                .contains("normalizedName.startsWith(\"has\")")
                .contains("normalizedName.startsWith(\"sync\")")
                .contains("normalizedName.endsWith(\"period\")")
                .contains("normalizedName.endsWith(\"frequency\")")
                .contains("normalizedName.endsWith(\"source\")")
                .contains("normalizedName.endsWith(\"entity\")")
                .contains("normalizedName.endsWith(\"level\")")
                .contains("\"shelves\".equals(normalizedName)")
                .contains("\"servicework\".equals(normalizedName)")
                .contains("normalizedName.contains(\"collectionorsettlement\")")
                .contains("normalizedName.contains(\"rewardorpunish\")")
                .contains("isOptionalSearchParameterName")
                .contains("isDynamicMapParameterName")
                .contains("isOptionalDynamicTableName")
                .contains("hasDefaultParameterMap")
                .contains("generatedKeyProperties")
                .contains("generatedKeyProperty")
                .contains("parameterReferences")
                .contains("syntheticParameterName")
                .contains("DynamicIdentifierMetadata")
                .contains("collectionElementDefault")
                .contains("dynamicIdentifierParameter")
                .contains("defaultValueForJdbcType")
                .contains("configuredValueWithStatementDefaults")
                .contains("inferredConfiguredPlaceholderDefault")
                .contains("isGeneratedNullPlaceholderValue")
                .contains("existing == null && isGeneratedNullPlaceholderValue(configuredValue)")
                .contains("!isNumericSqlFragmentName(normalized)")
                .contains("contextualDefaultValue")
                .contains("adaptContextualDefaultValue")
                .contains("dateTimeContextualValue")
                .contains("defaultValue instanceof String && !(configuredValue instanceof String)")
                .contains("\"null\".equalsIgnoreCase(text)")
                .contains("\"syncpwd\".equals(normalizedName)")
                .contains("isDateTimeDefaultValue")
                .contains("Date.class.isAssignableFrom(targetType)")
                .contains("defaultNameBasedTypedValue")
                .contains("jdbcType(valueMatcher.group(2))")
                .contains("metadata.addDefaultValue(condition.parameterName, condition.defaultValue)")
                .contains("addSetAssignmentDefaults")
                .contains("looksLikeSetAssignment")
                .contains("defaultValueForSetParameter")
                .contains("numericNotEquals")
                .contains("statement.defaultValues()")
                .contains("defaultDynamicIdentifier")
                .contains("defaultDynamicSqlFragmentValue")
                .contains("defaultDynamicSqlParameterValue")
                .contains("normalizedName.endsWith(\"balance\")")
                .contains("isSqlSegmentParameterName")
                .contains("shouldUseNullDefault")
                .contains("\"extField\"")
                .contains("statement.dynamicIdentifierNames()")
                .contains("parameterExpressionName")
                .contains("collectionSqlFragmentDefault")
                .contains("addCollectionSqlFragmentDefault")
                .contains("valueExpressionName")
                .contains("collectionExpressionName")
                .contains("canonicalCollectionName")
                .contains("isEntrySetCollection")
                .contains("scalarConfiguredCollectionItem")
                .contains("scalarCollectionParameter")
                .contains("normalized.contains(\"mapupdate\")")
                .contains("mapperMethod.statement.mapCollectionParameter(parameterName)")
                .contains("value instanceof Map<?, ?>")
                .contains("configuredDateValue")
                .contains("configuredInstant")
                .contains("topLevelColon")
                .contains("sameNamedNestedCollectionValue")
                .contains("statementRequiredCollectionValue(entryPath, statement)")
                .contains("\"mainsearch\".equals(normalized)")
                .contains("statusDisplay")
                .contains("categoryDisplay")
                .contains("failurePatternDisplay")
                .contains("defaultSchemaIdentifier(valueName)")
                .contains("validationSchemas")
                .contains("invokeMapperMethodWithSchema")
                .contains("isPrimitiveNullReturnFailure")
                .contains("SQL 已执行，但 mapper 基本类型返回值收到 null")
                .contains("isSchemaObjectFailureRecord")
                .contains("schemaAttemptSummary")
                .contains("schemaLabel")
                .contains("SchemaAttempt")
                .contains("config.schemas()")
                .contains("splitAsStream(schema)")
                .contains("All configured schemas failed")
                .contains("isRawSqlInjectionName")
                .contains("recordKey(mapperMethod.key())")
                .contains("javaMapperSignatureIssue")
                .contains("simpleMapperParameterType")
                .contains("hasUsableActualParameterName")
                .contains("parameter.isNamePresent()")
                .contains("paramAnnotationName")
                .contains("JAVA_MAPPER_PARAM_ANNOTATION")
                .contains("Skipped business Java mapper signature issue")
                .contains("shouldPutEffectiveParameterName")
                .contains("Java mapper method has multiple simple parameters without @Param")
                .contains("Java mapper signature has duplicate @Param")
                .contains("Java mapper method has a single simple parameter named")
                .contains("Java mapper method has a single simple parameter without @Param")
                .contains("parameterName")
                .contains("defaultString")
                .contains("private static void writeString(Path path, String content, Charset charset)")
                .contains("private static <T> Set<T> copySet(Collection<? extends T> values)")
                .contains("unescapeYamlDoubleQuoted")
                .contains("current == 34 || current == 92")
                .contains("trimmed.charAt(0) == 34")
                .contains("isDoubleQuotedSqlIdentifier")
                .contains("isSimpleQualifiedIdentifier")
                .contains("normalized.endsWith(\"schema\")")
                .contains("return quotedIdentifier(stripped)")
                .contains("Object rawConfigured = normalizedParams.get(field.getName())")
                .contains("Cannot assign null to primitive field")
                .contains("DYNAMIC_IDENTIFIER_PARAMETER")
                .contains("DYNAMIC_SQL_FRAGMENT_PARAMETER")
                .contains("skipMissingDynamicSqlFragment(record)")
                .contains("skipGeneratedDynamicSqlOrArgs(record)")
                .contains("Dynamic SQL fragment parameter is missing or still uses a generated placeholder")
                .contains("Dynamic SQL still contains generated placeholder identifiers/fragments")
                .contains("generated-dynamic-sql-or-args")
                .contains("if (hasDynamicSqlFragmentParameterIssue(message))")
                .contains("hasGeneratedDynamicSqlOrArgumentIssue")
                .contains("(?im)^### SQL:\\\\s*(?:ID|test)\\\\s*$")
                .contains("(?i)### SQL:\\\\s*(?:ID|test)(?:\\\\s*###|\\\\s*$)")
                .contains("(?:from|join|into|update|table)\\\\s+'(?:ID|test|\\\\d{4}-\\\\d{2}-\\\\d{2})'")
                .contains("Tuple3{f0=null")
                .contains("Tuple4{f0=null")
                .doesNotContain("if (isAutoParameter(record) && hasDynamicSqlFragmentParameterIssue(message))")
                .contains("RAW_SQL_PARAMETER")
                .contains("MYSQL_UPDATE_JOIN")
                .contains("MYSQL_UPDATE_JOIN_MULTI_TARGET")
                .contains("INSERT_IGNORE")
                .contains("MYSQL_GROUP_CONCAT")
                .contains("MYSQL_DATE_SUB_INTERVAL")
                .contains("MYSQL_DATE_ADD_INTERVAL")
                .contains("MYSQL_MAKEDATE")
                .contains("MYSQL_SUBDATE")
                .contains("\\\\+\\\\s*interval")
                .contains("MYSQL_PERIOD_DIFF_YEARMONTH")
                .contains("MYSQL_COUNT_CONDITION_OR_NULL")
                .contains("MYSQL_COUNT_DISTINCT_IF")
                .contains("MYSQL_BARE_INTERVAL")
                .contains("MYSQL_NOT_ISNULL")
                .contains("MYSQL_BOOLEAN_OPERATOR")
                .contains("MYSQL_CONVERT_UNSIGNED")
                .contains("MYSQL_CONVERT_DECIMAL")
                .contains("MYSQL_CONVERT_GBK_ORDER")
                .contains("MYSQL_UPDATE_ORDER_LIMIT")
                .contains("MYSQL_SELECT_MODIFIER")
                .contains("MYSQL_INSERT_VALUE_KEYWORD")
                .contains("DAMENG_RESERVED_IDENTIFIER")
                .contains("where\\\\s+where")
                .contains("from\\\\s+where")
                .contains("ID\\\\s+select")
                .contains("MYSQL_INDEX_HINT")
                .contains("MYSQL_USER_VARIABLE")
                .contains("hasMysqlUserVariableAssignment(message)")
                .contains("if (hasMysqlUserVariableAssignment(message))")
                .contains("isMysqlMetadataSql")
                .contains("(?i)### SQL:[\\\\s\\\\S]*?\\\\bdescribe\\\\b")
                .contains("MYSQL_COLLATE_CLAUSE")
                .contains("hasMysqlCollateClause")
                .contains("MYSQL_JSON_TABLE_JOIN_WITHOUT_ON")
                .contains("hasJsonTableJoinWithoutCondition")
                .contains("MYSQL_IMPLICIT_CROSS_JOIN")
                .contains("hasMysqlImplicitCrossJoin")
                .contains("MYSQL_TEMPORARY_TABLE_AS_SELECT")
                .contains("DM_CTAS_BIND_PARAMETER")
                .contains("hasDamengCtasBindParameter")
                .contains("\\\\bas\\\\s+select\\\\b[\\\\s\\\\S]*?\\\\?")
                .contains("CREATE TABLE AS SELECT 中使用 JDBC 绑定参数")
                .contains("DAMENG_KEYWORD_TABLE_ALIAS")
                .contains("hasGeneratedDynamicIdentifierPlaceholder")
                .contains("hasMissingDynamicIdentifierIssue")
                .contains("\\\\b(?:from|join|update|into|table)\\\\s+(?:t|b|ID)\\\\b")
                .contains("if (hasMissingDynamicIdentifierIssue(message))")
                .contains("hasTestDataOrConstraintIssue")
                .contains("if (hasTestDataOrConstraintIssue(message))")
                .contains("hasValidationTestDataIssue")
                .contains("hasBrokenDynamicSqlShape")
                .contains("isSchemaObjectFailure")
                .contains("Type handler was null")
                .contains("\\\\bcast\\\\s*\\\\(\\\\s*[\\\\[{]")
                .contains("__frch_[A-Za-z][A-Za-z0-9_]*_\\\\d+")
                .contains("matcher.start(\"join\")")
                .contains("MYSQL_JSON_SQL")
                .contains("GENERATED_SEARCH_PARAMETER")
                .contains("ORIGINAL_XML_SYNTAX_DEFECT")
                .contains("hasMysqlSubdate")
                .contains("hasUnresolvedFunctionObject")
                .contains("hasGeneratedSearchParameterIssue")
                .contains("hasOriginalXmlSyntaxDefect")
                .contains("hasUnbalancedSqlParentheses")
                .contains("containsTrailingCommaOutsideQuotes")
                .contains("parenthesisBalance")
                .contains("sqlFromMessage")
                .contains("\\\\bfrom\\\\s+(?:where|$)")
                .contains("\\\\bupdate\\\\b[\\\\s\\\\S]*?\\\\bset\\\\b[\\\\s\\\\S]*?(?:,\\\\s*)?\\\\?(?:\\\\s*,|\\\\s+where\\\\b)")
                .contains("\\\\s+(?:in\\\\s*\\\\(|=|<>|!=|>=|<=|>|<|like\\\\b|is\\\\b)")
                .contains("hasForeachItemBindingIssue")
                .contains("TEST_SCHEMA_FUNCTION")
                .contains("测试库缺少函数/自定义函数")
                .contains("先对齐达梦测试 schema 中缺失的表、视图、字段、函数")
                .contains("schemaIssueCounts(")
                .contains("\"无效的列名\"")
                .contains("\"Invalid column name\"")
                .contains("\\\\blike\\\\s+\\\\?\\\\s*'")
                .contains("\\\\(\\\\s*(?:is\\\\s+(?:not\\\\s+)?null")
                .contains("and[A-Za-z_][A-Za-z0-9_$]*")
                .contains("BROKEN_DYNAMIC_SQL_OR_ARGS")
                .contains("TEST_DATA_TYPE_MISMATCH")
                .contains("lower.contains(\"invalid comparison:\")")
                .contains("NumberFormatException")
                .contains("TEST_DATA_FOREIGN_KEY_CONSTRAINT")
                .contains("RETURN_TYPE_MISMATCH")
                .contains("MAPPER_PROPERTY_NAME")
                .contains("FOREACH_ITEM_BINDING")
                .contains("KEY_PROPERTY_PARAMETER_OBJECT_MISMATCH")
                .contains("No setter found for the keyProperty")
                .contains("INSERT_VALUES_ASSIGNMENT")
                .contains("列表不匹配")
                .contains("重复的列名")
                .contains("SET IDENTITY_INSERT")
                .contains("optionalSecret(resolvePlaceholders(config.datasource.password), \"datasource.password\")")
                .contains("references an unresolved placeholder")
                .contains("isMybatisPlusPageType")
                .contains("defaultMybatisPlusPage")
                .contains("isMybatisPlusWrapperType")
                .contains("defaultMybatisPlusWrapper")
                .contains("defaultProxyReturnValue")
                .contains("set schema")
                .contains("quotedIdentifier(schema)")
                .contains("actualParameterTypeInferenceCandidates(")
                .contains("ActualParameterTypeIndex.build(projectRoot, inferenceCandidates)")
                .contains("usageFilter.unused(mapperMethod, config)")
                .contains("config.methodArguments(mapperMethod.key()) != null")
                .contains("actualParameterTypeIndex.actualType(")
                .contains("JAVA_VARIABLE_DECLARATION_PATTERN")
                .contains("MAPPER_CALL_PATTERN")
                .contains("sourceVariableDeclarations(source)")
                .contains("declarationTypeBefore(")
                .contains("javaSourceRoots(projectRoot, deadlineNanos, scanState)")
                .contains("FileVisitResult.SKIP_SUBTREE")
                .contains("sourceFiles=")
                .contains("elapsedMs=")
                .doesNotContain("mapperVariablesBySimpleName(")
                .doesNotContain("variableTypeBefore(")
                .doesNotContain("/src/test/java/")
                .contains("auto:actual-type")
                .contains("\"now\".equals(normalizedName)")
                .contains("normalizedName.endsWith(\"datestr\")")
                .doesNotContain("@SpringBootTest")
                .doesNotContain("@ActiveProfiles")
                .doesNotContain("PlatformTransactionManager")
                .doesNotContain("RabbitTemplate");
        assertThat(generatedTestSource.indexOf("if (lower.contains(\"on duplicate key update\"))"))
                .isLessThan(generatedTestSource.indexOf("if (hasOriginalXmlSyntaxDefect(message))"));
        assertThat(generatedTestSource)
                .doesNotContain("return switch")
                .doesNotContain("try (var ")
                .doesNotContain("Path.of(")
                .doesNotContain("private record ")
                .doesNotContain("List.of(")
                .doesNotContain("Set.of(")
                .doesNotContain("Map.of(")
                .doesNotContain("List.copyOf(")
                .doesNotContain("Set.copyOf(")
                .doesNotContain("Map.copyOf(")
                .doesNotContain("Files.writeString(")
                .doesNotContain(".isBlank()")
                .doesNotContain(".stripLeading()")
                .doesNotContain(".canAccess(")
                .doesNotContain(" instanceof String name")
                .doesNotContain(" instanceof Map map")
                .doesNotContain(" instanceof Collection<?> collection")
                .doesNotContain(" instanceof ParameterizedType parameterizedType")
                .doesNotContain(" instanceof Class<?> clazz")
                .doesNotContain(" instanceof Element element")
                .doesNotContain(" instanceof Element child")
                .doesNotContain("singleValue(collectionElementDefaults)")
                .doesNotContain("singleValue(collectionScalarDefaults)")
                .doesNotContain("singleValue(collectionSqlFragmentDefaults)")
                .doesNotContain("singleValue(collectionColumnReferences)")
                .doesNotContain("singleValue(collectionElementColumnReferences)")
                .doesNotContainPattern("case\\s+[^:\\n]+->")
                .doesNotContainPattern("case\\s+[^:\\n]+,\\s+[^:\\n]+:");
        assertGeneratedTestCompilesForJava8(test);
    }

    @Test
    void generatedValidationTestBuildsTopLevelMapParametersFromStatementDefaults() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString()
        );

        String generatedTestSource = Files.readString(tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java"));
        assertThat(exitCode).isZero();
        assertThat(generatedTestSource)
                .contains("depth == 0 && statement != null && statement.hasDefaultParameterMap()")
                .contains("? defaultParameterMap(statement)")
                .contains("putDefaultParameterValue(value, valueName, collectionValue)")
                .contains("isDateTimeDefaultValue(configuredDefault)")
                .contains("defaultStringDateTimeForConfiguredDefault(configuredDefault)")
                .contains("private String defaultStringDateTimeForConfiguredDefault(Object value)")
                .contains("Map<String, Object> defaultValue = nestedProperty")
                .contains("? defaultMapCollectionValue(valueName, statement)")
                .contains(": defaultMapParameterValue(valueName, statement)");
    }

    @Test
    void generatedValidationTestKeepsNestedSetAssignmentDefaults() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString()
        );

        String generatedTestSource = Files.readString(tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java"));
        assertThat(exitCode).isZero();
        assertThat(generatedTestSource)
                .contains("metadata.addDefaultValue(expression, defaultValue);")
                .contains("metadata.addDefaultValue(valueMatcher.group(1), defaultValue);")
                .contains("metadata.addSetDefaultValue(propertyName);")
                .contains("metadata.addSetDefaultValue(valueMatcher.group(1));")
                .contains("|| isSetTrimElement(element)")
                .contains("private boolean isSetTrimElement(Element element)")
                .contains("Pattern.compile(\"(?is)(?:^|\\\\s)set\\\\s*$\")")
                .contains("private boolean shouldPreserveConfiguredNullDefault(")
                .contains("!statement.setDefaultValue(valueName) && !statement.hasSetDefaultUnder(valueName)")
                .contains("&& !statementRequiredDefaultValue(valueName, statement)")
                .contains("private boolean statementRequiredDefaultValue(String valueName, MapperStatement statement)")
                .contains("configuredValue == null && shouldPreserveConfiguredNullDefault(entryPath, existing, statement)")
                .contains("return dynamicIdentifierMetadata.hasSetDefaultUnder(valueName)");
    }

    @Test
    void generatedValidationTestNormalizesConfiguredValidationPlaceholders() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString()
        );

        String generatedTestSource = Files.readString(tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java"));
        assertThat(exitCode).isZero();
        assertThat(generatedTestSource)
                .contains("return normalizeValidationParameterMap(value);")
                .contains("normalizeSqlIsComparisonValue(value);")
                .contains("normalizeMutuallyExclusiveFlagValues(value);")
                .contains("\"IS\".equalsIgnoreCase(String.valueOf(value.get(comparisonKey)).trim())")
                .contains("value.put(fieldValueKey, \"NULL\");")
                .contains("normalized.startsWith(\"sum\")")
                .contains("value.put(beforeCurrentFlagKey, null);")
                .contains("isRegexpSqlFragmentName(normalizeName(valueName))")
                .contains("defaultTemporalString")
                .contains("defaultSqlFragmentForName")
                .contains("isMonthLikeParameterName")
                .contains("isYearLikeParameterName")
                .contains("isGeneratedTemporalPlaceholderText(text)")
                .contains("private boolean isGeneratedTemporalPlaceholderText(String value)")
                .contains("private boolean shouldReplaceGeneratedTemporalPlaceholder(String normalizedName)")
                .contains("&& !\"firstdayofyear\".equals(normalizedName)")
                .contains("normalizedName.contains(\"thisday\")")
                .contains("hasTemporalRangeQualifier")
                .contains("shouldPreferConfiguredSqlFragmentDefault")
                .contains("if (isBlank(columnType)")
                .contains("&& shouldPreferConfiguredSqlFragmentDefault(valueName)")
                .contains("isDayOfMonthParameterName")
                .contains("DateTimeFormatter.ofPattern(\"yyyy-MM-dd HH:mm:ss\")")
                .contains("\"yyyy-MM-dd HH:mm:ss.S\"")
                .contains("\"yyyy-MM-dd HH:mm:ss.SSS\"")
                .contains("private boolean isConfiguredDateTimeLiteral(String value)")
                .contains("if (isConfiguredDateTimeLiteral(text))")
                .contains("int fieldLimit = 32;")
                .contains("shouldKeepConfiguredCollectionValue")
                .contains("Object collection = configuredCollectionValue(")
                .contains("private Object configuredCollectionValue(")
                .contains("new LinkedHashMap<>(defaultElement)")
                .contains("\"ID\".equalsIgnoreCase(text)")
                .contains("private Set<String> optionalDynamicSqlFragmentNames(String test)")
                .contains("optionalDynamicExpressions.contains(normalizeName(expression))")
                .contains("metadata.addDefaultValue(expression, null);")
                .contains("statement.hasDefaultValue(valueName)")
                .contains("&& \"ID\".equalsIgnoreCase(stripSqlLiteralQuotes(text))")
                .contains("return quoteSqlLiteral(\"1\");")
                .contains("ValidationRecord connectionFailure = databaseConnectionFailure(sqlSessionFactory);")
                .contains("private ValidationRecord databaseConnectionFailure(SqlSessionFactory sqlSessionFactory)")
                .contains("Checking database connection...")
                .contains("Failed to open Dameng validation connection after ")
                .contains("isDatabaseConnectionFailure(message)")
                .contains("return \"DATABASE_CONNECTION\";")
                .contains("return \"数据库连接失败\";")
                .contains("private ValidationRecord skippedRegexpPlaceholderRecord(")
                .contains("isRegexpMemoryLimitFailure(summary)")
                .contains("hasGeneratedRegexpPlaceholderParameter(mapperMethod, parameters)")
                .contains("\"regexp-placeholder\"")
                .contains("private boolean hasMysqlTimeDiff(String message)")
                .contains("return \"MYSQL_TIMEDIFF\";")
                .contains("record = skipMissingDynamicIdentifier(record);")
                .contains("ValidationRecord unsupportedReturnType = skipUnsupportedReturnType(mapperMethod);")
                .contains("record = skipExistingDdlObject(record);")
                .contains("private ValidationRecord skipMissingDynamicIdentifier(ValidationRecord record)")
                .contains("private ValidationRecord skipUnsupportedReturnType(MapperMethod mapperMethod)")
                .contains("\"unsupported-return-type\"")
                .contains("private ValidationRecord skipExistingDdlObject(ValidationRecord record)")
                .contains("\"existing-ddl-object\"")
                .contains("\"dynamic-identifier-parameter\"")
                .contains("configure a real identifier in sql-rewrite.yml validationArgs")
                .contains("private boolean hasRegexpOperatorIssue(String message)")
                .contains("lower.contains(\"regexp_like\")")
                .contains("lower.contains(\"正则表达式\")");
        assertThat(generatedTestSource)
                .doesNotContain("return isDateLikeParameterName(normalized) && configuredInstant(text) != null;");
        assertThat(generatedTestSource)
                .contains("Map<String, Object> normalizedParams = normalizeValidationParameterMap(new LinkedHashMap<>(params));")
                .contains("!normalizedParams.containsKey(field.getName())")
                .contains("Object rawConfigured = normalizedParams.get(field.getName())")
                .contains("mapperMethod.parameterType != null")
                .contains("&& Map.class.isAssignableFrom(mapperMethod.parameterType)")
                .contains("configuredParameterMap(")
                .contains("(Map<String, Object>) configuredArgs.args.get(0)")
                .contains("configuredValue instanceof Map<?, ?>")
                .contains("configuredMapOverridesGeneratedCollection(existing, configuredValue, statement, entryPath)")
                .contains("return !statementExactCollectionValue(valueName, statement)")
                .contains("|| statementObjectPathParameter(valueName, statement)")
                .contains("return existing == null")
                .contains("private boolean statementObjectPathParameter(String valueName, MapperStatement statement)")
                .contains("private boolean hasDefaultUnder(String valueName)")
                .contains("parameterPathReferences(element)")
                .contains("private Set<String> parameterPathReferences(Element statement)")
                .contains("private boolean hasParameterPathUnder(String valueName)")
                .contains("private boolean exactCollectionParameter(String valueName)");
    }

    @Test
    void generateValidationTestPreservesExistingRuntimeSelectionConfiguration() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");
        writeFile(".dm-adapter/sql-validation.yml", """
                schema: "preserved-schema"
                mapperXmlLocations:
                  - "custom/mapper-dm/SelectedMapper.xml"
                typeAliasesPackages:
                  - com.example.domain
                typeHandlersPackages:
                  - com.example.mybatis
                usageFilterEnabled: false
                usageClassDirectories:
                  - "custom-module/target/classes"
                methods:
                  com.example.UserMapper.selectUsers:
                    args:
                      - 42
                includedMethods:
                  - com.example.UserMapper.selectUsers
                excludedMethods:
                  - com.example.UserMapper.deleteAll
                  - "com.example.LegacyMapper.*"
                """);

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString()
        );

        String config = Files.readString(tempDir.resolve(".dm-adapter/sql-validation.yml"));
        assertThat(exitCode).isZero();
        assertThat(config)
                .contains("schema: \"preserved-schema\"")
                .contains("  - \"custom/mapper-dm/SelectedMapper.xml\"")
                .contains("""
                        typeAliasesPackages:
                          - "com.example.domain"
                        typeHandlersPackages:
                          - "com.example.mybatis"
                        """)
                .contains("""
                        usageFilterEnabled: false
                        usageClassDirectories:
                          - "custom-module/target/classes"
                        """)
                .contains("""
                        methods:
                          com.example.UserMapper.selectUsers:
                            args:
                              - 42
                        """)
                .contains("""
                        includedMethods:
                          - "com.example.UserMapper.selectUsers"
                        """)
                .contains("""
                        excludedMethods:
                          - "com.example.UserMapper.deleteAll"
                          - "com.example.LegacyMapper.*"
                        """)
                .doesNotContain("  # - com.example.UserMapper.deleteAll");
    }

    @Test
    void generatedValidationTestKeepsScalarForeachCollectionsFromReusingObjectElementDefaults() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString()
        );

        String generatedTestSource = Files.readString(tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java"));
        assertThat(exitCode).isZero();
        assertThat(generatedTestSource)
                .contains("metadata.addCollectionScalarDefault(")
                .contains("defaultValueForDirectParameter(collection, jdbcType)")
                .contains("statement.scalarCollectionParameter(collectionName)")
                .contains("!statement.hasCollectionElementDefault(collectionName)")
                .contains("!statement.hasCollectionElementColumnReferences(collectionName)")
                .contains("return dynamicIdentifierMetadata.hasCollectionElementDefault(valueName)")
                .contains("return dynamicIdentifierMetadata.hasCollectionElementColumnReferences(valueName)")
                .contains("if (scalarCollectionParameter(valueName))")
                .contains("if (references == null && scalarCollectionParameter(collectionName))")
                .contains("return scalarConfiguredCollectionDefault(collectionName, statement)")
                .contains("statement.collectionScalarDefault(collectionName)")
                .contains("configuredValue instanceof Number && isCharacterColumnType(columnType)")
                .contains("return String.valueOf(configuredValue);")
                .contains("boolean scalarCharacterCollection = scalarCollectionUsesCharacterColumn(")
                .contains("if (scalarCharacterCollection) {")
                .contains("converted.add(normalizedItem);")
                .contains("private boolean scalarCollectionUsesCharacterColumn(")
                .contains("private String resolvedScalarCollectionName(")
                .contains("String requiredCollectionName = requiredCollectionValueName(collectionName, statement);")
                .contains("String resolvedCollectionName = resolvedScalarCollectionName(collectionName, statement);")
                .contains("String columnType = statement.collectionColumnType(resolvedCollectionName, dbColumnMetadata);")
                .contains("stripConfiguredScalarCollectionLiteral(")
                .contains("configuredValue = strippedConfigured;")
                .contains("dynamicPlaceholderInsideSqlLiteral(text, startIndex, endIndex)")
                .contains("metadata.addCollectionScalarDefault(")
                .contains("stripSqlLiteralQuotes(String.valueOf(defaultValue))")
                .contains("Object scalarDefault = statement.collectionScalarDefault(collectionName);")
                .contains("if (scalarDefault == null && isBlank(columnType))")
                .contains("return stripped;")
                .contains("mergeConfiguredParameterMap(value, configuredParams, statement, \"\")")
                .contains("scalarConfiguredCollectionValue(entryPath, configuredValue, statement)")
                .contains("mapConfiguredCollectionValue(existing, configuredValue, statement, entryPath)")
                .contains("return new ArrayList<>(listOf(merged));")
                .contains("scalarCollectionElementType(nestedClass)")
                .contains("configuredScalarCollectionElement(")
                .contains("for (Object candidate : item.values())")
                .contains("normalizeConfiguredDynamicIdentifierValue(")
                .contains("String.class.equals(targetType) && rawValue instanceof String")
                .contains("statement == null ? null : statement.defaultValue(valueName)")
                .contains("field.getGenericType(),\n                            statement,\n                            field.getName()")
                .contains("configuredItem,\n                            statement,\n                            collectionValueName")
                .contains("nestedCollection.directElement")
                .contains("defaultDirectNestedForeachCollectionValue(")
                .contains("addDirectNestedForeachBranchDefaults(element, item, elementDefault)")
                .contains("private void addDirectNestedForeachBranchDefaults(")
                .contains("directNestedForeachCollectionPath(")
                .contains("isCollectionOfCollections(existing)")
                .contains("firstCollectionElement(")
                .contains("firstMapElementDefault(")
                .contains("defaultElement = firstMapElementDefault(statement.collectionScalarDefault(collectionValueName))")
                .contains("converted.add(normalizeConfiguredCollectionScalarValue(\n"
                        + "                            collectionValueName,\n"
                        + "                            scalarItem,\n"
                        + "                            statement")
                .contains("Map<String, Object> nestedDefault = firstMapElementDefault(values)")
                .contains("Map<String, Object> scalarDefault = firstMapElementDefault(")
                .contains("statement.collectionScalarDefault(collectionName)")
                .contains("configuredItem = mergeConfiguredCollectionElementMap(")
                .contains("Object nestedCollection = nestedConfiguredCollectionValue(")
                .contains("normalizeConfiguredCollectionScalarValue(")
                .contains("shouldReplaceGeneratedCollectionPlaceholder(")
                .contains("isDateTimeCollectionParameterName(")
                .contains("existingDefault,")
                .contains("configured,")
                .contains("field.getName()")
                .contains("private Object nestedConfiguredCollectionValue(")
                .contains("MapperStatement statement,\n            String pathPrefix")
                .contains("Collection.class.isAssignableFrom(nestedClass)")
                .contains("rawCollectionElementType(genericType)")
                .contains("configuredCollectionObjectItem(collectionName, item, statement)")
                .contains("knownCollectionObjectPropertyCount(item) >= 2")
                .contains("private int knownCollectionObjectPropertyCount(Map<?, ?> item)")
                .contains("isKnownCollectionObjectProperty(")
                .contains("if (scalarItem == MethodArgumentConfig.MISSING) {")
                .contains("return MethodArgumentConfig.MISSING;")
                .contains("return new ArrayList<>(listOf(normalizeConfiguredCollectionScalarValue(")
                .contains("value = scalarDefault;")
                .contains("isGeneratedDynamicIdentifierPlaceholder(")
                .contains("isLikelyDynamicIdentifierName(normalized)")
                .contains("configuredArgs.valueFor(parameterName, effectiveParameterName, i)")
                .contains("private Object valueFor(String parameterName, String effectiveParameterName, int index)")
                .contains("Object value = valueForName(effectiveParameterName)")
                .contains("String resolvedCollectionName = statement.scalarCollectionName(collectionName)")
                .contains("Object sqlFragmentDefault = statement.collectionSqlFragmentDefault(collectionName)")
                .contains("Character.isDigit(normalized.charAt(i))")
                .contains("collectionLike ? collectionParameterIndex : -1")
                .contains("collectionExpressionName(collectionIndex, fallbackName)")
                .contains("return new ArrayList<>(namedCollectionParameterNames).get(index);")
                .contains("scalarNames.addAll(collectionSqlFragmentDefaults.keySet())")
                .contains("shouldUsePojoCollectionElement(nestedClass)")
                .contains("rawValue instanceof Map<?, ?> && shouldUsePojoCollectionElement(targetType)")
                .contains("Object existingDefault = field.get(instance);")
                .contains("Object valueToConvert = coerced != configured")
                .contains("serializablePojo(value, depth)")
                .contains("return \"2024-01-01 00:00:00\";")
                .contains("normalized.contains(\"comparision\")")
                .contains("\"list\",")
                .contains("\"collection\",")
                .contains("\"array\",")
                .contains("private ValueResult configuredNullDefaultValue(")
                .contains("statementRequiredCollectionValue(valueName, statement)")
                .contains("String collectionValueName = requiredCollectionValueName(valueName, statement)")
                .contains("return defaultValue(collectionValueName, targetType, genericType, 0, statement);")
                .contains("if (rawValue == null) {")
                .contains("return defaultCollectionParameter(collectionValueName, statement);")
                .contains("boolean nestedProperty")
                .contains("field.getName(),")
                .contains("private Map<String, Object> defaultMapCollectionValue(")
                .contains("depth > 0 && statement != null && statement.mapCollectionParameter(valueName)")
                .contains("Object collectionScalarDefault = statement == null ? null : statement.collectionScalarDefault(valueName)")
                .contains("collectionScalarDefault instanceof Collection<?>")
                .contains("\"comparision\".equals(normalized)")
                .contains("\"relateformfiltermodelkey\".equals(normalized)")
                .contains("containsMetadataName(nonEmptyCollectionParameterNames, valueName)")
                .contains("containsMetadataName(dynamicIdentifierNames, valueName)")
                .contains("matchingMetadataName(values, valueName)")
                .contains("isSyntheticMetadataName(valueName) && values.size() == 1")
                .contains("private String requiredCollectionValueName(String valueName, MapperStatement statement)")
                .contains("Set<String> collectionNames = statement.collectionParameterNames()")
                .contains("valueByMetadataName(collectionScalarDefaults, valueName)")
                .contains("normalized.contains(\"month\")")
                .contains("return \"202401\";");
        int collectionBranchIndex = generatedTestSource.indexOf("if (Collection.class.isAssignableFrom(targetType)) {");
        int collectionColumnDefaultIndex = generatedTestSource.indexOf(
                "String columnType = statement == null",
                collectionBranchIndex
        );
        int scalarDefaultIndex = generatedTestSource.indexOf(
                "Object scalarDefault = collectionScalarDefault;",
                collectionColumnDefaultIndex
        );
        int sqlFragmentDefaultIndex = generatedTestSource.indexOf(
                "Object sqlFragmentDefault = statement == null ? null : statement.collectionSqlFragmentDefault(valueName);",
                scalarDefaultIndex
        );
        int defaultCollectionParameterIndex = generatedTestSource.indexOf("private Object defaultCollectionParameter(");
        int defaultCollectionColumnDefaultIndex = generatedTestSource.indexOf(
                "String columnType = statement == null",
                defaultCollectionParameterIndex
        );
        int defaultCollectionScalarDefaultIndex = generatedTestSource.indexOf(
                "Object scalarDefault = statement == null ? null : statement.collectionScalarDefault(collectionName);",
                defaultCollectionColumnDefaultIndex
        );
        int scalarConfiguredDefaultIndex = generatedTestSource.indexOf("private Object scalarConfiguredCollectionDefault(");
        int scalarConfiguredColumnDefaultIndex = generatedTestSource.indexOf(
                "String columnType = statement.collectionColumnType(collectionName, dbColumnMetadata);",
                scalarConfiguredDefaultIndex
        );
        int scalarConfiguredScalarDefaultIndex = generatedTestSource.indexOf(
                "Object scalarDefault = statement.collectionScalarDefault(collectionName);",
                scalarConfiguredColumnDefaultIndex
        );
        int mapCollectionParameterIndex = generatedTestSource.indexOf("private Object defaultMapCollectionParameter(");
        int mapCollectionColumnDefaultIndex = generatedTestSource.indexOf(
                "String columnType = statement == null",
                mapCollectionParameterIndex
        );
        int mapCollectionScalarDefaultIndex = generatedTestSource.indexOf(
                "Object scalarDefault = statement == null ? null : statement.collectionScalarDefault(collectionName);",
                mapCollectionColumnDefaultIndex
        );
        assertThat(collectionBranchIndex).isGreaterThanOrEqualTo(0);
        assertThat(collectionColumnDefaultIndex).isGreaterThan(collectionBranchIndex);
        assertThat(scalarDefaultIndex).isGreaterThanOrEqualTo(0);
        assertThat(sqlFragmentDefaultIndex).isGreaterThan(scalarDefaultIndex);
        assertThat(defaultCollectionParameterIndex).isGreaterThanOrEqualTo(0);
        assertThat(defaultCollectionColumnDefaultIndex).isGreaterThan(defaultCollectionParameterIndex);
        assertThat(defaultCollectionScalarDefaultIndex).isGreaterThan(defaultCollectionColumnDefaultIndex);
        assertThat(scalarConfiguredDefaultIndex).isGreaterThanOrEqualTo(0);
        assertThat(scalarConfiguredColumnDefaultIndex).isGreaterThan(scalarConfiguredDefaultIndex);
        assertThat(scalarConfiguredScalarDefaultIndex).isGreaterThan(scalarConfiguredColumnDefaultIndex);
        assertThat(mapCollectionParameterIndex).isGreaterThanOrEqualTo(0);
        assertThat(mapCollectionColumnDefaultIndex).isGreaterThan(mapCollectionParameterIndex);
        assertThat(mapCollectionScalarDefaultIndex).isGreaterThanOrEqualTo(0);
        assertThat(mapCollectionScalarDefaultIndex).isGreaterThan(mapCollectionColumnDefaultIndex);
    }

    @Test
    void generatedValidationTestScansDynamicMetadataFromSqlIncludes() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString()
        );

        String generatedTestSource = Files.readString(tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java"));
        assertThat(exitCode).isZero();
        assertThat(generatedTestSource)
                .contains("Map<String, Element> globalSqlFragments = globalSqlFragments(mapperXmlFiles);")
                .contains("statements.addAll(mapperStatements(mapperXmlFile, globalSqlFragments));")
                .contains("Map<String, Element> sqlFragments = new LinkedHashMap<>(globalSqlFragments);")
                .contains("sqlFragments.putAll(sqlFragments(root, namespace));")
                .contains("private Map<String, Element> globalSqlFragments(List<Path> mapperXmlFiles)")
                .contains("fragments.putAll(qualifiedSqlFragments(root, namespace));")
                .contains("private Map<String, Element> qualifiedSqlFragments(Element mapperRoot, String namespace)")
                .contains("if (entry.getKey().indexOf('.') >= 0)")
                .contains("private Map<String, Element> sqlFragments(Element mapperRoot, String namespace)")
                .contains("dynamicIdentifierMetadata(element, sqlFragments, namespace)")
                .contains("if (\"include\".equals(element.getTagName()))")
                .contains("sqlFragment(sqlFragments, namespace, element.getAttribute(\"refid\"))")
                .contains("currentIncludeStack.add(includeKey)")
                .contains("private Element sqlFragment(Map<String, Element> sqlFragments, String namespace, String refid)")
                .contains("private String sqlFragmentKey(String namespace, String refid)");
    }

    @Test
    void generatedValidationTestAvoidsDoubleQuotedDynamicSqlFragmentDefaults() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString()
        );

        String generatedTestSource = Files.readString(tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java"));
        assertThat(exitCode).isZero();
        assertThat(generatedTestSource)
                .contains("quoteAwareDynamicSqlFragmentDefault")
                .contains("dynamicPlaceholderInsideSqlLiteral(text, startIndex, endIndex)")
                .contains("mixedLiteralContextTemporalDefault")
                .contains("dynamicPlaceholderAppearsInBothLiteralContexts")
                .contains("normalizedName.contains(\"firstdayofyear\")")
                .contains("return \"202401\";")
                .contains("normalizedName.contains(\"lastdayofyear\")")
                .contains("return \"202412\";")
                .contains("return stripSqlLiteralQuotes(value);")
                .contains("previousNonWhitespaceIndex(text, startIndex - 1)")
                .contains("nextNonWhitespaceIndex(text, endIndex)")
                .contains("Matcher directItemMatcher = Pattern.compile(")
                .contains("boolean directItemPlaceholder = false;")
                .contains("directItemPlaceholder = true;")
                .contains("if (!dynamicPlaceholderInsideSqlLiteral(text, directItemMatcher.start(), directItemMatcher.end()))")
                .contains("if (directItemPlaceholder) {")
                .contains("defaultText.equals(strippedDefault)")
                .contains("!configuredText.equals(strippedConfigured)")
                .contains("&& isGeneratedPlaceholderText(defaultText)")
                .contains("return strippedConfigured;");
    }

    @Test
    void generatedValidationTestUsesCompactPeriodForMixedLiteralContexts() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString()
        );

        Path generatedTest = tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java");
        assertThat(exitCode).isZero();
        assertGeneratedTestCompilesForJava8(generatedTest);
        Path classes = tempDir.resolve("generated-test-classes");
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(
                new java.net.URL[] {classes.toUri().toURL()},
                getClass().getClassLoader()
        )) {
            Class<?> generatedClass = loader.loadClass("com.example.DmSqlValidationTest");
            Object generatedInstance = generatedClass.getDeclaredConstructor().newInstance();
            java.lang.reflect.Method method = generatedClass.getDeclaredMethod(
                    "mixedLiteralContextTemporalDefault",
                    String.class,
                    String.class,
                    String.class
            );
            method.setAccessible(true);
            String mixedSql = "account_book >= ${firstDayOfYear} "
                    + "and created_at >= concat('${firstDayOfYear}','01') "
                    + "and account_book <= ${lastDayOfYear} "
                    + "and created_at <= concat('${lastDayOfYear}','31')";
            assertThat(method.invoke(generatedInstance, "firstDayOfYear", "firstdayofyear", mixedSql))
                    .isEqualTo("202401");
            assertThat(method.invoke(generatedInstance, "lastDayOfYear", "lastdayofyear", mixedSql))
                    .isEqualTo("202412");
            assertThat(method.invoke(
                    generatedInstance,
                    "firstDayOfYear",
                    "firstdayofyear",
                    "created_at >= '${firstDayOfYear}'"
            )).isNull();
        }
    }

    @Test
    void generateValidationTestPreservesCommaSeparatedSchemas() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString(),
                "--schema",
                "sample-charge-10,sample-bill-10,sample-owner"
        );

        assertThat(exitCode).isZero();
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/sql-validation.yml")))
                .contains("schema: \"sample-charge-10,sample-bill-10,sample-owner\"");
        assertThat(Files.readString(tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java")))
                .contains("primarySchema()")
                .contains("defaultSchemaIdentifier(valueName)")
                .contains("matchingConfiguredSchema(normalized, currentConfig.schemas())")
                .contains("schemaQualifierName(normalizedName)")
                .contains("normalizedSchema.contains(qualifier)")
                .contains("SCHEMA FALLBACK");
    }

    @Test
    void generateValidationTestUpdatesExistingGeneratedFiles() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");
        Path config = tempDir.resolve(".dm-adapter/sql-validation.yml");
        Path test = tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java");
        Files.createDirectories(config.getParent());
        Files.createDirectories(test.getParent());
        Files.writeString(config, "schema: \"custom\"\n");
        Files.writeString(test, "stale generated test");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString(),
                "--schema",
                "sample-system"
        );

        assertThat(exitCode).isZero();
        assertThat(Files.readString(config))
                .contains("schema: \"sample-system\"")
                .contains("mapperXmlLocations:")
                .doesNotContain("schema: \"custom\"");
        assertThat(Files.readString(test))
                .contains("package com.example;")
                .contains("public static void main(String[] args) throws Exception")
                .doesNotContain("org.junit")
                .doesNotContain("stale generated test");
    }

    @Test
    void generateValidationTestFailsWhenMapperDmXmlIsMalformed() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");
        Path malformedMapper = writeFile("src/main/resources/mapper-dm/BrokenMapper.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="com.example.BrokenMapper">
                    <select id="selectBroken">
                        <when test="enabled == true">
                            select 1
                    </select>
                </mapper>
                """);

        PrintStream originalErr = System.err;
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int exitCode;
        try (PrintStream capturedErr = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
            System.setErr(capturedErr);
            exitCode = execute(
                    "generate-validation-test",
                    "--project",
                    tempDir.toString(),
                    "--schema",
                    "sample-system"
            );
        } finally {
            System.setErr(originalErr);
        }

        assertThat(exitCode).isEqualTo(1);
        assertThat(stderr.toString(StandardCharsets.UTF_8))
                .contains("Failed to parse mapper XML while generating Dameng validation test")
                .contains(malformedMapper.toAbsolutePath().normalize().toString());
        assertThat(Files.exists(tempDir.resolve(".dm-adapter/sql-validation.yml"))).isFalse();
        assertThat(Files.exists(tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java"))).isFalse();
        assertThat(malformedMapper).exists();
    }

    @Test
    void generateValidationTestPrintsTimestampedConsoleOutput() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");
        PrintStream originalOut = System.out;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();

        int exitCode;
        try (PrintStream capturedOut = new PrintStream(stdout, true, StandardCharsets.UTF_8)) {
            System.setOut(capturedOut);
            exitCode = execute(
                    "generate-validation-test",
                    "--project",
                    tempDir.toString()
            );
        } finally {
            System.setOut(originalOut);
        }

        assertThat(exitCode).isZero();
        String output = stdout.toString(StandardCharsets.UTF_8);
        assertThat(output)
                .containsPattern("(?m)^\\[\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\] Dameng SQL validation test generation completed\\.$")
                .containsPattern("(?m)^\\[\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\] Config: .+sql-validation\\.yml$")
                .containsPattern("(?m)^\\[\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\] - CREATE .+DmSqlValidationTest\\.java$");
    }

    @Test
    void generateValidationTestPrefersMigratedMapperDmLocations() throws Exception {
        writeDemoProject();
        writeApplicationClass("src/main/java/com/example/DemoApplication.java", "com.example", "DemoApplication");

        int migrateExitCode = execute("migrate", "--project", tempDir.toString());
        int generateExitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString()
        );

        assertThat(migrateExitCode).isZero();
        assertThat(generateExitCode).isZero();
        assertThat(Files.readString(tempDir.resolve(".dm-adapter/sql-validation.yml")))
                .contains("src/main/resources/mapper-dm/**/*.xml")
                .doesNotContain("src/main/resources/mapper/**/*.xml");
    }

    @Test
    void generateValidationTestRequiresAppModuleWhenMultipleApplicationsExist() throws Exception {
        writeMultiModuleProjectWithIndependentRootPom();
        writeAdditionalAppModule("another-rest", "AnotherApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString()
        );

        assertThat(exitCode).isEqualTo(1);
        assertThat(Files.exists(tempDir.resolve(".dm-adapter/sql-validation.yml"))).isFalse();
    }

    @Test
    void generateValidationTestUsesExplicitAppModule() throws Exception {
        writeMultiModuleProjectWithIndependentRootPom();
        writeAdditionalAppModule("another-rest", "AnotherApplication");

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString(),
                "--app-module",
                "sample-system-rest"
        );

        assertThat(exitCode).isZero();
        assertThat(Files.exists(tempDir.resolve(".dm-adapter/sql-validation.yml"))).isTrue();
        assertThat(Files.exists(tempDir.resolve("sample-system-rest/src/test/java/com/example/DmSqlValidationTest.java"))).isTrue();
        assertThat(Files.exists(tempDir.resolve("another-rest/src/test/java/com/example/DmSqlValidationTest.java"))).isFalse();
    }

    @Test
    void generateValidationTestUsesRootPomWhenAppModuleMatchesArtifactId() throws Exception {
        writeDemoProject();

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString(),
                "--app-module",
                "demo"
        );

        assertThat(exitCode).isZero();
        assertThat(Files.exists(tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java"))).isTrue();
        assertThat(Files.readString(tempDir.resolve("src/test/java/com/example/DmSqlValidationTest.java")))
                .contains("dm.adapter.dir")
                .contains("DM_ADAPTER_DIR")
                .doesNotContain(".dm-adapter/sql-validation-report.md");
    }

    @Test
    void generateValidationTestUsesModuleWhenAppModuleMatchesArtifactIdInsteadOfDirectoryName() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>sample-root</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                    <packaging>pom</packaging>
                </project>
                """);
        Path modulePom = tempDir.resolve("fastdfs-service/pom.xml");
        Files.createDirectories(modulePom.getParent());
        Files.writeString(modulePom, """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>sample-fastdfs</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                </project>
                """);
        writeApplicationClass(
                "fastdfs-service/src/main/java/com/example/fastdfs/FastdfsApplication.java",
                "com.example.fastdfs",
                "FastdfsApplication"
        );
        Path mapper = tempDir.resolve("fastdfs-service/src/main/resources/mapper/FileMapper.xml");
        Files.createDirectories(mapper.getParent());
        Files.writeString(mapper, """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.fastdfs.dao.FileMapper">
                    <select id="selectFiles">
                        select id from files
                    </select>
                </mapper>
                """);

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString(),
                "--app-module",
                "sample-fastdfs"
        );

        assertThat(exitCode).isZero();
        assertThat(Files.exists(tempDir.resolve("fastdfs-service/src/test/java/com/example/fastdfs/DmSqlValidationTest.java"))).isTrue();
        assertThat(Files.exists(tempDir.resolve("sample-fastdfs/src/test/java/com/example/fastdfs/DmSqlValidationTest.java"))).isFalse();
    }

    @Test
    void generateValidationTestFailsWhenAppModuleArtifactIdMatchesMultiplePoms() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>sample-root</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                    <packaging>pom</packaging>
                </project>
                """);
        writeDuplicateArtifactModule("first-module", "duplicate-app");
        writeDuplicateArtifactModule("second-module", "duplicate-app");
        PrintStream originalErr = System.err;
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();

        int exitCode;
        try (PrintStream capturedErr = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
            System.setErr(capturedErr);
            exitCode = execute(
                    "generate-validation-test",
                    "--project",
                    tempDir.toString(),
                    "--app-module",
                    "duplicate-app"
            );
        } finally {
            System.setErr(originalErr);
        }

        assertThat(exitCode).isEqualTo(1);
        assertThat(stderr.toString(StandardCharsets.UTF_8))
                .contains("Application module artifactId matched multiple pom.xml files for 'duplicate-app'")
                .contains("first-module/pom.xml")
                .contains("second-module/pom.xml")
                .contains("Pass an explicit module path.");
        assertThat(Files.exists(tempDir.resolve(".dm-adapter/sql-validation.yml"))).isFalse();
    }

    @Test
    void generateValidationTestInfersPackageFromMapperNamespaceForExplicitModuleWithoutApplicationClass() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>sample-root</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                    <packaging>pom</packaging>
                </project>
                """);
        Path modulePom = tempDir.resolve("sample-system-rest/pom.xml");
        Files.createDirectories(modulePom.getParent());
        Files.writeString(modulePom, """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>sample-system-rest</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                </project>
                """);
        Path controller = tempDir.resolve("sample-system-rest/src/main/java/com/example/hr/controller/UserController.java");
        Path service = tempDir.resolve("sample-system-rest/src/main/java/com/example/hr/service/UserService.java");
        Path binarySource = tempDir.resolve("sample-system-rest/src/main/java/com/example/hr/HrApp.java");
        Path mapper = tempDir.resolve("sample-system-rest/src/main/resources/mapper-dm/UserMapper.xml");
        Files.createDirectories(controller.getParent());
        Files.createDirectories(service.getParent());
        Files.createDirectories(binarySource.getParent());
        Files.createDirectories(mapper.getParent());
        Files.write(binarySource, new byte[] {0, 1, 2, 3, 4, 5});
        Files.writeString(controller, "package com.example.hr.controller;\npublic class UserController {}\n");
        Files.writeString(service, "package com.example.hr.service;\npublic class UserService {}\n");
        Files.writeString(mapper, """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.hr.dao.UserMapper">
                    <select id="selectUsers">
                        select id from users
                    </select>
                </mapper>
                """);

        int exitCode = execute(
                "generate-validation-test",
                "--project",
                tempDir.toString(),
                "--app-module",
                "sample-system-rest"
        );

        assertThat(exitCode).isZero();
        Path generatedTest = tempDir.resolve("sample-system-rest/src/test/java/com/example/hr/DmSqlValidationTest.java");
        assertThat(Files.exists(generatedTest)).isTrue();
        assertThat(Files.readString(generatedTest)).contains("package com.example.hr;");
    }

    private void assertGeneratedTestCompilesForJava8(Path sourceFile) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("JDK compiler").isNotNull();
        Path outputDirectory = tempDir.resolve("generated-test-classes");
        int exitCode = JavaCompilerTestSupport.compileJava8(
                compiler,
                List.of(sourceFile),
                outputDirectory,
                JavaCompilerTestSupport.runtimeClasspath()
        );
        assertThat(exitCode).as("generated Java 8 validation test compilation").isZero();
    }

    private void writeDemoProject() throws Exception {
        writeDemoProject(tempDir);
    }

    private void writeDemoProject(Path projectRoot) throws Exception {
        Files.createDirectories(projectRoot);
        Files.writeString(projectRoot.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>3.3.2</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>demo</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.mybatis.spring.boot</groupId>
                            <artifactId>mybatis-spring-boot-starter</artifactId>
                            <version>3.0.3</version>
                        </dependency>
                    </dependencies>
                </project>
                """);
        Path mapper = projectRoot.resolve("src/main/resources/mapper/UserMapper.xml");
        Files.createDirectories(mapper.getParent());
        Files.writeString(mapper, """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.UserMapper">
                    <select id="selectUsers">
                        select IFNULL(name, 'n/a') from user limit #{offset}, #{size}
                    </select>
                    <select id="selectByDate">
                        select DATE_FORMAT(created_at, '%Y-%m-%d') from user
                    </select>
                    <update id="updateByLevel">
                        update user_org
                        <if test="'primaryDepartment' == entryOrgLevel">
                            set primary_department_id = #{item.primaryDepartmentId}
                            where primary_department = #{item.primaryDepartment}
                        </if>
                        <if test="'secondaryDepartment' == entryOrgLevel">
                            set secondary_department_id = #{item.secondaryDepartmentId}
                            where secondary_department = #{item.secondaryDepartment}
                        </if>
                        and audit_status = 1
                    </update>
                    <update id="dayClosingByIds" parameterType="java.util.Map">
                        update payment
                        <set>
                            <if test="closingDay != null and isDayClosing != 0">
                                closing_day = #{closingDay},
                            </if>
                            <if test="isDayClosing == 0">
                                closing_day = null,
                            </if>
                        </set>
                        where id in
                        <foreach collection="ids" item="item" open="(" close=")" separator=",">
                            #{item}
                        </foreach>
                    </update>
                    <select id="getBatchOpenBillChargeItem">
                        select charge_item_id, charge_item
                        from payment
                        where order_no in
                        <foreach collection="orders" item="orderNo" open="(" close=")" separator=",">
                            #{orderNo}
                        </foreach>
                        group by charge_item_id
                    </select>
                    <select id="selectApprovalStateByPaymentIds">
                        select approval_state as approvalState, payment_ids as paymentIds
                        from ns_process_relevance_deposit_refund refund
                        where refund.precinct_id in
                        <foreach collection="precinctIds" item="item" open="(" close=")" separator=",">
                            #{item}
                        </foreach>
                        and refund.payment_ids in
                        <foreach collection="paymentIds" item="item" open="(" close=")" separator=",">
                            #{item}
                        </foreach>
                    </select>
                    <delete id="deleteByLogical" parameterType="com.alibaba.fastjson.JSONObject">
                        update bill_detail set is_delete = #{isDelete}
                        where id in
                        <foreach collection="ids" item="item" open="(" close=")" separator=",">
                            ${item}
                        </foreach>
                    </delete>
                    <select id="listPageWithScopedCollections" parameterType="com.sample.common.vo.SearchVo">
                        select id
                        from user
                        <where>
                            delete_flag = 0
                            <if test="seeOrganizationIdList != null and seeOrganizationIdList.size() > 0">
                                and organization_id in
                                <foreach collection="seeOrganizationIdList" item="item" open="(" close=")" separator=",">
                                    #{item}
                                </foreach>
                            </if>
                            <if test="filterList != null">
                                <foreach collection="filterList" item="item">
                                    <if test="item.comparison != null and item.comparison == 'EQUAL'">
                                        and ${item.fieldName} = #{item.fieldValue}
                                    </if>
                                </foreach>
                            </if>
                        </where>
                    </select>
                    <update id="dynamicUpdateBatchCreateTemp">
                        create temporary table t_${tmpTableName} as
                        <foreach collection="list" item="item" separator=" union all ">
                            select
                            <foreach collection="item" item="field" separator=",">
                                #{field.fieldValue} AS ${field.fieldName}
                            </foreach>
                            from dual
                        </foreach>
                    </update>
                    <update id="dynamicUpdateWithConstFields">
                        update ${targetTable} t
                        set
                        <foreach collection="fieldNameList" item="fieldName" separator=",">
                            t.${fieldName} = #{fieldName}
                        </foreach>
                        where
                        <foreach collection="constFieldList" item="constFieldName" separator=" and ">
                            ${constFieldName.key}<if test="constFieldName.value != null">=#{constFieldName.value}</if>
                        </foreach>
                    </update>
                    <update id="updateOwnerIdByIdAndSplitOwnerId">
                        update owner_customer
                        <trim prefix="set" suffixOverrides=",">
                            owner_id = case owner_id
                            <foreach collection="list" item="item">
                                when #{item.splitOldOwnerId} then #{item.ownerId}
                            </foreach>
                            end,
                        </trim>
                        where owner_id in
                        <foreach collection="list" item="item" open="(" close=")" separator=",">
                            #{item.splitOldOwnerId}
                        </foreach>
                        and id in
                        <foreach collection="processTaskDetailIdList" item="item" open="(" close=")" separator=",">
                            #{item}
                        </foreach>
                    </update>
                </mapper>
                """);
    }

    private Path writeFile(String relativePath, String content) throws Exception {
        Path path = tempDir.resolve(relativePath);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
        return path;
    }

    private void writeMultiModuleProjectWithIndependentRootPom() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>sample-root</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                    <packaging>pom</packaging>
                </project>
                """);
        writeRestModule();
        writeBaseModule();
    }

    private void writeRestModule() throws Exception {
        Path restPom = tempDir.resolve("sample-system-rest/pom.xml");
        Files.createDirectories(restPom.getParent());
        Files.writeString(restPom, """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>3.3.2</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>sample-system-rest</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.mybatis.spring.boot</groupId>
                            <artifactId>mybatis-spring-boot-starter</artifactId>
                            <version>3.0.3</version>
                        </dependency>
                    </dependencies>
                </project>
                """);

        writeApplicationClass("sample-system-rest/src/main/java/com/example/RestApplication.java", "com.example", "RestApplication");

        Path properties = tempDir.resolve("sample-system-rest/src/main/resources/application.properties");
        Files.createDirectories(properties.getParent());
        Files.writeString(properties, "mybatis.mapperLocations=classpath*:/mapper/*.xml\n");
    }

    private void writeAdditionalAppModule(String moduleName, String className) throws Exception {
        Path pom = tempDir.resolve(moduleName + "/pom.xml");
        Files.createDirectories(pom.getParent());
        Files.writeString(pom, """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>3.3.2</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>%s</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                </project>
                """.formatted(moduleName));
        writeApplicationClass(
                moduleName + "/src/main/java/com/example/" + className + ".java",
                "com.example",
                className
        );
    }

    private void writeDuplicateArtifactModule(String moduleName, String artifactId) throws Exception {
        Path pom = tempDir.resolve(moduleName + "/pom.xml");
        Files.createDirectories(pom.getParent());
        Files.writeString(pom, """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>%s</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                </project>
                """.formatted(artifactId));
    }

    private void writeApplicationClass(String relativePath, String packageName, String className) throws Exception {
        Path app = tempDir.resolve(relativePath);
        Files.createDirectories(app.getParent());
        Files.writeString(app, """
                package %s;

                import org.springframework.boot.SpringApplication;
                import org.springframework.boot.autoconfigure.SpringBootApplication;

                @SpringBootApplication
                public class %s {
                    public static void main(String[] args) {
                        SpringApplication.run(%s.class, args);
                    }
                }
                """.formatted(packageName, className, className));
    }

    private void writeBaseModule() throws Exception {
        Path basePom = tempDir.resolve("sample-system-base/pom.xml");
        Files.createDirectories(basePom.getParent());
        Files.writeString(basePom, """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>sample-system-base</artifactId>
                    <version>0.0.1-SNAPSHOT</version>
                </project>
                """);

        Path mapper = tempDir.resolve("sample-system-base/src/main/resources/mapper/UserMapper.xml");
        Files.createDirectories(mapper.getParent());
        Files.writeString(mapper, """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.UserMapper">
                    <select id="selectUsers">
                        select NOW() from dual
                    </select>
                </mapper>
                """);
    }
}
