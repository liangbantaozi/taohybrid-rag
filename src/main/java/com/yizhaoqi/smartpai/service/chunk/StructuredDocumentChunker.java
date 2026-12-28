package com.yizhaoqi.smartpai.service.chunk;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 面向 Markdown、Word 结构块与 PDF 页的结构感知分块器。
 */
@Component
public class StructuredDocumentChunker {

    public static final int MAX_SECTION_TITLE_LENGTH = 255;
    public static final int MAX_SECTION_PATH_LENGTH = 512;
    private static final String SECTION_PATH_SEPARATOR = " > ";

    private static final Pattern ATX_HEADING_PATTERN = Pattern.compile("^\\s{0,3}(#{1,6})(?:[ \\t]+(.*?))?\\s*$");
    private static final Pattern FENCE_OPEN_PATTERN = Pattern.compile("^\\s{0,3}(`{3,}|~{3,})(.*)$");
    private static final Pattern LIST_ITEM_PATTERN = Pattern.compile("^\\s*(?:[-*+]|\\d+[.)])[ \\t]+\\S.*$");
    private static final Pattern TABLE_DELIMITER_CELL_PATTERN = Pattern.compile("^:?-+:?$");
    private static final Pattern PDF_CHAPTER_HEADING_PATTERN =
            Pattern.compile("^第[一二三四五六七八九十百零〇\\d]{1,6}[章节篇部](?:[\\s、.．:：\\-]+\\S.{0,48})?$");
    private static final Pattern PDF_NUMBERED_HEADING_PATTERN =
            Pattern.compile("^(\\d{1,2}(?:\\.\\d{1,3}){1,3})[\\s、.．]+([^\\d\\s].{0,48})$");
    private static final Pattern PDF_CN_ENUM_HEADING_PATTERN =
            Pattern.compile("^[一二三四五六七八九十]{1,3}、\\s*\\S.{1,45}$");

    private final DocumentChunker documentChunker;

    public StructuredDocumentChunker(DocumentChunker documentChunker) {
        this.documentChunker = Objects.requireNonNull(documentChunker, "documentChunker must not be null");
    }

    public record PdfPage(int pageNumber, String text) {
    }

    public enum BlockType {
        HEADING,
        PARAGRAPH,
        LIST,
        CODE,
        TABLE
    }

    public record StructuredBlock(
            BlockType type,
            int headingLevel,
            String text,
            List<List<String>> tableRows,
            Integer pageNumber
    ) {
        public StructuredBlock {
            tableRows = tableRows == null ? List.of() : List.copyOf(tableRows);
        }

        public static StructuredBlock heading(int level, String title) {
            return heading(level, title, null);
        }

        public static StructuredBlock heading(int level, String title, Integer pageNumber) {
            return new StructuredBlock(BlockType.HEADING, clampHeadingLevel(level), title, List.of(), pageNumber);
        }

        public static StructuredBlock paragraph(String text) {
            return paragraph(text, null);
        }

        public static StructuredBlock paragraph(String text, Integer pageNumber) {
            return new StructuredBlock(BlockType.PARAGRAPH, 0, text, List.of(), pageNumber);
        }

        public static StructuredBlock list(String text) {
            return list(text, null);
        }

        public static StructuredBlock list(String text, Integer pageNumber) {
            return new StructuredBlock(BlockType.LIST, 0, text, List.of(), pageNumber);
        }

        public static StructuredBlock code(String text) {
            return code(text, null);
        }

        public static StructuredBlock code(String text, Integer pageNumber) {
            return new StructuredBlock(BlockType.CODE, 0, text, List.of(), pageNumber);
        }

        public static StructuredBlock table(List<List<String>> rows) {
            return table(rows, null);
        }

        public static StructuredBlock table(List<List<String>> rows, Integer pageNumber) {
            return new StructuredBlock(BlockType.TABLE, 0, null, rows == null ? List.of() : rows, pageNumber);
        }
    }

    public record StructuredChild(
            String text,
            Integer pageNumber,
            String sectionTitle,
            String sectionPath
    ) {
    }

    public record StructuredParent(
            String text,
            Integer pageNumber,
            String sectionTitle,
            String sectionPath,
            List<StructuredChild> children
    ) {
        public StructuredParent {
            children = children == null ? List.of() : List.copyOf(children);
        }
    }

    /**
     * 对 Markdown 文本进行结构感知分块：识别 ATX 标题、围栏代码块、管道表格、列表与段落。
     */
    public List<StructuredParent> chunkMarkdown(String markdown, int maxParentSize) {
        if (markdown == null || markdown.isBlank()) {
            return List.of();
        }
        List<StructuredBlock> blocks = parseMarkdownBlocks(markdown);
        return chunkStructuredBlocks(blocks, maxParentSize);
    }

    /**
     * 对 PDF 页列表进行短页跨页聚合分块，同时保留每个子块的精确原始页码。
     */
    public List<StructuredParent> chunkPdfPages(List<PdfPage> pages, int maxParentSize) {
        if (pages == null || pages.isEmpty()) {
            return List.of();
        }

        int effectiveParentLimit = effectiveParentLimit(maxParentSize);
        List<StructuredParent> parents = new ArrayList<>();
        List<PdfPage> bufferedPages = new ArrayList<>();
        List<HeadingEntry> pdfHeadingStack = new ArrayList<>();
        int bufferedLength = 0;

        for (PdfPage page : pages) {
            if (page == null || page.text() == null || page.text().isBlank()) {
                continue;
            }

            String text = page.text().strip();
            updatePdfHeadingStackFromText(text, pdfHeadingStack);
            if (text.length() > effectiveParentLimit) {
                flushPdfBuffer(bufferedPages, parents, pdfHeadingStack);
                bufferedLength = 0;

                String pageSectionTitle = currentSectionTitle(pdfHeadingStack);
                String pageSectionPath = currentSectionPath(pdfHeadingStack);
                DocumentChunker.ParentGrouping grouping = documentChunker.parentGrouping(effectiveParentLimit, segment -> {
                    List<String> chunkTexts = documentChunker.chunk(segment);
                    if (chunkTexts.isEmpty()) {
                        return;
                    }
                    List<StructuredChild> children = new ArrayList<>(chunkTexts.size());
                    for (String chunkText : chunkTexts) {
                        children.add(new StructuredChild(chunkText, page.pageNumber(), pageSectionTitle, pageSectionPath));
                    }
                    parents.add(new StructuredParent(segment, page.pageNumber(), pageSectionTitle, pageSectionPath, children));
                });
                grouping.append(text);
                grouping.finish();
                continue;
            }

            int addedLength = bufferedPages.isEmpty() ? text.length() : 2 + text.length();
            if (!bufferedPages.isEmpty() && bufferedLength + addedLength > effectiveParentLimit) {
                flushPdfBuffer(bufferedPages, parents, pdfHeadingStack);
                bufferedLength = 0;
                addedLength = text.length();
            }

            bufferedPages.add(new PdfPage(page.pageNumber(), text));
            bufferedLength += addedLength;
        }

        flushPdfBuffer(bufferedPages, parents, pdfHeadingStack);
        return parents;
    }

    /**
     * 对结构块序列（Word 或 Markdown 解析结果）进行父子聚合分块。
     */
    public List<StructuredParent> chunkStructuredBlocks(List<StructuredBlock> blocks, int maxParentSize) {
        if (blocks == null || blocks.isEmpty()) {
            return List.of();
        }

        int effectiveParentLimit = effectiveParentLimit(maxParentSize);
        int effectiveChunkSize = effectiveChunkSize();

        List<StructuredParent> parents = new ArrayList<>();
        List<HeadingEntry> headingStack = new ArrayList<>();
        List<String> pendingHeadings = new ArrayList<>();
        Integer pendingHeadingPage = null;
        ParentBuilder currentParent = new ParentBuilder();

        for (StructuredBlock block : blocks) {
            if (block == null || block.type() == null) {
                continue;
            }

            if (block.type() == BlockType.HEADING) {
                String rawHeading = block.text() == null ? "" : block.text().trim();
                String cleanTitle = extractHeadingTitle(rawHeading);
                if (cleanTitle.isEmpty()) {
                    continue;
                }

                flushParentBuilder(currentParent, parents, effectiveChunkSize);
                pushHeading(headingStack, clampHeadingLevel(block.headingLevel()), cleanTitle);
                pendingHeadings.add(rawHeading);
                if (pendingHeadingPage == null) {
                    pendingHeadingPage = block.pageNumber();
                }
                continue;
            }

            List<List<String>> normalizedTableRows = List.of();
            String renderedText;
            if (block.type() == BlockType.TABLE) {
                normalizedTableRows = resolveTableRows(block);
                if (normalizedTableRows.isEmpty()) {
                    continue;
                }
                renderedText = formatFullTable(normalizedTableRows);
            } else {
                renderedText = block.text() == null ? "" : block.text().trim();
                if (renderedText.isEmpty()) {
                    continue;
                }
            }

            String sectionTitle = currentSectionTitle(headingStack);
            String sectionPath = currentSectionPath(headingStack);
            String headingPrefix = consumePendingHeadings(pendingHeadings);
            Integer entryPage = block.pageNumber() != null ? block.pageNumber() : pendingHeadingPage;
            pendingHeadingPage = null;

            String entryFullText = combineWithPrefix(headingPrefix, renderedText);
            if (entryFullText.length() > effectiveParentLimit) {
                flushParentBuilder(currentParent, parents, effectiveChunkSize);
                emitOversizedBlock(
                        block.type(),
                        renderedText,
                        normalizedTableRows,
                        headingPrefix,
                        entryPage,
                        sectionTitle,
                        sectionPath,
                        effectiveParentLimit,
                        effectiveChunkSize,
                        parents
                );
                continue;
            }

            int addedLength = currentParent.isEmpty() ? entryFullText.length() : 2 + entryFullText.length();
            if (!currentParent.isEmpty() && currentParent.textLength + addedLength > effectiveParentLimit) {
                flushParentBuilder(currentParent, parents, effectiveChunkSize);
            }

            if (currentParent.isEmpty()) {
                currentParent.sectionTitle = sectionTitle;
                currentParent.sectionPath = sectionPath;
            }
            currentParent.add(new ParentEntry(block.type(), renderedText, normalizedTableRows, entryPage, headingPrefix));
        }

        flushParentBuilder(currentParent, parents, effectiveChunkSize);

        if (!pendingHeadings.isEmpty()) {
            handleTrailingOrphanHeadings(
                    pendingHeadings,
                    pendingHeadingPage,
                    currentSectionTitle(headingStack),
                    currentSectionPath(headingStack),
                    effectiveParentLimit,
                    parents
            );
        }

        return parents;
    }

    /**
     * 通用表格切块（使用配置的 chunkSize）：每块保留完整表头与分隔行。
     */
    public List<String> chunkTable(List<List<String>> rows) {
        return chunkTable(rows, effectiveChunkSize());
    }

    /**
     * 通用表格切块：按“表头 + 若干数据行”切分，每块重复保留表头；单行超长时仍保留表头不丢弃。
     */
    public List<String> chunkTable(List<List<String>> rows, int maxChunkSize) {
        List<List<String>> normalized = normalizeTableRows(rows);
        if (normalized.isEmpty()) {
            return List.of();
        }
        return splitTableRows(normalized, Math.max(1, maxChunkSize), Math.max(1, maxChunkSize));
    }

    List<StructuredBlock> parseMarkdownBlocks(String markdown) {
        String normalized = stripBom(markdown)
                .replace("\r\n", "\n")
                .replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);

        List<StructuredBlock> blocks = new ArrayList<>();
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            if (line.isBlank()) {
                i++;
                continue;
            }

            // 1. 围栏代码块（优先级最高，代码块内部不识别标题、表格或列表）
            FenceInfo fence = matchFenceOpen(line);
            if (fence != null) {
                List<String> codeLines = new ArrayList<>();
                codeLines.add(line.stripTrailing());
                i++;
                while (i < lines.length) {
                    String current = lines[i];
                    codeLines.add(current.stripTrailing());
                    i++;
                    if (isFenceClose(current, fence)) {
                        break;
                    }
                }
                blocks.add(StructuredBlock.code(String.join("\n", codeLines)));
                continue;
            }

            // 2. ATX 标题
            Matcher headingMatcher = ATX_HEADING_PATTERN.matcher(line);
            if (headingMatcher.matches()) {
                int level = headingMatcher.group(1).length();
                String cleanTitle = extractHeadingTitle(line.trim());
                if (!cleanTitle.isEmpty()) {
                    blocks.add(StructuredBlock.heading(level, line.trim()));
                }
                i++;
                continue;
            }

            // 3. Markdown 管道表格（表头 + 分隔行 + 数据行）
            if (isMarkdownTableStart(lines, i)) {
                List<List<String>> rows = new ArrayList<>();
                rows.add(parseMarkdownTableRow(lines[i]));
                i += 2; // 跳过表头和分隔行
                while (i < lines.length && !lines[i].isBlank() && isMarkdownTableDataRow(lines[i])) {
                    rows.add(parseMarkdownTableRow(lines[i]));
                    i++;
                }
                blocks.add(StructuredBlock.table(rows));
                continue;
            }

            // 4. 列表块
            if (LIST_ITEM_PATTERN.matcher(line).matches()) {
                List<String> listLines = new ArrayList<>();
                listLines.add(line.stripTrailing());
                i++;
                while (i < lines.length && !lines[i].isBlank()) {
                    if (matchFenceOpen(lines[i]) != null
                            || ATX_HEADING_PATTERN.matcher(lines[i]).matches()
                            || isMarkdownTableStart(lines, i)) {
                        break;
                    }
                    if (LIST_ITEM_PATTERN.matcher(lines[i]).matches() || isIndentedContinuation(lines[i])) {
                        listLines.add(lines[i].stripTrailing());
                        i++;
                    } else {
                        break;
                    }
                }
                blocks.add(StructuredBlock.list(String.join("\n", listLines)));
                continue;
            }

            // 5. 普通段落
            List<String> paragraphLines = new ArrayList<>();
            paragraphLines.add(line.strip());
            i++;
            while (i < lines.length && !lines[i].isBlank()) {
                if (matchFenceOpen(lines[i]) != null
                        || ATX_HEADING_PATTERN.matcher(lines[i]).matches()
                        || isMarkdownTableStart(lines, i)
                        || LIST_ITEM_PATTERN.matcher(lines[i]).matches()) {
                    break;
                }
                paragraphLines.add(lines[i].strip());
                i++;
            }
            blocks.add(StructuredBlock.paragraph(String.join("\n", paragraphLines)));
        }

        return blocks;
    }

    private void flushPdfBuffer(List<PdfPage> bufferedPages,
                                List<StructuredParent> parents,
                                List<HeadingEntry> pdfHeadingStack) {
        if (bufferedPages.isEmpty()) {
            return;
        }

        StringBuilder parentText = new StringBuilder();
        List<StructuredChild> children = new ArrayList<>();
        Integer firstPageNumber = bufferedPages.get(0).pageNumber();
        String sectionTitle = currentSectionTitle(pdfHeadingStack);
        String sectionPath = currentSectionPath(pdfHeadingStack);

        for (PdfPage page : bufferedPages) {
            if (!parentText.isEmpty()) {
                parentText.append("\n\n");
            }
            parentText.append(page.text());

            List<String> pageChunks = documentChunker.chunk(page.text());
            for (String chunkText : pageChunks) {
                children.add(new StructuredChild(chunkText, page.pageNumber(), sectionTitle, sectionPath));
            }
        }

        if (!children.isEmpty()) {
            parents.add(new StructuredParent(parentText.toString(), firstPageNumber, sectionTitle, sectionPath, children));
        }
        bufferedPages.clear();
    }

    private void updatePdfHeadingStackFromText(String pageText, List<HeadingEntry> headingStack) {
        if (pageText == null || pageText.isBlank()) {
            return;
        }
        String[] lines = pageText.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine == null ? "" : rawLine.trim();
            if (line.isEmpty() || line.length() > 60 || line.endsWith("。") || line.endsWith("；") || line.endsWith(";")) {
                continue;
            }
            if (PDF_CHAPTER_HEADING_PATTERN.matcher(line).matches()) {
                pushHeading(headingStack, 1, line);
            } else if (PDF_CN_ENUM_HEADING_PATTERN.matcher(line).matches()) {
                pushHeading(headingStack, 2, line);
            } else {
                Matcher numbered = PDF_NUMBERED_HEADING_PATTERN.matcher(line);
                if (numbered.matches()) {
                    int dots = (int) numbered.group(1).chars().filter(ch -> ch == '.').count();
                    pushHeading(headingStack, clampHeadingLevel(1 + dots), line);
                }
            }
        }
    }

    private void flushParentBuilder(ParentBuilder builder, List<StructuredParent> parents, int chunkSize) {
        if (builder.isEmpty()) {
            return;
        }

        String parentText = builder.buildParentText();
        Integer parentPage = builder.firstPageNumber();
        List<StructuredChild> children = new ArrayList<>();

        int i = 0;
        while (i < builder.entries.size()) {
            ParentEntry entry = builder.entries.get(i);
            if (entry.type == BlockType.PARAGRAPH || entry.type == BlockType.LIST) {
                String headingPrefix = entry.boundHeadingPrefix;
                Integer groupPage = entry.pageNumber;
                StringBuilder proseBody = new StringBuilder(entry.renderedText);
                i++;
                while (i < builder.entries.size()) {
                    ParentEntry next = builder.entries.get(i);
                    if ((next.type == BlockType.PARAGRAPH || next.type == BlockType.LIST)
                            && next.boundHeadingPrefix == null
                            && Objects.equals(groupPage, next.pageNumber)) {
                        proseBody.append("\n\n").append(next.renderedText);
                        i++;
                    } else {
                        break;
                    }
                }
                for (String chunkText : chunkProseWithHeading(headingPrefix, proseBody.toString(), chunkSize)) {
                    children.add(new StructuredChild(chunkText, groupPage, builder.sectionTitle, builder.sectionPath));
                }
            } else if (entry.type == BlockType.CODE) {
                for (String chunkText : chunkCodeWithHeading(entry.boundHeadingPrefix, entry.renderedText, chunkSize)) {
                    children.add(new StructuredChild(chunkText, entry.pageNumber, builder.sectionTitle, builder.sectionPath));
                }
                i++;
            } else if (entry.type == BlockType.TABLE) {
                for (String chunkText : chunkTableWithHeading(entry.boundHeadingPrefix, entry.tableRows, chunkSize)) {
                    children.add(new StructuredChild(chunkText, entry.pageNumber, builder.sectionTitle, builder.sectionPath));
                }
                i++;
            } else {
                i++;
            }
        }

        if (!children.isEmpty()) {
            parents.add(new StructuredParent(parentText, parentPage, builder.sectionTitle, builder.sectionPath, children));
        }
        builder.clear();
    }

    private void emitOversizedBlock(
            BlockType type,
            String renderedText,
            List<List<String>> normalizedTableRows,
            String headingPrefix,
            Integer pageNumber,
            String sectionTitle,
            String sectionPath,
            int parentLimit,
            int chunkSize,
            List<StructuredParent> parents
    ) {
        if (type == BlockType.TABLE) {
            emitOversizedTable(normalizedTableRows, headingPrefix, pageNumber, sectionTitle, sectionPath,
                    parentLimit, chunkSize, parents);
            return;
        }
        if (type == BlockType.CODE) {
            emitOversizedCode(renderedText, headingPrefix, pageNumber, sectionTitle, sectionPath,
                    parentLimit, chunkSize, parents);
            return;
        }

        List<String> parentSegments = splitProseForParents(renderedText, type, parentLimit);
        for (int idx = 0; idx < parentSegments.size(); idx++) {
            String segment = parentSegments.get(idx);
            String prefix = idx == 0 ? headingPrefix : null;
            String parentText = combineWithPrefix(prefix, segment);
            List<String> chunkTexts = chunkProseWithHeading(prefix, segment, chunkSize);
            if (chunkTexts.isEmpty()) {
                continue;
            }
            List<StructuredChild> children = new ArrayList<>(chunkTexts.size());
            for (String chunkText : chunkTexts) {
                children.add(new StructuredChild(chunkText, pageNumber, sectionTitle, sectionPath));
            }
            parents.add(new StructuredParent(parentText, pageNumber, sectionTitle, sectionPath, children));
        }
    }

    private void emitOversizedTable(
            List<List<String>> normalizedTableRows,
            String headingPrefix,
            Integer pageNumber,
            String sectionTitle,
            String sectionPath,
            int parentLimit,
            int chunkSize,
            List<StructuredParent> parents
    ) {
        int prefixCost = headingPrefix == null ? 0 : headingPrefix.length() + 2;
        int firstParentBudget = Math.max(1, parentLimit - prefixCost);
        List<List<List<String>>> tableSegments = splitTableRowGroups(normalizedTableRows, firstParentBudget, parentLimit);

        for (int idx = 0; idx < tableSegments.size(); idx++) {
            List<List<String>> segmentRows = tableSegments.get(idx);
            String prefix = idx == 0 ? headingPrefix : null;
            String parentText = combineWithPrefix(prefix, formatFullTable(segmentRows));
            List<String> chunkTexts = chunkTableWithHeading(prefix, segmentRows, chunkSize);
            if (chunkTexts.isEmpty()) {
                continue;
            }
            List<StructuredChild> children = new ArrayList<>(chunkTexts.size());
            for (String chunkText : chunkTexts) {
                children.add(new StructuredChild(chunkText, pageNumber, sectionTitle, sectionPath));
            }
            parents.add(new StructuredParent(parentText, pageNumber, sectionTitle, sectionPath, children));
        }
    }

    private void emitOversizedCode(
            String codeText,
            String headingPrefix,
            Integer pageNumber,
            String sectionTitle,
            String sectionPath,
            int parentLimit,
            int chunkSize,
            List<StructuredParent> parents
    ) {
        int prefixCost = headingPrefix == null ? 0 : headingPrefix.length() + 2;
        int firstParentBudget = Math.max(1, parentLimit - prefixCost);
        List<String> codeSegments = splitCodeByLines(codeText, firstParentBudget, parentLimit);

        for (int idx = 0; idx < codeSegments.size(); idx++) {
            String segment = codeSegments.get(idx);
            String prefix = idx == 0 ? headingPrefix : null;
            String parentText = combineWithPrefix(prefix, segment);
            List<String> chunkTexts = chunkCodeWithHeading(prefix, segment, chunkSize);
            if (chunkTexts.isEmpty()) {
                continue;
            }
            List<StructuredChild> children = new ArrayList<>(chunkTexts.size());
            for (String chunkText : chunkTexts) {
                children.add(new StructuredChild(chunkText, pageNumber, sectionTitle, sectionPath));
            }
            parents.add(new StructuredParent(parentText, pageNumber, sectionTitle, sectionPath, children));
        }
    }

    private List<String> splitProseForParents(String text, BlockType type, int parentLimit) {
        if (type == BlockType.LIST) {
            List<String> lineGrouped = splitListByLines(text, parentLimit);
            List<String> result = new ArrayList<>();
            for (String group : lineGrouped) {
                if (group.length() <= parentLimit) {
                    result.add(group);
                } else {
                    result.addAll(groupWithDocumentChunker(group, parentLimit));
                }
            }
            return result;
        }
        return groupWithDocumentChunker(text, parentLimit);
    }

    private List<String> splitListByLines(String listText, int limit) {
        String[] lines = listText.split("\n", -1);
        List<String> groups = new ArrayList<>();
        StringBuilder current = new StringBuilder();

        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            int added = current.isEmpty() ? line.length() : 1 + line.length();
            if (!current.isEmpty() && current.length() + added > limit) {
                groups.add(current.toString());
                current = new StringBuilder();
            }
            if (!current.isEmpty()) {
                current.append('\n');
            }
            current.append(line);
        }
        if (!current.isEmpty()) {
            groups.add(current.toString());
        }
        return groups;
    }

    private List<String> groupWithDocumentChunker(String text, int parentLimit) {
        List<String> segments = new ArrayList<>();
        DocumentChunker.ParentGrouping grouping = documentChunker.parentGrouping(parentLimit, segments::add);
        grouping.append(text);
        grouping.finish();
        return segments;
    }

    private void handleTrailingOrphanHeadings(
            List<String> pendingHeadings,
            Integer headingPage,
            String sectionTitle,
            String sectionPath,
            int parentLimit,
            List<StructuredParent> parents
    ) {
        String orphanText = String.join("\n\n", pendingHeadings);
        if (orphanText.isBlank()) {
            return;
        }

        if (!parents.isEmpty()) {
            StructuredParent last = parents.get(parents.size() - 1);
            if (!last.children().isEmpty()
                    && last.text().length() + 2 + orphanText.length() <= parentLimit
                    && canAbsorbTrailingHeading(last.children().get(last.children().size() - 1).text())) {
                List<StructuredChild> updatedChildren = new ArrayList<>(last.children());
                int lastIdx = updatedChildren.size() - 1;
                StructuredChild lastChild = updatedChildren.get(lastIdx);
                updatedChildren.set(lastIdx, new StructuredChild(
                        lastChild.text() + "\n\n" + orphanText,
                        lastChild.pageNumber(),
                        lastChild.sectionTitle(),
                        lastChild.sectionPath()
                ));
                parents.set(parents.size() - 1, new StructuredParent(
                        last.text() + "\n\n" + orphanText,
                        last.pageNumber(),
                        last.sectionTitle(),
                        last.sectionPath(),
                        updatedChildren
                ));
                return;
            }
        }

        StructuredChild fallbackChild = new StructuredChild(orphanText, headingPage, sectionTitle, sectionPath);
        parents.add(new StructuredParent(orphanText, headingPage, sectionTitle, sectionPath, List.of(fallbackChild)));
    }

    private boolean canAbsorbTrailingHeading(String lastChildText) {
        if (lastChildText == null || lastChildText.isBlank()) {
            return false;
        }
        String trimmed = lastChildText.trim();
        if (trimmed.endsWith("```") || trimmed.endsWith("~~~")) {
            return false;
        }
        int lastNewline = trimmed.lastIndexOf('\n');
        String lastLine = lastNewline >= 0 ? trimmed.substring(lastNewline + 1).trim() : trimmed;
        return !(lastLine.startsWith("|") && lastLine.endsWith("|"));
    }

    private List<String> chunkProseWithHeading(String headingPrefix, String proseBody, int chunkSize) {
        if (proseBody == null || proseBody.isBlank()) {
            return headingPrefix == null || headingPrefix.isBlank() ? List.of() : List.of(headingPrefix);
        }
        if (headingPrefix == null || headingPrefix.isBlank()) {
            return documentChunker.chunk(proseBody);
        }

        String combined = headingPrefix + "\n\n" + proseBody;
        if (combined.length() <= chunkSize) {
            return List.of(combined);
        }

        List<String> bodyChunks = documentChunker.chunk(proseBody);
        if (bodyChunks.isEmpty()) {
            return List.of(combined);
        }

        List<String> result = new ArrayList<>(bodyChunks.size());
        result.add(headingPrefix + "\n\n" + bodyChunks.get(0));
        for (int i = 1; i < bodyChunks.size(); i++) {
            result.add(bodyChunks.get(i));
        }
        return result;
    }

    private List<String> chunkCodeWithHeading(String headingPrefix, String codeText, int chunkSize) {
        if (codeText == null || codeText.isBlank()) {
            return List.of();
        }
        String trimmed = codeText.trim();
        if (trimmed.length() <= chunkSize) {
            return List.of(combineWithPrefix(headingPrefix, trimmed));
        }

        int prefixCost = headingPrefix == null ? 0 : headingPrefix.length() + 2;
        int firstBudget = Math.max(1, chunkSize - prefixCost);
        List<String> pieces = splitCodeByLines(trimmed, firstBudget, chunkSize);
        if (pieces.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(pieces.size());
        result.add(combineWithPrefix(headingPrefix, pieces.get(0)));
        for (int i = 1; i < pieces.size(); i++) {
            result.add(pieces.get(i));
        }
        return result;
    }

    private List<String> splitCodeByLines(String codeText, int firstBudget, int subsequentBudget) {
        String trimmed = codeText.trim();
        if (trimmed.length() <= Math.min(firstBudget, subsequentBudget)) {
            return List.of(trimmed);
        }

        String[] lines = trimmed.split("\n", -1);
        FenceInfo openFenceInfo = lines.length > 0 ? matchFenceOpen(lines[0]) : null;
        String openFenceLine = "";
        String closeFenceLine = "";
        int bodyStart = 0;
        int bodyEnd = lines.length;

        if (openFenceInfo != null) {
            openFenceLine = lines[0];
            bodyStart = 1;
            if (lines.length > 1 && isFenceClose(lines[lines.length - 1], openFenceInfo)) {
                closeFenceLine = lines[lines.length - 1];
                bodyEnd = lines.length - 1;
            } else {
                closeFenceLine = String.valueOf(openFenceInfo.fenceChar).repeat(openFenceInfo.fenceLength);
            }
        }

        if (bodyStart >= bodyEnd) {
            return List.of(trimmed);
        }

        int fenceOverhead = openFenceLine.isEmpty() ? 0 : openFenceLine.length() + 1 + 1 + closeFenceLine.length();
        List<String> chunks = new ArrayList<>();
        List<String> currentBodyLines = new ArrayList<>();
        int currentBodyLength = 0;

        for (int i = bodyStart; i < bodyEnd; i++) {
            String line = lines[i];
            int budget = chunks.isEmpty() ? firstBudget : subsequentBudget;
            int addedLength = currentBodyLines.isEmpty() ? line.length() : 1 + line.length();

            if (!currentBodyLines.isEmpty() && fenceOverhead + currentBodyLength + addedLength > budget) {
                chunks.add(wrapCodeLines(openFenceLine, closeFenceLine, currentBodyLines));
                currentBodyLines.clear();
                currentBodyLength = 0;
                addedLength = line.length();
            }

            currentBodyLines.add(line);
            currentBodyLength += addedLength;
        }

        if (!currentBodyLines.isEmpty()) {
            chunks.add(wrapCodeLines(openFenceLine, closeFenceLine, currentBodyLines));
        }

        return chunks;
    }

    private String wrapCodeLines(String openFenceLine, String closeFenceLine, List<String> bodyLines) {
        String body = String.join("\n", bodyLines);
        if (openFenceLine.isEmpty()) {
            return body;
        }
        return openFenceLine + "\n" + body + "\n" + closeFenceLine;
    }

    private List<String> chunkTableWithHeading(String headingPrefix, List<List<String>> normalizedRows, int chunkSize) {
        if (normalizedRows == null || normalizedRows.isEmpty()) {
            return List.of();
        }
        String fullTable = formatFullTable(normalizedRows);
        if (fullTable.length() <= chunkSize) {
            return List.of(combineWithPrefix(headingPrefix, fullTable));
        }

        int prefixCost = headingPrefix == null ? 0 : headingPrefix.length() + 2;
        int firstBudget = Math.max(1, chunkSize - prefixCost);
        List<String> tableChunks = splitTableRows(normalizedRows, firstBudget, chunkSize);
        if (tableChunks.isEmpty()) {
            return List.of();
        }

        List<String> result = new ArrayList<>(tableChunks.size());
        result.add(combineWithPrefix(headingPrefix, tableChunks.get(0)));
        for (int i = 1; i < tableChunks.size(); i++) {
            result.add(tableChunks.get(i));
        }
        return result;
    }

    private List<String> splitTableRows(List<List<String>> normalizedRows, int firstBudget, int subsequentBudget) {
        int colCount = resolveColumnCount(normalizedRows);
        String headerBlock = formatTableHeader(normalizedRows.get(0), colCount);
        if (normalizedRows.size() == 1) {
            return List.of(headerBlock);
        }

        List<String> chunks = new ArrayList<>();
        List<String> currentDataLines = new ArrayList<>();
        int currentLen = headerBlock.length();

        for (int i = 1; i < normalizedRows.size(); i++) {
            String rowLine = formatTableRow(normalizedRows.get(i), colCount);
            int budget = chunks.isEmpty() ? firstBudget : subsequentBudget;
            int addedLen = 1 + rowLine.length();

            if (!currentDataLines.isEmpty() && currentLen + addedLen > budget) {
                chunks.add(headerBlock + "\n" + String.join("\n", currentDataLines));
                currentDataLines.clear();
                currentLen = headerBlock.length();
            }

            currentDataLines.add(rowLine);
            currentLen += addedLen;
        }

        if (!currentDataLines.isEmpty()) {
            chunks.add(headerBlock + "\n" + String.join("\n", currentDataLines));
        }
        return chunks;
    }

    private List<List<List<String>>> splitTableRowGroups(
            List<List<String>> normalizedRows,
            int firstBudget,
            int subsequentBudget
    ) {
        int colCount = resolveColumnCount(normalizedRows);
        List<String> headerRow = normalizedRows.get(0);
        String headerBlock = formatTableHeader(headerRow, colCount);
        if (normalizedRows.size() == 1) {
            return List.of(normalizedRows);
        }

        List<List<List<String>>> groups = new ArrayList<>();
        List<List<String>> currentGroup = new ArrayList<>();
        currentGroup.add(headerRow);
        int currentLen = headerBlock.length();

        for (int i = 1; i < normalizedRows.size(); i++) {
            List<String> row = normalizedRows.get(i);
            String rowLine = formatTableRow(row, colCount);
            int budget = groups.isEmpty() ? firstBudget : subsequentBudget;
            int addedLen = 1 + rowLine.length();

            if (currentGroup.size() > 1 && currentLen + addedLen > budget) {
                groups.add(List.copyOf(currentGroup));
                currentGroup = new ArrayList<>();
                currentGroup.add(headerRow);
                currentLen = headerBlock.length();
            }

            currentGroup.add(row);
            currentLen += addedLen;
        }

        if (currentGroup.size() > 1) {
            groups.add(List.copyOf(currentGroup));
        }
        return groups;
    }

    private List<List<String>> resolveTableRows(StructuredBlock block) {
        if (!block.tableRows().isEmpty()) {
            return normalizeTableRows(block.tableRows());
        }
        if (block.text() == null || block.text().isBlank()) {
            return List.of();
        }
        String[] lines = block.text().replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<List<String>> parsed = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank()) {
                continue;
            }
            if (i == 1 && isMarkdownTableDelimiterLine(line)) {
                continue;
            }
            parsed.add(parseMarkdownTableRow(line));
        }
        return normalizeTableRows(parsed);
    }

    private List<List<String>> normalizeTableRows(List<List<String>> rawRows) {
        if (rawRows == null || rawRows.isEmpty()) {
            return List.of();
        }
        List<List<String>> cleaned = new ArrayList<>();
        for (List<String> row : rawRows) {
            if (row == null || row.isEmpty()) {
                continue;
            }
            List<String> cleanedRow = new ArrayList<>(row.size());
            boolean hasNonBlankCell = false;
            for (String cell : row) {
                String value = normalizeTableCell(cell);
                if (!value.isEmpty()) {
                    hasNonBlankCell = true;
                }
                cleanedRow.add(value);
            }
            if (hasNonBlankCell) {
                cleaned.add(List.copyOf(cleanedRow));
            }
        }
        return cleaned;
    }

    private String normalizeTableCell(String cell) {
        if (cell == null) {
            return "";
        }
        return cell.replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace('\n', ' ')
                .replaceAll("\\s+", " ")
                .trim();
    }

    private int resolveColumnCount(List<List<String>> rows) {
        int colCount = 1;
        for (List<String> row : rows) {
            colCount = Math.max(colCount, row.size());
        }
        return colCount;
    }

    private String formatFullTable(List<List<String>> normalizedRows) {
        int colCount = resolveColumnCount(normalizedRows);
        StringBuilder sb = new StringBuilder(formatTableHeader(normalizedRows.get(0), colCount));
        for (int i = 1; i < normalizedRows.size(); i++) {
            sb.append('\n').append(formatTableRow(normalizedRows.get(i), colCount));
        }
        return sb.toString();
    }

    private String formatTableHeader(List<String> headerRow, int colCount) {
        StringBuilder sep = new StringBuilder("|");
        for (int c = 0; c < colCount; c++) {
            sep.append(" --- |");
        }
        return formatTableRow(headerRow, colCount) + "\n" + sep;
    }

    private String formatTableRow(List<String> row, int colCount) {
        StringBuilder sb = new StringBuilder("|");
        for (int c = 0; c < colCount; c++) {
            String cell = c < row.size() ? row.get(c) : "";
            String escaped = cell.replace("|", "\\|");
            sb.append(' ').append(escaped).append(" |");
        }
        return sb.toString();
    }

    private boolean isMarkdownTableStart(String[] lines, int index) {
        if (index + 1 >= lines.length) {
            return false;
        }
        String headerLine = lines[index];
        String delimiterLine = lines[index + 1];
        if (headerLine.isBlank() || delimiterLine.isBlank()) {
            return false;
        }
        if (!headerLine.contains("|") || !delimiterLine.contains("|")) {
            return false;
        }
        if (ATX_HEADING_PATTERN.matcher(headerLine).matches() || matchFenceOpen(headerLine) != null) {
            return false;
        }
        return isMarkdownTableDelimiterLine(delimiterLine);
    }

    private boolean isMarkdownTableDelimiterLine(String line) {
        if (line == null || !line.contains("|")) {
            return false;
        }
        List<String> cells = parseMarkdownTableRow(line);
        if (cells.isEmpty()) {
            return false;
        }
        for (String cell : cells) {
            if (!TABLE_DELIMITER_CELL_PATTERN.matcher(cell).matches()) {
                return false;
            }
        }
        return true;
    }

    private boolean isMarkdownTableDataRow(String line) {
        if (line == null || line.isBlank() || !line.contains("|")) {
            return false;
        }
        return matchFenceOpen(line) == null && !ATX_HEADING_PATTERN.matcher(line).matches();
    }

    private List<String> parseMarkdownTableRow(String line) {
        String trimmed = line.trim();
        if (trimmed.startsWith("|")) {
            trimmed = trimmed.substring(1);
        }
        if (trimmed.endsWith("|") && !endsWithEscapedPipe(trimmed)) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }

        List<String> cells = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '\\' && i + 1 < trimmed.length() && trimmed.charAt(i + 1) == '|') {
                current.append('|');
                i++;
            } else if (c == '|') {
                cells.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        cells.add(current.toString().trim());
        return cells;
    }

    private boolean endsWithEscapedPipe(String text) {
        int backslashes = 0;
        for (int i = text.length() - 2; i >= 0 && text.charAt(i) == '\\'; i--) {
            backslashes++;
        }
        return (backslashes % 2) == 1;
    }

    private FenceInfo matchFenceOpen(String line) {
        Matcher matcher = FENCE_OPEN_PATTERN.matcher(line);
        if (!matcher.matches()) {
            return null;
        }
        String marker = matcher.group(1);
        String info = matcher.group(2);
        char fenceChar = marker.charAt(0);
        if (fenceChar == '`' && info != null && info.indexOf('`') >= 0) {
            return null;
        }
        return new FenceInfo(fenceChar, marker.length());
    }

    private boolean isFenceClose(String line, FenceInfo openFence) {
        String trimmed = line.trim();
        if (trimmed.length() < openFence.fenceLength) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) != openFence.fenceChar) {
                return false;
            }
        }
        return true;
    }

    private boolean isIndentedContinuation(String line) {
        return !line.isEmpty() && (line.charAt(0) == ' ' || line.charAt(0) == '\t');
    }

    private String extractHeadingTitle(String rawHeading) {
        if (rawHeading == null || rawHeading.isBlank()) {
            return "";
        }
        String trimmed = rawHeading.trim();
        Matcher matcher = ATX_HEADING_PATTERN.matcher(trimmed);
        if (matcher.matches()) {
            String content = matcher.group(2);
            if (content == null) {
                return "";
            }
            content = content.trim();
            // 去除可选的尾部 closing hashes（如 "## 标题 ##"）
            content = content.replaceAll("(?:^|[ \\t]+)#+$", "").trim();
            return content;
        }
        return trimmed;
    }

    private void pushHeading(List<HeadingEntry> stack, int level, String title) {
        while (!stack.isEmpty() && stack.get(stack.size() - 1).level >= level) {
            stack.remove(stack.size() - 1);
        }
        stack.add(new HeadingEntry(level, title));
    }

    private String currentSectionTitle(List<HeadingEntry> stack) {
        if (stack.isEmpty()) {
            return null;
        }
        return truncateSafely(stack.get(stack.size() - 1).title, MAX_SECTION_TITLE_LENGTH);
    }

    private String currentSectionPath(List<HeadingEntry> stack) {
        if (stack.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < stack.size(); i++) {
            if (i > 0) {
                sb.append(SECTION_PATH_SEPARATOR);
            }
            sb.append(stack.get(i).title);
        }
        return truncateSafely(sb.toString(), MAX_SECTION_PATH_LENGTH);
    }

    private String consumePendingHeadings(List<String> pendingHeadings) {
        if (pendingHeadings.isEmpty()) {
            return null;
        }
        String prefix = String.join("\n\n", pendingHeadings);
        pendingHeadings.clear();
        return prefix;
    }

    private String combineWithPrefix(String prefix, String body) {
        if (prefix == null || prefix.isBlank()) {
            return body;
        }
        if (body == null || body.isBlank()) {
            return prefix;
        }
        return prefix + "\n\n" + body;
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

    private String stripBom(String text) {
        if (text != null && !text.isEmpty() && text.charAt(0) == '\uFEFF') {
            return text.substring(1);
        }
        return text;
    }

    private int effectiveParentLimit(int maxParentSize) {
        int configured = documentChunker.getProperties().getParentTargetSize();
        return Math.max(2, Math.min(configured, maxParentSize));
    }

    private int effectiveChunkSize() {
        return Math.max(1, documentChunker.getProperties().getChunkSize());
    }

    private static int clampHeadingLevel(int level) {
        return Math.max(1, Math.min(6, level));
    }

    private record FenceInfo(char fenceChar, int fenceLength) {
    }

    private record HeadingEntry(int level, String title) {
    }

    private record ParentEntry(
            BlockType type,
            String renderedText,
            List<List<String>> tableRows,
            Integer pageNumber,
            String boundHeadingPrefix
    ) {
        String fullText() {
            if (boundHeadingPrefix == null || boundHeadingPrefix.isBlank()) {
                return renderedText;
            }
            return boundHeadingPrefix + "\n\n" + renderedText;
        }
    }

    private static final class ParentBuilder {
        private String sectionTitle;
        private String sectionPath;
        private final List<ParentEntry> entries = new ArrayList<>();
        private int textLength;

        boolean isEmpty() {
            return entries.isEmpty();
        }

        void add(ParentEntry entry) {
            String text = entry.fullText();
            if (!entries.isEmpty()) {
                textLength += 2;
            }
            textLength += text.length();
            entries.add(entry);
        }

        String buildParentText() {
            StringBuilder sb = new StringBuilder(textLength);
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) {
                    sb.append("\n\n");
                }
                sb.append(entries.get(i).fullText());
            }
            return sb.toString();
        }

        Integer firstPageNumber() {
            for (ParentEntry entry : entries) {
                if (entry.pageNumber != null) {
                    return entry.pageNumber;
                }
            }
            return null;
        }

        void clear() {
            sectionTitle = null;
            sectionPath = null;
            entries.clear();
            textLength = 0;
        }
    }
}
