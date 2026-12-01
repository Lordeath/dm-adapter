package com.github.dmadapter.mybatis;

import com.github.dmadapter.core.SqlChange;

import java.util.List;
import java.util.Set;

record MapperRewriteResult(
        List<SqlChange> automaticConversions,
        List<SqlChange> manualReviewItems,
        List<String> warnings,
        Set<String> matchedUnixEpochHourMethods
) {
    MapperRewriteResult {
        automaticConversions = List.copyOf(automaticConversions == null ? List.of() : automaticConversions);
        manualReviewItems = List.copyOf(manualReviewItems == null ? List.of() : manualReviewItems);
        warnings = List.copyOf(warnings == null ? List.of() : warnings);
        matchedUnixEpochHourMethods = Set.copyOf(matchedUnixEpochHourMethods);
    }
}
