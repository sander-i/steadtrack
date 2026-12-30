package com.steadtrack.integration.spi.port;

import com.steadtrack.integration.spi.model.BuildDispatchReceipt;
import com.steadtrack.integration.spi.model.BuildExecutionSnapshot;
import com.steadtrack.integration.spi.model.BuildLogChunk;
import com.steadtrack.integration.spi.model.CancelBuildResult;
import com.steadtrack.integration.spi.model.ConnectionCheckResult;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.model.PipelineCoordinates;
import com.steadtrack.integration.spi.model.PipelineDescriptor;
import com.steadtrack.integration.spi.model.PipelineParameterSpec;
import com.steadtrack.integration.spi.model.TriggerBuildCmd;
import com.steadtrack.integration.spi.plugin.IntegrationProvider;

import java.util.List;

/**
 * CI/CD 平台集成提供方端口。
 */
public interface CiCdProvider extends IntegrationProvider {

    /**
     * 探测 CI/CD 连接可用性与能力信息。
     *
     * @param ctx 集成调用上下文
     * @return 连接健康检查结果
     */
    ConnectionCheckResult testConnection(IntegrationCallContext ctx);

    /**
     * 列出当前连接可见的流水线摘要列表。
     *
     * @param ctx 集成调用上下文
     * @return 流水线摘要列表
     */
    List<PipelineDescriptor> listPipelines(IntegrationCallContext ctx);

    /**
     * 获取指定流水线的参数规格定义。
     *
     * @param ctx 集成调用上下文
     * @param pipeline 流水线坐标
     * @return 参数规格列表
     */
    List<PipelineParameterSpec> getParametersSchema(IntegrationCallContext ctx, PipelineCoordinates pipeline);

    /**
     * 触发指定流水线的构建执行。
     *
     * @param ctx 集成调用上下文
     * @param pipeline 流水线坐标
     * @param cmd 触发构建命令
     * @return 构建触发受理回执
     */
    BuildDispatchReceipt triggerBuild(IntegrationCallContext ctx, PipelineCoordinates pipeline, TriggerBuildCmd cmd);

    /**
     * 查询指定运行或队列引用的构建执行快照。
     *
     * @param ctx 集成调用上下文
     * @param pipeline 流水线坐标
     * @param runOrQueueRef 运行引用或队列引用
     * @return 构建执行快照
     */
    BuildExecutionSnapshot queryBuildStatus(
            IntegrationCallContext ctx,
            PipelineCoordinates pipeline,
            String runOrQueueRef
    );

    /**
     * 请求取消正在排队或执行中的构建。
     *
     * @param ctx 集成调用上下文
     * @param pipeline 流水线坐标
     * @param runOrQueueRef 运行引用或队列引用
     * @return 取消构建结果
     */
    CancelBuildResult cancelBuild(
            IntegrationCallContext ctx,
            PipelineCoordinates pipeline,
            String runOrQueueRef
    );

    /**
     * 按字节偏移量渐进式拉取构建日志分片。
     *
     * @param ctx 集成调用上下文
     * @param pipeline 流水线坐标
     * @param runRef 构建运行引用
     * @param byteOffset 起始字节偏移量
     * @param maxBytes 本次最大读取字节数
     * @return 日志分片结果
     */
    BuildLogChunk fetchBuildLogChunk(
            IntegrationCallContext ctx,
            PipelineCoordinates pipeline,
            String runRef,
            long byteOffset,
            int maxBytes
    );
}
