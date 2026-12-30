// SPDX-License-Identifier: MIT
package com.steadtrack.stats.repository;

/**
 * 统计派生数据的重建 SQL（架构设计 §6.4.3 / §6.5.2）。
 *
 * <p>所有时间边界由 Java 侧按 {@code Asia/Shanghai} 计算后传入；SQL 内只出现
 * {@code AT TIME ZONE 'Asia/Shanghai'} 用于「某时刻属于哪个自然日/月」的展示分桶。</p>
 */
public final class StatsSql {

    private StatsSql() {
    }

    /**
     * 区间全量重建：调用方先 {@code DELETE FROM fact_state_interval WHERE project_id=?}，
     * 同一事务内执行本 INSERT ... SELECT。
     *
     * <p>要点：</p>
     * <ul>
     *   <li>seed：优先初始状态事件（{@code old_value IS NULL}）；缺失时用最早状态事件的
     *       {@code old_value} 回推；再缺失才用当前 {@code state_id} 兜底；</li>
     *   <li>同类别不同状态相邻事件合并为一个 island；{@code done → todo/doing} 产生新
     *       island（两个 done 区间）；</li>
     *   <li>窗口排序统一 {@code ORDER BY at, ord}，{@code ord=work_item_event.id}
     *       保证同微秒事件稳定；seed 的 ord=0；</li>
     *   <li>软删：最后一个区间在 {@code deleted_at} 闭合；</li>
     *   <li>{@code duration_seconds} 在重建时一次性求值，进行中区间取到重建时刻。</li>
     * </ul>
     */
    public static final String REBUILD_INTERVALS = """
            WITH seed AS (
                SELECT wi.id AS item_id, wi.project_id, wi.type AS item_type,
                       COALESCE(
                         (SELECT MIN(e.at) FROM work_item_event e
                           WHERE e.item_id = wi.id AND e.field = 'state_id'
                             AND e.old_value IS NULL),
                         wi.created_at) AS at,
                       COALESCE(
                         (SELECT (e.new_value)::bigint FROM work_item_event e
                           WHERE e.item_id = wi.id AND e.field = 'state_id'
                             AND e.old_value IS NULL
                             AND e.new_value ~ '^[0-9]+$'
                           ORDER BY e.at, e.id LIMIT 1),
                         (SELECT (e.old_value)::bigint FROM work_item_event e
                           WHERE e.item_id = wi.id AND e.field = 'state_id'
                             AND e.old_value IS NOT NULL
                             AND e.old_value ~ '^[0-9]+$'
                           ORDER BY e.at, e.id LIMIT 1),
                         wi.state_id) AS state_id,
                       0::bigint AS ord
                  FROM work_item wi
                 WHERE wi.project_id = :projectId
            ),
            events AS (
                SELECT s.item_id, s.project_id, s.item_type, s.at, s.state_id, s.ord
                  FROM seed s
                UNION ALL
                SELECT e.item_id, wi.project_id, wi.type, e.at, (e.new_value)::bigint, e.id
                  FROM work_item_event e
                  JOIN work_item wi ON wi.id = e.item_id
                 WHERE e.field = 'state_id' AND e.old_value IS NOT NULL
                   AND e.new_value ~ '^[0-9]+$'
                   AND wi.project_id = :projectId
            ),
            categorized AS (
                SELECT ev.item_id, ev.project_id, ev.item_type, ev.at, ev.ord, ws.category
                  FROM events ev
                  JOIN v_state_category ws ON ws.state_id = ev.state_id
            ),
            marked AS (
                SELECT c.*,
                       CASE WHEN c.category IS DISTINCT FROM
                                 LAG(c.category) OVER (
                                     PARTITION BY c.item_id ORDER BY c.at, c.ord)
                            THEN 1 ELSE 0 END AS is_new_island
                  FROM categorized c
            ),
            islands AS (
                SELECT m.*,
                       SUM(m.is_new_island) OVER (
                           PARTITION BY m.item_id ORDER BY m.at, m.ord
                           ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS island_no
                  FROM marked m
            ),
            agg AS (
                SELECT item_id, project_id, item_type, category,
                       MIN(at) AS entered_at,
                       MIN(island_no) AS island_no,
                       LEAD(MIN(at)) OVER (
                           PARTITION BY item_id ORDER BY MIN(at), MIN(island_no)
                       ) AS next_entered_at
                  FROM islands
                 GROUP BY item_id, project_id, item_type, category, island_no
            ),
            agg2 AS (
                SELECT a.*,
                       LAG(a.category) OVER (
                           PARTITION BY a.item_id ORDER BY a.entered_at, a.island_no
                       ) AS prev_category
                  FROM agg a
            )
            INSERT INTO fact_state_interval
                  (item_id, project_id, item_type, category, entered_at, left_at,
                   duration_seconds, is_reopen, calc_version)
            SELECT a.item_id, a.project_id, a.item_type, a.category, a.entered_at,
                   COALESCE(a.next_entered_at,
                            CASE WHEN w.deleted_at IS NOT NULL THEN w.deleted_at END) AS left_at,
                   EXTRACT(EPOCH FROM (
                       COALESCE(a.next_entered_at,
                                CASE WHEN w.deleted_at IS NOT NULL THEN w.deleted_at END,
                                now()) - a.entered_at))::bigint,
                   COALESCE(a.prev_category = 'done' AND a.category IN ('todo','doing'), false),
                   :calcVersion
              FROM agg2 a
              JOIN work_item w ON w.id = a.item_id
            """;

    /**
     * 按日桶与区间求交，生成三种 item_type 的全量行并幂等 upsert。
     *
     * <p>参数：{@code projectId, fromDate, toDate}（含）、{@code calcVersion}。
     * 软删除口径（D-05）：区间有效终点 = LEAST(left_at, deleted_at)；
     * 删除前历史保留，删除后不计未完成/逾期；{@code new_cnt} 不按 deleted_at 过滤。</p>
     */
    public static final String UPSERT_DAILY = """
            INSERT INTO stat_daily
                  (stat_date, project_id, item_type, open_cnt, new_cnt, done_cnt,
                   done_item_cnt, reopen_cnt, canceled_cnt, cycle_sum_hours, cycle_cnt,
                   avg_cycle_hours, median_cycle_hours, overdue_cnt, calc_version, updated_at)
            WITH bounds AS (
                SELECT d::date AS stat_date,
                       (d AT TIME ZONE 'Asia/Shanghai') AS day_start,
                       ((d + interval '1 day') AT TIME ZONE 'Asia/Shanghai') AS day_end
                  FROM generate_series(
                         CAST(:fromDate AS timestamp),
                         CAST(:toDate AS timestamp),
                         interval '1 day') AS d
            ),
            open_cnt AS (
                SELECT b.stat_date, fsi.item_type, count(DISTINCT fsi.item_id) AS cnt
                  FROM bounds b
                  JOIN fact_state_interval fsi
                    ON fsi.project_id = :projectId
                   AND fsi.category IN ('todo','doing')
                   AND fsi.entered_at < b.day_end
                  JOIN work_item wi ON wi.id = fsi.item_id
                 WHERE LEAST(COALESCE(fsi.left_at, 'infinity'::timestamptz),
                             COALESCE(wi.deleted_at, 'infinity'::timestamptz)) >= b.day_end
                 GROUP BY b.stat_date, fsi.item_type
            ),
            new_cnt AS (
                SELECT b.stat_date, wi.type AS item_type, count(*) AS cnt
                  FROM bounds b
                  JOIN work_item wi
                    ON wi.project_id = :projectId
                   AND wi.created_at >= b.day_start
                   AND wi.created_at < b.day_end
                 GROUP BY b.stat_date, wi.type
            ),
            done_cnt AS (
                SELECT b.stat_date, fsi.item_type,
                       count(*) AS cnt,
                       count(DISTINCT fsi.item_id) AS item_cnt,
                       sum(EXTRACT(EPOCH FROM (fsi.entered_at - wi.created_at)) / 3600.0)
                           AS sum_hours,
                       percentile_cont(0.5) WITHIN GROUP (
                           ORDER BY EXTRACT(EPOCH FROM (fsi.entered_at - wi.created_at)) / 3600.0)
                           AS median_hours
                  FROM bounds b
                  JOIN fact_state_interval fsi
                    ON fsi.project_id = :projectId
                   AND fsi.category = 'done'
                   AND fsi.entered_at >= b.day_start
                   AND fsi.entered_at < b.day_end
                  JOIN work_item wi ON wi.id = fsi.item_id
                 WHERE wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at
                 GROUP BY b.stat_date, fsi.item_type
            ),
            canceled_cnt AS (
                SELECT b.stat_date, fsi.item_type, count(*) AS cnt
                  FROM bounds b
                  JOIN fact_state_interval fsi
                    ON fsi.project_id = :projectId
                   AND fsi.category = 'canceled'
                   AND fsi.entered_at >= b.day_start
                   AND fsi.entered_at < b.day_end
                  JOIN work_item wi ON wi.id = fsi.item_id
                 WHERE wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at
                 GROUP BY b.stat_date, fsi.item_type
            ),
            reopen_cnt AS (
                SELECT b.stat_date, fsi.item_type, count(*) AS cnt
                  FROM bounds b
                  JOIN fact_state_interval fsi
                    ON fsi.project_id = :projectId
                   AND fsi.category = 'done'
                   AND fsi.left_at >= b.day_start
                   AND fsi.left_at < b.day_end
                  JOIN work_item wi ON wi.id = fsi.item_id
                 WHERE (wi.deleted_at IS NULL OR fsi.left_at < wi.deleted_at)
                   AND EXISTS (
                       SELECT 1 FROM fact_state_interval nxt
                        WHERE nxt.item_id = fsi.item_id
                          AND nxt.entered_at = fsi.left_at
                          AND nxt.category IN ('todo','doing'))
                 GROUP BY b.stat_date, fsi.item_type
            ),
            overdue_cnt AS (
                SELECT b.stat_date, wi.type AS item_type, count(*) AS cnt
                  FROM bounds b
                  JOIN work_item wi
                    ON wi.project_id = :projectId
                   AND wi.due_date IS NOT NULL
                   AND wi.due_date < b.stat_date
                   AND (wi.deleted_at IS NULL OR wi.deleted_at >= b.day_end)
                 WHERE NOT EXISTS (
                       SELECT 1 FROM fact_state_interval fsi
                        WHERE fsi.item_id = wi.id
                          AND fsi.category IN ('done','canceled')
                          AND fsi.entered_at < b.day_end
                          AND (fsi.left_at IS NULL OR fsi.left_at >= b.day_end))
                 GROUP BY b.stat_date, wi.type
            )
            SELECT b.stat_date, :projectId, t.item_type,
                   COALESCE(o.cnt, 0), COALESCE(n.cnt, 0), COALESCE(d.cnt, 0),
                   COALESCE(d.item_cnt, 0), COALESCE(r.cnt, 0), COALESCE(ca.cnt, 0),
                   COALESCE(d.sum_hours, 0), COALESCE(d.cnt, 0),
                   CASE WHEN COALESCE(d.cnt, 0) = 0 THEN NULL
                        ELSE ROUND(COALESCE(d.sum_hours, 0) / d.cnt, 2) END,
                   d.median_hours,
                   COALESCE(ov.cnt, 0), :calcVersion, now()
              FROM bounds b
              CROSS JOIN (VALUES ('REQUIREMENT'), ('BUG'), ('TASK')) AS t(item_type)
              LEFT JOIN open_cnt o     ON o.stat_date = b.stat_date AND o.item_type = t.item_type
              LEFT JOIN new_cnt n      ON n.stat_date = b.stat_date AND n.item_type = t.item_type
              LEFT JOIN done_cnt d     ON d.stat_date = b.stat_date AND d.item_type = t.item_type
              LEFT JOIN reopen_cnt r   ON r.stat_date = b.stat_date AND r.item_type = t.item_type
              LEFT JOIN canceled_cnt ca ON ca.stat_date = b.stat_date AND ca.item_type = t.item_type
              LEFT JOIN overdue_cnt ov ON ov.stat_date = b.stat_date AND ov.item_type = t.item_type
            ON CONFLICT (stat_date, project_id, item_type) DO UPDATE
               SET open_cnt           = EXCLUDED.open_cnt,
                   new_cnt            = EXCLUDED.new_cnt,
                   done_cnt           = EXCLUDED.done_cnt,
                   done_item_cnt      = EXCLUDED.done_item_cnt,
                   reopen_cnt         = EXCLUDED.reopen_cnt,
                   canceled_cnt       = EXCLUDED.canceled_cnt,
                   cycle_sum_hours    = EXCLUDED.cycle_sum_hours,
                   cycle_cnt          = EXCLUDED.cycle_cnt,
                   avg_cycle_hours    = EXCLUDED.avg_cycle_hours,
                   median_cycle_hours = EXCLUDED.median_cycle_hours,
                   overdue_cnt        = EXCLUDED.overdue_cnt,
                   calc_version       = EXCLUDED.calc_version,
                   updated_at         = now()
            """;
}