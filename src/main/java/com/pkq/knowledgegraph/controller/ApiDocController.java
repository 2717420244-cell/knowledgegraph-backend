package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.doc.ApiCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 接口文档。
 *
 * 两个入口：
 * - GET /api/docs              → 给人看的 HTML 页面（不依赖任何 CDN，断网也能看）
 * - GET /api/docs/openapi.json → OpenAPI 3.0.3 JSON，可导入 Apifox / Postman / Swagger Editor
 */
@RestController
@RequestMapping("/api/docs")
@RequiredArgsConstructor
public class ApiDocController {

    @GetMapping(value = "/openapi.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> openapi() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("openapi", "3.0.3");

        doc.put("info", Map.of(
                "title", ApiCatalog.TITLE,
                "version", ApiCatalog.VERSION,
                "description", ApiCatalog.DESCRIPTION));

        doc.put("servers", List.of(Map.of("url", "http://localhost:8080", "description", "本地开发")));

        List<Map<String, Object>> tags = new ArrayList<>();
        for (String tag : ApiCatalog.tags()) {
            tags.add(Map.of("name", tag));
        }
        doc.put("tags", tags);

        // paths：同一个路径的不同方法合并到一个 path item 下
        Map<String, Map<String, Object>> paths = new LinkedHashMap<>();
        for (ApiCatalog.Endpoint ep : ApiCatalog.endpoints()) {
            Map<String, Object> operation = new LinkedHashMap<>();
            operation.put("tags", List.of(ep.tag()));
            operation.put("summary", ep.summary());
            operation.put("operationId", ep.method().toLowerCase() + sanitize(ep.path()));

            if (!ep.params().isEmpty() || ep.path().contains("{")) {
                List<Map<String, Object>> parameters = new ArrayList<>();
                for (String p : ep.params()) {
                    if (p.contains("=")) {
                        String[] kv = p.split("=", 2);
                        parameters.add(Map.of("name", kv[0], "in", "query",
                                "required", false, "schema", Map.of("type", "string"),
                                "example", kv[1]));
                    } else {
                        parameters.add(Map.of("name", p, "in", "path",
                                "required", true, "schema", Map.of("type", "string")));
                    }
                }
                operation.put("parameters", parameters);
            }

            if (ep.body() != null) {
                operation.put("requestBody", requestBody(ep));
            }

            Map<String, Object> responses = new LinkedHashMap<>();
            responses.put("200", Map.of("description", "业务结果，错误码见响应体 code 字段",
                    "content", Map.of(MediaType.APPLICATION_JSON_VALUE, Map.of(
                            "schema", Map.of("$ref", "#/components/schemas/Result")))));
            operation.put("responses", responses);

            if (ep.secured()) {
                operation.put("security", List.of(Map.of("bearerAuth", List.of())));
            }

            paths.computeIfAbsent(ep.path(), k -> new LinkedHashMap<>())
                    .put(ep.method().toLowerCase(), operation);
        }
        doc.put("paths", paths);

        doc.put("components", Map.of(
                "securitySchemes", Map.of("bearerAuth", Map.of(
                        "type", "http", "scheme", "bearer", "bearerFormat", "JWT")),
                "schemas", Map.of("Result", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "code", Map.of("type", "integer", "example", 200),
                                "msg", Map.of("type", "string", "example", "操作成功"),
                                "data", Map.of("description", "业务数据，结构因接口而异"))))));

        return doc;
    }

    @GetMapping(produces = MediaType.TEXT_HTML_VALUE)
    public String page() {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                <!doctype html>
                <html lang="zh-CN"><head><meta charset="utf-8">
                <title>知识图谱问答系统 · 接口文档</title>
                <style>
                  body{font-family:system-ui,-apple-system,"Segoe UI",sans-serif;max-width:1000px;margin:32px auto;padding:0 20px;color:#1f2933}
                  h1{font-size:22px;margin-bottom:4px}
                  .meta{color:#667085;font-size:13px;line-height:1.8;white-space:pre-wrap;margin-bottom:20px}
                  h2{font-size:15px;margin:28px 0 8px;padding-bottom:6px;border-bottom:1px solid #e4e7ec}
                  table{border-collapse:collapse;width:100%;font-size:13px}
                  th,td{text-align:left;padding:8px 10px;border-bottom:1px solid #eef0f3;vertical-align:top}
                  th{color:#667085;font-weight:600;background:#fafbfc}
                  code{font-family:ui-monospace,Consolas,monospace;font-size:12.5px;background:#f4f6f8;padding:1px 5px;border-radius:4px}
                  .m{display:inline-block;min-width:52px;font-weight:700;font-size:12px}
                  .GET{color:#1a7f37}.POST{color:#9a6700}.PUT{color:#0b5ed7}.DELETE{color:#c0392b}
                  .lock{color:#c0392b;font-size:12px}
                  .tip{background:#f8f9fb;border:1px solid #eef0f3;border-radius:8px;padding:12px 14px;font-size:13px;margin:18px 0}
                  a{color:#0b5ed7}
                </style></head><body>
                """);
        sb.append("<h1>").append(escape(ApiCatalog.TITLE)).append("</h1>\n");
        sb.append("<div class=\"meta\">").append(escape(ApiCatalog.DESCRIPTION)).append("</div>\n");
        sb.append("<div class=\"tip\">本页由 <code>/api/docs</code> 直接渲染，不依赖任何 CDN；")
                .append("机器可读版本见 <a href=\"/api/docs/openapi.json\">/api/docs/openapi.json</a>")
                .append("（可导入 Apifox / Postman / Swagger Editor）。</div>\n");

        String currentTag = null;
        for (ApiCatalog.Endpoint ep : ApiCatalog.endpoints()) {
            if (!ep.tag().equals(currentTag)) {
                if (currentTag != null) {
                    sb.append("</table>\n");
                }
                currentTag = ep.tag();
                sb.append("<h2>").append(escape(currentTag)).append("</h2>\n<table>\n")
                        .append("<tr><th style=\"width:80px\">方法</th><th style=\"width:280px\">路径</th>")
                        .append("<th>说明</th><th style=\"width:190px\">参数 / 请求体</th></tr>\n");
            }
            sb.append("<tr><td><span class=\"m ").append(ep.method()).append("\">")
                    .append(ep.method()).append("</span></td>")
                    .append("<td><code>").append(escape(ep.path())).append("</code>");
            if (ep.secured()) {
                sb.append(" <span class=\"lock\" title=\"需要 Bearer Token\">🔒</span>");
            }
            sb.append("</td><td>").append(escape(ep.summary())).append("</td><td>");
            List<String> bits = new ArrayList<>(ep.params());
            if (ep.body() != null) {
                bits.add("body: " + ep.body());
            }
            sb.append(bits.isEmpty() ? "—" : escape(String.join("，", bits)));
            sb.append("</td></tr>\n");
        }
        if (currentTag != null) {
            sb.append("</table>\n");
        }
        sb.append("</body></html>");
        return sb.toString();
    }

    private static String sanitize(String path) {
        return path.replaceAll("[^a-zA-Z0-9]", "_");
    }

    /**
     * 构造 requestBody。
     *
     * 文件上传（body 以 multipart/form-data 开头）不能用 application/json，
     * 否则导入 Apifox / Swagger Editor 后会给一个 JSON 编辑器，文件字段填不进去。
     * 这里统一按「一个名为 file 的二进制字段」描述，与 NoteController 的
     * @RequestParam("file") MultipartFile 对齐。
     */
    private static Map<String, Object> requestBody(ApiCatalog.Endpoint ep) {
        String body = ep.body();
        if (body.startsWith("multipart/form-data")) {
            return Map.of(
                    "required", true,
                    "content", Map.of("multipart/form-data", Map.of(
                            "schema", Map.of(
                                    "type", "object",
                                    "properties", Map.of(
                                            "file", Map.of("type", "string", "format", "binary",
                                                    "description", body))),
                            "encoding", Map.of("file", Map.of("contentType", "text/markdown, text/plain")))));
        }
        return Map.of(
                "required", true,
                "content", Map.of(MediaType.APPLICATION_JSON_VALUE, Map.of(
                        "schema", Map.of("type", "object", "description", body))));
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
