package com.steadtrack.workitem.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/**
 * 筛选/排序/分页参数解析单测（FR-ITEM-09 / FR-ITEM-10 / FR-BOARD）。
 */
class WorkItemFilterParserTest {

    @Test
    void parsesRepeatedAndCommaSeparatedMultiValues() {
        MultiValueMap<String, String> params = params();
        params.add("type", "BUG");
        params.add("type", "TASK,REQUIREMENT");
        params.add("state", "1,2");
        params.add("state", "2");
        params.add("assignee", "5");
        params.add("assignee", "none");
        params.add("module", "core");
        params.add("module", "none");
        params.add("priority", "P0,P1");
        params.add("label", "backend");
        params.add("label", "urgent");

        WorkItemFilterParser.ListQuery parsed = WorkItemFilterParser.parseList(params);
        var filter = parsed.filter();
        assertThat(filter.getTypes()).containsExactly("BUG", "TASK", "REQUIREMENT");
        assertThat(filter.getStateIds()).containsExactly(1L, 2L);
        assertThat(filter.getAssigneeIds()).containsExactly(5L);
        assertThat(filter.isAssigneeNone()).isTrue();
        assertThat(filter.getModules()).containsExactly("core");
        assertThat(filter.isModuleNone()).isTrue();
        assertThat(filter.getPriorities()).containsExactly("P0", "P1");
        assertThat(filter.getLabels()).containsExactly("backend", "urgent");
    }

    @Test
    void defaultsToUpdatedAtDescAndPageOneSizeTwenty() {
        WorkItemFilterParser.ListQuery parsed =
                WorkItemFilterParser.parseList(params());
        assertThat(parsed.filter().getSortField()).isEqualTo("updatedAt");
        assertThat(parsed.filter().getSortDirection()).isEqualTo("desc");
        assertThat(parsed.page()).isEqualTo(1);
        assertThat(parsed.size()).isEqualTo(20);
        assertThat(parsed.filter().getLimit()).isEqualTo(20);
        assertThat(parsed.filter().getOffset()).isZero();
    }

    @Test
    void parsesBoardStateFilter() {
        MultiValueMap<String, String> params = params();
        params.add("state", "7");
        params.add("state", "8,9");
        WorkItemFilterParser.BoardQuery board = WorkItemFilterParser.parseBoard(params);
        assertThat(board.filter().getStateIds()).containsExactly(7L, 8L, 9L);
    }

    @Test
    void appliesPerFieldDefaultDirectionAndExplicitOverride() {
        assertThat(parseSort("updatedAt").getSortDirection()).isEqualTo("desc");
        assertThat(parseSort("createdAt").getSortDirection()).isEqualTo("desc");
        assertThat(parseSort("priority").getSortDirection()).isEqualTo("asc");
        assertThat(parseSort("dueDate").getSortDirection()).isEqualTo("asc");
        assertThat(parseSort("itemKey").getSortDirection()).isEqualTo("asc");
        assertThat(parseSort("state").getSortDirection()).isEqualTo("asc");
        assertThat(parseSort("priority,desc").getSortDirection()).isEqualTo("desc");
        assertThat(parseSort("dueDate,DESC").getSortDirection()).isEqualTo("desc");
        assertThat(parseSort("itemKey,desc").getSortDirection()).isEqualTo("desc");
        assertThat(parseSort("state,DESC").getSortDirection()).isEqualTo("desc");
    }

    @Test
    void acceptsItemKeyAndStateSortForList() {
        assertThat(parseSort("itemKey,asc").getSortField()).isEqualTo("itemKey");
        assertThat(parseSort("itemKey,asc").getSortDirection()).isEqualTo("asc");
        assertThat(parseSort("state,desc").getSortField()).isEqualTo("state");
        assertThat(parseSort("state,desc").getSortDirection()).isEqualTo("desc");
    }

    @Test
    void convertsCreatedDateRangeToShanghaiDayBoundaries() {
        MultiValueMap<String, String> params = params();
        params.add("createdFrom", "2026-12-01");
        params.add("createdTo", "2026-12-02");
        var filter = WorkItemFilterParser.parseList(params).filter();
        assertThat(filter.getCreatedFrom().toString())
                .isEqualTo("2026-12-01T00:00+08:00");
        assertThat(filter.getCreatedToExclusive().toString())
                .isEqualTo("2026-12-03T00:00+08:00");
    }

    @Test
    void parsesPendingVerificationBoolean() {
        MultiValueMap<String, String> params = params();
        params.add("pendingVerification", "true");
        assertThat(WorkItemFilterParser.parseList(params).filter().getPendingVerification())
                .isTrue();

        MultiValueMap<String, String> falseParams = params();
        falseParams.add("pendingVerification", "FALSE");
        assertThat(WorkItemFilterParser.parseList(falseParams).filter().getPendingVerification())
                .isFalse();

        MultiValueMap<String, String> bad = params();
        bad.add("pendingVerification", "yes");
        assertThatThrownBy(() -> WorkItemFilterParser.parseList(bad))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void escapesLikeWildcardsInKeyword() {
        MultiValueMap<String, String> params = params();
        params.add("q", "  100%_done  ");
        var filter = WorkItemFilterParser.parseList(params).filter();
        assertThat(filter.getQ()).isEqualTo("100\\%\\_done");
    }

    @Test
    void boardParsesSwimlaneAndColumnSort() {
        MultiValueMap<String, String> params = params();
        params.add("swimlane", "assignee");
        params.add("sort", "priority");
        WorkItemFilterParser.BoardQuery board = WorkItemFilterParser.parseBoard(params);
        assertThat(board.swimlane()).isEqualTo("assignee");
        assertThat(board.filter().getSortField()).isEqualTo("priority");
        assertThat(board.filter().getSortDirection()).isEqualTo("asc");

        assertThat(WorkItemFilterParser.parseBoard(params()).swimlane()).isEqualTo("none");
    }

    @Test
    void rejectsInvalidFilterValuesWith1001() {
        assertInvalid("type", "FOO");
        assertInvalid("state", "abc");
        assertInvalid("state", "0");
        assertInvalid("assignee", "oops");
        assertInvalid("priority", "P9");
        assertInvalid("overdue", "maybe");
        assertInvalid("createdFrom", "2026/12/01");
        assertInvalid("dueTo", "not-a-date");
    }

    @Test
    void rejectsInvalidSortAndPagingWith1001() {
        assertInvalid("sort", "title,asc");
        assertInvalid("sort", "priority,sideways");
        assertInvalid("sort", "priority,asc,extra");
        assertInvalid("page", "0");
        assertInvalid("page", "x");
        assertInvalid("size", "0");
        assertInvalid("size", "101");
    }

    @Test
    void rejectsInvalidBoardParametersWith1001() {
        MultiValueMap<String, String> swimlane = params();
        swimlane.add("swimlane", "state");
        assertThatThrownBy(() -> WorkItemFilterParser.parseBoard(swimlane))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        MultiValueMap<String, String> sort = params();
        sort.add("sort", "createdAt");
        assertThatThrownBy(() -> WorkItemFilterParser.parseBoard(sort))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        // 列表新增的排序字段不进看板白名单（看板列内顺序另定）。
        assertThatThrownBy(() -> WorkItemFilterParser.parseBoard(sortParams("itemKey,asc")))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> WorkItemFilterParser.parseBoard(sortParams("state,asc")))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    private static MultiValueMap<String, String> sortParams(String sort) {
        MultiValueMap<String, String> params = params();
        params.add("sort", sort);
        return params;
    }

    private static com.steadtrack.workitem.domain.WorkItemQuery parseSort(String sort) {
        return WorkItemFilterParser.parseList(sortParams(sort)).filter();
    }

    private static void assertInvalid(String name, String value) {
        MultiValueMap<String, String> params = params();
        params.add(name, value);
        assertThatThrownBy(() -> WorkItemFilterParser.parseList(params))
                .as("%s=%s 应当 1001", name, value)
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    private static MultiValueMap<String, String> params() {
        return new LinkedMultiValueMap<>();
    }
}