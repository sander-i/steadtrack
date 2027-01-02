package com.steadtrack.integration.core.credential;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.integration.core.config.IntegrationCryptoProperties;
import com.steadtrack.integration.core.credential.EnvelopeEncryptor.EncryptedPayload;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link EnvelopeEncryptor} 与 {@link EnvMasterKeyProvider} AES-256-GCM 加解密与密钥轮换测试。
 */
class EnvelopeEncryptorTest {

    private static String generateBase64Key(byte seed) {
        byte[] raw = new byte[32];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (seed + i * 3);
        }
        return Base64.getEncoder().encodeToString(raw);
    }

    @Test
    void encryptsAndDecryptsRoundTripWithUniqueRandomIv() {
        IntegrationCryptoProperties props = new IntegrationCryptoProperties();
        props.setMasterKey(generateBase64Key((byte) 1));
        props.setActiveKeyVersion(1);

        EnvelopeEncryptor encryptor = new EnvelopeEncryptor(new EnvMasterKeyProvider(props));
        String plaintext = "synthetic-credential-value-01";
        String aad = "conn:101:gitlab";

        EncryptedPayload first = encryptor.encrypt(plaintext, aad);
        EncryptedPayload second = encryptor.encrypt(plaintext, aad);

        assertThat(first.keyVersion()).isEqualTo(1);
        assertThat(first.iv()).hasSize(12);
        assertThat(first.iv()).isNotEqualTo(second.iv());
        assertThat(first.ciphertext()).isNotEqualTo(second.ciphertext());

        assertThat(encryptor.decrypt(first, aad)).isEqualTo(plaintext);
        assertThat(encryptor.decrypt(second, aad)).isEqualTo(plaintext);
    }

    @Test
    void supportsKeyRotationDecryptingHistoricalV1WithActiveV2() {
        String keyV1 = generateBase64Key((byte) 10);
        String keyV2 = generateBase64Key((byte) 40);

        IntegrationCryptoProperties v1Props = new IntegrationCryptoProperties();
        v1Props.setMasterKey(keyV1);
        v1Props.setActiveKeyVersion(1);
        EnvelopeEncryptor v1Encryptor = new EnvelopeEncryptor(new EnvMasterKeyProvider(v1Props));
        EncryptedPayload v1Payload = v1Encryptor.encrypt("synthetic-rotated-token", "conn:202");

        IntegrationCryptoProperties v2Props = new IntegrationCryptoProperties();
        Map<Integer, String> keys = new LinkedHashMap<>();
        keys.put(1, keyV1);
        keys.put(2, keyV2);
        v2Props.setMasterKeys(keys);
        v2Props.setActiveKeyVersion(2);
        EnvelopeEncryptor v2Encryptor = new EnvelopeEncryptor(new EnvMasterKeyProvider(v2Props));

        assertThat(v2Encryptor.decrypt(v1Payload, "conn:202")).isEqualTo("synthetic-rotated-token");

        EncryptedPayload v2Payload = v2Encryptor.encrypt("synthetic-new-token", "conn:202");
        assertThat(v2Payload.keyVersion()).isEqualTo(2);
        assertThat(v2Encryptor.decrypt(v2Payload, "conn:202")).isEqualTo("synthetic-new-token");
    }

    @Test
    void rejectsTamperedCiphertextIvAndAadWithCredentialDecryptFailed() {
        IntegrationCryptoProperties props = new IntegrationCryptoProperties();
        props.setMasterKey(generateBase64Key((byte) 7));
        EnvelopeEncryptor encryptor = new EnvelopeEncryptor(new EnvMasterKeyProvider(props));

        EncryptedPayload payload = encryptor.encrypt("sensitive-dummy-payload", "conn:303");

        byte[] tamperedCipher = payload.ciphertext().clone();
        tamperedCipher[0] ^= 0x01;
        assertDecryptFails(encryptor, new EncryptedPayload(tamperedCipher, payload.iv(), payload.keyVersion()), "conn:303");

        byte[] tamperedIv = payload.iv().clone();
        tamperedIv[0] ^= 0x01;
        assertDecryptFails(encryptor, new EncryptedPayload(payload.ciphertext(), tamperedIv, payload.keyVersion()), "conn:303");

        assertDecryptFails(encryptor, payload, "conn:999");
    }

    @Test
    void failsFastWhenMasterKeyUnconfiguredOrInvalidLength() {
        IntegrationCryptoProperties emptyProps = new IntegrationCryptoProperties();
        EnvMasterKeyProvider unconfigured = new EnvMasterKeyProvider(emptyProps);
        assertThat(unconfigured.isConfigured()).isFalse();
        assertThatThrownBy(unconfigured::getActiveKey)
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.CREDENTIAL_DECRYPT_FAILED);

        IntegrationCryptoProperties shortKeyProps = new IntegrationCryptoProperties();
        shortKeyProps.setMasterKey(Base64.getEncoder().encodeToString(new byte[16]));
        assertThatThrownBy(() -> new EnvMasterKeyProvider(shortKeyProps))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.CREDENTIAL_DECRYPT_FAILED);
    }

    @Test
    void authenticatesWrappedKeyTagAndVersionEvenWhenVersionsShareKeyMaterial() {
        IntegrationCryptoProperties props = new IntegrationCryptoProperties();
        String key = generateBase64Key((byte) 8);
        props.setMasterKeys(Map.of(1, key, 2, key));
        props.setActiveKeyVersion(1);
        EnvelopeEncryptor encryptor = new EnvelopeEncryptor(new EnvMasterKeyProvider(props));
        String aad = CredentialVaultService.credentialAad(7);
        EncryptedPayload payload = encryptor.encrypt("synthetic", aad);
        assertDecryptFails(encryptor, new EncryptedPayload(payload.ciphertext(), payload.iv(), 2), aad);
        assertDecryptFails(encryptor, payload, CredentialVaultService.refreshAad(7));
        for (int index : new int[]{1, payload.ciphertext().length - 1}) {
            byte[] bytes = payload.ciphertext().clone();
            bytes[index] ^= 1;
            assertDecryptFails(encryptor, new EncryptedPayload(bytes, payload.iv(), 1), aad);
        }
    }

    private static void assertDecryptFails(EnvelopeEncryptor encryptor, EncryptedPayload payload, String aad) {
        assertThatThrownBy(() -> encryptor.decrypt(payload, aad))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException biz = (BusinessException) ex;
                    assertThat(biz.getErrorCode()).isEqualTo(ErrorCode.CREDENTIAL_DECRYPT_FAILED);
                    assertThat(biz.getMessage()).doesNotContain("sensitive-dummy-payload");
                });
    }
}
