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
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import software.amazon.awssdk.services.s3.model.S3Exception;


@Component
@Profile("postgres")
class UploadStorage {
    private static final Logger log = LoggerFactory.getLogger(UploadStorage.class);
    static final Duration GRANT_DURATION = Duration.ofMinutes(5);
    private final String bucket;
    private final String prefix;
    private final S3Client s3;
    private final DefaultCredentialsProvider credentials = DefaultCredentialsProvider.builder().build();
    private final String uploadEndpoint;
    private final String region;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter SIGNING_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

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
        clientBuilder.credentialsProvider(credentials);
        if (!endpoint.isBlank()) {
            clientBuilder.endpointOverride(URI.create(endpoint));
        }
        String browserEndpoint = publicEndpoint.isBlank() ? endpoint : publicEndpoint;
        this.region = region;
        s3 = clientBuilder.build();
        uploadEndpoint = browserEndpoint.replaceFirst("/+$", "");
    }

    static String uploadKey(String prefix, UUID id, boolean registry) {
        return prefix + (registry ? "registry/" : "") + id;
    }

    static boolean matchesPurpose(String prefix, String key, boolean registry) {
        String base = prefix + (registry ? "registry/" : "");
        if (key == null || !key.startsWith(base)) return false;
        String leaf = key.substring(base.length());
        return !leaf.isBlank() && !leaf.contains("/");
    }

    SignedGrant sign(UUID id, String contentType, long fileSize, String checksum, boolean registry) {
        if (bucket.isBlank()) {
            throw UploadException.unavailable();
        }
        if (!validChecksum(checksum)) {
            throw UploadException.invalid("checksumSha256", "마스킹된 파일의 SHA-256 값(Base64)을 확인해 주세요.");
        }
        Instant now = Instant.now();
        Instant expires = now.plus(GRANT_DURATION);
        String timestamp = SIGNING_TIME.format(now);
        String date = timestamp.substring(0, 8);
        String key = uploadKey(prefix, id, registry);
        try {
            AwsCredentials identity = credentials.resolveCredentials();
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("key", key);
            fields.put("Content-Type", contentType);
            fields.put("success_action_status", "201");
            fields.put("x-amz-checksum-algorithm", "SHA256");
            fields.put("x-amz-checksum-sha256", checksum);
            fields.put("x-amz-algorithm", "AWS4-HMAC-SHA256");
            fields.put("x-amz-credential", identity.accessKeyId() + "/" + date + "/" + region + "/s3/aws4_request");
            fields.put("x-amz-date", timestamp);
            if (identity instanceof AwsSessionCredentials session) {
                fields.put("x-amz-security-token", session.sessionToken());
            }
            List<Object> conditions = new ArrayList<>();
            conditions.add(Map.of("bucket", bucket));
            fields.forEach((name, value) -> conditions.add(Map.of(name, value)));
            conditions.add(List.of("content-length-range", fileSize, fileSize));
            String policy = Base64.getEncoder().encodeToString(JSON.writeValueAsBytes(
                    Map.of("expiration", expires.toString(), "conditions", conditions)));
            fields.put("policy", policy);
            byte[] signingKey = ("AWS4" + identity.secretAccessKey()).getBytes(StandardCharsets.UTF_8);
            for (String part : List.of(date, region, "s3", "aws4_request")) {
                signingKey = hmac(signingKey, part);
            }
            fields.put("x-amz-signature", HexFormat.of().formatHex(hmac(signingKey, policy)));
            String objectUrl = uploadEndpoint.isEmpty()
                    ? s3.utilities().getUrl(builder -> builder.bucket(bucket).key(key)).toExternalForm()
                    : uploadEndpoint + "/" + bucket + "/" + key;
            String postUrl = objectUrl.substring(0, objectUrl.length() - key.length());
            return new SignedGrant(bucket, key, postUrl, objectUrl, Map.copyOf(fields),
                    expires.atOffset(ZoneOffset.UTC));
        } catch (SdkException | GeneralSecurityException exception) {
            log.warn("Could not sign a contract upload ({})", exception.getClass().getSimpleName());
            throw UploadException.unavailable();
        }
    }

    private static boolean validChecksum(String checksum) {
        if (checksum == null || checksum.length() != 44) {
            return false;
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(checksum);
            return bytes.length == 32 && Base64.getEncoder().encodeToString(bytes).equals(checksum);
        } catch (IllegalArgumentException invalidBase64) {
            return false;
        }
    }

    private static byte[] hmac(byte[] key, String value) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    }

    void verify(String issuedBucket, String key, String contentType, long expectedSize) {
        verifyObject(issuedBucket, key, contentType, expectedSize, false);
    }

    CleanupObject verifyRegistry(String issuedBucket, String key, long expectedSize) {
        return verifyObject(issuedBucket, key, ContractUploadService.PDF, expectedSize, true);
    }

    private CleanupObject verifyObject(String issuedBucket, String key, String contentType,
                                       long expectedSize, boolean registry) {
        if (!bucket.equals(issuedBucket) || !matchesPurpose(prefix, key, registry)) {
            throw UploadException.conflict("UPLOAD_MISMATCH", "발급된 업로드 정보를 확인해 주세요.");
        }
        CleanupObject copy;
        byte[] data;
        try (ResponseInputStream<GetObjectResponse> object =
                     s3.getObject(request -> request.bucket(issuedBucket).key(key))) {
            copy = new CleanupObject(issuedBucket, key, object.response().eTag(), object.response().lastModified());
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
        if (registry) {
            try {
                ContractFileFormat.verifyRegistry(data);
            } catch (RuntimeException rejected) {
                removeRegistryCopy(copy);
                throw rejected;
            }
        } else {
            ContractFileFormat.verify(contentType, data);
        }
        return copy;
    }

    void removeRegistryCopy(CleanupObject copy) {
        try {
            deleteExpired(copy);
        } catch (RuntimeException error) {
            // Never log object keys or override the analysis outcome on cleanup failure.
            log.warn("Registry copy cleanup failed ({})", error.getClass().getSimpleName());
        }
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
        credentials.close();
        s3.close();
    }

    record SignedGrant(String bucket, String objectKey, String uploadUrl, String objectUrl, Map<String, String> fields,
                       OffsetDateTime expiresAt) {}
}
