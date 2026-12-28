package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.service.chunk.ContextualPrefixBuilder;
import com.yizhaoqi.smartpai.service.chunk.DocumentChunker;
import com.yizhaoqi.smartpai.service.chunk.StructuredDocumentChunker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.apache.tika.detect.DefaultDetector;
import org.apache.tika.detect.Detector;
import org.apache.tika.exception.TikaException;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.mime.MediaType;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.sax.BodyContentHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.*;
import java.net.URLEncoder;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ParseService {

    private static final Logger logger = LoggerFactory.getLogger(ParseService.class);
    private static final String PDF_PARSER_LITEPARSE = "liteparse";
    private static final Pattern LITEPARSE_PAGE_FOOTER_PATTERN = Pattern.compile("(?i)^No\\.\\s*\\d+\\s*/\\s*\\d+%?$");

    @Autowired
    private DocumentVectorRepository documentVectorRepository;

    @Autowired
    private UsageQuotaService usageQuotaService;

    @PersistenceContext
    private EntityManager entityManager;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final DocumentChunker documentChunker;

    private final StructuredDocumentChunker structuredDocumentChunker;

    @Value("${file.parsing.parent-chunk-size:1048576}")
    private int parentChunkSize;
    
    @Value("${file.parsing.buffer-size:8192}")
    private int bufferSize;
    
    @Value("${file.parsing.max-memory-threshold:0.8}")
    private double maxMemoryThreshold;

    @Value("${file.parsing.pdf.engine:liteparse}")
    private String pdfParsingEngine;

    @Value("${file.parsing.liteparse.command:lit}")
    private String liteParseCommand;

    @Value("${file.parsing.liteparse.ocr-enabled:true}")
    private boolean liteParseOcrEnabled;

    @Value("${file.parsing.liteparse.ocr-language:chi_sim+eng}")
    private String liteParseOcrLanguage;

    @Value("${aliyun.ocr.enabled:false}")
    private boolean aliyunOcrEnabled;

    @Value("${aliyun.ocr.callback-token:}")
    private String aliyunOcrCallbackToken;

    @Value("${server.port:8081}")
    private int serverPort;

    @Value("${server.servlet.context-path:}")
    private String serverContextPath;

    @Value("${file.parsing.liteparse.tessdata-path:}")
    private String liteParseTessdataPath;

    @Value("${file.parsing.liteparse.max-pages:1000}")
    private int liteParseMaxPages;

    @Value("${file.parsing.liteparse.dpi:150}")
    private int liteParseDpi;

    @Value("${file.parsing.liteparse.num-workers:0}")
    private int liteParseNumWorkers;

    @Value("${file.parsing.liteparse.timeout-seconds:300}")
    private long liteParseTimeoutSeconds;

    @Value("${file.parsing.max-concurrent-parses:8}")
    private int maxConcurrentParses = 8;

    @Value("${file.parsing.acquire-timeout-seconds:60}")
    private long acquireTimeoutSeconds = 60;

    @Value("${file.parsing.liteparse.max-concurrent-processes:2}")
    private int maxConcurrentLiteParseProcesses = 2;

    private volatile Semaphore parseSemaphore;
    private volatile Semaphore liteParseProcessSemaphore;
    
    public ParseService(DocumentChunker documentChunker) {
        this(documentChunker, new StructuredDocumentChunker(documentChunker));
    }

    @Autowired
    public ParseService(DocumentChunker documentChunker, StructuredDocumentChunker structuredDocumentChunker) {
        this.documentChunker = documentChunker;
        this.structuredDocumentChunker = structuredDocumentChunker;
    }

    /**
     * 以流式方式解析文件，将内容分块并保存到数据库，以避免OOM。
     * 采用"父文档-子切片"策略，并按文档格式路由至对应结构感知分块链路。
     *
     * @param fileMd5    文件的MD5哈希值，用于唯一标识文件
     * @param fileStream 文件输入流，用于读取文件内容
     * @param userId     上传用户ID
     * @param orgTag     组织标签
     * @param isPublic   是否公开
     * @param fileName   原始文件名（可选，用于多格式路由与 Tika 解析提示）
     * @throws IOException   如果文件读取过程中发生错误
     * @throws TikaException 如果文件解析过程中发生错误
     */
    @Transactional(rollbackFor = Exception.class)
    public void parseAndSave(String fileMd5, InputStream fileStream,
            String userId, String orgTag, boolean isPublic, String fileName) throws IOException, TikaException {
        logger.info("开始流式解析文件，fileMd5: {}, fileName: {}, userId: {}, orgTag: {}, isPublic: {}",
                fileMd5, fileName, userId, orgTag, isPublic);
        
        Semaphore permitPool = resolveParseSemaphore();
        acquirePermitOrThrow(permitPool, "文档流式解析并发背压保护");
        try {
            checkMemorySafetyWithoutFullGc();
            try (BufferedInputStream bufferedStream = new BufferedInputStream(fileStream, bufferSize)) {
                if (documentVectorRepository.existsByFileMd5AndUserIdNot(fileMd5, userId)) {
                    throw new IllegalStateException("无法替换其他用户的文档分块");
                }
                documentVectorRepository.deleteByFileMd5AndUserId(fileMd5, userId);

                ChunkWriter writer = new ChunkWriter(fileMd5, userId, orgTag, isPublic);
                readStructuredParents(bufferedStream, fileName, writer::save);
                logger.info("文件流式解析和入库完成，fileMd5: {}, 父块数: {}, 子块数: {}",
                        fileMd5, writer.parentCount, writer.childCount);
            } catch (SAXException e) {
                logger.error("文档解析失败，fileMd5: {}", fileMd5, e);
                throw new RuntimeException("文档解析失败", e);
            }
        } finally {
            permitPool.release();
        }
    }

    /**
     * 兼容旧版本的五参解析方法
     */
    @Transactional(rollbackFor = Exception.class)
    public void parseAndSave(String fileMd5, InputStream fileStream,
            String userId, String orgTag, boolean isPublic) throws IOException, TikaException {
        parseAndSave(fileMd5, fileStream, userId, orgTag, isPublic, null);
    }

    /**
     * 兼容旧版本的两参解析方法
     */
    @Transactional(rollbackFor = Exception.class)
    public void parseAndSave(String fileMd5, InputStream fileStream) throws IOException, TikaException {
        // 使用默认值调用新方法
        parseAndSave(fileMd5, fileStream, "unknown", "DEFAULT", false);
    }

    public EmbeddingEstimate estimateEmbeddingUsage(InputStream fileStream, String fileName) throws IOException, TikaException {
        logger.info("开始估算文档 Embedding Token, fileName: {}", fileName);
        Semaphore permitPool = resolveParseSemaphore();
        acquirePermitOrThrow(permitPool, "文档Token预估并发背压保护");
        try {
            checkMemorySafetyWithoutFullGc();
            try (BufferedInputStream bufferedStream = new BufferedInputStream(fileStream, bufferSize)) {
                EmbeddingUsageEstimator estimator = new EmbeddingUsageEstimator();
                readStructuredParents(bufferedStream, fileName, estimator::add);
                return new EmbeddingEstimate(estimator.tokens, estimator.childCount);
            } catch (SAXException e) {
                logger.error("文档 Embedding Token 估算失败", e);
                throw new RuntimeException("文档 Embedding Token 估算失败", e);
            }
        } finally {
            permitPool.release();
        }
    }

    public EmbeddingEstimate estimateEmbeddingUsage(InputStream fileStream) throws IOException, TikaException {
        return estimateEmbeddingUsage(fileStream, null);
    }

    /**
     * 基于信号量背压与无停顿内存水位检查，严禁手动调用 System.gc() 引发在线聊天 Stop-The-World 卡顿。
     */
    private void checkMemorySafetyWithoutFullGc() {
        if (maxMemoryThreshold <= 0 || maxMemoryThreshold >= 1.0) {
            return;
        }
        Runtime runtime = Runtime.getRuntime();
        long maxMemory = runtime.maxMemory();
        long usedMemory = runtime.totalMemory() - runtime.freeMemory();
        double memoryUsage = (double) usedMemory / maxMemory;
        if (memoryUsage > Math.max(maxMemoryThreshold, 0.92)) {
            logger.warn("JVM 内存水位偏高 ({}%)，交由后台并发信号量限流并触发 Kafka 退避重试",
                    String.format("%.2f", memoryUsage * 100));
            throw new RuntimeException("系统内存负载较高，任务稍后自动重试。当前使用率: "
                    + String.format("%.2f%%", memoryUsage * 100));
        }
    }

    private Semaphore resolveParseSemaphore() {
        Semaphore current = parseSemaphore;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (parseSemaphore == null) {
                parseSemaphore = new Semaphore(Math.max(1, maxConcurrentParses), true);
            }
            return parseSemaphore;
        }
    }

    private Semaphore resolveLiteParseSemaphore() {
        Semaphore current = liteParseProcessSemaphore;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (liteParseProcessSemaphore == null) {
                liteParseProcessSemaphore = new Semaphore(Math.max(1, maxConcurrentLiteParseProcesses), true);
            }
            return liteParseProcessSemaphore;
        }
    }

    private void acquirePermitOrThrow(Semaphore semaphore, String stageName) {
        long waitSeconds = Math.max(1L, acquireTimeoutSeconds);
        try {
            if (!semaphore.tryAcquire(waitSeconds, TimeUnit.SECONDS)) {
                throw new RuntimeException(stageName + "等待超时（并发解析队列繁忙，稍后自动重试）");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(stageName + "等待许可被中断", e);
        }
    }
    
    private void readStructuredParents(BufferedInputStream stream, String fileName,
            Consumer<StructuredDocumentChunker.StructuredParent> onParent)
            throws IOException, TikaException, SAXException {
        if (isPdfDocument(stream)) {
            List<LiteParsePage> liteParsePages = parsePdfWithLiteParse(stream);
            List<StructuredDocumentChunker.PdfPage> pdfPages = new ArrayList<>(liteParsePages.size());
            for (LiteParsePage page : liteParsePages) {
                if (page != null) {
                    pdfPages.add(new StructuredDocumentChunker.PdfPage(page.pageNumber(), page.text()));
                }
            }
            for (StructuredDocumentChunker.StructuredParent parent : structuredDocumentChunker.chunkPdfPages(pdfPages, parentChunkSize)) {
                onParent.accept(parent);
            }
            return;
        }

        if (isMarkdownFileName(fileName)) {
            String markdown = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            for (StructuredDocumentChunker.StructuredParent parent : structuredDocumentChunker.chunkMarkdown(markdown, parentChunkSize)) {
                onParent.accept(parent);
            }
            return;
        }

        Metadata metadata = buildMetadata(fileName);
        if (isWordFileName(fileName)) {
            parseWordDocument(stream, metadata, onParent);
            return;
        }

        if (looksLikeOfficeContainer(stream)) {
            try (TikaInputStream tikaStream = TikaInputStream.get(stream)) {
                Detector detector = new DefaultDetector();
                MediaType detectedType = detector.detect(tikaStream, metadata);
                if (isWordMediaType(detectedType)) {
                    parseWordDocument(tikaStream, metadata, onParent);
                } else {
                    parsePlainDocument(tikaStream, metadata, onParent);
                }
            }
            return;
        }

        parsePlainDocument(stream, metadata, onParent);
    }

    private void parseWordDocument(InputStream stream, Metadata metadata,
            Consumer<StructuredDocumentChunker.StructuredParent> onParent)
            throws IOException, TikaException, SAXException {
        WordStructureContentHandler handler = new WordStructureContentHandler();
        AutoDetectParser parser = new AutoDetectParser();
        parser.parse(stream, handler, metadata, new ParseContext());
        List<StructuredDocumentChunker.StructuredBlock> blocks = handler.getBlocks();
        for (StructuredDocumentChunker.StructuredParent parent : structuredDocumentChunker.chunkStructuredBlocks(blocks, parentChunkSize)) {
            onParent.accept(parent);
        }
    }

    private void parsePlainDocument(InputStream stream, Metadata metadata,
            Consumer<StructuredDocumentChunker.StructuredParent> onParent)
            throws IOException, TikaException, SAXException {
        DocumentChunker.ParentGrouping grouping = documentChunker.parentGrouping(
                parentChunkSize, parentText -> {
                    List<String> childTexts = documentChunker.chunk(parentText);
                    if (childTexts.isEmpty()) {
                        return;
                    }
                    List<StructuredDocumentChunker.StructuredChild> children = new ArrayList<>(childTexts.size());
                    for (String childText : childTexts) {
                        children.add(new StructuredDocumentChunker.StructuredChild(childText, null, null, null));
                    }
                    onParent.accept(new StructuredDocumentChunker.StructuredParent(
                            parentText, null, null, null, children));
                });
        AutoDetectParser parser = new AutoDetectParser();
        parser.parse(stream, new StreamingContentHandler(grouping), metadata, new ParseContext());
    }

    private Metadata buildMetadata(String fileName) {
        Metadata metadata = new Metadata();
        if (hasText(fileName)) {
            metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, fileName.trim());
        }
        return metadata;
    }

    private boolean isMarkdownFileName(String fileName) {
        if (!hasText(fileName)) {
            return false;
        }
        String lower = fileName.trim().toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".markdown");
    }

    private boolean isWordFileName(String fileName) {
        if (!hasText(fileName)) {
            return false;
        }
        String lower = fileName.trim().toLowerCase(Locale.ROOT);
        return lower.endsWith(".docx") || lower.endsWith(".doc");
    }

    private boolean looksLikeOfficeContainer(BufferedInputStream stream) throws IOException {
        stream.mark(Math.max(bufferSize, 16));
        byte[] header = stream.readNBytes(8);
        stream.reset();
        return isZipHeader(header) || isOle2Header(header);
    }

    private boolean isZipHeader(byte[] header) {
        return header.length >= 4
                && header[0] == 0x50
                && header[1] == 0x4B
                && ((header[2] == 0x03 && header[3] == 0x04)
                        || (header[2] == 0x05 && header[3] == 0x06)
                        || (header[2] == 0x07 && header[3] == 0x08));
    }

    private boolean isOle2Header(byte[] header) {
        return header.length >= 8
                && (header[0] & 0xFF) == 0xD0
                && (header[1] & 0xFF) == 0xCF
                && (header[2] & 0xFF) == 0x11
                && (header[3] & 0xFF) == 0xE0
                && (header[4] & 0xFF) == 0xA1
                && (header[5] & 0xFF) == 0xB1
                && (header[6] & 0xFF) == 0x1A
                && (header[7] & 0xFF) == 0xE1;
    }

    private boolean isWordMediaType(MediaType mediaType) {
        if (mediaType == null) {
            return false;
        }
        String baseType = mediaType.getBaseType().toString().toLowerCase(Locale.ROOT);
        return "application/msword".equals(baseType)
                || "application/vnd.openxmlformats-officedocument.wordprocessingml.document".equals(baseType)
                || "application/vnd.ms-word.document.macroenabled.12".equals(baseType)
                || "application/vnd.openxmlformats-officedocument.wordprocessingml.template".equals(baseType);
    }

    private static class WordStructureContentHandler extends DefaultHandler {
        private static final Pattern HEADING_CLASS_PATTERN = Pattern.compile("^(?:heading|标题)\\s*([1-6])(?:\\s+.*)?$");
        private static final Pattern SHORT_HEADING_CLASS_PATTERN = Pattern.compile("^h([1-6])$");
        private static final Pattern EXISTING_LIST_MARKER_PATTERN =
                Pattern.compile("^(?:[-*+•·▪◦–—]|\\d+[.)、]|\\(\\d+\\))\\s+.*");

        private final List<StructuredDocumentChunker.StructuredBlock> blocks = new ArrayList<>();
        private final List<String> pendingListItems = new ArrayList<>();
        private final Deque<Boolean> orderedListStack = new ArrayDeque<>();
        private final Deque<Integer> orderedListCounters = new ArrayDeque<>();

        private final StringBuilder activeText = new StringBuilder();
        private final StringBuilder listItemText = new StringBuilder();
        private final StringBuilder currentCellText = new StringBuilder();
        private final StringBuilder looseText = new StringBuilder();

        private boolean inBody;
        private int ignoredDepth;
        private StructuredDocumentChunker.BlockType activeBlockType;
        private int activeHeadingLevel;
        private boolean inListItem;

        private int tableDepth;
        private List<List<String>> currentTableRows;
        private List<String> currentRow;
        private boolean inTableCell;

        List<StructuredDocumentChunker.StructuredBlock> getBlocks() {
            return blocks;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attributes) {
            String tag = resolveTagName(localName, qName);
            if ("body".equals(tag)) {
                inBody = true;
                return;
            }
            if (!inBody) {
                return;
            }
            if ("script".equals(tag) || "style".equals(tag)) {
                ignoredDepth++;
                return;
            }
            if (ignoredDepth > 0) {
                return;
            }

            if ("table".equals(tag)) {
                if (tableDepth == 0) {
                    flushCurrentListItem();
                    flushLooseText();
                    flushPendingList();
                    currentTableRows = new ArrayList<>();
                }
                tableDepth++;
                return;
            }

            if (tableDepth > 0) {
                if (tableDepth == 1 && "tr".equals(tag)) {
                    currentRow = new ArrayList<>();
                } else if (tableDepth == 1 && ("td".equals(tag) || "th".equals(tag))) {
                    inTableCell = true;
                    currentCellText.setLength(0);
                } else if (inTableCell && isCellBreakTag(tag)) {
                    appendSpaceIfNeeded(currentCellText);
                }
                return;
            }

            if ("ul".equals(tag) || "ol".equals(tag)) {
                if (inListItem) {
                    flushCurrentListItem();
                }
                flushLooseText();
                orderedListStack.push("ol".equals(tag));
                orderedListCounters.push(0);
                return;
            }

            if ("li".equals(tag)) {
                flushLooseText();
                if (inListItem) {
                    flushCurrentListItem();
                }
                inListItem = true;
                listItemText.setLength(0);
                if (!orderedListStack.isEmpty() && Boolean.TRUE.equals(orderedListStack.peek())
                        && !orderedListCounters.isEmpty()) {
                    orderedListCounters.push(orderedListCounters.pop() + 1);
                }
                return;
            }

            if ("br".equals(tag)) {
                if (inListItem) {
                    appendSpaceIfNeeded(listItemText);
                } else if (activeBlockType == StructuredDocumentChunker.BlockType.HEADING) {
                    appendSpaceIfNeeded(activeText);
                } else if (activeBlockType != null) {
                    activeText.append('\n');
                } else {
                    looseText.append('\n');
                }
                return;
            }

            int headingTagLevel = resolveHeadingTagLevel(tag);
            if (headingTagLevel > 0) {
                if (inListItem) {
                    appendSpaceIfNeeded(listItemText);
                    return;
                }
                flushLooseText();
                flushPendingList();
                activeBlockType = StructuredDocumentChunker.BlockType.HEADING;
                activeHeadingLevel = headingTagLevel;
                activeText.setLength(0);
                return;
            }

            if ("p".equals(tag)) {
                if (inListItem) {
                    appendSpaceIfNeeded(listItemText);
                    return;
                }
                flushLooseText();
                String cssClass = getAttributeValue(attributes, "class");
                int headingLevel = resolveHeadingLevelFromClass(cssClass);
                if (headingLevel > 0) {
                    flushPendingList();
                    activeBlockType = StructuredDocumentChunker.BlockType.HEADING;
                    activeHeadingLevel = headingLevel;
                    activeText.setLength(0);
                } else if (isListParagraphClass(cssClass)) {
                    activeBlockType = StructuredDocumentChunker.BlockType.LIST;
                    activeHeadingLevel = 0;
                    activeText.setLength(0);
                } else {
                    flushPendingList();
                    activeBlockType = StructuredDocumentChunker.BlockType.PARAGRAPH;
                    activeHeadingLevel = 0;
                    activeText.setLength(0);
                }
                return;
            }

            if ("div".equals(tag) && !inListItem && activeBlockType == null) {
                flushLooseText();
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            if (!inBody || ignoredDepth > 0 || length <= 0) {
                return;
            }
            if (tableDepth > 0) {
                if (inTableCell) {
                    currentCellText.append(ch, start, length);
                }
                return;
            }
            if (inListItem) {
                listItemText.append(ch, start, length);
            } else if (activeBlockType != null) {
                activeText.append(ch, start, length);
            } else {
                looseText.append(ch, start, length);
            }
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            String tag = resolveTagName(localName, qName);
            if ("body".equals(tag)) {
                flushCurrentListItem();
                flushLooseText();
                flushPendingList();
                inBody = false;
                return;
            }
            if (!inBody) {
                return;
            }
            if ("script".equals(tag) || "style".equals(tag)) {
                ignoredDepth = Math.max(0, ignoredDepth - 1);
                return;
            }
            if (ignoredDepth > 0) {
                return;
            }

            if ("table".equals(tag) && tableDepth > 0) {
                tableDepth--;
                if (tableDepth == 0) {
                    if (currentTableRows != null && !currentTableRows.isEmpty()) {
                        blocks.add(StructuredDocumentChunker.StructuredBlock.table(currentTableRows));
                    }
                    currentTableRows = null;
                    currentRow = null;
                    inTableCell = false;
                    currentCellText.setLength(0);
                }
                return;
            }

            if (tableDepth > 0) {
                if (tableDepth == 1 && ("td".equals(tag) || "th".equals(tag)) && inTableCell) {
                    if (currentRow != null) {
                        currentRow.add(normalizeSingleLineText(currentCellText));
                    }
                    inTableCell = false;
                    currentCellText.setLength(0);
                } else if (tableDepth == 1 && "tr".equals(tag) && currentRow != null) {
                    if (hasNonBlankCell(currentRow) && currentTableRows != null) {
                        currentTableRows.add(List.copyOf(currentRow));
                    }
                    currentRow = null;
                }
                return;
            }

            if ("li".equals(tag)) {
                flushCurrentListItem();
                return;
            }

            if ("ul".equals(tag) || "ol".equals(tag)) {
                flushCurrentListItem();
                if (!orderedListStack.isEmpty()) {
                    orderedListStack.pop();
                }
                if (!orderedListCounters.isEmpty()) {
                    orderedListCounters.pop();
                }
                if (orderedListStack.isEmpty()) {
                    flushPendingList();
                }
                return;
            }

            if (resolveHeadingTagLevel(tag) > 0) {
                if (!inListItem && activeBlockType == StructuredDocumentChunker.BlockType.HEADING) {
                    String heading = normalizeSingleLineText(activeText);
                    if (!heading.isEmpty()) {
                        blocks.add(StructuredDocumentChunker.StructuredBlock.heading(activeHeadingLevel, heading));
                    }
                    activeBlockType = null;
                    activeHeadingLevel = 0;
                    activeText.setLength(0);
                }
                return;
            }

            if ("p".equals(tag)) {
                if (inListItem || activeBlockType == null) {
                    return;
                }
                if (activeBlockType == StructuredDocumentChunker.BlockType.HEADING) {
                    String heading = normalizeSingleLineText(activeText);
                    if (!heading.isEmpty()) {
                        blocks.add(StructuredDocumentChunker.StructuredBlock.heading(activeHeadingLevel, heading));
                    }
                } else if (activeBlockType == StructuredDocumentChunker.BlockType.LIST) {
                    String item = normalizeSingleLineText(activeText);
                    if (!item.isEmpty()) {
                        pendingListItems.add(formatListItem(item, false, 0));
                    }
                } else if (activeBlockType == StructuredDocumentChunker.BlockType.PARAGRAPH) {
                    String paragraph = normalizeMultiLineText(activeText);
                    if (!paragraph.isEmpty()) {
                        blocks.add(StructuredDocumentChunker.StructuredBlock.paragraph(paragraph));
                    }
                }
                activeBlockType = null;
                activeHeadingLevel = 0;
                activeText.setLength(0);
                return;
            }

            if ("div".equals(tag) && !inListItem && activeBlockType == null) {
                flushLooseText();
            }
        }

        @Override
        public void endDocument() {
            flushCurrentListItem();
            flushLooseText();
            flushPendingList();
        }

        private void flushCurrentListItem() {
            if (!inListItem) {
                return;
            }
            String item = normalizeSingleLineText(listItemText);
            if (!item.isEmpty()) {
                boolean ordered = !orderedListStack.isEmpty() && Boolean.TRUE.equals(orderedListStack.peek());
                int index = !orderedListCounters.isEmpty() ? Math.max(1, orderedListCounters.peek()) : 1;
                pendingListItems.add(formatListItem(item, ordered, index));
            }
            inListItem = false;
            listItemText.setLength(0);
        }

        private void flushPendingList() {
            if (pendingListItems.isEmpty()) {
                return;
            }
            blocks.add(StructuredDocumentChunker.StructuredBlock.list(String.join("\n", pendingListItems)));
            pendingListItems.clear();
        }

        private void flushLooseText() {
            if (looseText.isEmpty()) {
                return;
            }
            String text = normalizeMultiLineText(looseText);
            looseText.setLength(0);
            if (!text.isEmpty()) {
                flushPendingList();
                blocks.add(StructuredDocumentChunker.StructuredBlock.paragraph(text));
            }
        }

        private String formatListItem(String item, boolean ordered, int index) {
            if (EXISTING_LIST_MARKER_PATTERN.matcher(item).matches()) {
                return item;
            }
            return ordered ? (index + ". " + item) : ("- " + item);
        }

        private boolean hasNonBlankCell(List<String> row) {
            for (String cell : row) {
                if (cell != null && !cell.isBlank()) {
                    return true;
                }
            }
            return false;
        }

        private boolean isCellBreakTag(String tag) {
            return "p".equals(tag) || "br".equals(tag) || "div".equals(tag) || "li".equals(tag)
                    || resolveHeadingTagLevel(tag) > 0;
        }

        private void appendSpaceIfNeeded(StringBuilder sb) {
            if (!sb.isEmpty() && !Character.isWhitespace(sb.charAt(sb.length() - 1))) {
                sb.append(' ');
            }
        }

        private String resolveTagName(String localName, String qName) {
            String raw = (localName != null && !localName.isEmpty()) ? localName : qName;
            if (raw == null) {
                return "";
            }
            int colon = raw.indexOf(':');
            String clean = colon >= 0 ? raw.substring(colon + 1) : raw;
            return clean.toLowerCase(Locale.ROOT);
        }

        private String getAttributeValue(Attributes attributes, String name) {
            if (attributes == null) {
                return null;
            }
            String value = attributes.getValue(name);
            if (value != null) {
                return value;
            }
            for (int i = 0; i < attributes.getLength(); i++) {
                if (name.equalsIgnoreCase(attributes.getLocalName(i)) || name.equalsIgnoreCase(attributes.getQName(i))) {
                    return attributes.getValue(i);
                }
            }
            return null;
        }

        private int resolveHeadingTagLevel(String tag) {
            if (tag.length() == 2 && tag.charAt(0) == 'h' && tag.charAt(1) >= '1' && tag.charAt(1) <= '6') {
                return tag.charAt(1) - '0';
            }
            return 0;
        }

        private int resolveHeadingLevelFromClass(String cssClass) {
            if (cssClass == null || cssClass.isBlank()) {
                return 0;
            }
            String normalized = cssClass.trim()
                    .toLowerCase(Locale.ROOT)
                    .replaceAll("[\\s_-]+", " ");
            if (normalized.contains("toc")) {
                return 0;
            }
            if ("title".equals(normalized) || "document title".equals(normalized)
                    || "文档标题".equals(normalized) || "标题".equals(normalized)) {
                return 1;
            }
            if ("subtitle".equals(normalized) || "副标题".equals(normalized)) {
                return 2;
            }
            Matcher headingMatcher = HEADING_CLASS_PATTERN.matcher(normalized);
            if (headingMatcher.matches()) {
                return Integer.parseInt(headingMatcher.group(1));
            }
            Matcher shortMatcher = SHORT_HEADING_CLASS_PATTERN.matcher(normalized);
            if (shortMatcher.matches()) {
                return Integer.parseInt(shortMatcher.group(1));
            }
            return 0;
        }

        private boolean isListParagraphClass(String cssClass) {
            if (cssClass == null || cssClass.isBlank()) {
                return false;
            }
            String normalized = cssClass.trim()
                    .toLowerCase(Locale.ROOT)
                    .replaceAll("[\\s_-]+", " ");
            return normalized.contains("list")
                    || normalized.contains("bullet")
                    || normalized.contains("列表")
                    || normalized.contains("项目符号");
        }

        private String normalizeSingleLineText(CharSequence raw) {
            if (raw == null || raw.isEmpty()) {
                return "";
            }
            return raw.toString()
                    .replace('\u00A0', ' ')
                    .replaceAll("\\s+", " ")
                    .trim();
        }

        private String normalizeMultiLineText(CharSequence raw) {
            if (raw == null || raw.isEmpty()) {
                return "";
            }
            String[] lines = raw.toString()
                    .replace('\u00A0', ' ')
                    .replace("\r\n", "\n")
                    .replace('\r', '\n')
                    .split("\n", -1);
            List<String> cleaned = new ArrayList<>(lines.length);
            for (String line : lines) {
                String normalizedLine = line.replaceAll("[ \\t\\f]+", " ").trim();
                if (!normalizedLine.isEmpty()) {
                    cleaned.add(normalizedLine);
                }
            }
            return String.join("\n", cleaned);
        }
    }

    private static class StreamingContentHandler extends BodyContentHandler {
        private final DocumentChunker.ParentGrouping grouping;

        private StreamingContentHandler(DocumentChunker.ParentGrouping grouping) {
            super(-1);
            this.grouping = grouping;
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            grouping.append(CharBuffer.wrap(ch, start, length));
        }

        @Override
        public void endDocument() {
            grouping.finish();
        }
    }

    private class EmbeddingUsageEstimator {
        private long tokens;
        private int childCount;

        private void add(StructuredDocumentChunker.StructuredParent structuredParent) {
            if (structuredParent == null || structuredParent.children().isEmpty()) {
                return;
            }
            List<String> childTexts = structuredParent.children().stream()
                    .filter(child -> child != null && child.text() != null && !child.text().isBlank())
                    .map(StructuredDocumentChunker.StructuredChild::text)
                    .toList();
            if (childTexts.isEmpty()) {
                return;
            }
            childCount += childTexts.size();
            tokens += usageQuotaService.estimateEmbeddingTokens(childTexts);
        }
    }

    private class ChunkWriter {
        private final String fileMd5;
        private final String userId;
        private final String orgTag;
        private final boolean isPublic;
        private int parentCount;
        private int childCount;

        private ChunkWriter(String fileMd5, String userId, String orgTag, boolean isPublic) {
            this.fileMd5 = fileMd5;
            this.userId = userId;
            this.orgTag = orgTag;
            this.isPublic = isPublic;
        }

        private void save(StructuredDocumentChunker.StructuredParent structuredParent) {
            if (structuredParent == null || structuredParent.children().isEmpty()) {
                return;
            }
            List<StructuredDocumentChunker.StructuredChild> validChildren = structuredParent.children().stream()
                    .filter(child -> child != null && child.text() != null && !child.text().isBlank())
                    .toList();
            if (validChildren.isEmpty()) {
                return;
            }

            DocumentVector parent = createRow(
                    -++parentCount,
                    structuredParent.text(),
                    structuredParent.pageNumber(),
                    structuredParent.sectionTitle(),
                    structuredParent.sectionPath()
            );
            parent.setChunkType(DocumentVector.PARENT);
            Long parentId = saveRow(parent);
            if (parentId == null) {
                throw new IllegalStateException("父块保存后缺少主键");
            }

            for (StructuredDocumentChunker.StructuredChild structuredChild : validChildren) {
                DocumentVector child = createRow(
                        ++childCount,
                        structuredChild.text(),
                        structuredChild.pageNumber(),
                        structuredChild.sectionTitle(),
                        structuredChild.sectionPath()
                );
                child.setChunkType(DocumentVector.CHILD);
                child.setParentChunkId(parentId);
                child.setAnchorText(buildAnchorText(structuredChild.text()));
                saveRow(child);
            }
        }

        private DocumentVector createRow(int chunkId, String text, Integer pageNumber,
                String sectionTitle, String sectionPath) {
            DocumentVector row = new DocumentVector();
            row.setFileMd5(fileMd5);
            row.setChunkId(chunkId);
            row.setTextContent(text);
            row.setPageNumber(pageNumber);
            row.setSectionTitle(truncateSafely(sectionTitle, StructuredDocumentChunker.MAX_SECTION_TITLE_LENGTH));
            row.setSectionPath(truncateSafely(sectionPath, StructuredDocumentChunker.MAX_SECTION_PATH_LENGTH));
            row.setUserId(userId);
            row.setOrgTag(orgTag);
            row.setPublic(isPublic);
            return row;
        }

        private Long saveRow(DocumentVector row) {
            DocumentVector saved = documentVectorRepository.save(row);
            // IDENTITY 在保存时插入，分离实体以限制长事务的持久化上下文占用。
            entityManager.detach(saved);
            return saved.getVectorId();
        }
    }

    List<LiteParsePage> parsePdfWithLiteParse(InputStream fileStream) throws IOException {
        if (!PDF_PARSER_LITEPARSE.equalsIgnoreCase(pdfParsingEngine)) {
            throw new IOException("不支持的 PDF 解析引擎: " + pdfParsingEngine);
        }

        Semaphore ocrPermitPool = resolveLiteParseSemaphore();
        acquirePermitOrThrow(ocrPermitPool, "LiteParse PDF/OCR 外部进程并发背压保护");
        try {
            return executeLiteParseSubprocess(fileStream);
        } finally {
            ocrPermitPool.release();
        }
    }

    private List<LiteParsePage> executeLiteParseSubprocess(InputStream fileStream) throws IOException {
        Path inputPath = Files.createTempFile("paismart-liteparse-", ".pdf");
        Path outputPath = Files.createTempFile("paismart-liteparse-", ".json");
        Path stdoutPath = Files.createTempFile("paismart-liteparse-", ".out");
        Path stderrPath = Files.createTempFile("paismart-liteparse-", ".err");

        try {
            Files.copy(fileStream, inputPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

            List<String> command = buildLiteParseCommand(inputPath, outputPath);
            logger.info("调用 LiteParse 解析 PDF: command={}", maskLiteParseCommand(command));

            Process process;
            try {
                ProcessBuilder processBuilder = new ProcessBuilder(command)
                        .redirectOutput(stdoutPath.toFile())
                        .redirectError(stderrPath.toFile());
                applyLiteParseEnvironment(processBuilder);
                process = processBuilder.start();
            } catch (IOException e) {
                throw new IOException("启动 LiteParse 失败，请确认已安装 lit 命令或配置 file.parsing.liteparse.command: " + liteParseCommand, e);
            }

            boolean finished;
            try {
                finished = process.waitFor(liteParseTimeoutSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待 LiteParse 解析被中断", e);
            }

            if (!finished) {
                process.destroyForcibly();
                throw new IOException("LiteParse 解析超时: " + liteParseTimeoutSeconds + " 秒");
            }

            int exitCode = process.exitValue();
            if (exitCode != 0) {
                String stderr = readProcessLog(stderrPath);
                String stdout = readProcessLog(stdoutPath);
                throw new IOException("LiteParse 解析失败，exitCode=" + exitCode
                        + ", stderr=" + stderr + ", stdout=" + stdout);
            }

            return readLiteParsePages(outputPath);
        } finally {
            deleteQuietly(inputPath);
            deleteQuietly(outputPath);
            deleteQuietly(stdoutPath);
            deleteQuietly(stderrPath);
        }
    }

    private List<String> buildLiteParseCommand(Path inputPath, Path outputPath) {
        List<String> command = new ArrayList<>();
        command.add(liteParseCommand);
        command.add("parse");
        command.add(inputPath.toString());
        command.add("--format");
        command.add("json");
        command.add("--output");
        command.add(outputPath.toString());
        command.add("--max-pages");
        command.add(String.valueOf(liteParseMaxPages));
        command.add("--dpi");
        command.add(String.valueOf(liteParseDpi));

        if (!liteParseOcrEnabled) {
            command.add("--no-ocr");
        } else {
            command.add("--ocr-language");
            command.add(liteParseOcrLanguage);
            String ocrServerUrl = effectiveLiteParseOcrServerUrl();
            if (hasText(ocrServerUrl)) {
                command.add("--ocr-server-url");
                command.add(ocrServerUrl);
            }
        }

        if (liteParseNumWorkers > 0) {
            command.add("--num-workers");
            command.add(String.valueOf(liteParseNumWorkers));
        }

        command.add("--quiet");
        return command;
    }

    private String effectiveLiteParseOcrServerUrl() {
        if (!aliyunOcrEnabled) {
            return "";
        }

        String contextPath = normalizeContextPath(serverContextPath);
        String url = "http://127.0.0.1:" + serverPort + contextPath + "/api/v1/internal/ocr/liteparse";
        if (hasText(aliyunOcrCallbackToken)) {
            url += "?token=" + URLEncoder.encode(aliyunOcrCallbackToken.trim(), StandardCharsets.UTF_8);
        }
        return url;
    }

    private String normalizeContextPath(String contextPath) {
        if (!hasText(contextPath) || "/".equals(contextPath.trim())) {
            return "";
        }
        String normalized = contextPath.trim();
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        if (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private void applyLiteParseEnvironment(ProcessBuilder processBuilder) {
        if (hasText(liteParseTessdataPath)) {
            processBuilder.environment().put("TESSDATA_PREFIX", liteParseTessdataPath.trim());
        }
    }

    private List<LiteParsePage> readLiteParsePages(Path outputPath) throws IOException {
        JsonNode root = objectMapper.readTree(outputPath.toFile());
        JsonNode pagesNode = root.path("pages");
        if (!pagesNode.isArray()) {
            throw new IOException("LiteParse 输出缺少 pages 数组");
        }

        List<LiteParsePage> pages = new ArrayList<>();
        for (JsonNode pageNode : pagesNode) {
            int pageNumber = pageNode.path("page").asInt(0);
            if (pageNumber <= 0) {
                pageNumber = pages.size() + 1;
            }

            String pageText = pageNode.path("text").asText("");
            pages.add(new LiteParsePage(pageNumber, normalizeLiteParseText(pageText)));
        }

        return pages;
    }

    private String normalizeLiteParseText(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }

        String[] lines = text
                .replace('\u00A0', ' ')
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .split("\n", -1);

        List<String> cleanedLines = new ArrayList<>(lines.length);
        boolean previousBlank = true;
        for (String line : lines) {
            String cleanedLine = normalizeLiteParseLine(line);
            if (cleanedLine.isBlank() || shouldSkipLiteParseLine(cleanedLine)) {
                if (!previousBlank) {
                    cleanedLines.add("");
                    previousBlank = true;
                }
                continue;
            }

            cleanedLines.add(cleanedLine);
            previousBlank = false;
        }

        return String.join("\n", cleanedLines)
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
    }

    private String normalizeLiteParseLine(String line) {
        if (line == null || line.isBlank()) {
            return "";
        }

        String cleaned = line.strip()
                .replaceAll("[ \\t\\x0B\\f]+", " ");

        cleaned = cleaned.replaceAll("(?<=\\p{IsHan})\\s+(?=\\p{IsHan})", "");
        cleaned = cleaned.replaceAll("(?<=[A-Za-z0-9])\\s+(?=\\p{IsHan})", "");
        cleaned = cleaned.replaceAll("(?<=\\p{IsHan})\\s+(?=[A-Za-z0-9])", "");
        cleaned = cleaned.replaceAll("\\s+([，。！？；：、）】》])", "$1");
        cleaned = cleaned.replaceAll("([，。！？；：、])\\s+(?=\\p{IsHan})", "$1");
        cleaned = cleaned.replaceAll("([（【《])\\s+", "$1");
        return cleaned.trim();
    }

    private boolean shouldSkipLiteParseLine(String line) {
        return LITEPARSE_PAGE_FOOTER_PATTERN.matcher(line).matches();
    }

    private String readProcessLog(Path path) {
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8).trim();
            int maxLength = 2000;
            if (content.length() <= maxLength) {
                return content;
            }
            return content.substring(0, maxLength) + "...";
        } catch (IOException e) {
            return "";
        }
    }

    private void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            logger.debug("删除临时文件失败: {}", path, e);
        }
    }

    private boolean isPdfDocument(BufferedInputStream stream) throws IOException {
        stream.mark(Math.max(bufferSize, 16));
        byte[] header = stream.readNBytes(5);
        stream.reset();
        return header.length == 5 && "%PDF-".equals(new String(header, StandardCharsets.US_ASCII));
    }

    private List<String> maskLiteParseCommand(List<String> command) {
        List<String> masked = new ArrayList<>(command.size());
        for (int i = 0; i < command.size(); i++) {
            String arg = command.get(i);
            if (i > 0 && "--password".equals(command.get(i - 1))) {
                masked.add("******");
            } else {
                masked.add(arg);
            }
        }
        return masked;
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private String buildAnchorText(String chunk) {
        if (chunk == null || chunk.isBlank()) {
            return null;
        }

        String normalized = chunk.replaceAll("\\s+", " ").trim();
        int maxLength = 120;
        if (normalized.length() <= maxLength) {
            return normalized;
        }
        return normalized.substring(0, maxLength) + "…";
    }

    private String truncateSafely(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() <= maxLength) {
            return trimmed;
        }
        int end = maxLength;
        if (end > 1 && Character.isHighSurrogate(trimmed.charAt(end - 1))
                && Character.isLowSurrogate(trimmed.charAt(end))) {
            end--;
        }
        return trimmed.substring(0, end);
    }

    record LiteParsePage(int pageNumber, String text) {
    }

    public record EmbeddingEstimate(long estimatedTokens, int estimatedChunkCount) {
    }
}
