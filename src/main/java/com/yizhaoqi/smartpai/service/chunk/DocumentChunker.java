package com.yizhaoqi.smartpai.service.chunk;

import com.hankcs.hanlp.seg.common.Term;
import com.hankcs.hanlp.tokenizer.StandardTokenizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class DocumentChunker {

    private static final Logger logger = LoggerFactory.getLogger(DocumentChunker.class);

    private final ChunkingProperties properties;

    public DocumentChunker(ChunkingProperties properties) {
        this.properties = properties;
    }

    public ChunkingProperties getProperties() {
        return properties;
    }

    public ParentGrouping parentGrouping(int bufferLimit, Consumer<String> onParent) {
        int limit = Math.max(2, Math.min(properties.getParentTargetSize(), bufferLimit));
        return new ParentGrouping(limit, onParent);
    }

    /**
     * 按段落、句子、空白的优先级选取父块边界，每次仅保留一个待分组窗口。
     */
    public static final class ParentGrouping {
        private final int limit;
        private final Consumer<String> onParent;
        private final StringBuilder buffer = new StringBuilder();

        private ParentGrouping(int limit, Consumer<String> onParent) {
            this.limit = limit;
            this.onParent = onParent;
        }

        public void append(CharSequence text) {
            int start = 0;
            while (start < text.length()) {
                int count = (int) Math.min(text.length() - start, (long) limit + 1 - buffer.length());
                buffer.append(text, start, start + count);
                start += count;
                if (buffer.length() > limit) {
                    emit(nextBoundary());
                }
            }
        }

        public void finish() {
            emit(buffer.length());
        }

        private int nextBoundary() {
            int earliestBoundary = limit - limit / 4;
            int sentenceBoundary = 0;
            int spaceBoundary = 0;
            for (int i = limit; i >= earliestBoundary; i--) {
                char current = buffer.charAt(i - 1);
                if (current == '\n' && i > 1 && buffer.charAt(i - 2) == '\n') {
                    return i;
                }
                if (sentenceBoundary == 0 && "。！？；.!?;".indexOf(current) >= 0) {
                    sentenceBoundary = i;
                }
                if (spaceBoundary == 0 && Character.isWhitespace(current)) {
                    spaceBoundary = i;
                }
            }
            if (sentenceBoundary > 0) {
                return sentenceBoundary;
            }
            if (spaceBoundary > 0) {
                return spaceBoundary;
            }
            return Character.isSurrogatePair(buffer.charAt(limit - 1), buffer.charAt(limit)) ? limit - 1 : limit;
        }

        private void emit(int end) {
            String parent = buffer.substring(0, end).strip();
            buffer.delete(0, end);
            if (!parent.isEmpty()) {
                onParent.accept(parent);
            }
        }
    }

    /**
     * 智能文本分割，保持语义完整性
     */
    public List<String> chunk(String text) {
        if (text == null || text.isBlank()) {
            return new ArrayList<>();
        }

        int effectiveChunkSize = Math.max(1, properties.getChunkSize());
        List<String> baseChunks = splitTextIntoBaseChunks(text, effectiveChunkSize);
        List<String> mergedChunks = mergeSmallChunks(baseChunks, effectiveChunkSize);
        return addSemanticOverlap(mergedChunks, effectiveChunkSize);
    }

    private List<String> splitTextIntoBaseChunks(String text, int chunkSize) {
        List<String> chunks = new ArrayList<>();

        // 按段落分割
        String[] paragraphs = text.split("\n\n+");

        StringBuilder currentChunk = new StringBuilder();

        for (String paragraph : paragraphs) {
            if (paragraph == null || paragraph.isBlank()) {
                continue;
            }

            paragraph = paragraph.trim();

            // 如果单个段落超过chunk大小，需要进一步分割
            if (paragraph.length() > chunkSize) {
                // 先保存当前chunk
                if (currentChunk.length() > 0) {
                    chunks.add(currentChunk.toString().trim());
                    currentChunk = new StringBuilder();
                }

                // 按句子分割长段落
                List<String> sentenceChunks = splitLongParagraph(paragraph, chunkSize);
                chunks.addAll(sentenceChunks);
            }
            // 如果添加这个段落会超过chunk大小
            else if (currentChunk.length() + paragraph.length() + paragraphSeparatorLength(currentChunk) > chunkSize) {
                // 保存当前chunk
                if (currentChunk.length() > 0) {
                    chunks.add(currentChunk.toString().trim());
                }
                // 开始新chunk
                currentChunk = new StringBuilder(paragraph);
            }
            // 可以添加到当前chunk
            else {
                if (currentChunk.length() > 0) {
                    currentChunk.append("\n\n");
                }
                currentChunk.append(paragraph);
            }
        }

        // 添加最后一个chunk
        if (currentChunk.length() > 0) {
            chunks.add(currentChunk.toString().trim());
        }

        return chunks;
    }

    private int paragraphSeparatorLength(StringBuilder currentChunk) {
        return currentChunk.length() > 0 ? 2 : 0;
    }

    private List<String> mergeSmallChunks(List<String> chunks, int chunkSize) {
        List<String> merged = new ArrayList<>();
        int effectiveMinChunkSize = normalizedMinChunkSize(chunkSize);
        int maxMergedChunkSize = chunkSize + normalizedOverlapSize(chunkSize);

        for (String chunk : chunks) {
            String normalizedChunk = normalizeChunk(chunk);
            if (normalizedChunk.isEmpty()) {
                continue;
            }

            if (!merged.isEmpty()) {
                String previous = merged.get(merged.size() - 1);
                String combined = combineChunks(previous, normalizedChunk);
                if ((normalizedChunk.length() < effectiveMinChunkSize || previous.length() < effectiveMinChunkSize)
                        && combined.length() <= maxMergedChunkSize) {
                    merged.set(merged.size() - 1, combined);
                    continue;
                }
            }

            merged.add(normalizedChunk);
        }

        return merged;
    }

    private String normalizeChunk(String chunk) {
        return chunk == null ? "" : chunk.trim();
    }

    private int normalizedMinChunkSize(int chunkSize) {
        int minChunkSize = properties.getMinChunkSize();
        if (minChunkSize <= 0) {
            return 0;
        }
        return Math.min(minChunkSize, chunkSize);
    }

    private int normalizedOverlapSize(int chunkSize) {
        int overlapSize = properties.getOverlapSize();
        if (overlapSize <= 0 || chunkSize <= 1) {
            return 0;
        }
        return Math.min(overlapSize, chunkSize - 1);
    }

    private String combineChunks(String first, String second) {
        if (first == null || first.isBlank()) {
            return normalizeChunk(second);
        }
        if (second == null || second.isBlank()) {
            return normalizeChunk(first);
        }
        return normalizeChunk(first) + "\n\n" + normalizeChunk(second);
    }

    private List<String> addSemanticOverlap(List<String> chunks, int chunkSize) {
        int effectiveOverlapSize = normalizedOverlapSize(chunkSize);
        if (effectiveOverlapSize <= 0 || chunks.size() <= 1) {
            return chunks;
        }

        List<String> overlappedChunks = new ArrayList<>(chunks.size());
        overlappedChunks.add(chunks.get(0));

        for (int i = 1; i < chunks.size(); i++) {
            String overlapText = buildOverlapText(chunks.get(i - 1), effectiveOverlapSize);
            String currentChunk = chunks.get(i);
            if (overlapText.isEmpty()) {
                overlappedChunks.add(currentChunk);
            } else {
                overlappedChunks.add(overlapText + "\n\n" + currentChunk);
            }
        }

        return overlappedChunks;
    }

    private String buildOverlapText(String text, int maxLength) {
        if (text == null || text.isBlank() || maxLength <= 0) {
            return "";
        }

        List<String> sentences = splitIntoSentenceUnits(text);
        StringBuilder overlap = new StringBuilder();

        for (int i = sentences.size() - 1; i >= 0; i--) {
            String sentence = sentences.get(i).trim();
            if (sentence.isEmpty()) {
                continue;
            }

            if (sentence.length() > maxLength) {
                return overlap.isEmpty()
                        ? tailByTokenBoundary(sentence, maxLength)
                        : overlap.toString().trim();
            }

            if (overlap.length() + sentence.length() > maxLength) {
                break;
            }

            overlap.insert(0, sentence);
        }

        if (overlap.isEmpty()) {
            return tailByTokenBoundary(text, maxLength);
        }
        return overlap.toString().trim();
    }

    private List<String> splitIntoSentenceUnits(String text) {
        List<String> sentences = new ArrayList<>();
        Matcher matcher = Pattern.compile("[^。！？；.!?;]+[。！？；.!?;]?").matcher(text);
        while (matcher.find()) {
            String sentence = matcher.group().trim();
            if (!sentence.isEmpty()) {
                sentences.add(sentence);
            }
        }

        if (sentences.isEmpty()) {
            sentences.add(text.trim());
        }
        return sentences;
    }

    private String tailByTokenBoundary(String text, int maxLength) {
        if (text == null || text.isBlank() || maxLength <= 0) {
            return "";
        }

        String normalized = text.trim();
        if (normalized.length() <= maxLength) {
            return normalized;
        }

        try {
            List<Term> termList = StandardTokenizer.segment(normalized);
            StringBuilder tail = new StringBuilder();
            for (int i = termList.size() - 1; i >= 0; i--) {
                String word = termList.get(i).word;
                if (word == null || word.isEmpty()) {
                    continue;
                }
                if (tail.length() + word.length() > maxLength) {
                    break;
                }
                tail.insert(0, word);
            }

            if (!tail.isEmpty()) {
                return tail.toString();
            }
        } catch (Exception e) {
            logger.debug("HanLP overlap 边界处理失败，使用字符兜底: {}", e.getMessage());
        }

        return safeTailSubstring(normalized, maxLength);
    }

    private String safeTailSubstring(String text, int maxLength) {
        if (text == null || text.isEmpty() || maxLength <= 0) {
            return "";
        }
        if (text.length() <= maxLength) {
            return text;
        }
        int start = text.length() - maxLength;
        if (start > 0 && Character.isLowSurrogate(text.charAt(start))
                && Character.isHighSurrogate(text.charAt(start - 1))) {
            start++;
        }
        return start >= text.length() ? "" : text.substring(start);
    }

    /**
     * 分割长段落，按句子边界
     */
    private List<String> splitLongParagraph(String paragraph, int chunkSize) {
        List<String> chunks = new ArrayList<>();

        // 按句子分割
        String[] sentences = paragraph.split("(?<=[。！？；])|(?<=[.!?;])\\s+");

        StringBuilder currentChunk = new StringBuilder();

        for (String sentence : sentences) {
            if (currentChunk.length() + sentence.length() > chunkSize) {
                if (currentChunk.length() > 0) {
                    chunks.add(currentChunk.toString().trim());
                    currentChunk = new StringBuilder();
                }

                // 如果单个句子太长，按词分割
                if (sentence.length() > chunkSize) {
                    chunks.addAll(splitLongSentence(sentence, chunkSize));
                } else {
                    currentChunk.append(sentence);
                }
            } else {
                currentChunk.append(sentence);
            }
        }

        if (currentChunk.length() > 0) {
            chunks.add(currentChunk.toString().trim());
        }

        return chunks;
    }

    /**
     * 使用HanLP智能分割超长句子，中文按语义切割
     */
    private List<String> splitLongSentence(String sentence, int chunkSize) {
        List<String> chunks = new ArrayList<>();
        if (sentence == null || sentence.isEmpty()) {
            return chunks;
        }
        int effectiveChunkSize = Math.max(1, chunkSize);

        try {
            // 使用HanLP StandardTokenizer进行分词
            List<Term> termList = StandardTokenizer.segment(sentence);

            StringBuilder currentChunk = new StringBuilder();
            for (Term term : termList) {
                String word = term.word;
                if (word == null || word.isEmpty()) {
                    continue;
                }

                if (!currentChunk.isEmpty()
                        && Character.isHighSurrogate(currentChunk.charAt(currentChunk.length() - 1))
                        && Character.isLowSurrogate(word.charAt(0))) {
                    char highSurrogate = currentChunk.charAt(currentChunk.length() - 1);
                    currentChunk.setLength(currentChunk.length() - 1);
                    word = highSurrogate + word;
                }

                if (word.length() > effectiveChunkSize) {
                    if (!currentChunk.isEmpty()) {
                        chunks.add(currentChunk.toString());
                        currentChunk = new StringBuilder();
                    }
                    chunks.addAll(splitByCharacters(word, effectiveChunkSize));
                    continue;
                }

                // 如果添加这个词会超过chunk大小限制，且当前chunk不为空
                if (currentChunk.length() + word.length() > effectiveChunkSize && !currentChunk.isEmpty()) {
                    chunks.add(currentChunk.toString());
                    currentChunk = new StringBuilder();
                }

                currentChunk.append(word);
            }

            if (!currentChunk.isEmpty()) {
                chunks.add(currentChunk.toString());
            }

            if (chunks.isEmpty()) {
                chunks = splitByCharacters(sentence, effectiveChunkSize);
            }

            logger.debug("HanLP智能分词成功，原文长度: {}, 分词数: {}, 分块数: {}",
                    sentence.length(), termList.size(), chunks.size());

        } catch (Exception e) {
            logger.warn("HanLP分词异常: {}, 使用字符分割作为备用方案", e.getMessage());
            chunks = splitByCharacters(sentence, effectiveChunkSize);
        }

        return chunks;
    }

    /**
     * 备用方案：按字符分割（保护 surrogate pair）
     */
    private List<String> splitByCharacters(String sentence, int chunkSize) {
        List<String> chunks = new ArrayList<>();
        if (sentence == null || sentence.isEmpty()) {
            return chunks;
        }
        int effectiveChunkSize = Math.max(1, chunkSize);
        StringBuilder currentChunk = new StringBuilder();

        for (int i = 0; i < sentence.length(); ) {
            int charCount = (i + 1 < sentence.length()
                    && Character.isSurrogatePair(sentence.charAt(i), sentence.charAt(i + 1))) ? 2 : 1;

            if (currentChunk.length() + charCount > effectiveChunkSize && !currentChunk.isEmpty()) {
                chunks.add(currentChunk.toString());
                currentChunk = new StringBuilder();
            }

            currentChunk.append(sentence, i, i + charCount);
            i += charCount;
        }

        if (!currentChunk.isEmpty()) {
            chunks.add(currentChunk.toString());
        }

        return chunks;
    }
}
