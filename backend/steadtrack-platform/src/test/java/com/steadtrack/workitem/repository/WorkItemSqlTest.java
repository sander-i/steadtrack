package com.steadtrack.workitem.repository;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 排序 SQL 片段单测：状态排序先按类别分组（todo → doing → done → canceled），
 * 再按状态列顺序，避免不同类别的状态按 sort 序号交错。
 */
class WorkItemSqlTest {

    private static final String STATE_CATEGORY_ORDER =
            "CASE ws.category WHEN 'todo' THEN 0 WHEN 'doing' THEN 1 "
                    + "WHEN 'done' THEN 2 WHEN 'canceled' THEN 3 ELSE 4 END";

    @Test
    void listStateSortGroupsByCategoryBeforeConfiguredSortOrder() {
        assertThat(WorkItemSql.ORDER_BY)
                .contains(STATE_CATEGORY_ORDER)
                .contains("ws.sort")
                .contains("ws.id")
                .doesNotContain("<when test=\"q.sortField == 'state'\">ws.sort</when>");
    }

    @Test
    void boardStateOrderGroupsByCategoryBeforeConfiguredSortOrder() {
        assertThat(WorkItemSql.BOARD_ORDER_BY)
                .contains("ORDER BY\n" + STATE_CATEGORY_ORDER + " ASC")
                .contains("ws.sort ASC, ws.id ASC");
    }
}
