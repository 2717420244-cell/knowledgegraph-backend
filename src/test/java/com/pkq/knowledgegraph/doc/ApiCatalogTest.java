package com.pkq.knowledgegraph.doc;

import com.pkq.knowledgegraph.controller.ApiDocController;
import com.pkq.knowledgegraph.controller.AuthController;
import com.pkq.knowledgegraph.controller.ChatController;
import com.pkq.knowledgegraph.controller.GraphController;
import com.pkq.knowledgegraph.controller.NoteController;
import com.pkq.knowledgegraph.controller.ParseController;
import com.pkq.knowledgegraph.controller.PromptController;
import com.pkq.knowledgegraph.controller.ReviewController;
import com.pkq.knowledgegraph.controller.UserController;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 防止「加了接口忘了登记文档」。
 *
 * 这里不用 Spring 上下文扫描，而是直接把控制器类列出来读注解：
 * 测试环境不起数据库也能跑，失败信息也更直白（会打印漏登记的路径）。
 */
class ApiCatalogTest {

    /** 登记了对外接口的控制器；新增控制器时要加进这个数组 */
    private static final List<Class<?>> CONTROLLERS = List.of(
            AuthController.class,
            NoteController.class,
            ParseController.class,
            GraphController.class,
            ChatController.class,
            PromptController.class,
            ReviewController.class,
            UserController.class,
            ApiDocController.class
    );

    @Test
    void 每个控制器映射都在接口清单里登记了() {
        Set<String> declared = new HashSet<>();
        for (Class<?> controller : CONTROLLERS) {
            String base = classPath(controller);
            for (Method method : controller.getDeclaredMethods()) {
                String suffix = null;
                String verb = null;
                GetMapping get = method.getAnnotation(GetMapping.class);
                PostMapping post = method.getAnnotation(PostMapping.class);
                PutMapping put = method.getAnnotation(PutMapping.class);
                PatchMapping patch = method.getAnnotation(PatchMapping.class);
                DeleteMapping delete = method.getAnnotation(DeleteMapping.class);
                if (get != null) {
                    verb = "GET";
                    suffix = first(get.value());
                } else if (post != null) {
                    verb = "POST";
                    suffix = first(post.value());
                } else if (patch != null) {
                    verb = "PATCH";
                    suffix = first(patch.value());
                } else if (put != null) {
                    verb = "PUT";
                    suffix = first(put.value());
                } else if (delete != null) {
                    verb = "DELETE";
                    suffix = first(delete.value());
                }
                if (verb == null) {
                    continue;
                }
                declared.add(verb + " " + normalize(base + (suffix == null ? "" : suffix)));
            }
        }

        Set<String> documented = new HashSet<>();
        for (ApiCatalog.Endpoint ep : ApiCatalog.endpoints()) {
            documented.add(ep.method() + " " + normalize(ep.path()));
        }

        Set<String> missing = new HashSet<>(declared);
        missing.removeAll(documented);
        assertTrue(missing.isEmpty(), "以下接口没有登记到 ApiCatalog：" + missing);

        Set<String> extra = new HashSet<>(documented);
        extra.removeAll(declared);
        assertTrue(extra.isEmpty(), "ApiCatalog 里登记了不存在的接口：" + extra);
    }

    @Test
    void 路径与方法都不重复() {
        Set<String> seen = new HashSet<>();
        for (ApiCatalog.Endpoint ep : ApiCatalog.endpoints()) {
            assertTrue(seen.add(ep.method() + " " + ep.path()), "重复登记：" + ep);
            assertTrue(ep.path().startsWith("/api/"), "路径必须以 /api/ 开头：" + ep.path());
        }
        assertEquals(ApiCatalog.endpoints().size(), seen.size());
    }

    private static String classPath(Class<?> controller) {
        RequestMapping mapping = controller.getAnnotation(RequestMapping.class);
        return mapping == null ? "" : first(mapping.value());
    }

    private static String first(String[] values) {
        return values.length == 0 ? "" : values[0];
    }

    /** 去掉多余的斜杠，保证 /api/docs 与 /api/docs/ 视为同一个 */
    private static String normalize(String path) {
        String p = path.replaceAll("/{2,}", "/");
        return p.length() > 1 && p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
    }
}
