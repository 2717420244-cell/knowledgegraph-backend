package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.model.dto.CreateNoteRequest;
import com.pkq.knowledgegraph.model.vo.NoteVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * 文件导入：把上传的 .md / .txt 变成一篇笔记。
 *
 * 这里**只建笔记，不解析**。解析仍然走 POST /api/notes/{id}/parse：
 * 解析一次要 10~30 秒，如果塞进上传请求里，multipart 超时和「失败回滚」都会很难处理；
 * 分开之后导入本身 <100ms，解析复用限流、缓存、状态抢占那一整套逻辑，只有一条解析路径。
 *
 * 编码问题不是小事：Windows 记事本默认存 GBK，用户不会想到先转 UTF-8。
 * 所以先按严格 UTF-8 解，解不动再退 GB18030（GBK 的超集），两种都失败才宽松解码并记日志。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NoteImportService {

    /** 单文件上限，与 application.yml 的 spring.servlet.multipart 配置保持一致 */
    public static final long MAX_BYTES = 1024 * 1024;

    /** 标题上限：必须与 CreateNoteRequest 的 @Size(max = 256) 对齐，否则校验层会 400 */
    static final int MAX_TITLE = 256;

    /** 允许的扩展名 */
    private static final Set<String> ALLOWED_EXT = Set.of("md", "markdown", "txt");

    /** 与 MYSQL 的 utf8mb4 无冲突，这里只用它做「二进制 → 文本」的解码 */
    private static final Charset GB18030 = Charset.forName("GB18030");

    private final NoteService noteService;

    /**
     * 导入单个文件（不判重，兼容旧调用与测试）。
     */
    public NoteVO importFile(MultipartFile file, Long userId) {
        return importFile(file, userId, false);
    }

    /**
     * 导入单个文件。
     *
     * @param force true 表示「我知道重复了，仍要一份副本」；默认 false，命中已有笔记就跳过新建
     * @return 新建的笔记（status=draft）；命中重复时返回已有的那篇，并置 duplicate=true
     */
    public NoteVO importFile(MultipartFile file, Long userId, boolean force) {
        if (file == null) {
            throw new BusinessException(400, "请选择要导入的文件");
        }
        if (file.getSize() == 0) {
            // 空文件要跟「没选文件」区分开：用户确实选了，只是文件是空的
            throw new BusinessException(400, "文件内容为空");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new BusinessException(400, "文件超过 1MB，请拆分或精简后再导入");
        }

        String filename = safeFilename(file.getOriginalFilename());
        String ext = extension(filename);
        if (!ALLOWED_EXT.contains(ext)) {
            throw new BusinessException(400, "只支持 .md / .markdown / .txt 文件");
        }

        String content = cleanContent(decode(file));
        if (content.isBlank()) {
            throw new BusinessException(400, "文件内容为空");
        }

        // 判重放在解码与清洗之后：BOM、CRLF、首尾空白的差异都已经被抹平，
        // 同一份文件即使被记事本另存过一次，指纹仍然一致。
        if (!force && !ContentHash.tooShortToCompare(content)) {
            NoteVO existing = noteService.findByContentHash(userId, ContentHash.of(content));
            if (existing != null) {
                existing.setDuplicate(true);
                log.info("导入命中已有笔记，跳过新建, noteId={}, userId={}, file={}",
                        existing.getId(), userId, filename);
                return existing;
            }
        }

        CreateNoteRequest request = new CreateNoteRequest();
        request.setTitle(resolveTitle(filename, content));
        request.setContent(content);
        request.setFileType("txt".equals(ext) ? "text" : "markdown");

        NoteVO vo = noteService.create(request, userId);
        log.info("文件导入成功, noteId={}, userId={}, file={}, bytes={}",
                vo.getId(), userId, filename, file.getSize());
        return vo;
    }

    // ==================== 解码 ====================

    /** 先 UTF-8，后 GB18030，都不行再宽松解码（宁可乱码也不让用户丢掉这篇笔记） */
    String decode(MultipartFile file) {
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new BusinessException(400, "文件读取失败，请重试");
        }

        String text = tryDecode(bytes, StandardCharsets.UTF_8);
        if (text == null) {
            text = tryDecode(bytes, GB18030);
        }
        if (text == null) {
            log.warn("文件既不是 UTF-8 也不是 GB18030，按 UTF-8 宽松解码，正文可能出现乱码");
            text = new String(bytes, StandardCharsets.UTF_8);
        }
        return text;
    }

    /** 严格解码：遇到非法字节直接失败，返回 null 交给上层换编码重试 */
    private static String tryDecode(byte[] bytes, Charset charset) {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * 清洗正文：去掉 BOM、把换行统一成 \n、去掉尾部空白。
     *
     * BOM 不处理的话，标题第一个字符会是看不见的 U+FEFF，前端显示和搜索都会对不上；
     * 换行不统一的话，同一篇文章在 Windows/Mac 上传后 snippet 定位会差一个字符。
     */
    static String cleanContent(String raw) {
        String text = raw;
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        return text.stripTrailing();
    }

    // ==================== 标题 ====================

    /**
     * 标题优先级：正文首个一级标题 > 文件名（去扩展名） > 「导入的笔记」。
     *
     * 只认「第一行是 # 标题」的情况：正文中间的一级标题通常是分节标题，拿来当标题反而错。
     */
    static String resolveTitle(String filename, String content) {
        String fromHeading = headingTitle(content);
        String base = (fromHeading != null) ? fromHeading : stripExtension(filename);
        String title = base.strip();
        if (title.isEmpty()) {
            title = "导入的笔记";
        }
        // @Size(max=256) 是硬校验，超长会直接 400，所以这里主动截断
        return title.length() > MAX_TITLE ? title.substring(0, MAX_TITLE) : title;
    }

    private static String headingTitle(String content) {
        for (String line : content.split("\n", 10)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.startsWith("# ")) {
                String title = trimmed.substring(2)
                        .replaceAll("^#+\\s*", "")   // "## x" 退化成 "# x" 时再剥一层
                        .replaceAll("\\s*#+$", "")
                        .strip();
                return title.isEmpty() ? null : title;
            }
            // 第一个非空行不是标题，就不再往下找
            return null;
        }
        return null;
    }

    // ==================== 文件名 ====================

    /** 扩展名（小写，不含点）；没有扩展名返回空串 */
    static String extension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot < 0 || dot == filename.length() - 1
                ? ""
                : filename.substring(dot + 1).toLowerCase();
    }

    static String stripExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot <= 0 ? filename : filename.substring(0, dot);
    }

    /**
     * 取一个可用的文件名。
     *
     * Tomcat 解析 multipart 的 part 头时默认按 ISO-8859-1 取字符，中文文件名到了这里
     * 可能已经变成「æµ‹è¯•.md」这种乱码。判定方法是：把它按 ISO-8859-1 取回原始字节、
     * 再按 UTF-8 解，能完整还原才采用 —— 正确的中文名走这一步会解出替换符，不会被二次改坏。
     */
    static String safeFilename(String original) {
        String name = (original == null || original.isBlank()) ? "未命名文件" : original.strip();

        // 某些客户端会把完整路径塞进 filename（C:\fakepath\a.md）
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }

        try {
            String decoded = new String(name.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
            boolean roundTrip = new String(decoded.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)
                    .equals(name);
            if (roundTrip && !decoded.equals(name) && decoded.indexOf('\uFFFD') < 0) {
                name = decoded;
            }
        } catch (RuntimeException e) {
            // 解码异常说明原文件名不是「UTF-8 被当成 ISO-8859-1」，沿用原值即可
        }
        return name;
    }
}
