package com.steadtrack.common.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

class PageResultTest {

    @Test
    void keepsListAndMetadata() {
        PageResult<String> page = new PageResult<>(List.of("a", "b"), 42L, 2, 20);

        assertThat(page.list()).containsExactly("a", "b");
        assertThat(page.total()).isEqualTo(42L);
        assertThat(page.page()).isEqualTo(2);
        assertThat(page.size()).isEqualTo(20);
    }

    @Test
    void nullListBecomesEmptyImmutableList() {
        PageResult<String> page = new PageResult<>(null, 0L, 1, 10);

        assertThat(page.list()).isEmpty();
    }

    @Test
    void emptyFactory() {
        PageResult<String> page = PageResult.empty(1, 50);

        assertThat(page.list()).isEmpty();
        assertThat(page.total()).isZero();
        assertThat(page.page()).isEqualTo(1);
        assertThat(page.size()).isEqualTo(50);
    }

    /**
     * 全局 Long→String 规则下，分页 {@code total} 仍须是 JSON 数字，
     * 否则前端 el-pagination 与算术比较会拿到字符串。
     */
    @Test
    void totalSerializesAsJsonNumberDespiteGlobalLongToString() throws Exception {
        ObjectMapper mapper = new Jackson2ObjectMapperBuilder()
                .serializerByType(Long.class,
                        com.fasterxml.jackson.databind.ser.std.ToStringSerializer.instance)
                .serializerByType(Long.TYPE,
                        com.fasterxml.jackson.databind.ser.std.ToStringSerializer.instance)
                .build();

        String json = mapper.writeValueAsString(new PageResult<>(List.of("a"), 7L, 1, 20));

        assertThat(json).contains("\"total\":7");
        assertThat(json).doesNotContain("\"total\":\"7\"");
    }
}
