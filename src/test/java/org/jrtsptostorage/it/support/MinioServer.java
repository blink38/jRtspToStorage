package org.jrtsptostorage.it.support;

import io.minio.BucketExistsArgs;
import io.minio.DownloadObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * MinIO through the Testcontainers MinIO module. The official {@code minio/minio} image is tried first; Docker Hub
 * and quay.io no longer serve it anonymously, so a compatible image (same {@code minio server} CLI) is used as a
 * fallback. Override with {@code -Dit.minio.image=...}. When no image can be started, {@link #shared()} is empty and
 * the MinIO parts of the tests are skipped through assumptions.
 */
public final class MinioServer {

    static final List<String> IMAGES = List.of(
            "minio/minio:RELEASE.2025-04-22T22-12-26Z",
            "cgr.dev/chainguard/minio:latest");

    private static boolean attempted;
    private static MinioServer shared;
    private static String unavailableReason = "not started";

    private final MinIOContainer container;
    private final MinioClient client;

    private MinioServer(MinIOContainer container) {
        this.container = container;
        this.client = MinioClient.builder()
                .endpoint(container.getS3URL())
                .credentials(container.getUserName(), container.getPassword())
                .build();
    }

    /** The shared MinIO server, or empty if no MinIO image could be pulled/started in this environment. */
    public static synchronized Optional<MinioServer> shared() {
        if (!attempted) {
            attempted = true;
            String override = System.getProperty("it.minio.image");
            List<String> images = override != null && !override.isBlank() ? List.of(override) : IMAGES;
            StringBuilder reasons = new StringBuilder();
            for (String image : images) {
                MinIOContainer c = new MinIOContainer(DockerImageName.parse(image).asCompatibleSubstituteFor("minio/minio"))
                        // some images run as a non-root user that cannot create /data
                        .withTmpFs(Map.of("/data", "rw,mode=1777"));
                try {
                    c.start();
                    shared = new MinioServer(c);
                    break;
                } catch (RuntimeException e) {
                    reasons.append(image).append(": ").append(e.getMessage()).append("; ");
                    try {
                        c.stop();
                    } catch (RuntimeException ignored) {
                        // not started
                    }
                }
            }
            if (shared == null) {
                unavailableReason = reasons.toString();
            }
        }
        return Optional.ofNullable(shared);
    }

    public static String unavailableReason() {
        return unavailableReason;
    }

    public String endpoint() {
        return container.getS3URL();
    }

    public String accessKey() {
        return container.getUserName();
    }

    public String secretKey() {
        return container.getPassword();
    }

    public void createBucket(String bucket) {
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Every object key of the bucket (empty if the bucket does not exist), sorted. */
    public List<String> listKeys(String bucket) {
        List<String> keys = new ArrayList<>();
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                return keys;
            }
            for (Result<Item> r : client.listObjects(ListObjectsArgs.builder().bucket(bucket).recursive(true).build())) {
                keys.add(r.get().objectName());
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        keys.sort(null);
        return keys;
    }

    public void put(String bucket, String key, byte[] content) {
        try {
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                    .data(content, content.length).build());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public void download(String bucket, String key, Path local) {
        try {
            Files.createDirectories(local.getParent());
            Files.deleteIfExists(local);
            client.downloadObject(DownloadObjectArgs.builder().bucket(bucket).object(key)
                    .filename(local.toString()).build());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
