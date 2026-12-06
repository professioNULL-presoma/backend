package com.professionull.presoma.contracts;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@Profile("postgres")
@ConditionalOnProperty(name = "OCR_ENABLED", havingValue = "true")
class ContractOcrConfiguration {
    @Bean(defaultCandidate = false)
    ThreadPoolTaskExecutor contractOcrExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(16);
        executor.setThreadNamePrefix("contract-ocr-");
        executor.setAwaitTerminationSeconds(250);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        return executor;
    }

    @Bean
    ContractOcrJob contractOcrJob(JdbcClient db, PlatformTransactionManager transactions, ObjectMapper json,
                                  @Qualifier("contractOcrExecutor") ThreadPoolTaskExecutor executor,
                                  @Value("${OCR_BASE_URL:}") String baseUrl,
                                  @Value("${OCR_S3_BUCKET:${UPLOAD_S3_BUCKET:}}") String bucket,
                                  @Value("${OCR_CONNECT_TIMEOUT:PT3S}") String connectTimeout,
                                  @Value("${OCR_READ_TIMEOUT:PT120S}") String readTimeout) {
        if (bucket.isBlank()) {
            throw new IllegalArgumentException("OCR_S3_BUCKET or UPLOAD_S3_BUCKET is required for OCR");
        }
        var client = new FastApiOcrClient(baseUrl, Duration.parse(connectTimeout), Duration.parse(readTimeout), json);
        return new ContractOcrJob(db, transactions, executor, client, bucket);
    }
}
