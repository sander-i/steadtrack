package com.steadtrack.integration.spi.capability;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ProviderDescriptor} 单元测试。
 */
class ProviderDescriptorTest {

    @Test
    void shouldNormalizeFieldsAndKeepCapabilitiesImmutable() {
        Set<ProviderCapability> mutable = EnumSet.of(ProviderCapability.REF_WRITE, ProviderCapability.COMMIT_STATUS);

        ProviderDescriptor descriptor = new ProviderDescriptor(
                ProviderDomain.SCM,
                "  GitLab  ",
                "  V4  ",
                "  GitLab Self-Managed  ",
                mutable,
                "{\"type\":\"object\"}",
                "{\"properties\":{}}"
        );

        mutable.add(ProviderCapability.CHANGE_REQUEST);

        assertThat(descriptor.domain()).isEqualTo(ProviderDomain.SCM);
        assertThat(descriptor.vendor()).isEqualTo("gitlab");
        assertThat(descriptor.apiVersion()).isEqualTo("v4");
        assertThat(descriptor.displayName()).isEqualTo("GitLab Self-Managed");
        assertThat(descriptor.supports(ProviderCapability.REF_WRITE)).isTrue();
        assertThat(descriptor.supports(ProviderCapability.CHANGE_REQUEST)).isFalse();
        assertThat(descriptor.supports(null)).isFalse();
        assertThat(descriptor.connectionConfigSchemaJson()).isEqualTo("{\"type\":\"object\"}");
        assertThat(descriptor.bindingConfigSchemaJson()).isEqualTo("{\"properties\":{}}");
        assertThatThrownBy(() -> descriptor.capabilities().add(ProviderCapability.CHANGE_REQUEST))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void shouldDefaultNullCapabilitiesAndSchemas() {
        ProviderDescriptor descriptor = new ProviderDescriptor(
                ProviderDomain.CICD,
                "Jenkins",
                "1",
                "Jenkins",
                null,
                null,
                null
        );

        assertThat(descriptor.capabilities()).isEmpty();
        assertThat(descriptor.connectionConfigSchemaJson()).isEqualTo("{}");
        assertThat(descriptor.bindingConfigSchemaJson()).isEqualTo("{}");
    }

    @Test
    void shouldRejectNullDomain() {
        assertThatThrownBy(() -> new ProviderDescriptor(
                null,
                "gitlab",
                "v4",
                "GitLab",
                Set.of(),
                "{}",
                "{}"
        )).isInstanceOf(NullPointerException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t"})
    void shouldRejectBlankVendorApiVersionAndDisplayName(String invalid) {
        assertThatThrownBy(() -> new ProviderDescriptor(
                ProviderDomain.SCM, invalid, "v4", "GitLab", Set.of(), "{}", "{}"
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new ProviderDescriptor(
                ProviderDomain.SCM, "gitlab", invalid, "GitLab", Set.of(), "{}", "{}"
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new ProviderDescriptor(
                ProviderDomain.SCM, "gitlab", "v4", invalid, Set.of(), "{}", "{}"
        )).isInstanceOf(IllegalArgumentException.class);
    }
}
