package com.steadtrack.integration.core.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.integration.core.audit.AuditRecordSink;
import com.steadtrack.integration.core.audit.SecretRedactor;
import com.steadtrack.integration.core.credential.CredentialResolutionPort;
import com.steadtrack.integration.core.credential.EnvMasterKeyProvider;
import com.steadtrack.integration.core.credential.EnvelopeEncryptor;
import com.steadtrack.integration.core.credential.HostCredentialSigner;
import com.steadtrack.integration.core.credential.MasterKeyProvider;
import com.steadtrack.integration.core.http.ConnectionResilienceRegistry;
import com.steadtrack.integration.core.http.IntegrationHttpExecutor;
import com.steadtrack.integration.core.registry.Pf4jPluginRuntimeService;
import com.steadtrack.integration.core.registry.PluginIntegrityVerifier;
import com.steadtrack.integration.core.registry.ProviderRegistry;
import com.steadtrack.integration.core.webhook.WebhookAuthenticationFilter;
import java.time.Clock;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 集成治理内核 Bean 装配（Phase 1：加密托管、出站治理管线、脱敏与 PF4J 运行时）。
 */
@Configuration
public class IntegrationCoreConfiguration {

    /** 验签仅由 SecurityFilterChain 执行，避免容器再注册同一过滤器。 */
    @Bean
    public FilterRegistrationBean<WebhookAuthenticationFilter> webhookFilterRegistration(
            WebhookAuthenticationFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public ProviderRegistry providerRegistry() {
        return new ProviderRegistry();
    }

    @Bean
    public PluginIntegrityVerifier pluginIntegrityVerifier() {
        return new PluginIntegrityVerifier();
    }

    @Bean
    public SecretRedactor secretRedactor() {
        return new SecretRedactor();
    }

    @Bean
    public MasterKeyProvider masterKeyProvider(IntegrationCryptoProperties cryptoProperties) {
        return new EnvMasterKeyProvider(cryptoProperties);
    }

    @Bean
    public EnvelopeEncryptor envelopeEncryptor(MasterKeyProvider masterKeyProvider) {
        return new EnvelopeEncryptor(masterKeyProvider);
    }

    @Bean
    public ConnectionResilienceRegistry connectionResilienceRegistry(IntegrationHttpProperties httpProperties) {
        return new ConnectionResilienceRegistry(httpProperties);
    }

    @Bean
    public HostCredentialSigner hostCredentialSigner(
            CredentialResolutionPort credentialResolutionPort,
            ObjectMapper objectMapper) {
        return new HostCredentialSigner(credentialResolutionPort, objectMapper);
    }

    @Bean
    public IntegrationHttpExecutor integrationHttpExecutor(
            CredentialResolutionPort credentialResolutionPort,
            ConnectionResilienceRegistry resilienceRegistry,
            SecretRedactor secretRedactor,
            AuditRecordSink auditRecordSink,
            IntegrationHttpProperties httpProperties) {
        return new IntegrationHttpExecutor(
                credentialResolutionPort,
                resilienceRegistry,
                secretRedactor,
                auditRecordSink,
                httpProperties);
    }

    @Bean
    public Pf4jPluginRuntimeService pf4jPluginRuntimeService(
            IntegrationPluginProperties properties,
            ProviderRegistry providerRegistry,
            PluginIntegrityVerifier verifier,
            ObjectMapper objectMapper,
            IntegrationHttpExecutor governedHttpExecutor,
            HostCredentialSigner credentialSigner,
            SecretRedactor secretRedactor) {
        return new Pf4jPluginRuntimeService(
                properties,
                providerRegistry,
                verifier,
                objectMapper,
                Clock.systemUTC(),
                governedHttpExecutor,
                credentialSigner,
                secretRedactor);
    }
}
