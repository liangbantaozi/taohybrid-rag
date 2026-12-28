package com.yizhaoqi.smartpai.service;

import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * 零延迟查询特征权重分析器：
 * 根据用户查询中的错误码、版本号、法条/制度编号、精确引号专名或自然语言口语特征，
 * 动态调节 RRF 融合中 Dense（稠密语义向量）与 BM25（稀疏精确匹配）的权重比例。
 */
@Component
public class QueryWeightAnalyzer {

    private static final Pattern EXACT_CODE_OR_VERSION_PATTERN = Pattern.compile(
            "(?i)(?:\\bv?\\d+\\.\\d+(?:\\.\\d+)?(?:-[a-z0-9.]+)?\\b"
                    + "|\\b[A-Z]{2,}[_-][A-Z0-9_-]{2,}\\b"
                    + "|\\b(?:HTTP|ERR|ORA|CVE|SQLSTATE)[-_\\s]?\\d{2,6}\\b"
                    + "|\\b[a-f0-9]{16,64}\\b)"
    );

    private static final Pattern QUOTED_OR_ARTICLE_PATTERN = Pattern.compile(
            "(?:[\"'“”‘’《》【】][^\"'“”‘’《》【】]{2,40}[\"'“”‘’《》【】]"
                    + "|第[一二三四五六七八九十百零〇\\d]{1,6}[条款章节项])"
    );

    private static final Pattern MIXED_TECH_TOKEN_PATTERN = Pattern.compile(
            "\\b[A-Za-z][A-Za-z0-9_./:-]{2,30}\\b"
    );

    public WeightProfile analyze(String query) {
        if (query == null || query.isBlank()) {
            return WeightProfile.SEMANTIC_DEFAULT;
        }
        String trimmed = query.trim();

        if (EXACT_CODE_OR_VERSION_PATTERN.matcher(trimmed).find()
                || QUOTED_OR_ARTICLE_PATTERN.matcher(trimmed).find()) {
            return WeightProfile.EXACT_IDENTIFIER;
        }

        if (MIXED_TECH_TOKEN_PATTERN.matcher(trimmed).find()) {
            return WeightProfile.BALANCED_TECHNICAL;
        }

        return WeightProfile.SEMANTIC_DEFAULT;
    }

    public record WeightProfile(double denseWeight, double bm25Weight, String profileName) {
        public static final WeightProfile SEMANTIC_DEFAULT = new WeightProfile(0.65d, 0.35d, "SEMANTIC_NATURAL");
        public static final WeightProfile BALANCED_TECHNICAL = new WeightProfile(0.55d, 0.45d, "BALANCED_TECHNICAL");
        public static final WeightProfile EXACT_IDENTIFIER = new WeightProfile(0.35d, 0.65d, "EXACT_IDENTIFIER");
    }
}
