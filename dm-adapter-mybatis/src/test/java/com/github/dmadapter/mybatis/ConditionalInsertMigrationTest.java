package com.github.dmadapter.mybatis;

import com.github.dmadapter.core.AdapterContext;
import com.github.dmadapter.core.MapperMigrationResult;
import com.github.dmadapter.core.MapperXmlFile;
import com.github.dmadapter.core.ProjectScanResult;
import com.github.dmadapter.sql.MySqlToDmSqlConverter;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ConditionalInsertMigrationTest {
    private static final String OPTIONAL_INSERT = """
            INSERT IGNORE INTO sample_target (sample_id, sample_state
                <if test="groupId != null">, group_id, group_name, group_code</if>)
            VALUES (#{id}, IFNULL(#{state}, 0)
                <if test="groupId != null">, #{groupId,jdbcType=BIGINT}, #{groupName}, #{groupCode}</if>)
            """;
    private static final String FILL_EMPTY_UPSERT = """
            INSERT INTO sample_target (sample_id, external_ref)
            SELECT src.id, #{reference,jdbcType=VARCHAR} FROM sample_source src
            WHERE src.scope_id = #{scopeId}
              AND src.id IN <foreach collection="ids" item="id" open="(" close=")" separator=",">#{id}</foreach>
            ORDER BY src.id
            ON DUPLICATE KEY UPDATE external_ref = CASE WHEN external_ref IS NULL OR LENGTH(external_ref) = 0
                THEN #{reference,jdbcType=VARCHAR} ELSE external_ref END
            """;

    @TempDir
    Path tempDir;

    @Test
    void preservesGroupedLeadingCommaColumnsAndValuesInSingleInsertIgnore() throws Exception {
        var result = migrate(OPTIONAL_INSERT);

        assertThat(result.manualReviewItems()).isEmpty();
        assertThat(result.automaticConversions()).singleElement().satisfies(change -> assertThat(change.appliedRules())
                .contains(MapperXmlRewriter.MYBATIS_SELECTIVE_INSERT_IGNORE_TO_DM_BLOCK_RULE));
        var statement = output().getMappedStatement("com.example.SampleMapper.write");
        var included = statement.getBoundSql(Map.of("id", 16, "groupId", 2, "groupName", "name", "groupCode", "A"));
        assertThat(included.getSql().replaceAll("\\s+", " ")).contains(
                "(sample_id, sample_state , group_id, group_name, group_code )",
                "VALUES (?, IFNULL(?, 0) , ?, ?, ? )",
                "WHEN DUP_VAL_ON_INDEX THEN NULL;");
        assertThat(included.getParameterMappings()).extracting(ParameterMapping::getProperty)
                .containsExactly("id", "state", "groupId", "groupName", "groupCode");
        var omitted = statement.getBoundSql(Map.of("id", 16));
        assertThat(omitted.getSql()).contains("IFNULL").doesNotContain("group_id", "INSERT IGNORE");
        assertThat(omitted.getParameterMappings()).extracting(ParameterMapping::getProperty)
                .containsExactly("id", "state");
    }

    @Test
    void reportsUnpairedLeadingCommaGroupWithTheConfiguredTableKey() throws Exception {
        String sql = OPTIONAL_INSERT.replace(", #{groupCode}", "");

        var result = migrate(sql);

        assertThat(result.automaticConversions()).isEmpty();
        assertThat(result.manualReviewItems()).singleElement().satisfies(item -> {
            assertThat(item.reason()).contains("sample_target", "sample_id", "列和值").doesNotContain("requires configured");
            assertThat(item.convertedSql()).isEqualTo(item.originalSql());
        });
    }

    @Test
    void rewritesFillEmptyCaseInOrderedInsertSelectAndPreservesBinds() throws Exception {
        var result = migrate(FILL_EMPTY_UPSERT);

        assertThat(result.manualReviewItems()).isEmpty();
        var sql = output().getMappedStatement("com.example.SampleMapper.write")
                .getBoundSql(Map.of("scopeId", 3, "ids", List.of(16, 17), "reference", "new"));
        assertThat(sql.getSql().replaceAll("\\s+", " ")).contains("ORDER BY src.id", "ON (t.sample_id = s.sample_id)",
                "t.external_ref = CASE WHEN t.external_ref IS NULL OR LENGTH(t.external_ref) = 0 THEN ? ELSE t.external_ref END")
                .doesNotContain("ON DUPLICATE KEY UPDATE");
        assertThat(sql.getParameterMappings()).extracting(ParameterMapping::getProperty)
                .containsExactly("reference", "scopeId", "__frch_id_0", "__frch_id_1", "reference");
    }

    @Test
    void reportsCrossColumnCaseAsUnsupportedInsteadOfMissingKeys() throws Exception {
        var result = migrate(FILL_EMPTY_UPSERT.replace("ELSE external_ref END", "ELSE other_ref END"));

        assertThat(result.automaticConversions()).isEmpty();
        assertThat(result.manualReviewItems()).singleElement().satisfies(item -> {
            assertThat(item.reason()).contains(MySqlToDmSqlConverter.UNSUPPORTED_INSERT_SELECT_UPSERT,
                    "sample_target", "sample_id").doesNotContain(MySqlToDmSqlConverter.MISSING_UPSERT_KEY_COLUMNS);
            assertThat(item.convertedSql()).contains("ON DUPLICATE KEY UPDATE");
        });
    }

    private MapperMigrationResult migrate(String sql) throws Exception {
        Path source = tempDir.resolve("src/main/resources/mapper/SampleMapper.xml");
        Files.createDirectories(source.getParent());
        String xml = """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.SampleMapper"><insert id="write">%s</insert></mapper>
                """.formatted(sql);
        Files.writeString(source, xml);
        var scan = new ProjectScanResult(true, true, true, false, "",
                List.of(new MapperXmlFile(source.toString(), "mapper/SampleMapper.xml")), List.of());
        var result = new MapperMigrator().migrate(scan, AdapterContext.builder(tempDir).build(),
                new MySqlToDmSqlConverter(), new SqlRewriteConfig(Map.of("sample_target", List.of("sample_id")), Map.of()));
        assertThat(Files.readString(source)).isEqualTo(xml);
        return result;
    }

    private Configuration output() throws Exception {
        var configuration = new Configuration();
        Path destination = tempDir.resolve("src/main/resources/mapper-dm/SampleMapper.xml");
        try (var input = Files.newInputStream(destination)) {
            new XMLMapperBuilder(input, configuration, destination.toString(), configuration.getSqlFragments()).parse();
        }
        return configuration;
    }
}
