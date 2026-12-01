package com.github.dmadapter.sql;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class UnixEpochHourConversionTest {
    private final MySqlToDmSqlConverter converter = new MySqlToDmSqlConverter();
    private final String expression =
            "DATE_FORMAT(CONVERT_TZ(FROM_UNIXTIME(e.event_time), @@session.time_zone, '+08:00'), '%k')";

    @Test
    void rewritesOnlySqlCodeAndKeepsTheUnixSecondsGuard() {
        String comment = "-- " + expression + "\n";
        String literal = "'" + expression.replace("'", "''") + "'";
        String sql = comment + "SELECT " + expression + ", " + literal + " FROM sample_events e";

        var result = converter.convertUnixEpochHour(sql);

        assertThat(result.appliedRules()).containsExactly(MySqlToDmSqlConverter.MYSQL_UNIX_EPOCH_HOUR_RULE);
        assertThat(result.convertedSql()).isEqualTo(comment
                + "SELECT CASE WHEN e.event_time BETWEEN 0 AND 32536771199 THEN "
                + "DATE_FORMAT(DATEADD(SECOND, e.event_time, TIMESTAMP '1970-01-01 08:00:00'), '%k') END, "
                + literal + " FROM sample_events e");
        assertThat(converter.convertUnixEpochHour(result.convertedSql()).changed()).isFalse();
        assertThat(converter.convert("SELECT " + expression).manualReviewRequired()).isTrue();
    }

    @Test
    void retainsUnprovenOffsetsAndTimestampExpressions() {
        List.of(
                expression.replace("+08:00", "+08:60"),
                expression.replace("+08:00", "+14:01"),
                expression.replace("+08:00", "Etc/UTC"),
                expression.replace("e.event_time", "e.event_time / 1000"),
                expression.replace("@@session.time_zone", "@@global.time_zone"),
                "sample_schema . " + expression,
                expression.replace("'%k'", "'%K'")
        ).forEach(unsupported -> {
            var result = converter.convertUnixEpochHour("SELECT " + unsupported);
            assertThat(result.changed()).as(unsupported).isFalse();
            assertThat(result.convertedSql()).isEqualTo("SELECT " + unsupported);
        });
    }
}
