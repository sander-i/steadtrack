package com.steadtrack.integration.core.credential;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 基于 AES-256-GCM 的集成凭据信封加解密器。
 *
 * <p>每次加密使用独立随机 12 字节 IV 与 128 位认证标签，支持通过 AAD 绑定上下文标识防密文替换，
 * 并通过 {@code keyVersion} 支持多版本主密钥轮换解密。任何异常消息均不暴露明文或密钥内容。</p>
 */
public class EnvelopeEncryptor {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    // V32 ciphertext = 格式版本 + AES-KW 包裹的随机数据密钥 + GCM 密文和标签。
    private static final byte FORMAT_VERSION = 1;
    private static final int DATA_KEY_BYTES = 32;
    private static final int WRAPPED_KEY_BYTES = DATA_KEY_BYTES + 8;
    private static final int IV_LENGTH_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final String DECRYPT_ERROR_MESSAGE = "集成凭据解密或完整性校验失败";
    private static final String ENCRYPT_ERROR_MESSAGE = "集成凭据加密失败";

    private final MasterKeyProvider masterKeyProvider;
    private final SecureRandom secureRandom;

    /**
     * 构造信封加解密器。
     *
     * @param masterKeyProvider 主密钥提供器，不可为 {@code null}
     */
    public EnvelopeEncryptor(MasterKeyProvider masterKeyProvider) {
        this(masterKeyProvider, new SecureRandom());
    }

    /**
     * 构造信封加解密器（支持注入自定义随机源以便测试）。
     *
     * @param masterKeyProvider 主密钥提供器
     * @param secureRandom 安全随机数生成器
     */
    public EnvelopeEncryptor(MasterKeyProvider masterKeyProvider, SecureRandom secureRandom) {
        this.masterKeyProvider = Objects.requireNonNull(masterKeyProvider, "masterKeyProvider must not be null");
        this.secureRandom = Objects.requireNonNull(secureRandom, "secureRandom must not be null");
    }

    /**
     * 使用当前激活版本主密钥加密明文凭据。
     *
     * @param plaintext 明文凭据，不可为 {@code null}
     * @param aad 附加认证数据（如连接标识/租户上下文），可为 {@code null}
     * @return 含密文、随机 IV 与密钥版本号的加密载荷
     */
    public EncryptedPayload encrypt(String plaintext, String aad) {
        if (plaintext == null) {
            throw new IllegalArgumentException("plaintext must not be null");
        }
        int keyVersion = masterKeyProvider.activeKeyVersion();
        SecretKey masterKey = masterKeyProvider.getKey(keyVersion);
        byte[] iv = new byte[IV_LENGTH_BYTES];
        byte[] dataKey = new byte[DATA_KEY_BYTES];
        secureRandom.nextBytes(iv);
        secureRandom.nextBytes(dataKey);
        byte[] plaintextBytes = plaintext.getBytes(StandardCharsets.UTF_8);
        try {
            Cipher wrapper = Cipher.getInstance("AESWrap");
            wrapper.init(Cipher.ENCRYPT_MODE, masterKey);
            byte[] wrapped = wrapper.doFinal(dataKey);
            Cipher cipher = dataCipher(Cipher.ENCRYPT_MODE, dataKey, iv, keyVersion, aad);
            byte[] ciphertext = cipher.doFinal(plaintextBytes);
            byte[] envelope = ByteBuffer.allocate(1 + wrapped.length + ciphertext.length)
                    .put(FORMAT_VERSION).put(wrapped).put(ciphertext).array();
            return new EncryptedPayload(envelope, iv, keyVersion);
        } catch (GeneralSecurityException ex) {
            throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, ENCRYPT_ERROR_MESSAGE);
        } finally {
            Arrays.fill(dataKey, (byte) 0);
            Arrays.fill(plaintextBytes, (byte) 0);
        }
    }

    /**
     * 按载荷中记录的 {@code keyVersion} 解密并校验 GCM 完整性标签与 AAD。
     *
     * @param payload 加密载荷
     * @param aad 附加认证数据（必须与加密时一致），可为 {@code null}
     * @return 解密后的明文凭据
     */
    public String decrypt(EncryptedPayload payload, String aad) {
        if (payload == null || payload.iv().length != IV_LENGTH_BYTES
                || payload.ciphertext().length < 1 + WRAPPED_KEY_BYTES + GCM_TAG_BITS / 8
                || payload.ciphertext()[0] != FORMAT_VERSION) {
            throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, DECRYPT_ERROR_MESSAGE);
        }
        SecretKey masterKey = masterKeyProvider.getKey(payload.keyVersion());
        byte[] dataKey = null;
        byte[] plaintextBytes = null;
        try {
            byte[] envelope = payload.ciphertext();
            Cipher wrapper = Cipher.getInstance("AESWrap");
            wrapper.init(Cipher.DECRYPT_MODE, masterKey);
            dataKey = wrapper.doFinal(envelope, 1, WRAPPED_KEY_BYTES);
            Cipher cipher = dataCipher(Cipher.DECRYPT_MODE, dataKey, payload.iv(), payload.keyVersion(), aad);
            int offset = 1 + WRAPPED_KEY_BYTES;
            plaintextBytes = cipher.doFinal(envelope, offset, envelope.length - offset);
            return new String(plaintextBytes, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException ex) {
            throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, DECRYPT_ERROR_MESSAGE);
        } finally {
            if (dataKey != null) {
                Arrays.fill(dataKey, (byte) 0);
            }
            if (plaintextBytes != null) {
                Arrays.fill(plaintextBytes, (byte) 0);
            }
        }
    }

    private static Cipher dataCipher(int mode, byte[] dataKey, byte[] iv, int keyVersion, String aad)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(mode, new SecretKeySpec(dataKey, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(ByteBuffer.allocate(1 + Integer.BYTES).put(FORMAT_VERSION).putInt(keyVersion).array());
        if (aad != null) {
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        }
        return cipher;
    }

    /**
     * AES-256-GCM 密文载荷值对象。
     *
     * @param ciphertext 含 128 位认证标签的密文字节数组
     * @param iv 12 字节随机初始化向量
     * @param keyVersion 加密使用的主密钥版本号
     */
    public record EncryptedPayload(byte[] ciphertext, byte[] iv, int keyVersion) {

        /**
         * 紧凑构造器：防御性拷贝字节数组。
         */
        public EncryptedPayload {
            if (ciphertext == null) {
                throw new IllegalArgumentException("ciphertext must not be null");
            }
            if (iv == null) {
                throw new IllegalArgumentException("iv must not be null");
            }
            ciphertext = ciphertext.clone();
            iv = iv.clone();
        }
    }
}
