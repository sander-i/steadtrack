package com.steadtrack.user.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.user.api.UserPreferencePort;
import com.steadtrack.user.domain.UserPreferenceRow;
import com.steadtrack.user.repository.UserPreferenceMapper;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * 用户偏好 JSON 校验与部分覆盖语义单测（FR-LIST-01）。
 */
class UserPreferenceServiceTest {

    private UserPreferenceMapper mapper;
    private ObjectMapper objectMapper;
    private UserPreferenceService service;

    @BeforeEach
    void setUp() {
        mapper = Mockito.mock(UserPreferenceMapper.class);
        objectMapper = new ObjectMapper();
        service = new UserPreferenceService(mapper, objectMapper);
    }

    @Test
    void returnsEmptyObjectsWhenNoRecord() {
        when(mapper.findByUserId(7L)).thenReturn(null);
        UserPreferencePort.UserPreferenceView view = service.get(7L);
        assertThat(view.listColumns().isObject()).isTrue();
        assertThat(view.listColumns().size()).isZero();
        assertThat(view.boardSettings().isObject()).isTrue();
        assertThat(view.boardSettings().size()).isZero();
        assertThat(view.extra().isObject()).isTrue();
        assertThat(view.extra().size()).isZero();
        assertThat(view.updatedAt()).isNull();
    }

    @Test
    void rejectsNonObjectValuesWith1001() {
        ObjectNode valid = objectMapper.createObjectNode();
        assertValidationFailure(new UserPreferencePort.PreferencePatch(
                objectMapper.createArrayNode(), true, valid, false, valid, false));
        assertValidationFailure(new UserPreferencePort.PreferencePatch(
                objectMapper.getNodeFactory().textNode("x"), true, valid, false, valid, false));
        assertValidationFailure(new UserPreferencePort.PreferencePatch(
                null, true, valid, false, valid, false));
        assertValidationFailure(new UserPreferencePort.PreferencePatch(
                valid, false, objectMapper.createArrayNode(), true, valid, false));
        assertValidationFailure(new UserPreferencePort.PreferencePatch(
                valid, false, valid, false, objectMapper.createArrayNode(), true));
        assertValidationFailure(new UserPreferencePort.PreferencePatch(
                valid, false, valid, false, null, true));
    }

    @Test
    void rejectsObjectLargerThanEightKilobytes() {
        ObjectNode huge = objectMapper.createObjectNode();
        huge.put("blob", "x".repeat(9 * 1024));
        ObjectNode empty = objectMapper.createObjectNode();
        assertValidationFailure(new UserPreferencePort.PreferencePatch(
                huge, true, empty, false, empty, false));
        assertValidationFailure(new UserPreferencePort.PreferencePatch(
                empty, false, empty, false, huge, true));
    }

    @Test
    void updatesOnlyProvidedKeyAndKeepsOther() {
        UserPreferenceRow existing = row("{\"order\":[\"title\"]}", "{\"swimlane\":\"none\"}",
                "{\"notifications\":{\"COMMENTED\":false}}");
        UserPreferenceRow after = row("{\"order\":[\"title\"]}", "{\"swimlane\":\"assignee\"}",
                "{\"notifications\":{\"COMMENTED\":false}}");
        when(mapper.findByUserId(7L)).thenReturn(existing, after);

        ObjectNode board = objectMapper.createObjectNode();
        board.put("swimlane", "assignee");
        UserPreferencePort.UserPreferenceView view = service.update(7L,
                new UserPreferencePort.PreferencePatch(null, false, board, true, null, false));

        ArgumentCaptor<String> listCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> boardCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> extraCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).upsert(eq(7L), listCaptor.capture(), boardCaptor.capture(),
                extraCaptor.capture());
        assertThat(listCaptor.getValue()).isEqualTo("{\"order\":[\"title\"]}");
        assertThat(boardCaptor.getValue()).isEqualTo("{\"swimlane\":\"assignee\"}");
        // 未传 extra 时沿用当前值，不能清空。
        assertThat(extraCaptor.getValue()).isEqualTo("{\"notifications\":{\"COMMENTED\":false}}");
        assertThat(view.boardSettings().path("swimlane").asText()).isEqualTo("assignee");
    }

    @Test
    void createsRowWithEmptyObjectWhenNothingProvided() {
        when(mapper.findByUserId(anyLong())).thenReturn(null);
        UserPreferenceRow saved = row("{}", "{}", "{}");
        when(mapper.findByUserId(9L)).thenReturn(null, saved);

        service.update(9L, null);

        ArgumentCaptor<String> listCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> boardCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> extraCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).upsert(eq(9L), listCaptor.capture(), boardCaptor.capture(),
                extraCaptor.capture());
        assertThat(listCaptor.getValue()).isEqualTo("{}");
        assertThat(boardCaptor.getValue()).isEqualTo("{}");
        assertThat(extraCaptor.getValue()).isEqualTo("{}");
    }

    @Test
    void overwritesProvidedObjectWholesale() {
        UserPreferenceRow existing = row("{\"a\":1}", "{}", "{}");
        UserPreferenceRow after = row("{\"b\":2}", "{}", "{}");
        when(mapper.findByUserId(11L)).thenReturn(existing, after);

        ObjectNode list = objectMapper.createObjectNode();
        list.put("b", 2);
        service.update(11L,
                new UserPreferencePort.PreferencePatch(list, true, null, false, null, false));

        ArgumentCaptor<String> listCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).upsert(eq(11L), listCaptor.capture(), anyString(), anyString());
        assertThat(listCaptor.getValue()).isEqualTo("{\"b\":2}");
    }

    @Test
    void getExtraParsesNotificationsObject() {
        when(mapper.findByUserId(5L)).thenReturn(row("{}", "{}",
                "{\"notifications\":{\"ASSIGNED\":false}}"));

        JsonNode extra = service.getExtra(5L);

        assertThat(extra.path("notifications").path("ASSIGNED").asBoolean(true)).isFalse();
    }

    @Test
    void getExtraReturnsEmptyObjectWhenNoRecord() {
        when(mapper.findByUserId(6L)).thenReturn(null);
        assertThat(service.getExtra(6L).isObject()).isTrue();
        assertThat(service.getExtra(6L).size()).isZero();
    }

    @Test
    void updatesExtraWithoutTouchingListColumnsAndBoardSettings() {
        UserPreferenceRow existing = row("{\"order\":[\"title\"]}", "{\"swimlane\":\"none\"}", "{}");
        UserPreferenceRow after = row("{\"order\":[\"title\"]}", "{\"swimlane\":\"none\"}",
                "{\"notifications\":{\"COMMENTED\":false}}");
        when(mapper.findByUserId(13L)).thenReturn(existing, after);

        ObjectNode extra = objectMapper.createObjectNode();
        extra.putObject("notifications").put("COMMENTED", false);
        UserPreferencePort.UserPreferenceView view = service.update(13L,
                new UserPreferencePort.PreferencePatch(null, false, null, false, extra, true));

        ArgumentCaptor<String> listCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> boardCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> extraCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).upsert(eq(13L), listCaptor.capture(), boardCaptor.capture(),
                extraCaptor.capture());
        assertThat(listCaptor.getValue()).isEqualTo("{\"order\":[\"title\"]}");
        assertThat(boardCaptor.getValue()).isEqualTo("{\"swimlane\":\"none\"}");
        assertThat(extraCaptor.getValue()).isEqualTo("{\"notifications\":{\"COMMENTED\":false}}");
        assertThat(view.extra().path("notifications").path("COMMENTED").asBoolean(true)).isFalse();
    }

    /**
     * extra 与其他两列互不影响（双向）：改 extra 不动另外两列（上一个用例），
     * 改 listColumns / boardSettings 也不能把 extra 清空。
     *
     * <p>这是「只改看板设置却把通知偏好清空」这类回归的守门用例。</p>
     */
    @Test
    void updatingOtherColumnsNeverClearsExtra() {
        String extraJson = "{\"notifications\":{\"ASSIGNED\":false}}";

        // 只改 listColumns：extra 原样保留。
        UserPreferenceRow listBefore = row("{\"order\":[\"title\"]}", "{\"swimlane\":\"none\"}",
                extraJson);
        UserPreferenceRow listAfter = row("{\"hidden\":[\"dueDate\"]}", "{\"swimlane\":\"none\"}",
                extraJson);
        when(mapper.findByUserId(21L)).thenReturn(listBefore, listAfter);
        ObjectNode list = objectMapper.createObjectNode();
        list.putArray("hidden").add("dueDate");
        service.update(21L,
                new UserPreferencePort.PreferencePatch(list, true, null, false, null, false));

        ArgumentCaptor<String> listCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> boardCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> extraCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).upsert(eq(21L), listCaptor.capture(), boardCaptor.capture(),
                extraCaptor.capture());
        assertThat(extraCaptor.getValue()).isEqualTo(extraJson);
        assertThat(boardCaptor.getValue()).isEqualTo("{\"swimlane\":\"none\"}");

        // 只改 boardSettings：listColumns 与 extra 都保留。
        UserPreferenceRow boardBefore = row("{\"order\":[\"title\"]}", "{\"swimlane\":\"none\"}",
                extraJson);
        UserPreferenceRow boardAfter = row("{\"order\":[\"title\"]}",
                "{\"swimlane\":\"assignee\"}", extraJson);
        when(mapper.findByUserId(22L)).thenReturn(boardBefore, boardAfter);
        ObjectNode board = objectMapper.createObjectNode();
        board.put("swimlane", "assignee");
        service.update(22L,
                new UserPreferencePort.PreferencePatch(null, false, board, true, null, false));

        ArgumentCaptor<String> listCaptor2 = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> boardCaptor2 = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> extraCaptor2 = ArgumentCaptor.forClass(String.class);
        verify(mapper).upsert(eq(22L), listCaptor2.capture(), boardCaptor2.capture(),
                extraCaptor2.capture());
        assertThat(listCaptor2.getValue()).isEqualTo("{\"order\":[\"title\"]}");
        assertThat(extraCaptor2.getValue()).isEqualTo(extraJson);
    }

    private void assertValidationFailure(UserPreferencePort.PreferencePatch patch) {
        assertThatThrownBy(() -> service.update(7L, patch))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    private static UserPreferenceRow row(String listColumns, String boardSettings, String extra) {
        UserPreferenceRow row = new UserPreferenceRow();
        row.setUserId(7L);
        row.setListColumns(listColumns);
        row.setBoardSettings(boardSettings);
        row.setExtra(extra);
        row.setUpdatedAt(OffsetDateTime.now());
        return row;
    }
}
