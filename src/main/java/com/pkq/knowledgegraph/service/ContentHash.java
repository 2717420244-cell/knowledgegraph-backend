package com.pkq.knowledgegraph.service;

import org.springframework.util.DigestUtils;

import java.nio.charset.StandardCharsets;

/**
 * 正文指纹：只服务「导入判重」这一件事。
 *
 * <p>为什么用 MD5 而不是 SHA-256：这里不是安全场景，只是判断两段文本是否相同，
 * 32 字符刚好塞进 CHAR(32)，索引也小。真需要抗碰撞的场景（密码、签名）由别处负责。
 *
 * <p>为什么不放在 Controller 或导入服务里各算一次：算哈希的地方必须和「写库时算哈希」的地方
 * 用同一套规则（空串怎么算、编码用哪个），否则判重会静默失效。这类「两处实现只改一处」的坑
 * 在这个项目里已经踩过（缺陷 F-07 / F-11）。
 */
public final class ContentHash {

    /**
     * 短于这个长度的正文不参与判重。
     *
     * <p>「待补充」「TODO」这类占位笔记本来就会有多篇内容一样，
     * 把它们判成重复会直接吞掉用户的操作。
     */
    static final int MIN_DEDUPE_LENGTH = 50;

    private ContentHash() {
    }

    /** 正文 MD5；null 当空串处理，保证同样内容永远得到同样的值 */
    public static String of(String content) {
        return DigestUtils.md5DigestAsHex(normalize(content).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 是否短到不该判重。
     *
     * <p>用 {@code strip()} 后再比长度：只有空行和空格的「空壳笔记」也算短。
     */
    public static boolean tooShortToCompare(String content) {
        return normalize(content).length() < MIN_DEDUPE_LENGTH;
    }

    /** 统一换行与首尾空白：CRLF / LF 混用不该让同一份文件算出两个指纹 */
    private static String normalize(String content) {
        if (content == null) {
            return "";
        }
        return content.replace("\r\n", "\n").replace('\r', '\n').strip();
    }
}
