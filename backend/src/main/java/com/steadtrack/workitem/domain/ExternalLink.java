// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 工作项外链（表 {@code external_link}，V1 + V15 扩展枚举）。
 *
 * <p>{@code metadata} 按 jsonb 存储，Mapper 读写均显式使用 {@code ::text} /
 * {@code CAST(... AS jsonb)}；本实体仅承载原始 JSON 文本。</p>
 */
@Getter
@Setter
@TableName("external_link")
public class ExternalLink {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long itemId;

    /** git / github / gitlab / ci / im / other / docmost。 */
    private String system;

    /** commit / branch / pull_request / merge_request / pipeline / issue / message / other / document。 */
    private String linkType;

    private String externalId;

    private String url;

    private String title;

    /** JSON 对象文本；写入时转 jsonb。 */
    private String metadata;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;
}
