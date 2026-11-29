package com.professionull.presoma.contracts;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Component
@Profile("postgres")
class UploadStorage {
    private static final Logger log = LoggerFactory.getLogger(UploadStorage.class);
    static final Duration GRANT_DURATION = Duration.ofMinutes(5);
    private final String bucket;
    private final String prefix;
    private final S3Client s3;
    private final S3Presigner presigner;

    UploadStorage(@Value("${UPLOAD_S3_BUCKET:}") String bucket,
                  @Value("${UPLOAD_S3_REGION:ap-northeast-2}") String region,
                  @Value("${UPLOAD_S3_PREFIX:incoming/}") String prefix,
                  @Value("${UPLOAD_S3_ENDPOINT:}") String endpoint,
                  @Value("${UPLOAD_S3_PUBLIC_ENDPOINT:}") String publicEndpoint) {
        if (!prefix.matches("(?:[A-Za-z0-9_-]+/)+")) {
            throw new IllegalArgumentException("UPLOAD_S3_PREFIX must contain path segments ending in /");
        }
        this.bucket = bucket;
        this.prefix = prefix;

        S3Configuration configuration = S3Configuration.builder()
                .pathStyleAccessEnabled(!endpoint.isBlank() || !publicEndpoint.isBlank())
                .checksumValidationEnabled(false)
                .build();
        Region awsRegion = Region.of(region);
        var clientBuilder = S3Client.builder().region(awsRegion).serviceConfiguration(configuration)
                .overrideConfiguration(options -> options.apiCallTimeout(Duration.ofSeconds(20))
                        .apiCallAttemptTimeout(Duration.ofSeconds(10)));
        var presignerBuilder = S3Presigner.builder().region(awsRegion).serviceConfiguration(configuration);
        if (!endpoint.isBlank()) {
            clientBuilder.endpointOverride(URI.create(endpoint));
        }
        String browserEndpoint = publicEndpoint.isBlank() ? endpoint : publicEndpoint;
        if (!browserEndpoint.isBlank()) {
            presignerBuilder.endpointOverride(URI.create(browserEndpoint));
        }
        s3 = clientBuilder.build();
        presigner = presignerBuilder.build();
    }

    SignedGrant sign(UUID id, String contentType, long fileSize) {
        if (bucket.isBlank()) {
            throw UploadException.unavailable();
        }
        String key = prefix + id;
        try {
            PutObjectRequest put = PutObjectRequest.builder().bucket(bucket).key(key)
                    .contentType(contentType).contentLength(fileSize).ifNoneMatch("*").build();
            var presigned = presigner.presignPutObject(builder -> builder.signatureDuration(GRANT_DURATION)
                    .putObjectRequest(put));
            String url = presigned.url().toExternalForm();
            if (presigned.signedHeaders().entrySet().stream().noneMatch(header ->
                    header.getKey().equalsIgnoreCase("Content-Length")
                            && header.getValue().equals(List.of(Long.toString(fileSize))))) {
                throw UploadException.unavailable();
            }
            Map<String, String> headers = new LinkedHashMap<>();
            presigned.signedHeaders().forEach((name, values) -> {
                // A browser sends Content-Length itself for a File body.
                if (!name.equalsIgnoreCase("host") && !name.equalsIgnoreCase("Content-Length")) {
                    headers.put(name, String.join(",", values));
                }
            });
            // Content-Type also has to be sent if the S3 signer excluded it from the signature.
            if (headers.keySet().stream().noneMatch(name -> name.equalsIgnoreCase("Content-Type"))) {
                headers.put("Content-Type", contentType);
            }
            if (headers.entrySet().stream().noneMatch(header -> header.getKey().equalsIgnoreCase("If-None-Match")
                    && header.getValue().equals("*"))) {
                throw UploadException.unavailable();
            }
            return new SignedGrant(bucket, key, url, url.substring(0, url.indexOf('?')), Map.copyOf(headers),
                    OffsetDateTime.ofInstant(presigned.expiration(), ZoneOffset.UTC));
        } catch (SdkException exception) {
            log.warn("Could not sign a contract upload ({})", exception.getClass().getSimpleName());
            throw UploadException.unavailable();
        }
    }

    void verify(String issuedBucket, String key, String contentType, long expectedSize) {
        if (!bucket.equals(issuedBucket) || !key.startsWith(prefix)) {
            throw UploadException.conflict("UPLOAD_MISMATCH", "발급된 업로드 정보를 확인해 주세요.");
        }
        byte[] data;
        try (ResponseInputStream<GetObjectResponse> object =
                     s3.getObject(request -> request.bucket(issuedBucket).key(key))) {
            Long length = object.response().contentLength();
            if (length == null || length > ContractUploadService.MAX_FILE_BYTES) {
                object.abort();
                throw UploadException.tooLarge();
            }
            if (!contentType.equals(object.response().contentType())) {
                object.abort();
                throw UploadException.unsupportedType();
            }
            if (length != expectedSize) {
                object.abort();
                throw mismatchedSize();
            }
            data = object.readNBytes(Math.toIntExact(expectedSize + 1));
        } catch (S3Exception exception) {
            if (exception.statusCode() == 404 || (exception.statusCode() == 403 && objectIsMissing(issuedBucket, key))) {
                throw UploadException.notReady();
            }
            log.warn("Could not verify a contract upload (S3 HTTP {})", exception.statusCode());
            throw UploadException.unavailable();
        } catch (SdkException | IOException exception) {
            log.warn("Could not read a contract upload ({})", exception.getClass().getSimpleName());
            throw UploadException.unavailable();
        }
        if (data.length != expectedSize) {
            throw mismatchedSize();
        }
        ContractFileFormat.verify(contentType, data);
    }

    // S3 can mask missing keys as 403 when GetObject cannot determine bucket listing permission.
    private boolean objectIsMissing(String issuedBucket, String key) {
        try {
            return s3.listObjectsV2(request -> request.bucket(issuedBucket).prefix(key).maxKeys(1))
                    .contents().stream().noneMatch(object -> key.equals(object.key()));
        } catch (SdkException exception) {
            return false;
        }
    }

    Stream<CleanupObject> cleanupCandidates() {
        if (bucket.isBlank()) {
            throw new IllegalStateException("UPLOAD_S3_BUCKET is required for cleanup");
        }
        return s3.listObjectsV2Paginator(request -> request.bucket(bucket).prefix(prefix))
                .contents().stream()
                .filter(object -> object.key().startsWith(prefix) && object.eTag() != null)
                .map(object -> new CleanupObject(bucket, object.key(), object.eTag(), object.lastModified()));
    }

    void deleteExpired(CleanupObject object) {
        if (!bucket.equals(object.bucket()) || !object.objectKey().startsWith(prefix)) {
            throw new IllegalArgumentException("Cleanup object is outside the configured S3 location");
        }
        try {
            var head = s3.headObject(request -> request.bucket(object.bucket()).key(object.objectKey())
                    .ifMatch(object.etag()));
            var delete = DeleteObjectRequest.builder().bucket(object.bucket()).key(object.objectKey());
            if (head.versionId() != null) {
                delete.versionId(head.versionId());
            } else {
                delete.ifMatch(object.etag());
            }
            s3.deleteObject(delete.build());
        } catch (S3Exception exception) {
            if (exception.statusCode() != 404 && exception.statusCode() != 412) {
                throw exception;
            }
        }
    }

    record CleanupObject(String bucket, String objectKey, String etag, Instant lastModified) {}

    private static UploadException mismatchedSize() {
        return UploadException.invalidFile("INVALID_FILE", "업로드한 파일 크기가 발급 요청과 달라요.");
    }

    @PreDestroy
    void close() {
        presigner.close();
        s3.close();
    }

    record SignedGrant(String bucket, String objectKey, String uploadUrl, String objectUrl, Map<String, String> headers,
                       OffsetDateTime expiresAt) {}
}
