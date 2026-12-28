package com.yizhaoqi.smartpai.consumer;

import com.yizhaoqi.smartpai.config.KafkaConfig;
import com.yizhaoqi.smartpai.model.FileProcessingTask;
import com.yizhaoqi.smartpai.service.DocumentService;
import io.minio.errors.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;

@Service
@Slf4j
public class FileProcessingConsumer {

    private final DocumentService documentService;
    @Autowired
    private KafkaConfig kafkaConfig;


    public FileProcessingConsumer(DocumentService documentService) {
        this.documentService = documentService;
    }

    @KafkaListener(
            topics = "#{kafkaConfig.getFastFileProcessingTopic()}",
            groupId = "#{kafkaConfig.getFileProcessingGroupId() + '-fast'}",
            containerFactory = "fastKafkaListenerContainerFactory"
    )
    public void processFastTask(FileProcessingTask task) {
        log.info("[FastLane] 收到轻量文件并发处理任务: fileMd5={}, fileName={}", task.getFileMd5(), task.getFileName());
        processTask(task);
    }

    @KafkaListener(
            topics = "#{kafkaConfig.getSlowFileProcessingTopic()}",
            groupId = "#{kafkaConfig.getFileProcessingGroupId() + '-slow'}",
            containerFactory = "slowKafkaListenerContainerFactory"
    )
    public void processSlowTask(FileProcessingTask task) {
        log.info("[SlowLane] 收到重度文档/OCR处理任务: fileMd5={}, fileName={}", task.getFileMd5(), task.getFileName());
        processTask(task);
    }

    @KafkaListener(topics = "#{kafkaConfig.getFileProcessingTopic()}", groupId = "#{kafkaConfig.getFileProcessingGroupId()}")
    public void processTask(FileProcessingTask task) {
        log.info("收到文件处理任务: fileMd5={}, taskType={}", task.getFileMd5(), task.getTaskType());
        log.info("文件权限信息: userId={}, orgTag={}, isPublic={}", 
                task.getUserId(), task.getOrgTag(), task.isPublic());

        if (FileProcessingTask.TASK_TYPE_REINDEX.equals(task.getTaskType())) {
            processReindexTask(task);
            return;
        }

        InputStream fileStream = null;
        try {
            documentService.markUploadVectorizationProcessing(task.getFileMd5(), task.getUserId());
            // 下载文件
            fileStream = downloadFileFromStorage(task.getFilePath());
            // 在 downloadFileFromStorage 返回后立即检查流是否可读
            if (fileStream == null) {
                throw new IOException("流为空");
            }

            // 强制转换为可缓存流
            if (!fileStream.markSupported()) {
                fileStream = new BufferedInputStream(fileStream);
            }

            documentService.indexUploadedDocument(task.getFileMd5(), task.getUserId(), fileStream);
            log.info("向量化完成，fileMd5: {}", task.getFileMd5());
        } catch (Exception e) {
            documentService.markUploadVectorizationFailed(task.getFileMd5(), task.getUserId(), e);
            log.error("处理文件任务失败: fileMd5={}", task.getFileMd5(), e);
            // 抛出异常让 Kafka 的 DefaultErrorHandler 捕获并触发重试 / 死信
            throw new RuntimeException("Error processing task", e);
        } finally {
            // 确保关闭输入流
            if (fileStream != null) {
                try {
                    fileStream.close();
                } catch (IOException e) {
                    log.error("Error closing file stream", e);
                }
            }
        }
    }

    private void processReindexTask(FileProcessingTask task) {
        try {
            String requesterId = task.getRequesterId() == null || task.getRequesterId().isBlank()
                    ? task.getUserId()
                    : task.getRequesterId();
            documentService.reindexDocument(task.getFileMd5(), requesterId, task.getUserId());
        } catch (Exception e) {
            documentService.markUploadVectorizationFailed(task.getFileMd5(), task.getUserId(), e);
            log.error("重建文件索引任务失败: fileMd5={}", task.getFileMd5(), e);
            throw new RuntimeException("Error reindexing task", e);
        }
    }

    /**
     * 模拟从存储系统下载文件
     *
     * @param filePath 文件路径或 URL
     * @return 文件输入流
     */
    private InputStream downloadFileFromStorage(String filePath) throws ServerException, InsufficientDataException, ErrorResponseException, IOException, NoSuchAlgorithmException, InvalidKeyException, InvalidResponseException, XmlParserException, InternalException {
        try {
            // 如果是文件系统路径
            File file = new File(filePath);
            if (file.exists()) {
                log.info("Detected file system path: {}", filePath);
                return new FileInputStream(file);
            }

            // 如果是远程 URL
            if (filePath.startsWith("http://") || filePath.startsWith("https://")) {
                URL url = new URL(filePath);
                HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(30000); // 连接超时30秒
                connection.setReadTimeout(180000);   // 读取超时时间3分钟

                // 添加必要的请求头
                connection.setRequestProperty("User-Agent", "TaoHybridRAG-FileProcessor/1.0");

                int responseCode = connection.getResponseCode();
                if (responseCode == HttpURLConnection.HTTP_OK) {
                    log.info("Successfully connected to URL, starting download...");
                    return connection.getInputStream();
                } else if (responseCode == HttpURLConnection.HTTP_FORBIDDEN) {
                    log.error("Access forbidden - possible expired presigned URL");
                    throw new IOException("Access forbidden - the presigned URL may have expired");
                } else {
                    log.error("Failed to download file, HTTP response code: {}", responseCode);
                    throw new IOException(String.format("Failed to download file, HTTP response code: %d", responseCode));
                }
            }

            // 如果既不是文件路径也不是 URL
            throw new IllegalArgumentException("Unsupported file path format: " + filePath);
        } catch (Exception e) {
            log.error("Error downloading file from storage: {}", e.getClass().getSimpleName());
            return null; // 或者抛出异常
        }
    }

}
