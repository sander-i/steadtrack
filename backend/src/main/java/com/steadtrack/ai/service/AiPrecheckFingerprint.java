// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.workitem.domain.WorkItem;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 预检输入指纹（STEADTRACK-31 §5.3）。
 *
 * <p>工作项标题/描述/类型/父项/标签/预估工时任一变化后，旧预检即视为失效（stale），
 * 触发任务时后端仍会重新执行同一套预检。</p>
 */
@Component
public class AiPrecheckFingerprint {

    public String itemFingerprint(WorkItem item) {
        if (item == null) {
            return "";
        }
        List<String> labels = new ArrayList<>();
        if (item.getLabels() != null) {
            for (String label : item.getLabels()) {
                if (label != null) {
                    labels.add(label);
                }
            }
            labels.sort(String::compareTo);
        }
        BigDecimal estimate = item.getEstimateHours() == null
                ? null : item.getEstimateHours().stripTrailingZeros();
        String canonical = String.join("\u001f",
                nullSafe(item.getTitle()),
                nullSafe(item.getDescription()),
                nullSafe(item.getType()),
                item.getParentId() == null ? "" : String.valueOf(item.getParentId()),
                String.join("\u001e", labels),
                estimate == null ? "" : estimate.toPlainString());
        return sha256(canonical);
    }

    public String fingerprintFromSnapshot(Map<String, Object> snapshot) {
        if (snapshot == null) {
            return null;
        }
        Object value = snapshot.get("itemFingerprint");
        return value == null ? null : String.valueOf(value);
    }

    public boolean isStale(WorkItem item, Map<String, Object> snapshot) {
        String recorded = fingerprintFromSnapshot(snapshot);
        if (recorded == null || recorded.isBlank()) {
            return true;
        }
        return !recorded.equals(itemFingerprint(item));
    }

    public static String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }
}
