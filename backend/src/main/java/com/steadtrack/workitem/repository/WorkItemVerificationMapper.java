// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.workitem.domain.VerificationStatsRow;
import com.steadtrack.workitem.domain.WorkItemVerification;
import com.steadtrack.workitem.domain.WorkItemVerificationViewRow;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * {@code work_item_verification} 数据访问（STEADTRACK-20）。
 *
 * <p>只提供插入（{@link BaseMapper#insert}）与查询：验证记录不可修改/删除。</p>
 */
@Mapper
public interface WorkItemVerificationMapper extends BaseMapper<WorkItemVerification> {

    /**
     * 工作项最近一次进入指定状态的事件时间；用于计算验收时长。
     *
     * <p>调用时机在写入本次验证事件之前，因此取到的就是「本次进入待验证」的时间。
     * 数据异常（无事件）时返回 {@code null}，由服务层退化为「当前时间、时长为 0」。</p>
     */
    @Select("""
            SELECT at FROM work_item_event
             WHERE item_id = #{itemId}
               AND field = 'state_id'
               AND new_value = CAST(#{stateId} AS text)
             ORDER BY at DESC, id DESC
             LIMIT 1
            """)
    OffsetDateTime findLatestStateEnteredAt(@Param("itemId") long itemId,
            @Param("stateId") long stateId);

    /**
     * 验证记录分页（时间倒序），JOIN 验证人展示字段。
     */
    @Select("""
            SELECT v.id, v.item_id, v.verifier_id,
                   u.display_name AS verifier_name, u.avatar_url AS verifier_avatar_url,
                   v.conclusion, v.environment, v.verified_version, v.note, v.evidence_url,
                   v.state_id, v.entered_at, v.duration_seconds, v.created_at
              FROM work_item_verification v
              JOIN app_user u ON u.id = v.verifier_id
             WHERE v.item_id = #{itemId}
             ORDER BY v.created_at DESC, v.id DESC
             LIMIT #{limit} OFFSET #{offset}
            """)
    List<WorkItemVerificationViewRow> pageByItemId(@Param("itemId") long itemId,
            @Param("limit") int limit,
            @Param("offset") long offset);

    /**
     * 验证记录总数。
     */
    @Select("SELECT count(*) FROM work_item_verification WHERE item_id = #{itemId}")
    long countByItemId(@Param("itemId") long itemId);

    /**
     * 项目级验收统计：总数、通过数、平均验收时长（秒）。
     *
     * <p>时间区间左闭右开（{@code created_at}）；{@code from/toExclusive} 为空表示不限。</p>
     */
    @Select("""
            <script>
            SELECT count(*) AS total,
                   count(*) FILTER (WHERE conclusion = 'PASS') AS passed,
                   COALESCE(avg(duration_seconds), 0) AS avg_duration_seconds
              FROM work_item_verification
             WHERE project_id = #{projectId}
            <if test="from != null">
               AND created_at &gt;= #{from}
            </if>
            <if test="toExclusive != null">
               AND created_at &lt; #{toExclusive}
            </if>
            </script>
            """)
    VerificationStatsRow stats(@Param("projectId") long projectId,
            @Param("from") OffsetDateTime from,
            @Param("toExclusive") OffsetDateTime toExclusive);
}
