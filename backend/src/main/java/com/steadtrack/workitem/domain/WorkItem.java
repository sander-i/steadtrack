// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.steadtrack.common.mybatis.BaseEntity;
import com.steadtrack.common.mybatis.typehandler.StringArrayTypeHandler;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 工作项实体（表 {@code work_item}，V1 + V4）。
 *
 * <p>软删除不走 MyBatis-Plus 全局逻辑删除，查询显式带 {@code deleted_at IS NULL}
 * （架构设计 §5.7.1）。{@code labels} 为 PostgreSQL {@code text[]}，用
 * {@link StringArrayTypeHandler} 映射；{@code autoResultMap = true} 让自定义 SQL
 * 也能复用该类型处理器。</p>
 */
@Getter
@Setter
@TableName(value = "work_item", autoResultMap = true)
public class WorkItem extends BaseEntity {

    private Long projectId;

    /** 项目内序号（从 1 起，永不复用）。 */
    private Long seq;

    /** 全局唯一编号 {@code KEY-序号}。 */
    private String itemKey;

    /** REQUIREMENT / BUG / TASK。 */
    private String type;

    private Long parentId;

    private String title;

    private String description;

    private Long stateId;

    /** P0 / P1 / P2 / P3。 */
    private String priority;

    /** BUG 必填：blocker / critical / major / minor。 */
    private String severity;

    /** 仅 BUG 可填（V4）。 */
    private String affectedScope;

    /** 仅 BUG 可填（V4）。 */
    private String fixVersion;

    private Long assigneeId;

    /** 所属迭代（V9，M3-2 I-03），可空。 */
    private Long iterationId;

    /** 关联里程碑（V9，M3-2 I-03），可空。 */
    private Long milestoneId;

    private Long reporterId;

    private String module;

    /** 标签数组；数据库 NOT NULL DEFAULT '{}'。 */
    @TableField(typeHandler = StringArrayTypeHandler.class)
    private String[] labels;

    private BigDecimal estimateHours;

    private LocalDate startDate;

    private LocalDate dueDate;

    /** 进入 done 类别的时间（冗余加速列）；离开 done 置 NULL。 */
    private OffsetDateTime closedAt;
}