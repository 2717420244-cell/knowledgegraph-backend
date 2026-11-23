package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.model.dto.CreateNoteRequest;
import com.pkq.knowledgegraph.model.vo.NoteVO;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 文件导入的纯单元测试：不起 Spring、不连数据库。
 *
 * 重点覆盖那些「用户不会主动测试、但一定会遇到」的情况：
 * 中文文件名、GBK 编码的记事本文件、带 BOM 的文件、行尾 CRLF、超长文件名。
 */
class NoteImportServiceTest {

    private static final Charset GB18030 = Charset.forName("GB18030");

    private final NoteService noteService = mock(NoteService.class);
    private final NoteImportService service = new NoteImportService(noteService);

    NoteImportServiceTest() {
        NoteVO vo = new NoteVO();
        vo.setId(1L);
        vo.setStatus("draft");
        when(noteService.create(any(CreateNoteRequest.class), eq(7L))).thenReturn(vo);
    }

    @Test
    void markdown标题取正文首个一级标题() {
        MockMultipartFile file = utf8("readme.md", """
                # RAG 检索增强生成

                正文第一段。
                """);

        service.importFile(file, 7L);

        CreateNoteRequest request = captured();
        assertEquals("RAG 检索增强生成", request.getTitle());
        assertEquals("markdown", request.getFileType());
        assertTrue(request.getContent().startsWith("# RAG"));
    }

    @Test
    void 没有标题时用文件名去掉扩展名() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "我的笔记.txt", "text/plain", "纯文本一行。".getBytes(GB18030));

        service.importFile(file, 7L);

        CreateNoteRequest request = captured();
        assertEquals("我的笔记", request.getTitle());
        assertEquals("text", request.getFileType());
        assertEquals("纯文本一行。", request.getContent());
    }

    @Test
    void 剥掉BOM且统一换行() {
        String raw = "\uFEFF# 标题\r\n\r\n第二行\r\n";
        MockMultipartFile file = new MockMultipartFile(
                "file", "bom.md", "text/markdown", raw.getBytes(StandardCharsets.UTF_8));

        service.importFile(file, 7L);

        CreateNoteRequest request = captured();
        assertEquals("标题", request.getTitle());
        assertFalse(request.getContent().startsWith("\uFEFF"), "BOM 没剥掉");
        assertFalse(request.getContent().contains("\r"), "换行没统一成 \\n");
    }

    @Test
    void 超长文件名截断到256() {
        String longName = "长".repeat(400) + ".md";
        MockMultipartFile file = utf8(longName, "正文");

        service.importFile(file, 7L);

        assertEquals(NoteImportService.MAX_TITLE, captured().getTitle().length());
    }

    @Test
    void 中文文件名被按ISO8859解成乱码时能还原() {
        // 模拟 Tomcat 把 UTF-8 字节当 ISO-8859-1 解出来的样子：æµ‹è¯•
        String mojibake = new String("测试.md".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        MockMultipartFile file = utf8(mojibake, "正文");

        service.importFile(file, 7L);

        assertEquals("测试", captured().getTitle());
    }

    @Test
    void 正确的中文文件名不会被二次解码弄坏() {
        MockMultipartFile file = utf8("正常中文名.md", "正文");

        service.importFile(file, 7L);

        assertEquals("正常中文名", captured().getTitle());
    }

    @Test
    void 拒绝非白名单扩展名() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.importFile(utf8("paper.pdf", "x"), 7L));
        assertEquals(400, e.getCode());
        assertTrue(e.getMessage().contains(".md"));
    }

    @Test
    void 拒绝空文件() {
        MockMultipartFile empty = new MockMultipartFile("file", "empty.md", "text/markdown", new byte[0]);
        BusinessException e = assertThrows(BusinessException.class, () -> service.importFile(empty, 7L));
        assertEquals(400, e.getCode());
        assertTrue(e.getMessage().contains("内容为空"), "空文件应提示内容为空，而不是「没选文件」");
    }

    @Test
    void 拒绝只有空白的文件() {
        MockMultipartFile blank = utf8("blank.md", "   \n\n\t\n");
        BusinessException e = assertThrows(BusinessException.class, () -> service.importFile(blank, 7L));
        assertEquals(400, e.getCode());
        assertTrue(e.getMessage().contains("内容为空"));
    }

    @Test
    void 拒绝超过1MB的文件() {
        byte[] big = new byte[(int) NoteImportService.MAX_BYTES + 1];
        MockMultipartFile file = new MockMultipartFile("file", "big.md", "text/markdown", big);
        BusinessException e = assertThrows(BusinessException.class, () -> service.importFile(file, 7L));
        assertEquals(400, e.getCode());
        assertTrue(e.getMessage().contains("1MB"));
    }

    // ==================== 辅助 ====================

    private static MockMultipartFile utf8(String filename, String content) {
        return new MockMultipartFile("file", filename, "text/markdown",
                content.getBytes(StandardCharsets.UTF_8));
    }

    private CreateNoteRequest captured() {
        ArgumentCaptor<CreateNoteRequest> captor = ArgumentCaptor.forClass(CreateNoteRequest.class);
        verify(noteService).create(captor.capture(), eq(7L));
        return captor.getValue();
    }
}
