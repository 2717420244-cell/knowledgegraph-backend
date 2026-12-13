package com.pkq.knowledgegraph.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 正文指纹的纯单元测试。
 *
 * <p>要守住的是「同一份文件必须算出同一个指纹」这条：换行符差异、首尾空白、BOM
 * 都算同一份内容；只要有一处规则不一致，判重就会静默失效——用户看不到报错，
 * 只会看到笔记又变多了一篇。
 */
class ContentHashTest {

    @Test
    void 同样内容算出同样指纹() {
        String a = "细胞是生命活动的基本单位。";
        String b = "细胞是生命活动的基本单位。";
        assertEquals(ContentHash.of(a), ContentHash.of(b));
        assertEquals(32, ContentHash.of(a).length(), "MD5 应为 32 位十六进制");
    }

    @Test
    void 换行符与首尾空白不影响指纹() {
        String lf = "第一行\n第二行\n";
        String crlf = "\r\n第一行\r\n第二行\r\n\r\n";
        assertEquals(ContentHash.of(lf), ContentHash.of(crlf),
                "记事本另存过的同一份文件不应被当成两篇笔记");
    }

    @Test
    void 内容不同则指纹不同() {
        assertNotEquals(ContentHash.of("原核细胞没有核膜"), ContentHash.of("真核细胞有核膜"));
    }

    @Test
    void 空内容也有稳定指纹() {
        assertEquals(ContentHash.of(null), ContentHash.of(""));
        assertFalse(ContentHash.of(null).isBlank());
    }

    @Test
    void 太短的正文标记为不判重() {
        assertTrue(ContentHash.tooShortToCompare("待补充"));
        assertTrue(ContentHash.tooShortToCompare("   \n\t "));
        assertTrue(ContentHash.tooShortToCompare(null));
        assertFalse(ContentHash.tooShortToCompare(
                "光合作用把光能转变成化学能，储存在有机物中；光反应发生在类囊体薄膜上，"
                        + "暗反应在叶绿体基质中进行，两个阶段通过 ATP 与 NADPH 联系起来。"));
    }
}
