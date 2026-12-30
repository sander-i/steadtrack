// SPDX-License-Identifier: MIT
package com.steadtrack.common.mybatis;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 自动填充审计时间：插入时写 createdAt/updatedAt，更新时刷新 updatedAt。
 *
 * <p>业务时区以 {@code steadtrack.timezone} 为准（默认 Asia/Shanghai），
 * 不使用 JVM 默认时区，避免部署环境漂移。</p>
 */
@Component
public class MetaObjectHandlerImpl implements MetaObjectHandler {

    private final ZoneId zoneId;

    public MetaObjectHandlerImpl(@Value("${steadtrack.timezone:Asia/Shanghai}") String timezone) {
        this.zoneId = ZoneId.of(timezone);
    }

    @Override
    public void insertFill(MetaObject metaObject) {
        OffsetDateTime now = OffsetDateTime.now(zoneId);
        if (getFieldValByName("createdAt", metaObject) == null) {
            setFieldValByName("createdAt", now, metaObject);
        }
        if (getFieldValByName("updatedAt", metaObject) == null) {
            setFieldValByName("updatedAt", now, metaObject);
        }
    }

    @Override
    public void updateFill(MetaObject metaObject) {
        // 更新时实体的 updatedAt 通常已非空，strictUpdateFill 不会覆盖，必须显式赋值。
        setFieldValByName("updatedAt", OffsetDateTime.now(zoneId), metaObject);
    }
}