package com.concordia.cloudcowork.core.file.storage;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;

/** 只有 put/get/delete；私有桶、固定 endpoint，不向用户发送可长期复用的下载直链。 */
@Component
public class S3FileStorage {
    private final S3Client client;
    private final String bucket;
    private final boolean createBucket;
    private volatile boolean initialized;

    public S3FileStorage(@Value("${app.files.enabled:false}") boolean enabled,
            @Value("${app.files.endpoint:http://127.0.0.1:19000}") String endpoint,
            @Value("${app.files.region:us-east-1}") String region,
            @Value("${app.files.bucket:concordia-files}") String bucket,
            @Value("${app.files.access-key:}") String accessKey,
            @Value("${app.files.secret-key:}") String secretKey,
            @Value("${app.files.create-bucket:false}") boolean createBucket) {
        this.bucket=bucket;
        this.createBucket=createBucket;
        if (!enabled) { client=null; return; }
        if (accessKey.isBlank() || secretKey.isBlank()) throw new IllegalArgumentException("File storage credentials required");
        client=S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.of(region))
            .forcePathStyle(true).credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey,secretKey)))
            .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(15)))
            .overrideConfiguration(c->c.apiCallTimeout(Duration.ofSeconds(30)).apiCallAttemptTimeout(Duration.ofSeconds(20)))
            .build();
    }

    private void requireEnabled() { if(client==null) throw new FileStorageException("File storage is disabled"); }
    private synchronized void prepareBucket() {
        requireEnabled();
        if(initialized) return;
        try { client.headBucket(b->b.bucket(bucket)); }
        catch (software.amazon.awssdk.services.s3.model.S3Exception e) {
            if(e.statusCode()!=404 || !createBucket) throw e;
            try { client.createBucket(b->b.bucket(bucket)); }
            catch(software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException ignored) { }
        }
        initialized=true;
    }
    public void put(String key, InputStream stream, long length) {
        try {
            prepareBucket();
            client.putObject(b->b.bucket(bucket).key(key).contentType("application/octet-stream"),RequestBody.fromInputStream(stream,length));
        } catch(RuntimeException e) { throw new FileStorageException(e); }
    }
    public InputStream open(String key) {
        try { requireEnabled(); return client.getObject(b->b.bucket(bucket).key(key)); }
        catch(RuntimeException e) { throw new FileStorageException(e); }
    }
    public void delete(String key) {
        try { requireEnabled(); client.deleteObject(b->b.bucket(bucket).key(key)); }
        catch(RuntimeException e) { throw new FileStorageException(e); }
    }
    @PreDestroy public void close() { if(client!=null) client.close(); }
}
