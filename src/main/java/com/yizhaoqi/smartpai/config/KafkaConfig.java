package com.yizhaoqi.smartpai.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.util.backoff.FixedBackOff;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Configuration
public class KafkaConfig {

    private static final Set<String> HEAVY_IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "tiff", "tif", "bmp");

    @Value("${spring.kafka.bootstrap-servers:127.0.0.1:9092}")
    private String bootstrapServers;

    @Value("${spring.kafka.topic.file-processing:tao-hybrid-rag-file-processing-topic}")
    private String fileProcessingTopic;

    @Value("${spring.kafka.topic.file-processing-fast:tao-hybrid-rag-file-processing-fast-topic}")
    private String fastFileProcessingTopic;

    @Value("${spring.kafka.topic.file-processing-slow:tao-hybrid-rag-file-processing-slow-topic}")
    private String slowFileProcessingTopic;

    @Value("${spring.kafka.topic.dlt:tao-hybrid-rag-file-processing-dlt}")
    private String fileProcessingDltTopic;

    @Value("${spring.kafka.topic.partitions:1}")
    private int topicPartitions;

    @Value("${spring.kafka.topic.fast-partitions:3}")
    private int fastTopicPartitions;

    @Value("${spring.kafka.topic.slow-partitions:2}")
    private int slowTopicPartitions;

    @Value("${spring.kafka.topic.replication-factor:1}")
    private short topicReplicationFactor;

    @Value("${spring.kafka.consumer.group-id:tao-hybrid-rag-file-processing-group}")
    private String fileProcessingGroupId;

    @Value("${spring.kafka.consumer.fast-concurrency:3}")
    private int fastConsumerConcurrency;

    @Value("${spring.kafka.consumer.slow-concurrency:2}")
    private int slowConsumerConcurrency;

    @Value("${spring.kafka.consumer.auto-offset-reset:earliest}")
    private String autoOffsetReset;

    @Value("${spring.kafka.consumer.properties.spring.json.trusted.packages:*}")
    private String trustedPackages;

    @Value("${file.parsing.slow-lane-threshold-bytes:5242880}")
    private long slowLaneThresholdBytes;

    @Value("${file.parsing.pdf-slow-lane-threshold-bytes:1048576}")
    private long pdfSlowLaneThresholdBytes;

    public String getFileProcessingTopic() {
        return fileProcessingTopic;
    }

    public String getFastFileProcessingTopic() {
        return fastFileProcessingTopic;
    }

    public String getSlowFileProcessingTopic() {
        return slowFileProcessingTopic;
    }

    public String getFileProcessingGroupId() {
        return fileProcessingGroupId;
    }

    /**
     * 按文件类型与体积路由快慢队列，消除大扫描 PDF / OCR 任务对常规小文档的队头阻塞。
     */
    public String resolveProcessingTopic(String fileName, Long fileSizeBytes) {
        String fastTopic = (fastFileProcessingTopic == null || fastFileProcessingTopic.isBlank())
                ? fileProcessingTopic
                : fastFileProcessingTopic;
        String slowTopic = (slowFileProcessingTopic == null || slowFileProcessingTopic.isBlank())
                ? fileProcessingTopic
                : slowFileProcessingTopic;

        long threshold = slowLaneThresholdBytes > 0 ? slowLaneThresholdBytes : 5L * 1024 * 1024;
        long pdfThreshold = pdfSlowLaneThresholdBytes > 0 ? pdfSlowLaneThresholdBytes : 1024L * 1024;

        if (fileSizeBytes != null && fileSizeBytes >= threshold) {
            return slowTopic;
        }
        String ext = extractExtension(fileName);
        if (HEAVY_IMAGE_EXTENSIONS.contains(ext)) {
            return slowTopic;
        }
        if ("pdf".equals(ext) && (fileSizeBytes == null || fileSizeBytes >= pdfThreshold)) {
            return slowTopic;
        }
        return fastTopic;
    }

    private String extractExtension(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
    }

    @Bean
    public NewTopic fileProcessingNewTopic() {
        return TopicBuilder.name(fileProcessingTopic)
                .partitions(Math.max(1, topicPartitions))
                .replicas(topicReplicationFactor)
                .build();
    }

    @Bean
    public NewTopic fastFileProcessingNewTopic() {
        return TopicBuilder.name(fastFileProcessingTopic)
                .partitions(Math.max(1, fastTopicPartitions))
                .replicas(topicReplicationFactor)
                .build();
    }

    @Bean
    public NewTopic slowFileProcessingNewTopic() {
        return TopicBuilder.name(slowFileProcessingTopic)
                .partitions(Math.max(1, slowTopicPartitions))
                .replicas(topicReplicationFactor)
                .build();
    }

    @Bean
    public NewTopic fileProcessingDltNewTopic() {
        int dltPartitions = Math.max(Math.max(1, topicPartitions), Math.max(fastTopicPartitions, slowTopicPartitions));
        return TopicBuilder.name(fileProcessingDltTopic)
                .partitions(dltPartitions)
                .replicas(topicReplicationFactor)
                .build();
    }

    @Bean
    public ProducerFactory<String, Object> producerFactory() {
        Map<String, Object> config = new HashMap<>();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.RETRIES_CONFIG, 3);

        DefaultKafkaProducerFactory<String, Object> factory = new DefaultKafkaProducerFactory<>(config);
        factory.setTransactionIdPrefix("file-upload-tx-");
        return factory;
    }

    @Bean
    public KafkaTemplate<String, Object> kafkaTemplate() {
        return new KafkaTemplate<>(producerFactory());
    }

    @Bean
    public ConsumerFactory<String, Object> consumerFactory() {
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ConsumerConfig.GROUP_ID_CONFIG, fileProcessingGroupId);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, autoOffsetReset);
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, JsonDeserializer.class);
        config.put(JsonDeserializer.TRUSTED_PACKAGES, trustedPackages);
        return new DefaultKafkaConsumerFactory<>(config);
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Object> kafkaListenerContainerFactory(
            ConsumerFactory<String, Object> consumerFactory,
            KafkaTemplate<String, Object> kafkaTemplate) {
        return buildContainerFactory(consumerFactory, kafkaTemplate, 1);
    }

    @Bean(name = "fastKafkaListenerContainerFactory")
    public ConcurrentKafkaListenerContainerFactory<String, Object> fastKafkaListenerContainerFactory(
            ConsumerFactory<String, Object> consumerFactory,
            KafkaTemplate<String, Object> kafkaTemplate) {
        return buildContainerFactory(consumerFactory, kafkaTemplate, Math.max(1, fastConsumerConcurrency));
    }

    @Bean(name = "slowKafkaListenerContainerFactory")
    public ConcurrentKafkaListenerContainerFactory<String, Object> slowKafkaListenerContainerFactory(
            ConsumerFactory<String, Object> consumerFactory,
            KafkaTemplate<String, Object> kafkaTemplate) {
        return buildContainerFactory(consumerFactory, kafkaTemplate, Math.max(1, slowConsumerConcurrency));
    }

    private ConcurrentKafkaListenerContainerFactory<String, Object> buildContainerFactory(
            ConsumerFactory<String, Object> consumerFactory,
            KafkaTemplate<String, Object> kafkaTemplate,
            int concurrency) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, ex) -> new TopicPartition(fileProcessingDltTopic, 0));

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(3000L, 4));

        ConcurrentKafkaListenerContainerFactory<String, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        factory.setCommonErrorHandler(errorHandler);
        factory.setConcurrency(Math.max(1, concurrency));
        return factory;
    }
}
