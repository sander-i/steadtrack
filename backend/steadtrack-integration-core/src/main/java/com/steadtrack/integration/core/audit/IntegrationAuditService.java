package com.steadtrack.integration.core.audit;

import com.steadtrack.common.metrics.SteadTrackMetrics;
import com.steadtrack.integration.core.repository.IntegrationCoreRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 集成出站审计落库与低基数指标上报服务。
 */
@Service
public class IntegrationAuditService implements AuditRecordSink {

    private static final Logger log = LoggerFactory.getLogger(IntegrationAuditService.class);

    private final IntegrationCoreRepository repository;
    private final SteadTrackMetrics metrics;

    public IntegrationAuditService(
            IntegrationCoreRepository repository,
            @Autowired(required = false) SteadTrackMetrics metrics) {
        this.repository = repository;
        this.metrics = metrics;
    }

    @Override
    public void record(AuditRecord entry) {
        if (entry == null) {
            return;
        }
        if (metrics != null) {
            metrics.recordIntegrationCall(entry.vendor(), entry.outcome(), entry.durationMs());
        }
        try {
            repository.insertAuditLog(entry);
        } catch (RuntimeException ex) {
            // 审计写入故障不阻断外部业务主流程，仅记录错误类型（不含任何凭据）
            log.warn("写入集成审计日志失败 connId={} vendor={} err={}",
                    entry.connectionId(), entry.vendor(), ex.getClass().getSimpleName());
        }
    }
}
