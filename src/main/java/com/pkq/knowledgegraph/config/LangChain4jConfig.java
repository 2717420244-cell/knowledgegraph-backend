package com.pkq.knowledgegraph.config;

import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class LangChain4jConfig {

    /**
     * 用 OpenAI 兼容协议连 DeepSeek。
     * DeepSeek 的 API 和 OpenAI 接口完全一致，所以直接复用 OpenAiChatModel，
     * 只要把 baseUrl 换掉就行。
     */
    @Bean
    public ChatLanguageModel chatLanguageModel(
            @Value("${langchain4j.open-ai.chat-model.base-url}") String baseUrl,
            @Value("${langchain4j.open-ai.chat-model.api-key}") String apiKey,
            @Value("${langchain4j.open-ai.chat-model.model-name}") String modelName,
            @Value("${langchain4j.open-ai.chat-model.temperature}") Double temperature,
            @Value("${langchain4j.open-ai.chat-model.max-tokens}") Integer maxTokens) {

        return OpenAiChatModel.builder()
                .baseUrl(baseUrl)          // https://api.deepseek.com
                .apiKey(apiKey)            // 来自环境变量 DEEPSEEK_API_KEY
                .modelName(modelName)      // deepseek-chat
                .temperature(temperature)  // 0.7，抽取任务不宜太高
                .maxTokens(maxTokens)      // 4096
                .timeout(Duration.ofSeconds(120))
                .build();
    }

    /**
     * 同一个模型再建一个「流式」客户端，供问答的 SSE 输出使用。
     *
     * <p>为什么不让所有调用都走流式：实体抽取、笔记解析要的是**完整的 JSON**，
     * 流式只会把一次响应拆成几十个回调，最后还得自己拼起来，没有任何收益。
     * 只有问答需要「一个字一个字地给用户看」，所以单独开一个 Bean，
     * 抽取侧继续用上面的同步模型 —— 两条路径互不影响。</p>
     *
     * <p>参数与同步模型完全一致：同一个 base-url / key / 模型名，
     * 这样「流式」和「非流式」问同一个问题的答案风格不会出现差异。</p>
     */
    @Bean
    public StreamingChatLanguageModel streamingChatLanguageModel(
            @Value("${langchain4j.open-ai.chat-model.base-url}") String baseUrl,
            @Value("${langchain4j.open-ai.chat-model.api-key}") String apiKey,
            @Value("${langchain4j.open-ai.chat-model.model-name}") String modelName,
            @Value("${langchain4j.open-ai.chat-model.temperature}") Double temperature,
            @Value("${langchain4j.open-ai.chat-model.max-tokens}") Integer maxTokens) {

        return OpenAiStreamingChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)
                .temperature(temperature)
                .maxTokens(maxTokens)
                .timeout(Duration.ofSeconds(120))
                .build();
    }
}