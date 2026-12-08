package com.redis.demo.spring.ai.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Agent 统一限制配置。
 * 所有阶段的预算上限集中管理，确保整体预算小于 Controller 超时。
 */
@ConfigurationProperties(prefix = "agent.limits")
public record AgentLimits(
        int maxSubQuestions,
        int maxInitialQueries,
        int maxSupplementalQueries,
        int maxToolCalls,
        int maxTopK,
        int maxEvidence,
        int maxContextCharacters,
        Duration totalTimeout
) {
    // 各限制项缺省值（agent.limits.* 未配置或配置非法时回退）
    private static final int DEFAULT_MAX_SUB_QUESTIONS = 3;
    private static final int DEFAULT_MAX_INITIAL_QUERIES = 3;
    private static final int DEFAULT_MAX_SUPPLEMENTAL_QUERIES = 1;
    private static final int DEFAULT_MAX_TOOL_CALLS = 4;
    private static final int DEFAULT_MAX_TOP_K = 20;
    private static final int DEFAULT_MAX_EVIDENCE = 12;
    private static final int DEFAULT_MAX_CONTEXT_CHARACTERS = 12_000;
    private static final Duration DEFAULT_TOTAL_TIMEOUT = Duration.ofSeconds(55);

    public AgentLimits {
        maxSubQuestions = positiveOrDefault(maxSubQuestions, DEFAULT_MAX_SUB_QUESTIONS);
        maxInitialQueries = positiveOrDefault(maxInitialQueries, DEFAULT_MAX_INITIAL_QUERIES);
        maxSupplementalQueries = positiveOrDefault(maxSupplementalQueries, DEFAULT_MAX_SUPPLEMENTAL_QUERIES);
        maxToolCalls = positiveOrDefault(maxToolCalls, DEFAULT_MAX_TOOL_CALLS);
        maxTopK = positiveOrDefault(maxTopK, DEFAULT_MAX_TOP_K);
        maxEvidence = positiveOrDefault(maxEvidence, DEFAULT_MAX_EVIDENCE);
        maxContextCharacters = positiveOrDefault(maxContextCharacters, DEFAULT_MAX_CONTEXT_CHARACTERS);
        totalTimeout = totalTimeout == null
                ? DEFAULT_TOTAL_TIMEOUT
                : totalTimeout;
    }

    private static int positiveOrDefault(int value, int fallback) {
        return value > 0 ? value : fallback;
    }
}
