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
import static org.mockito.Mockito.never;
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

    // ==================== 判重（同一份文件导两次） ====================

    @Test
    void 同一份内容第二次导入时不再新建笔记() {
        String body = "细胞学说是关于生物体结构统一性的学说。\n它由施莱登和施旺主要建立，"
                + "后人加以修正。\n判断一个学说是否成立，要看它能否解释已有的观察结果。";
        NoteVO existing = new NoteVO();
        existing.setId(220L);
        existing.setStatus("parsed");
        when(noteService.findByContentHash(eq(7L), eq(ContentHash.of(body)))).thenReturn(existing);

        NoteVO vo = service.importFile(utf8("细胞学说.md", body), 7L);

        assertEquals(220L, vo.getId(), "命中重复时应返回已有笔记的 id");
        assertTrue(vo.getDuplicate(), "应标记 duplicate=true，前端据此显示「已存在，跳过」");
        verify(noteService, never()).create(any(CreateNoteRequest.class), eq(7L));
        assertEquals("parsed", vo.getStatus());
    }

    @Test
    void force为true时仍然新建一份副本() {
        String body = "光合作用把光能转变成化学能，储存在有机物中。\n"
                + "光反应发生在类囊体薄膜上，暗反应在叶绿体基质中进行。\n"
                + "两个阶段通过 ATP 与 NADPH 联系。";
        when(noteService.findByContentHash(eq(7L), any())).thenReturn(new NoteVO());

        service.importFile(utf8("光合作用.md", body), 7L, true);

        verify(noteService).create(any(CreateNoteRequest.class), eq(7L));
    }

    @Test
    void 太短的正文不参与判重() {
        // 「待补充」这类占位笔记本来就会有多篇内容一样，判重会吞掉用户操作
        MockMultipartFile file = utf8("todo.md", "待补充");

        service.importFile(file, 7L);

        verify(noteService, never()).findByContentHash(any(), any());
        verify(noteService).create(any(CreateNoteRequest.class), eq(7L));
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
