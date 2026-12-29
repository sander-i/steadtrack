// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.workitem.domain.WorkItemEvent;
import com.steadtrack.workitem.repository.WorkItemEventMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 工作项事件写入（架构设计 §5.5）。
 *
 * <p>独立 Bean：命令服务通过代理调用，保证事务语义清晰；{@code REQUIRED}
 * 传播随外层事务提交/回滚，事件写失败时工作项更新整体回滚。</p>
 */
@Service
public class WorkItemEventService {

    private final WorkItemEventMapper workItemEventMapper;

    public WorkItemEventService(WorkItemEventMapper workItemEventMapper) {
        this.workItemEventMapper = workItemEventMapper;
    }

    /**
     * 追加一条事件。
     *
     * @param itemId   工作项 ID
     * @param field    字段名（数据库列名）或生命周期事件
     * @param oldValue 旧值（文本化，可空）
     * @param newValue 新值（文本化，可空）
     * @param actorId  操作人用户 ID
     * @return 事件 ID（{@code work_item_event.id}），供通知 dedupe_key 区分不同次操作
     */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public long append(long itemId, String field, String oldValue, String newValue, long actorId) {
        WorkItemEvent event = new WorkItemEvent();
        event.setItemId(itemId);
        event.setField(field);
        event.setOldValue(oldValue);
        event.setNewValue(newValue);
        event.setActorId(actorId);
        // at 由数据库默认 clock_timestamp() 生成，插入时不传。
        workItemEventMapper.insert(event);
        return event.getId();
    }
}