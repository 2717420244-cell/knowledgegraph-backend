package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.mapper.NoteMapper;
import com.pkq.knowledgegraph.model.entity.Note;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「解析失败原因可见」的持久化验证（2026-12-13）。
 *
 * <p>为什么不走 HTTP：失败态很难从外部稳定触发——真让模型报错得改配置或断网，
 * 而这四条 SQL 的语义（失败写原因、重新解析清原因、成功后清原因、状态仍是 draft/parsed）
 * 才是要守住的东西，直接调 service 更准。
 *
 * <p>用 999999 这个不存在的用户 id：{@code markParsed} 会触发向量索引重建，
 * 换成 demo(5) 会在测试里白白重建一遍 48 篇笔记的索引。
 */
@SpringBootTest
class ParseErrorPersistenceTest {

    private static final Long USER = 999_999L;

    @Autowired
    private NoteMapper noteMapper;

    @Autowired
    private NoteService noteService;

    @Test
    void parseErrorIsWrittenThenCleared() {
        Note note = new Note();
        note.setUserId(USER);
        note.setTitle("解析失败原因可见性测试");
        note.setContent("测试正文");
        note.setFileType("markdown");
        note.setStatus("draft");
        note.setDeleted(0);
        noteMapper.insert(note);
        Long id = note.getId();
        try {
            // 1. 抢占解析中
            assertTrue(noteService.tryMarkParsing(id, USER), "首次应当能抢到解析中");

            // 2. 失败：状态回 draft，原因落库
            noteService.markParseFailed(id, USER, "模拟失败：模型返回的 JSON 无法解析");
            Note failed = noteMapper.selectById(id);
            assertEquals("draft", failed.getStatus(), "失败后必须回到未解析");
            assertNotNull(failed.getParseError(), "失败原因必须写进 parse_error");
            assertTrue(failed.getParseError().contains("JSON"), "原因内容应原样保留");

            // 3. 重新解析：抢占时清掉上一次的原因，避免「解析中却显示上次失败」
            assertTrue(noteService.tryMarkParsing(id, USER), "失败后应当能再次抢占");
            assertNull(noteMapper.selectById(id).getParseError(), "重新解析开始时应清空上次的失败原因");

            // 4. 成功：状态 parsed，原因保持为空
            noteService.markParsed(id, USER);
            Note parsed = noteMapper.selectById(id);
            assertEquals("parsed", parsed.getStatus());
            assertNull(parsed.getParseError(), "解析成功后不应残留失败原因");
        } finally {
            noteMapper.deleteById(id);
        }
    }
}
