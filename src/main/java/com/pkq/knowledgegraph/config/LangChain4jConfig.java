package com.pkq.knowledgegraph.config;

import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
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
}