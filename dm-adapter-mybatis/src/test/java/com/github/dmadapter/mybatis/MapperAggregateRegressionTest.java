package com.github.dmadapter.mybatis;

import com.github.dmadapter.sql.MySqlToDmSqlConverter;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MapperAggregateRegressionTest {
    @TempDir
    Path root;

    @Test
    void convertsConditionalPeriodAggregatesWithLocalInclude() throws Exception {
        Migration migration = migrate("""
                <sql id="eligiblePeriod">
                    d.deleted = 0 AND d.amount &gt; 0
                    AND d.period_code REGEXP '^[0-9]{4}(0[1-9]|1[0-2])$'
                </sql>
                <select id="query" resultType="map">
                    SELECT IFNULL(PERIOD_DIFF(
                        MAX(CASE WHEN <include refid="eligiblePeriod"/> THEN d.period_code END),
                        MIN(CASE WHEN <include refid="eligiblePeriod"/> THEN d.period_code END)
                    ), 0) AS period_span
                    FROM sample_detail d WHERE d.tenant_id = #{tenantId}
                </select>
                """);

        assertThat(migration.result().manualReviewItems()).isEmpty();
        assertThat(migration.sql()).doesNotContain("PERIOD_DIFF(").contains("MAX(CASE WHEN", "MIN(CASE WHEN");
        BoundSql bound = bound(migration.output(), Map.of("tenantId", 7));
        assertThat(bound.getSql()).contains("REGEXP_LIKE", "d.deleted = 0", "d.amount > 0", "AS period_span");
        assertThat(bound.getParameterMappings()).extracting(mapping -> mapping.getProperty()).containsExactly("tenantId");
    }

    @Test
    void convertsGroupConcatAcrossIfWithoutLosingEitherBranch() throws Exception {
        Migration migration = migrate("""
                <select id="query" resultType="map">
                    SELECT GROUP_CONCAT(DISTINCT CASE WHEN amount
                        <if test="includeExtra">+ IFNULL(extra_amount, 0)</if>
                        - IFNULL(paid_amount, 0) != 0 THEN period_code END) AS periods
                    FROM sample_detail WHERE tenant_id = #{tenantId}
                </select>
                """);

        assertThat(migration.result().manualReviewItems()).isEmpty();
        assertThat(migration.sql()).contains("LISTAGG(DISTINCT CASE WHEN").doesNotContain("GROUP_CONCAT(");
        for (boolean includeExtra : List.of(false, true)) {
            BoundSql bound = bound(migration.output(), Map.of("includeExtra", includeExtra, "tenantId", 7));
            assertThat(bound.getSql()).contains("THEN period_code END", "WITHIN GROUP");
            assertThat(bound.getSql().contains("extra_amount")).isEqualTo(includeExtra);
            assertThat(bound.getParameterMappings()).extracting(mapping -> mapping.getProperty()).containsExactly("tenantId");
        }
    }

    @Test
    void convertsDistinctCaseAggregateWithDynamicLocalPredicateAndColumn() throws Exception {
        Migration migration = migrate("""
                <sql id="dateRange">
                    <if test="${range}.start != null">
                        AND d.event_day &gt;= #{${range}.start,jdbcType=INTEGER}
                    </if>
                </sql>
                <sql id="window">
                    1 = 1
                    <include refid="dateRange"><property name="range" value="query.window"/></include>
                </sql>
                <sql id="projection">
                    <choose>
                        <when test="query.detail">d.label</when>
                        <otherwise>
                            COUNT(*) AS item_count
                            <if test="query.includeLabels">
                                , GROUP_CONCAT(DISTINCT CASE WHEN <include refid="window"/>
                                    THEN ${source.columns.label} ELSE NULL END) AS labels
                            </if>
                        </otherwise>
                    </choose>
                </sql>
                <select id="query" resultType="map">
                    SELECT <include refid="projection"/> FROM sample_detail d WHERE tenant_id = #{tenantId}
                </select>
                <select id="stream" resultType="map">
                    SELECT <include refid="projection"/> FROM sample_detail d WHERE tenant_id = #{tenantId}
                </select>
                """);

        assertThat(migration.result().manualReviewItems()).isEmpty();
        assertThat(migration.sql()).contains("<include refid=\"window\"/>", "WITHIN GROUP (ORDER BY ${source.columns.label})")
                .doesNotContain("GROUP_CONCAT(");
        Configuration configuration = read(migration.output());
        for (String method : List.of("query", "stream")) {
            for (boolean detail : List.of(false, true)) {
                var args = Map.of("source", Map.of("columns", Map.of("label", "d.label")), "tenantId", 7,
                        "query", Map.of("detail", detail, "includeLabels", true, "window", Map.of("start", 10)));
                BoundSql bound = configuration.getMappedStatement("com.example.SampleMapper." + method).getBoundSql(args);
                if (detail) {
                    assertThat(bound.getSql()).doesNotContain("LISTAGG");
                    assertThat(bound.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                            .containsExactly("tenantId");
                } else {
                    assertThat(bound.getSql()).contains("LISTAGG(DISTINCT CASE WHEN", "d.event_day >= ?",
                            "THEN d.label ELSE NULL END", "WITHIN GROUP (ORDER BY d.label)");
                    assertThat(bound.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                            .containsExactly("query.window.start", "tenantId");
                }
            }
        }
    }

    @Test
    void expandsMultipleAggregateAliasesInsideChooseHavingWithoutMovingThemToWhere() throws Exception {
        Migration migration = migrate("""
                <select id="query" resultType="map">
                    SELECT category_id,
                    <choose>
                        <when test="includeExtra">
                            SUM(amount + extra_amount - paid_amount) AS total_amount,
                            SUM(amount + extra_amount) AS net_amount,
                        </when>
                        <otherwise>
                            SUM(amount - paid_amount) + SUM(extra_amount) AS total_amount,
                            SUM(amount) AS net_amount,
                        </otherwise>
                    </choose>
                    COUNT(*) AS item_count
                    FROM sample_detail WHERE tenant_id = #{tenantId}
                    GROUP BY category_id
                    <choose>
                        <when test="useTotal">HAVING total_amount != 0</when>
                        <otherwise>HAVING net_amount != 0</otherwise>
                    </choose>
                    ORDER BY category_id
                </select>
                """);

        assertThat(migration.result().manualReviewItems()).isEmpty();
        for (boolean includeExtra : List.of(false, true)) {
            for (boolean useTotal : List.of(false, true)) {
                BoundSql bound = bound(migration.output(), Map.of(
                        "includeExtra", includeExtra, "useTotal", useTotal, "tenantId", 7));
                String sql = bound.getSql().replaceAll("\\s+", " ");
                String expected = useTotal
                        ? (includeExtra ? "SUM(amount + extra_amount - paid_amount)" : "SUM(amount - paid_amount) + SUM(extra_amount)")
                        : (includeExtra ? "SUM(amount + extra_amount)" : "SUM(amount)");
                assertThat(sql.substring(sql.indexOf("HAVING"))).contains(expected).contains("!= 0")
                        .doesNotContain("total_amount", "net_amount");
                assertThat(sql.substring(sql.indexOf("WHERE"), sql.indexOf("GROUP BY")))
                        .isEqualTo("WHERE tenant_id = ? ");
                assertThat(bound.getParameterMappings()).extracting(mapping -> mapping.getProperty()).containsExactly("tenantId");
            }
        }
    }

    @Test
    void expandsGroupedCaseAliasInSharedHavingComparison() throws Exception {
        Migration migration = migrate(groupedHavingFragment("base.amount, source_count, source_total"));

        assertThat(migration.result().manualReviewItems()).isEmpty();
        assertThat(migration.result().automaticConversions()).singleElement().satisfies(item ->
                assertThat(item.appliedRules()).contains(
                        MapperXmlRewriter.MYBATIS_DYNAMIC_HAVING_AGGREGATE_ALIAS_TO_EXPRESSION_RULE));
        Configuration configuration = read(migration.output());
        for (String method : List.of("query", "page")) {
            var statement = configuration.getMappedStatement("com.example.SampleMapper." + method);
            for (var args : List.of(Map.<String, Object>of("threshold", 0),
                    Map.<String, Object>of("threshold", 0, "start", 7))) {
                BoundSql bound = statement.getBoundSql(args);
                String sql = bound.getSql().replaceAll("\\s+", " ");
                assertThat(sql).contains("GROUP BY base.id, base.amount, totals.item_count, totals.total_amount, CASE")
                        .contains("HAVING (CASE WHEN totals.item_count = 1 THEN base.amount "
                                + "WHEN COALESCE(totals.total_amount, 0) = ABS(base.amount) "
                                + "THEN SUM(detail.amount) ELSE base.amount END) != ?")
                        .endsWith("ORDER BY base.id DESC");
                assertThat(bound.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                        .containsExactlyElementsOf(args.containsKey("start")
                                ? List.of("start", "start", "threshold") : List.of("threshold"));
            }
        }
    }

    @Test
    void keepsMixedHavingForReviewWhenAGroupingKeyIsMissingOrConditional() throws Exception {
        for (String groupKeys : List.of("base.amount, source_count",
                "base.amount, source_count /*, totals.total_amount, */",
                "base.amount, source_count <if test=\"start != null\">, source_total</if>")) {
            Migration migration = migrate(groupedHavingFragment(groupKeys));

            assertThat(migration.result().manualReviewItems()).singleElement().satisfies(item ->
                    assertThat(item.reason()).contains("mixes aggregate output with non-aggregate column references"));
            assertThat(migration.sql()).contains("HAVING net_amount != #{threshold}");
        }
    }

    @Test
    void keepsMixedHavingForReviewWhenExpansionWouldRepeatAFunctionOrBinding() throws Exception {
        for (String expression : List.of("RAND()", "#{extra}", "'#{extra}'", "CURRENT_TIMESTAMP")) {
            Migration migration = migrate(groupedHavingFragment("base.amount, source_count, source_total")
                    .replace("SUM(detail.amount)", "SUM(detail.amount + " + expression + ")"));

            assertThat(migration.result().manualReviewItems()).hasSize(1);
            assertThat(migration.sql()).contains("HAVING net_amount != #{threshold}");
        }
    }

    private String groupedHavingFragment(String groupKeys) {
        return """
                <sql id="groupedRows">
                    SELECT base.id, totals.item_count AS source_count, totals.total_amount AS source_total,
                           CASE WHEN totals.item_count = 1 THEN base.amount
                                WHEN COALESCE(totals.total_amount, 0) = ABS(base.amount)
                                THEN SUM(detail.amount) ELSE base.amount END AS net_amount
                    FROM sample_base base
                    LEFT JOIN sample_detail detail ON detail.base_id = base.id
                    LEFT JOIN (
                        SELECT d.base_id, COUNT(*) AS item_count, SUM(ABS(d.amount)) AS total_amount
                        FROM sample_detail d
                        <where><if test="start != null">d.day_no &gt;= #{start}</if></where>
                        GROUP BY d.base_id
                    ) totals ON totals.base_id = base.id
                    <where><if test="start != null">base.day_no &gt;= #{start}</if></where>
                    GROUP BY base.id, %s, CASE WHEN totals.item_count = 1 THEN base.label ELSE NULL END
                    HAVING net_amount != #{threshold}
                    ORDER BY base.id DESC
                </sql>
                <select id="query" resultType="map"><include refid="groupedRows"/></select>
                <select id="page" resultType="map"><include refid="groupedRows"/></select>
                """.formatted(groupKeys);
    }

    @Test
    void retainsUnknownPeriodExpressionAndDynamicAggregateFragmentsForReview() throws Exception {
        Migration migration = migrate("""
                <select id="query" resultType="map">
                    SELECT PERIOD_DIFF(sample_period(period_code), #{period}) AS span,
                        GROUP_CONCAT(CASE WHEN enabled = 1
                            <if test="includeExtra">${expression}</if>
                            THEN period_code END) AS periods
                    FROM sample_detail
                </select>
                """);

        assertThat(migration.result().manualReviewItems()).isNotEmpty();
        assertThat(migration.sql()).contains("PERIOD_DIFF(sample_period", "${expression}");
        read(migration.output());
    }

    @Test
    void keepsIncompleteProjectionChooseAndItsHavingBranchForReview() throws Exception {
        Migration migration = migrate("""
                <select id="query" resultType="map">
                    SELECT category_id,
                    <choose><when test="includeExtra">SUM(amount) AS total_amount,</when></choose>
                    COUNT(*) AS item_count FROM sample_detail GROUP BY category_id
                    <choose><when test="useTotal">HAVING total_amount != 0</when>
                        <otherwise>HAVING COUNT(*) > 0</otherwise></choose>
                </select>
                """);

        assertThat(migration.result().manualReviewItems()).isNotEmpty().allSatisfy(item ->
                assertThat(item.reason()).doesNotContain("malformed mapper XML"));
        assertThat(migration.sql()).contains("HAVING total_amount != 0");
    }

    @Test
    void preservesQuotedTextCommentsAndParameterBindingsInsideDynamicAggregation() throws Exception {
        Migration migration = migrate("""
                <select id="query" resultType="map">
                    SELECT GROUP_CONCAT(DISTINCT CASE WHEN label != ') GROUP_CONCAT('
                        <!-- keep ) and PERIOD_DIFF( text -->
                        <if test="includeExtra and marker == &quot;)&quot;">AND amount &gt; #{threshold}</if>
                        THEN label END) AS labels
                    FROM sample_detail WHERE tenant_id = #{tenantId}
                </select>
                """);

        assertThat(migration.result().manualReviewItems()).isEmpty();
        assertThat(migration.sql()).contains("<!-- keep ) and PERIOD_DIFF( text -->", "') GROUP_CONCAT('");
        BoundSql bound = bound(migration.output(), Map.of("includeExtra", true, "marker", ")", "threshold", 4, "tenantId", 7));
        assertThat(bound.getParameterMappings()).extracting(mapping -> mapping.getProperty())
                .containsExactly("threshold", "threshold", "tenantId");
        assertThat(bound.getSql()).contains("AND amount > ?");
        BoundSql excluded = bound(migration.output(), Map.of("includeExtra", false, "marker", ")", "tenantId", 7));
        assertThat(excluded.getParameterMappings()).extracting(mapping -> mapping.getProperty()).containsExactly("tenantId");
    }

    @Test
    void keepsCrossMapperIncludesAndUnbalancedDynamicExpressionsForReview() throws Exception {
        String xml = """
                <mapper namespace="com.example.SampleMapper">
                    <select id="query" resultType="map">
                        SELECT PERIOD_DIFF(MAX(CASE WHEN <include refid="com.example.OtherMapper.condition"/>
                            THEN period_code END), MIN(period_code)),
                            GROUP_CONCAT(<if test="enabled">COALESCE(</if>label<if test="enabled">, 'empty')</if>)
                        FROM sample_detail
                    </select>
                </mapper>
                """;
        Path input = root.resolve("SampleMapper.xml");
        Files.writeString(input, xml);
        MapperRewriteResult result = new MapperXmlRewriter().rewrite(input, input.toString(), false,
                new MySqlToDmSqlConverter());
        assertThat(result.manualReviewItems()).isNotEmpty();
        assertThat(Files.readString(input)).isEqualTo(xml);
    }

    private Migration migrate(String content) throws Exception {
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.SampleMapper">
                %s
                </mapper>
                """.formatted(content);
        Path source = root.resolve("mapper/SampleMapper.xml");
        Path output = root.resolve("mapper-dm/SampleMapper.xml");
        Files.createDirectories(source.getParent());
        Files.createDirectories(output.getParent());
        Files.writeString(source, xml);
        Files.writeString(output, xml);
        read(source);
        MapperRewriteResult result = new MapperXmlRewriter().rewrite(output, output.toString(), true,
                new MySqlToDmSqlConverter());
        assertThat(Files.readString(source)).isEqualTo(xml);
        read(output);
        return new Migration(result, output, Files.readString(output));
    }

    private Configuration read(Path path) throws Exception {
        Configuration configuration = new Configuration();
        try (var input = Files.newInputStream(path)) {
            new XMLMapperBuilder(input, configuration, path.toString(), configuration.getSqlFragments()).parse();
        }
        return configuration;
    }

    private BoundSql bound(Path path, Map<String, Object> args) throws Exception {
        return read(path).getMappedStatement("com.example.SampleMapper.query").getBoundSql(args);
    }

    private record Migration(MapperRewriteResult result, Path output, String sql) {
    }
}
