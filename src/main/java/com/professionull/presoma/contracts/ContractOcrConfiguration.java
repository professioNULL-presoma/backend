package com.professionull.presoma.contracts;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@Profile("postgres")
@EnableScheduling
@ConditionalOnProperty(name = "OCR_ENABLED", havingValue = "true")
class ContractOcrConfiguration {
    @Bean
    ContractAnalysisDeadline analysisDeadline(JdbcClient db, PlatformTransactionManager transactions,
            @Value("${ANALYSIS_TIMEOUT:PT16M}") Duration timeout,
            @Value("${EXTRACT_ENABLED:false}") boolean extractEnabled) {
        return new ContractAnalysisDeadline(db, transactions, timeout, extractEnabled);
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskExecutor contractOcrExecutor() {
        return executor("contract-ocr-", 250, 1);
    }

    @Bean(defaultCandidate = false)
    @ConditionalOnProperty(name = "EXTRACT_ENABLED", havingValue = "true")
    ThreadPoolTaskExecutor contractExtractExecutor() {
        return executor("contract-extract-", 110, 2);
    }

    private static ThreadPoolTaskExecutor executor(String prefix, int awaitTerminationSeconds, int workers) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(workers);
        executor.setMaxPoolSize(workers);
        executor.setQueueCapacity(16);
        executor.setThreadNamePrefix(prefix);
        executor.setAwaitTerminationSeconds(awaitTerminationSeconds);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        return executor;
    }

    @Bean
    ContractOcrJob contractOcrJob(JdbcClient db, PlatformTransactionManager transactions, ObjectMapper json,
                                  ApplicationEventPublisher events, ContractAnalysisDeadline deadline,
                                  @Qualifier("contractOcrExecutor") ThreadPoolTaskExecutor executor,
                                  @Value("${OCR_BASE_URL:}") String baseUrl,
                                  @Value("${OCR_S3_BUCKET:${UPLOAD_S3_BUCKET:}}") String bucket,
                                  @Value("${OCR_CONNECT_TIMEOUT:PT3S}") String connectTimeout,
                                  @Value("${OCR_READ_TIMEOUT:PT120S}") String readTimeout) {
        if (bucket.isBlank()) {
            throw new IllegalArgumentException("OCR_S3_BUCKET or UPLOAD_S3_BUCKET is required for OCR");
        }
        var client = new FastApiOcrClient(baseUrl, Duration.parse(connectTimeout), Duration.parse(readTimeout), json);
        return new ContractOcrJob(db, transactions, executor, client, bucket, events, deadline);
    }

    @Bean
    @ConditionalOnProperty(name = "EXTRACT_ENABLED", havingValue = "true")
    ContractExtractJob contractExtractJob(JdbcClient db, PlatformTransactionManager transactions, ObjectMapper json,
                                          ApplicationEventPublisher events, ContractAnalysisDeadline deadline,
                                          @Value("${REVIEW_ENABLED:false}") boolean reviewEnabled,
                                          @Qualifier("contractExtractExecutor") ThreadPoolTaskExecutor executor,
                                          @Value("${OCR_BASE_URL:}") String baseUrl,
                                          @Value("${OCR_CONNECT_TIMEOUT:PT3S}") String connectTimeout,
                                          @Value("${EXTRACT_READ_TIMEOUT:PT105S}") String readTimeout) {
        var client = new FastApiExtractClient(baseUrl, Duration.parse(connectTimeout), Duration.parse(readTimeout), json);
        return new ContractExtractJob(db, transactions, executor, client, deadline, events, reviewEnabled);
    }

    @Bean(defaultCandidate = false)
    @ConditionalOnProperty(name = {"EXTRACT_ENABLED", "REVIEW_ENABLED"}, havingValue = "true")
    ThreadPoolTaskExecutor contractReviewExecutor() {
        return executor("contract-review-", 430, 1);
    }

    @Bean
    @ConditionalOnProperty(name = {"EXTRACT_ENABLED", "REVIEW_ENABLED"}, havingValue = "true")
    ContractReviewJob contractReviewJob(JdbcClient db, PlatformTransactionManager transactions, ObjectMapper json,
                                        ContractAnalysisDeadline deadline,
                                        @Qualifier("contractReviewExecutor") ThreadPoolTaskExecutor executor,
                                        @Value("${OCR_BASE_URL:}") String baseUrl,
                                        @Value("${OCR_CONNECT_TIMEOUT:PT3S}") Duration connectTimeout,
                                        @Value("${REVIEW_READ_TIMEOUT:PT210S}") Duration readTimeout) {
        var client = new FastApiReviewClient(baseUrl, connectTimeout, readTimeout, json);
        return new ContractReviewJob(db, transactions, executor, client, deadline);
    }
}
