// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.workitem.domain.ExternalLink;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code external_link} 数据访问（STEADTRACK-33）。
 *
 * <p>jsonb 列统一 {@code ::text} 读出、{@code CAST(... AS jsonb)} 写入，与
 * {@code UserPreferenceMapper} 保持一致。去重依赖唯一索引
 * {@code uk_external_link (item_id, system, external_id)}。</p>
 */
@Mapper
public interface ExternalLinkMapper extends BaseMapper<ExternalLink> {

    /**
     * 读取工作项全部外链，按首次创建顺序（created_at, id）排序。
     */
    @Select("""
            SELECT id, item_id, system, link_type, external_id, url, title,
                   metadata::text AS metadata, created_at, updated_at
              FROM external_link
             WHERE item_id = #{itemId}
             ORDER BY created_at ASC, id ASC
            """)
    List<ExternalLink> findByItemId(@Param("itemId") long itemId);

    /**
     * 读取工作项下指定系统与外部标识的外链；不存在返回 null。
     */
    @Select("""
            SELECT id, item_id, system, link_type, external_id, url, title,
                   metadata::text AS metadata, created_at, updated_at
              FROM external_link
             WHERE item_id = #{itemId}
               AND system = #{system}
               AND external_id = #{externalId}
            """)
    ExternalLink findByItemAndExternalId(@Param("itemId") long itemId,
            @Param("system") String system,
            @Param("externalId") String externalId);

    /**
     * 幂等插入：唯一冲突时不插入。写入后若发生冲突，调用方需重新查询。
     */
    @Insert("""
            INSERT INTO external_link
                (item_id, system, link_type, external_id, url, title, metadata,
                 created_at, updated_at)
            VALUES (#{itemId}, #{system}, #{linkType}, #{externalId}, #{url}, #{title},
                    CAST(#{metadata} AS jsonb), now(), now())
            ON CONFLICT (item_id, system, external_id) DO NOTHING
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertIfAbsent(ExternalLink link);

    /**
     * 自动外链已存在时刷新 URL / 回退标题，并合并 metadata 补丁；
     * 已解析（RESOLVED）的标题与状态保持不变，避免同步覆盖真实文档名。
     * 仅允许更新 docmost + DESCRIPTION_AUTO 记录。
     */
    @Update("""
            UPDATE external_link
               SET url = #{url},
                   title = CASE
                       WHEN metadata->>'resolveStatus' = 'RESOLVED' THEN title
                       ELSE #{title}
                   END,
                   metadata = metadata || CAST(#{metadataPatch} AS jsonb),
                   updated_at = now()
             WHERE id = #{id}
               AND system = 'docmost'
               AND metadata->>'source' = 'DESCRIPTION_AUTO'
            """)
    int updateAutoLink(@Param("id") long id,
            @Param("url") String url,
            @Param("title") String title,
            @Param("metadataPatch") String metadataPatch);

    /**
     * 标题解析结果回写：更新 title，并以 jsonb 合并语义写入 metadata 补丁（避免覆盖并发
     * 同步的锚文本/页面标识）；仅作用于自动 docmost 外链。
     */
    @Update("""
            UPDATE external_link
               SET title = #{title},
                   metadata = metadata || CAST(#{metadataPatch} AS jsonb),
                   updated_at = now()
             WHERE id = #{id}
               AND system = 'docmost'
               AND metadata->>'source' = 'DESCRIPTION_AUTO'
            """)
    int updateResolution(@Param("id") long id,
            @Param("title") String title,
            @Param("metadataPatch") String metadataPatch);

    /**
     * 仅合并 metadata 补丁，不改 title（解析失败或刷新失败时保留现有回退/真实标题）。
     */
    @Update("""
            UPDATE external_link
               SET metadata = metadata || CAST(#{metadataPatch} AS jsonb),
                   updated_at = now()
             WHERE id = #{id}
               AND system = 'docmost'
               AND metadata->>'source' = 'DESCRIPTION_AUTO'
            """)
    int updateMetadataOnly(@Param("id") long id,
            @Param("metadataPatch") String metadataPatch);

    /**
     * 删除描述中已不存在的自动外链；非自动来源/其它系统不受影响。
     */
    @Delete("""
            DELETE FROM external_link
             WHERE id = #{id}
               AND system = 'docmost'
               AND metadata->>'source' = 'DESCRIPTION_AUTO'
            """)
    int deleteAutoById(@Param("id") long id);

    /**
     * 读取指定 ID 的外链。
     */
    @Select("""
            SELECT id, item_id, system, link_type, external_id, url, title,
                   metadata::text AS metadata, created_at, updated_at
              FROM external_link
             WHERE id = #{id}
            """)
    ExternalLink findById(@Param("id") long id);

    /**
     * 需要后台重试的自动外链：未删除工作项，状态 PENDING/FAILED，且
     * nextRetryAt 为空或已到期。按 nextRetryAt 升序限制批量，避免单次任务过大。
     */
    @Select("""
            SELECT l.id, l.item_id, l.system, l.link_type, l.external_id, l.url, l.title,
                   l.metadata::text AS metadata, l.created_at, l.updated_at
              FROM external_link l
              JOIN work_item wi ON wi.id = l.item_id
             WHERE wi.deleted_at IS NULL
               AND l.system = 'docmost'
               AND l.metadata->>'source' = 'DESCRIPTION_AUTO'
               AND (l.metadata->>'resolveStatus' IN ('PENDING', 'FAILED')
                    OR l.metadata->>'resolveStatus' IS NULL)
               AND (l.metadata->>'nextRetryAt' IS NULL
                    OR (l.metadata->>'nextRetryAt')::timestamptz <= now())
             ORDER BY l.metadata->>'nextRetryAt' NULLS FIRST, l.id ASC
             LIMIT #{limit}
            """)
    List<ExternalLink> findDueForRetry(@Param("limit") int limit);

    /**
     * 已解析且超过 TTL 的自动外链，供每日刷新任务重取标题。
     */
    @Select("""
            SELECT l.id, l.item_id, l.system, l.link_type, l.external_id, l.url, l.title,
                   l.metadata::text AS metadata, l.created_at, l.updated_at
              FROM external_link l
              JOIN work_item wi ON wi.id = l.item_id
             WHERE wi.deleted_at IS NULL
               AND l.system = 'docmost'
               AND l.metadata->>'source' = 'DESCRIPTION_AUTO'
               AND l.metadata->>'resolveStatus' = 'RESOLVED'
               AND (l.metadata->>'resolvedAt' IS NULL
                    OR (l.metadata->>'resolvedAt')::timestamptz <= now() - CAST(#{ttlSeconds} AS bigint) * interval '1 second')
             ORDER BY l.id ASC
             LIMIT #{limit}
            """)
    List<ExternalLink> findStaleResolved(@Param("limit") int limit,
            @Param("ttlSeconds") long ttlSeconds);

    /**
     * 存量回填候选：未删除且描述包含指定主机的 URL（大小写不敏感预筛，精确提取由应用层完成）。
     */
    @Select("""
            SELECT id, description
              FROM work_item
             WHERE deleted_at IS NULL
               AND id > #{afterId}
               AND description IS NOT NULL
               AND lower(description) LIKE '%' || lower(#{host}) || '%'
             ORDER BY id ASC
             LIMIT #{limit}
            """)
    List<BackfillRow> findBackfillCandidates(@Param("host") String host,
            @Param("afterId") long afterId,
            @Param("limit") int limit);

    /**
     * 系统操作人 ID：取首个启用中的系统管理员；不存在时回退 0（仍可写事件）。
     */
    @Select("""
            SELECT id
              FROM app_user
             WHERE system_admin = true
               AND deleted_at IS NULL
             ORDER BY id ASC
             LIMIT 1
            """)
    Long findSystemActorId();

    /**
     * 回填候选行（仅需 id 与 description）。
     */
    class BackfillRow {
        private Long id;
        private String description;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }
    }
}
