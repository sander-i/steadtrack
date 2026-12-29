package com.steadtrack.common.mybatis;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.junit.jupiter.api.Test;

class MetaObjectHandlerImplTest {

    private final MetaObjectHandlerImpl handler = new MetaObjectHandlerImpl("Asia/Shanghai");

    @Test
    void insertFillsCreatedAtAndUpdatedAt() {
        BaseEntity entity = new BaseEntity() {
        };
        MetaObject metaObject = SystemMetaObject.forObject(entity);

        handler.insertFill(metaObject);

        assertThat(entity.getCreatedAt()).isNotNull();
        assertThat(entity.getUpdatedAt()).isNotNull();
        assertThat(entity.getCreatedAt().getOffset().getTotalSeconds()).isEqualTo(8 * 3600);
        assertThat(entity.getUpdatedAt()).isEqualTo(entity.getCreatedAt());
    }

    @Test
    void insertDoesNotOverwriteExplicitTimestamps() {
        BaseEntity entity = new BaseEntity() {
        };
        OffsetDateTime explicit = OffsetDateTime.parse("2020-01-01T00:00:00+08:00");
        entity.setCreatedAt(explicit);
        entity.setUpdatedAt(explicit);
        MetaObject metaObject = SystemMetaObject.forObject(entity);

        handler.insertFill(metaObject);

        assertThat(entity.getCreatedAt()).isEqualTo(explicit);
        assertThat(entity.getUpdatedAt()).isEqualTo(explicit);
    }

    @Test
    void updateAlwaysRefreshesUpdatedAt() {
        BaseEntity entity = new BaseEntity() {
        };
        OffsetDateTime old = OffsetDateTime.parse("2020-01-01T00:00:00+08:00");
        entity.setCreatedAt(old);
        entity.setUpdatedAt(old);
        MetaObject metaObject = SystemMetaObject.forObject(entity);

        handler.updateFill(metaObject);

        assertThat(entity.getUpdatedAt()).isAfter(old);
        assertThat(entity.getCreatedAt()).isEqualTo(old);
    }
}