package org.jrtsptostorage.storage.minio;

import io.minio.BucketExistsArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectsArgs;
import io.minio.Result;
import io.minio.UploadObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.errors.MinioException;
import io.minio.messages.DeleteRequest;
import io.minio.messages.DeleteResult;
import io.minio.messages.Item;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import lombok.extern.log4j.Log4j2;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.storage.RemotePathResolver;
import org.jrtsptostorage.storage.StorageException;
import org.jrtsptostorage.storage.VideoStorage;

/**
 * MinIO / S3 storage. Object keys are the remote keys as is ({@code <camera>/yyyy/MM/dd/<file>}); a put is
 * atomic on the S3 side. The bucket is created lazily on first use when {@code create-bucket} is true, so that
 * an unreachable MinIO does not prevent the daemon from starting.
 */
@Log4j2
public class MinioVideoStorage implements VideoStorage {

    static final String CONTENT_TYPE = "video/x-matroska";
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration IO_TIMEOUT = Duration.ofSeconds(60);
    static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);
    private static final int DELETE_BATCH = 1000;

    private final String name;
    private final String bucket;
    private final boolean createBucket;
    private final MinioClient client;
    /** Same credentials, dispatcher and connection pool, short timeouts: used by {@link #isReachable()}. */
    private final MinioClient probeClient;
    private volatile boolean bucketReady;

    public MinioVideoStorage(String name, StorageConfig config) {
        this(name, config, defaultHttpClient());
    }

    MinioVideoStorage(String name, StorageConfig config, OkHttpClient http) {
        this.name = name;
        this.bucket = config.bucket();
        this.createBucket = config.createBucket();
        this.client = MinioClient.builder()
                .endpoint(config.endpoint())
                .credentials(config.accessKey(), config.secretKey())
                .httpClient(http, true)
                .build();
        OkHttpClient probeHttp = http.newBuilder()
                .connectTimeout(PROBE_TIMEOUT)
                .readTimeout(PROBE_TIMEOUT)
                .writeTimeout(PROBE_TIMEOUT)
                .callTimeout(PROBE_TIMEOUT.multipliedBy(2))
                .retryOnConnectionFailure(false)
                .build();
        this.probeClient = MinioClient.builder()
                .endpoint(config.endpoint())
                .credentials(config.accessKey(), config.secretKey())
                .httpClient(probeHttp, false)
                .build();
    }

    /** Modest client for a Raspberry Pi: few idle connections, bounded timeouts (SDK default: 5 min). */
    static OkHttpClient defaultHttpClient() {
        return new OkHttpClient.Builder()
                .connectTimeout(CONNECT_TIMEOUT)
                .readTimeout(IO_TIMEOUT)
                .writeTimeout(IO_TIMEOUT)
                .connectionPool(new ConnectionPool(2, 1, TimeUnit.MINUTES))
                .build();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public void upload(Path localFile, String remoteKey) throws StorageException {
        try {
            ensureBucket();
            client.uploadObject(UploadObjectArgs.builder()
                    .bucket(bucket)
                    .object(remoteKey)
                    .filename(localFile.toString())
                    .contentType(CONTENT_TYPE)
                    .parallelUploads(1)
                    .build());
            log.debug("Uploaded {} to {}:{}/{}", localFile, name, bucket, remoteKey);
        } catch (MinioException e) {
            throw failure("upload " + remoteKey, e);
        }
    }

    @Override
    public int deleteOlderThan(LocalDate cutoff) throws StorageException {
        int deleted = 0;
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                return 0;
            }
            List<DeleteRequest.Object> batch = new ArrayList<>(DELETE_BATCH);
            for (Result<Item> result : client.listObjects(
                    ListObjectsArgs.builder().bucket(bucket).recursive(true).build())) {
                Item item = result.get();
                if (item.isDir()) {
                    continue;
                }
                Optional<LocalDate> date = RemotePathResolver.dateOf(item.objectName());
                if (date.isPresent() && date.get().isBefore(cutoff)) {
                    batch.add(new DeleteRequest.Object(item.objectName()));
                    if (batch.size() == DELETE_BATCH) {
                        deleted += removeBatch(batch);
                        batch.clear();
                    }
                }
            }
            if (!batch.isEmpty()) {
                deleted += removeBatch(batch);
            }
            return deleted;
        } catch (MinioException e) {
            throw failure("retention (" + deleted + " objects deleted before the error)", e);
        }
    }

    /** Deletes a batch; the lazy result iterator must be consumed for the request to be sent. */
    private int removeBatch(List<DeleteRequest.Object> batch) throws MinioException, StorageException {
        int errors = 0;
        String firstError = null;
        for (Result<DeleteResult.Error> result : client.removeObjects(
                RemoveObjectsArgs.builder().bucket(bucket).objects(List.copyOf(batch)).build())) {
            DeleteResult.Error error = result.get();
            errors++;
            if (firstError == null) {
                firstError = error.objectName() + ": " + error.code() + " " + error.message();
            }
            log.warn("Retention {}: cannot delete {}: {} {}", name, error.objectName(), error.code(),
                    error.message());
        }
        if (errors > 0) {
            throw new StorageException("MinIO retention on " + name + ": " + errors + " of " + batch.size()
                    + " objects not deleted (first: " + firstError + ")");
        }
        return batch.size();
    }

    @Override
    public boolean isReachable() {
        try {
            return probeClient.bucketExists(BucketExistsArgs.builder().bucket(bucket).build()) || createBucket;
        } catch (MinioException | RuntimeException e) {
            log.debug("Storage {} unreachable: {}", name, e.getMessage());
            return false;
        }
    }

    private void ensureBucket() throws MinioException {
        if (bucketReady || !createBucket) {
            return;
        }
        synchronized (this) {
            if (bucketReady) {
                return;
            }
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                try {
                    client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                    log.info("Bucket {} created on storage {}", bucket, name);
                } catch (ErrorResponseException e) {
                    String code = e.errorResponse() == null ? null : e.errorResponse().code();
                    if (!"BucketAlreadyOwnedByYou".equals(code) && !"BucketAlreadyExists".equals(code)) {
                        throw e;
                    }
                }
            }
            bucketReady = true;
        }
    }

    private StorageException failure(String operation, MinioException e) {
        // MinioException messages never contain the secret key (requests are signed, not authenticated by it).
        return new StorageException("MinIO " + operation + " on " + name + " failed: " + describe(e), e);
    }

    private static String describe(MinioException e) {
        if (e instanceof ErrorResponseException ere && ere.errorResponse() != null) {
            return ere.errorResponse().code() + " " + ere.errorResponse().message();
        }
        Throwable cause = e.getCause();
        return cause != null && e.getMessage() == null ? cause.toString() : e.getMessage();
    }

    @Override
    public void close() {
        try {
            client.close(); // also shuts down the shared OkHttp dispatcher and pool
        } catch (Exception e) {
            log.debug("Error closing MinIO client of {}: {}", name, e.getMessage());
        }
    }

    @Override
    public String toString() {
        return "MinioVideoStorage[" + name + ", bucket=" + bucket + "]";
    }
}
