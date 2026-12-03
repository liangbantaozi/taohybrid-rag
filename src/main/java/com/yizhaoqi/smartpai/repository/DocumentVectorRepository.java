package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.DocumentVector;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

public interface DocumentVectorRepository extends JpaRepository<DocumentVector, Long> {
    String SEARCHABLE_CHUNK = "(d.chunkType is null or d.chunkType = '" + DocumentVector.CHILD + "')";

    @Query("select d from DocumentVector d where d.fileMd5 = :fileMd5 and " + SEARCHABLE_CHUNK)
    List<DocumentVector> findByFileMd5(@Param("fileMd5") String fileMd5);

    @Query("select d from DocumentVector d where d.fileMd5 = :fileMd5 and " + SEARCHABLE_CHUNK
            + " order by d.chunkId asc")
    List<DocumentVector> findByFileMd5OrderByChunkIdAsc(@Param("fileMd5") String fileMd5);

    @Query("select d from DocumentVector d where d.vectorId in :vectorIds and d.chunkType = '"
            + DocumentVector.PARENT + "'")
    List<DocumentVector> findParentsByVectorIdIn(@Param("vectorIds") Collection<Long> vectorIds);

    @Query("select d.parentChunkId, min(d.pageNumber), max(d.pageNumber) from DocumentVector d"
            + " where d.parentChunkId in :parentIds and d.pageNumber is not null and " + SEARCHABLE_CHUNK
            + " group by d.parentChunkId")
    List<Object[]> findPageRangesByParentChunkIdIn(@Param("parentIds") Collection<Long> parentIds);

    @Query("select d from DocumentVector d where d.fileMd5 = :fileMd5 and d.chunkId between :startChunkId and :endChunkId"
            + " and " + SEARCHABLE_CHUNK + " order by d.chunkId asc")
    List<DocumentVector> findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(
            @Param("fileMd5") String fileMd5,
            @Param("startChunkId") Integer startChunkId,
            @Param("endChunkId") Integer endChunkId);

    @Query("select d from DocumentVector d where d.fileMd5 = :fileMd5 and d.userId = :userId"
            + " and (d.orgTag = :orgTag or (d.orgTag is null and :orgTag is null)) and d.isPublic = :isPublic"
            + " and " + SEARCHABLE_CHUNK + " order by d.chunkId asc")
    List<DocumentVector> findSearchableChunksForOwner(@Param("fileMd5") String fileMd5,
                                                     @Param("userId") String userId,
                                                     @Param("orgTag") String orgTag,
                                                     @Param("isPublic") boolean isPublic);

    @Query("select count(d) from DocumentVector d where d.fileMd5 = :fileMd5 and " + SEARCHABLE_CHUNK)
    long countByFileMd5(@Param("fileMd5") String fileMd5);

    @Query("select count(d) from DocumentVector d where d.fileMd5 = :fileMd5 and d.pageNumber is not null and "
            + SEARCHABLE_CHUNK)
    long countByFileMd5AndPageNumberIsNotNull(@Param("fileMd5") String fileMd5);

    boolean existsByFileMd5AndUserIdNot(String fileMd5, String userId);

    @Transactional
    @Modifying
    @Query("delete from DocumentVector d where d.fileMd5 = :fileMd5 and d.userId = :userId")
    void deleteByFileMd5AndUserId(@Param("fileMd5") String fileMd5, @Param("userId") String userId);
    
    /**
     * 删除指定文件MD5的所有文档向量记录
     * 
     * @param fileMd5 文件MD5
     */
    @Transactional
    @Modifying
    @Query(value = "DELETE FROM document_vectors WHERE file_md5 = ?1", nativeQuery = true)
    void deleteByFileMd5(String fileMd5);
}
