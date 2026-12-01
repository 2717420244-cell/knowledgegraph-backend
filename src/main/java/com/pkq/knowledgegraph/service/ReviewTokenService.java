package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 题目凭据：把「这道题考的是哪条边」加密后随题下发。
 *
 * <p>为什么不在响应里直接给题目三要素：多跳题的三要素里，中间节点<b>就是答案</b>；
 * 关系类型题的关系类型<b>就是答案</b>。把三要素明文发出去，等于把答案发给客户端，
 * 打开浏览器的网络面板就能抄——那「考出来的缺口」就成了自欺欺人。
 *
 * <p>做法：AES/GCM 加密（密钥由 jwt.secret 派生，不新增配置项），客户端只拿到
 * 一串不透明密文；作答时把它原样带回来，服务端解密得到三要素，再按图重算标准答案。
 * GCM 自带完整性校验，客户端改一个字节就解不开，不存在「篡改题目骗判分」这条路。
 *
 * <p>这不是防作弊系统的强度（密钥就在服务端，题目本身也是从库里生成的），
 * 而是保证「答案不在客户端」这件事是真的——答辩被问到可以直接这么答。
 */
@Component
public class ReviewTokenService {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String SEP = "\u0001";
    private static final int FIELD_COUNT = 5;

    private final SecretKey key;
    private final SecureRandom random = new SecureRandom();

    public ReviewTokenService(@Value("${jwt.secret}") String secret) {
        this.key = new SecretKeySpec(sha256(secret), "AES");
    }

    /** 把一道题封成不透明凭据 */
    public String seal(ReviewQuestionService.ReviewQuestion question) {
        String payload = String.join(SEP,
                question.type().name(),
                question.subject(),
                question.relation(),
                question.object(),
                question.mid() == null ? "" : question.mid());
        return encrypt(payload);
    }

    /**
     * 解开凭据。
     *
     * <p>解不开一律 400「题目已失效，请重新出一组」——不区分「格式不对」和「被篡改」，
     * 因为对调用方来说处理方式一样，而区分开来只会暴露更多内部信息。
     */
    public Payload open(String token) {
        String payload;
        try {
            payload = decrypt(token);
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(400, "题目已失效，请重新出一组");
        }
        String[] parts = payload.split(SEP, -1);
        if (parts.length != FIELD_COUNT) {
            throw new BusinessException(400, "题目已失效，请重新出一组");
        }
        return new Payload(parts[0], parts[1], parts[2], parts[3], parts[4]);
    }

    private String encrypt(String payload) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] cipherText = cipher.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + cipherText.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(cipherText, 0, out, iv.length, cipherText.length);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
        } catch (Exception ex) {
            // 加密失败说明运行环境有问题（算法缺失），不是用户输入问题
            throw new IllegalStateException("题目凭据生成失败", ex);
        }
    }

    private String decrypt(String token) throws Exception {
        byte[] raw = Base64.getUrlDecoder().decode(token);
        if (raw.length <= IV_BYTES) {
            throw new IllegalArgumentException("token too short");
        }
        byte[] iv = new byte[IV_BYTES];
        System.arraycopy(raw, 0, iv, 0, IV_BYTES);
        byte[] cipherText = new byte[raw.length - IV_BYTES];
        System.arraycopy(raw, IV_BYTES, cipherText, 0, cipherText.length);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
        return new String(cipher.doFinal(cipherText), StandardCharsets.UTF_8);
    }

    private static byte[] sha256(String secret) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    /** 解开后的题目三要素。mid 为空串表示非多跳题。 */
    public record Payload(String type, String subject, String relation, String object, String mid) {
    }
}
