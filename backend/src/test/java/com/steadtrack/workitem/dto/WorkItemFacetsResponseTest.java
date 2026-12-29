package com.steadtrack.workitem.dto;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

/**
 * facets 响应序列化契约：全局 Long→String 下，{@code count} 仍须是 JSON 数字。
 *
 * <p>回归背景：{@code count} 曾是字符串（"3"），前端 facets 映射只接受 number，
 * 导致所有筛选项计数退化为 0。</p>
 */
class WorkItemFacetsResponseTest {

    private static ObjectMapper globalMapper() {
        return new Jackson2ObjectMapperBuilder()
                .serializerByType(Long.class, ToStringSerializer.instance)
                .serializerByType(Long.TYPE, ToStringSerializer.instance)
                .build();
    }

    @Test
    void countSerializesAsJsonNumberDespiteGlobalLongToString() throws Exception {
        WorkItemFacetsResponse response = new WorkItemFacetsResponse(
                List.of(new FacetValue("支付", 3L)),
                List.of(new FacetValue("前端", 8L)));

        String json = globalMapper().writeValueAsString(response);

        assertThat(json).contains("\"count\":3").contains("\"count\":8");
        assertThat(json).doesNotContain("\"count\":\"3\"");
    }

    @Test
    void valueAndCountAccessors() {
        FacetValue value = new FacetValue("支付", 3L);

        assertThat(value.value()).isEqualTo("支付");
        assertThat(value.count()).isEqualTo(3L);
    }
}
