// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 统计重建的会话级 advisory lock（架构设计 §6.7）。
 *
 * <p>{@code pg_try_advisory_lock} 绑定具体连接：加锁/解锁必须在同一条
 * {@link DataSource#getConnection()} 上完成。业务 SQL 仍走连接池的其他连接，
 * 锁的语义是「全局互斥」而非行锁。</p>
 *
 * <p>锁 key 固定为 {@code hashtext('steadtrack:stats:rebuild')}。</p>
 */
@Component
public class StatsAdvisoryLock {

    private static final Logger log = LoggerFactory.getLogger(StatsAdvisoryLock.class);

    /** 固定锁名（与架构设计 §6.7 一致）。 */
    public static final String LOCK_KEY = "steadtrack:stats:rebuild";

    private final DataSource dataSource;

    public StatsAdvisoryLock(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 尝试持锁执行；拿不到锁返回 {@link Optional#empty()}（调用方决定告警/409）。
     *
     * <p>异常语义：{@code action} 抛出的运行时异常原样传播，finally 中解锁并归还连接。</p>
     */
    public <T> Optional<T> tryRun(Supplier<T> action) {
        try (Connection connection = dataSource.getConnection()) {
            if (!tryLock(connection)) {
                return Optional.empty();
            }
            try {
                return Optional.ofNullable(action.get());
            } finally {
                unlock(connection);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("stats rebuild cannot acquire connection", ex);
        }
    }

    private static boolean tryLock(Connection connection) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT pg_try_advisory_lock(hashtext(?))")) {
            ps.setString(1, LOCK_KEY);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static void unlock(Connection connection) {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT pg_advisory_unlock(hashtext(?))")) {
            ps.setString(1, LOCK_KEY);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && !rs.getBoolean(1)) {
                    log.warn("stats advisory unlock returned false key={}", LOCK_KEY);
                }
            }
        } catch (SQLException ex) {
            log.warn("stats advisory unlock failed key={}", LOCK_KEY, ex);
        }
    }
}