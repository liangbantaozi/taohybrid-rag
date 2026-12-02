package com.yizhaoqi.smartpai.model;

import jakarta.persistence.*;
import lombok.Data;

/**
 * 文档向量实体类
 * 用于存储文本分块和相关元数据
 */
@Data
@Entity
@Table(name = "document_vectors", indexes = {
        @Index(name = "idx_document_vectors_file_owner", columnList = "file_md5, user_id")
})
public class DocumentVector {
    public static final String PARENT = "PARENT";
    public static final String CHILD = "CHILD";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long vectorId;

    @Column(name = "file_md5", nullable = false, length = 32)
    private String fileMd5;

    @Column(nullable = false)
    private Integer chunkId;

    @Column(name = "chunk_type", length = 16)
    private String chunkType;

    // 指向父块的 vectorId，历史分块保留空值。
    @Column(name = "parent_chunk_id")
    private Long parentChunkId;

    @Lob
    private String textContent;

    @Column(name = "page_number")
    private Integer pageNumber;

    @Column(name = "anchor_text", length = 512)
    private String anchorText;

    @Column(name = "section_title", length = 255)
    private String sectionTitle;

    @Column(name = "section_path", length = 512)
    private String sectionPath;

    @Column(length = 32)
    private String modelVersion;
    
    /**
     * 上传用户ID
     */
    @Column(nullable = false, name = "user_id", length = 64)
    private String userId;
    
    /**
     * 文件所属组织标签
     */
    @Column(name = "org_tag", length = 50)
    private String orgTag;
    
    /**
     * 文件是否公开
     */
    @Column(name = "is_public", nullable = false)
    private boolean isPublic = false;
}
