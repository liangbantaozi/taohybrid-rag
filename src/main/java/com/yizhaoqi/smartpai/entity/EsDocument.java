package com.yizhaoqi.smartpai.entity;


import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

/**
 * Elasticsearch存储的文档实体类
 * 包含文档内容和权限信息
 */
@Data
public class EsDocument {

    private String id;             // 文档唯一标识
    private String fileMd5;        // 文件指纹
    private Integer chunkId;       // 文本分块序号
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long parentChunkId;    // 父块的 vectorId
    private String textContent;    // 纯净原始切片文本（用于前端展示、上下文合并与锚点定位）
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String contextualText; // ConTra 可读上下文前缀增强文本（用于向量化、BM25检索与Reranker精排）
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String sectionPath;    // 章节层级路径
    private Integer pageNumber;    // PDF 页码
    private String anchorText;     // 页内定位锚点
    private float[] vector;        // 向量数据
    private String modelVersion;   // 向量生成模型版本
    private String userId;         // 上传用户ID
    private String orgTag;         // 组织标签
    private boolean isPublic;      // 是否公开

    /**
     * 默认构造函数，用于Jackson反序列化
     */
    public EsDocument() {
    }

    /**
     * 完整构造函数，包含权限字段
     */
    public EsDocument(String id, String fileMd5, int chunkId, String content,
                     Integer pageNumber, String anchorText,
                     float[] vector, String modelVersion, 
                     String userId, String orgTag, boolean isPublic) {
        this(id, fileMd5, chunkId, content, pageNumber, anchorText, vector, modelVersion, userId, orgTag, isPublic, null, null, null);
    }

    public EsDocument(String id, String fileMd5, int chunkId, String content,
                     Integer pageNumber, String anchorText,
                     float[] vector, String modelVersion,
                     String userId, String orgTag, boolean isPublic, Long parentChunkId) {
        this(id, fileMd5, chunkId, content, pageNumber, anchorText, vector, modelVersion, userId, orgTag, isPublic, parentChunkId, null, null);
    }

    public EsDocument(String id, String fileMd5, int chunkId, String content,
                     Integer pageNumber, String anchorText,
                     float[] vector, String modelVersion,
                     String userId, String orgTag, boolean isPublic, Long parentChunkId,
                     String contextualText, String sectionPath) {
        this.id = id;
        this.fileMd5 = fileMd5;
        this.chunkId = chunkId;
        this.parentChunkId = parentChunkId;
        this.textContent = content;
        this.contextualText = contextualText;
        this.sectionPath = sectionPath;
        this.pageNumber = pageNumber;
        this.anchorText = anchorText;
        this.vector = vector;
        this.modelVersion = modelVersion;
        this.userId = userId;
        this.orgTag = orgTag;
        this.isPublic = isPublic;
    }
    

}
