package com.yizhaoqi.smartpai.service.chunk;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * ConTra 范式（Contextual Retrieval）可读上下文前缀编译器：
 * 为每个子切片补充标准化、高信息密度的可读文档背景前缀（文档名、章节层级路径、页码），
 * 同时作用于 Embedding 向量表征、ES BM25 检索与下游 Cross-Encoder Reranker 重排，
 * 并支持与纯净展示原文 / anchorText 无损剥离解耦。
 */
@Component
public class ContextualPrefixBuilder {

    public static final String PREFIX_OPEN = "【";
    public static final String PREFIX_DOC_TAG = "【文档: ";
    public static final String PREFIX_SECTION_TAG = "【章节: ";
    public static final String PREFIX_PAGE_TAG = "【页码: ";
    public static final String PREFIX_CLOSE_NEWLINE = "】\n";

    public String buildPrefix(String fileName,
                              String sectionPath,
                              String sectionTitle,
                              Integer pageNumber) {
        List<String> parts = new ArrayList<>(3);

        String cleanFile = cleanInline(fileName);
        if (!cleanFile.isEmpty()) {
            parts.add("文档: " + cleanFile);
        }

        String effectiveSection = cleanInline(sectionPath);
        if (effectiveSection.isEmpty()) {
            effectiveSection = cleanInline(sectionTitle);
        }
        if (!effectiveSection.isEmpty()) {
            parts.add("章节: " + effectiveSection);
        }

        if (pageNumber != null && pageNumber > 0) {
            parts.add("页码: 第" + pageNumber + "页");
        }

        if (parts.isEmpty()) {
            return "";
        }
        return PREFIX_OPEN + String.join(" | ", parts) + PREFIX_CLOSE_NEWLINE;
    }

    public String buildContextualText(String fileName,
                                      String sectionPath,
                                      String sectionTitle,
                                      Integer pageNumber,
                                      String rawChunkText) {
        String body = rawChunkText == null ? "" : rawChunkText.trim();
        if (body.isEmpty()) {
            return "";
        }
        if (hasContextualPrefix(body)) {
            return body;
        }
        String prefix = buildPrefix(fileName, sectionPath, sectionTitle, pageNumber);
        if (prefix.isEmpty()) {
            return body;
        }
        return prefix + body;
    }

    public static boolean hasContextualPrefix(String text) {
        if (text == null) {
            return false;
        }
        return (text.startsWith(PREFIX_DOC_TAG)
                || text.startsWith(PREFIX_SECTION_TAG)
                || text.startsWith(PREFIX_PAGE_TAG))
                && text.contains(PREFIX_CLOSE_NEWLINE);
    }

    public static String stripPrefix(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        if (!hasContextualPrefix(text)) {
            return text;
        }
        int closeIdx = text.indexOf(PREFIX_CLOSE_NEWLINE);
        if (closeIdx < 0) {
            return text;
        }
        return text.substring(closeIdx + PREFIX_CLOSE_NEWLINE.length());
    }

    private String cleanInline(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return value.replace('\r', ' ')
                .replace('\n', ' ')
                .replace("】", "]")
                .replaceAll("\\s+", " ")
                .trim();
    }
}
