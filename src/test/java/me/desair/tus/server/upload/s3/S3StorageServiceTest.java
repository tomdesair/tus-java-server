package me.desair.tus.server.upload.s3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.minio.ComposeObjectArgs;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.RemoveObjectsArgs;
import io.minio.Result;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.DeleteResult;
import io.minio.messages.ErrorResponse;
import io.minio.messages.Item;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import me.desair.tus.server.checksum.ChecksumAlgorithm;
import me.desair.tus.server.checksum.ChecksumKey;
import me.desair.tus.server.exception.MaxAppendSizeExceededException;
import me.desair.tus.server.exception.MaxUploadLengthExceededException;
import me.desair.tus.server.exception.MinAppendSizeNotMetException;
import me.desair.tus.server.exception.MinUploadLengthNotReachedException;
import me.desair.tus.server.exception.UploadNotFoundException;
import me.desair.tus.server.upload.TimeBasedUploadIdFactory;
import me.desair.tus.server.upload.UploadId;
import me.desair.tus.server.upload.UploadInfo;
import me.desair.tus.server.upload.UploadLockingService;
import me.desair.tus.server.util.UploadInfoJsonSerializer;
import org.junit.Before;
import org.junit.Test;

public class S3StorageServiceTest {

  private MinioClient minioClient;
  private S3StorageService storageService;

  @Before
  public void setUp() {
    minioClient = mock(MinioClient.class);
    storageService =
        new S3StorageService(
            minioClient,
            "test-bucket",
            S3StorageService.DEFAULT_OBJECT_PREFIX,
            S3StorageService.DEFAULT_METADATA_PREFIX,
            S3StorageService.DEFAULT_CHECKSUMS_PREFIX,
            S3StorageService.DEFAULT_LOCKS_PREFIX,
            Paths.get(System.getProperty("java.io.tmpdir")),
            null);
  }

  @Test
  public void testCreateUpload() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(1024L);

    UploadInfo created = storageService.create(info, "owner-1");

    assertNotNull(created);
    assertEquals("uploads/24249a5b-01a4-4bf8-b67a-364273bb5a2e", created.getStorageUploadId());
    assertEquals("owner-1", created.getOwnerKey());
    assertEquals(
        "uploads/24249a5b-01a4-4bf8-b67a-364273bb5a2e", storageService.getS3ObjectKey(created));
  }

  @Test
  public void testNullTemporaryDirectoryConstructor() {
    java.nio.file.Path nullPath = null;
    S3StorageService serviceWithNullTmp =
        new S3StorageService(
            minioClient,
            "test-bucket",
            "uploads/",
            "uploads/",
            "checksums/",
            "locks/",
            nullPath,
            null);
    assertNotNull(serviceWithNullTmp);
  }

  @Test
  public void testExplicitConnectionParametersConstructors() {
    // 1. Constructor taking connection parameters directly without region (defaults to "local")
    S3StorageService serviceWithoutRegion =
        new S3StorageService("https://s3.amazonaws.com", "accessKey", "secretKey", "test-bucket");
    assertNotNull(serviceWithoutRegion);

    // 2. Constructor taking connection parameters directly with region
    S3StorageService serviceWithParams =
        new S3StorageService(
            "https://s3.amazonaws.com", "us-east-1", "accessKey", "secretKey", "test-bucket");
    assertNotNull(serviceWithParams);

    // 3. Full constructor taking connection parameters with prefix and temporary directory
    // configuration
    S3StorageService fullServiceWithParams =
        new S3StorageService(
            "https://s3.amazonaws.com",
            "us-east-1",
            "accessKey",
            "secretKey",
            "test-bucket",
            "uploads/",
            "metadata/",
            "checksums/",
            "locks/",
            java.nio.file.Paths.get(System.getProperty("java.io.tmpdir")));
    assertNotNull(fullServiceWithParams);

    // 4. Null/empty region defaults cleanly
    S3StorageService defaultRegionService =
        new S3StorageService(
            "https://s3.amazonaws.com", null, "accessKey", "secretKey", "test-bucket");
    assertNotNull(defaultRegionService);

    // 5. Package-private constructor with MinioClient and bucket
    S3StorageService service2Param = new S3StorageService(minioClient, "test-bucket");
    assertNotNull(service2Param);
  }

  @Test
  public void testGetS3ObjectKeyByUri() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setStorageUploadId("uploads/custom-key-123");
    info.setOwnerKey("owner-1");

    String json = UploadInfoJsonSerializer.serialize(info);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    storageService.setIdFactory(new me.desair.tus.server.upload.UuidUploadIdFactory());

    String keyByUri =
        storageService.getS3ObjectKey("/files/upload/24249a5b-01a4-4bf8-b67a-364273bb5a2e");
    // Upload belongs to specific owner, so without owner key it should return null
    assertNull(keyByUri);

    String keyByUriAndOwner =
        storageService.getS3ObjectKey(
            "/files/upload/24249a5b-01a4-4bf8-b67a-364273bb5a2e", "owner-1");
    assertEquals("uploads/custom-key-123", keyByUriAndOwner);

    String keyByUriAndOtherOwner =
        storageService.getS3ObjectKey(
            "/files/upload/24249a5b-01a4-4bf8-b67a-364273bb5a2e", "owner-2");
    assertNull(keyByUriAndOtherOwner);
  }

  @Test
  public void testGetS3ObjectKeyByUriExceptions() throws Exception {
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenThrow(new RuntimeException("MinIO failure"));

    storageService.setIdFactory(new me.desair.tus.server.upload.UuidUploadIdFactory());

    assertNull(storageService.getS3ObjectKey("/files/upload/24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    assertNull(
        storageService.getS3ObjectKey(
            "/files/upload/24249a5b-01a4-4bf8-b67a-364273bb5a2e", "owner-1"));
  }

  @Test(expected = me.desair.tus.server.exception.UploadNotFoundException.class)
  public void testGetUploadedBytesNotFound() throws Exception {
    ErrorResponse errorResponse = mock(ErrorResponse.class);
    when(errorResponse.code()).thenReturn("NoSuchKey");
    ErrorResponseException ex = new ErrorResponseException(errorResponse, null, null);
    when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(ex);

    storageService.getUploadedBytes(new UploadId("missing-123"));
  }

  @Test
  public void testWithS3ConditionalWritesSupported() {
    assertTrue(storageService.isS3ConditionalWritesSupported());
    storageService.withS3ConditionalWritesSupported(false);
    assertFalse(storageService.isS3ConditionalWritesSupported());
    storageService.setS3ConditionalWritesSupported(true);
    assertTrue(storageService.isS3ConditionalWritesSupported());
  }

  @Test
  public void testGetUploadedBytesDuplicate() throws Exception {
    UploadInfo child = new UploadInfo();
    child.setId(new UploadId("child-123"));
    child.setDuplicatesUploadId(new UploadId("parent-456"));

    UploadInfo parent = new UploadInfo();
    parent.setId(new UploadId("parent-456"));

    String childJson = UploadInfoJsonSerializer.serialize(child);
    String parentJson = UploadInfoJsonSerializer.serialize(parent);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().contains("child-123")) {
                return mockGetObjectResponse(childJson.getBytes());
              }
              if (args.object().contains("parent-456.info")) {
                return mockGetObjectResponse(parentJson.getBytes());
              }
              return mockGetObjectResponse("parent-data".getBytes());
            });

    InputStream stream = storageService.getUploadedBytes(new UploadId("child-123"));
    assertNotNull(stream);
  }

  @Test
  public void testGetUploadedBytesConcatenatedUnmerged() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("concat-123"));
    info.setUploadType(me.desair.tus.server.upload.UploadType.CONCATENATED);
    info.setStorageUploadId(null);

    UploadInfo mergedInfo = new UploadInfo();
    mergedInfo.setId(new UploadId("concat-123"));
    mergedInfo.setStorageUploadId("uploads/concat-123");

    String jsonBefore = UploadInfoJsonSerializer.serialize(info);
    String jsonAfter = UploadInfoJsonSerializer.serialize(mergedInfo);

    java.util.concurrent.atomic.AtomicInteger infoCallCount =
        new java.util.concurrent.atomic.AtomicInteger();

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                if (infoCallCount.getAndIncrement() == 0) {
                  return mockGetObjectResponse(jsonBefore.getBytes());
                }
                return mockGetObjectResponse(jsonAfter.getBytes());
              }
              return mockGetObjectResponse("merged-bytes".getBytes());
            });

    S3ConcatenationService mockConcat = mock(S3ConcatenationService.class);
    storageService.setUploadConcatenationService(mockConcat);

    InputStream stream = storageService.getUploadedBytes(new UploadId("concat-123"));
    assertNotNull(stream);
  }

  @Test(expected = me.desair.tus.server.exception.MaxAppendSizeExceededException.class)
  public void testAppendExceedsMaxAppendSizeLimit() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(10000L);

    String json = UploadInfoJsonSerializer.serialize(info);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    storageService.setMaxAppendSize(50L);
    storageService.append(info, new ByteArrayInputStream(new byte[100]));
  }

  @Test
  public void testAppendExceedsMaxAppendSizePreservesIncompletePartAndUpdatesOffset()
      throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId uploadId = new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e");
    info.setId(uploadId);
    info.setLength(10000L);
    info.setOffset(20L);
    String partKey1 = "metadata/" + uploadId + ".part.00001";
    info.setUploadPartKeys(new ArrayList<>(Collections.singletonList(partKey1)));

    String json = UploadInfoJsonSerializer.serialize(info);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().equals(partKey1)) {
                return mockGetObjectResponse(new byte[20]);
              }
              return mockGetObjectResponse(json.getBytes());
            });

    StatObjectResponse partStat = mock(StatObjectResponse.class);
    when(partStat.size()).thenReturn(20L);
    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().equals(partKey1)) {
                return partStat;
              }
              throw new ErrorResponseException(
                  new ErrorResponse("NoSuchKey", "Not found", null, null, null, null, null),
                  null,
                  null);
            });

    storageService.setMaxAppendSize(50L);
    try {
      storageService.append(info, new ByteArrayInputStream(new byte[100]));
      fail("Expected MaxAppendSizeExceededException to be thrown");
    } catch (me.desair.tus.server.exception.MaxAppendSizeExceededException e) {
      // Expected
    }

    // Verify that when maxAppendSize was exceeded, the prepended bytes were NOT lost
    // and were flushed back to S3 as a part chunk object.
    verify(minioClient, atLeastOnce())
        .putObject(argThat(args -> args != null && args.object().contains(".part.")));
  }

  @Test(expected = MinUploadLengthNotReachedException.class)
  public void testAppendBelowMinSize() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(1000L);

    String json = UploadInfoJsonSerializer.serialize(info);
    GetObjectResponse stream = mockGetObjectResponse(json.getBytes());

    when(minioClient.getObject(any(GetObjectArgs.class))).thenReturn(stream);

    storageService.setMinSize(2000L);
    storageService.append(info, new ByteArrayInputStream(new byte[100]));
  }

  @Test(expected = IOException.class)
  public void testAppendThrowsIOExceptionOnStreamError() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(1000L);

    String json = UploadInfoJsonSerializer.serialize(info);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    InputStream brokenStream = mock(InputStream.class);
    when(brokenStream.read(any(byte[].class))).thenThrow(new IOException("Read failed"));

    storageService.append(info, brokenStream);
  }

  @Test
  public void testAppendInterruptedSubPart() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(1000L);
    info.setOffset(0L);

    String json = UploadInfoJsonSerializer.serialize(info);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json.getBytes());
              }
              throw new RuntimeException("Unexpected getObject: " + args.object());
            });

    java.util.concurrent.atomic.AtomicBoolean partSaved =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    when(minioClient.putObject(any(PutObjectArgs.class)))
        .thenAnswer(
            inv -> {
              PutObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".part")) {
                partSaved.set(true);
              }
              return null;
            });

    StatObjectResponse partStat = mock(StatObjectResponse.class);
    when(partStat.size()).thenReturn(50L);
    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".part") && partSaved.get()) {
                return partStat;
              }
              ErrorResponse errorResponse = mock(ErrorResponse.class);
              when(errorResponse.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(errorResponse, null, null);
            });

    byte[] validBytes = "12345678901234567890123456789012345678901234567890".getBytes(); // 50 bytes
    InputStream brokenStream = mock(InputStream.class);
    when(brokenStream.read(
            any(byte[].class),
            org.mockito.ArgumentMatchers.anyInt(),
            org.mockito.ArgumentMatchers.anyInt()))
        .thenThrow(new IOException("Stream interrupted"));

    InputStream sequenceStream =
        new java.io.SequenceInputStream(new ByteArrayInputStream(validBytes), brokenStream);

    try {
      storageService.append(info, sequenceStream);
      org.junit.Assert.fail("Expected IOException to be thrown");
    } catch (IOException e) {
      assertEquals("Stream interrupted", e.getMessage());
    }

    assertEquals(Long.valueOf(50L), info.getOffset());
    org.mockito.Mockito.verify(minioClient, org.mockito.Mockito.atLeastOnce())
        .putObject(any(PutObjectArgs.class));
  }

  @Test
  public void testAppendInterruptedMultiPart() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(200000000L);
    info.setOffset(0L);
    info.setUploadPartKeys(new ArrayList<>());

    String json = UploadInfoJsonSerializer.serialize(info);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json.getBytes());
              }
              throw new RuntimeException("Unexpected getObject: " + args.object());
            });

    java.util.concurrent.atomic.AtomicBoolean partSaved =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    when(minioClient.putObject(any(PutObjectArgs.class)))
        .thenAnswer(
            inv -> {
              PutObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".part")) {
                partSaved.set(true);
              }
              return null;
            });

    Item item1 = mock(Item.class);
    when(item1.objectName()).thenReturn("metadata/24249a5b-01a4-4bf8-b67a-364273bb5a2e.part.00001");
    when(item1.size()).thenReturn(50L * 1024 * 1024);

    Result<Item> result1 = new Result<>(item1);
    Iterable<Result<Item>> listResults = Arrays.asList(result1);
    when(minioClient.listObjects(any(ListObjectsArgs.class))).thenReturn(listResults);

    StatObjectResponse chunk1Stat = mock(StatObjectResponse.class);
    when(chunk1Stat.size()).thenReturn(50L * 1024 * 1024);

    StatObjectResponse partStat = mock(StatObjectResponse.class);
    when(partStat.size()).thenReturn(100L);
    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().contains(".part.")) {
                return chunk1Stat;
              }
              if (args.object().endsWith(".part") && partSaved.get()) {
                return partStat;
              }
              ErrorResponse errorResponse = mock(ErrorResponse.class);
              when(errorResponse.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(errorResponse, null, null);
            });

    byte[] fiftyMb = new byte[50 * 1024 * 1024];
    byte[] extraBytes = new byte[100];
    InputStream brokenStream = mock(InputStream.class);
    when(brokenStream.read(
            any(byte[].class),
            org.mockito.ArgumentMatchers.anyInt(),
            org.mockito.ArgumentMatchers.anyInt()))
        .thenThrow(new IOException("Stream interrupted on part 2"));

    InputStream combinedStream =
        new java.io.SequenceInputStream(
            new java.io.SequenceInputStream(
                new ByteArrayInputStream(fiftyMb), new ByteArrayInputStream(extraBytes)),
            brokenStream);

    try {
      storageService.append(info, combinedStream);
      org.junit.Assert.fail("Expected IOException to be thrown");
    } catch (IOException e) {
      assertEquals("Stream interrupted on part 2", e.getMessage());
    }

    assertEquals(Long.valueOf(50L * 1024 * 1024 + 100L), info.getOffset());
  }

  @Test
  public void testGetUploadInfoReturnsNullForMissingKey() throws Exception {
    ErrorResponse errorResponse = mock(ErrorResponse.class);
    when(errorResponse.code()).thenReturn("NoSuchKey");

    ErrorResponseException ex = new ErrorResponseException(errorResponse, null, null);

    when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(ex);

    UploadInfo result =
        storageService.getUploadInfo(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    assertNull(result);
  }

  @Test(expected = IOException.class)
  public void testGetUploadInfoThrowsIOExceptionOnGenericException() throws Exception {
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenThrow(new RuntimeException("Storage failure"));

    storageService.getUploadInfo(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
  }

  @Test
  public void testGetS3ObjectKeyWithDuplicatesUploadId() {
    UploadInfo info = new UploadInfo();
    UploadId childId = new UploadId("child-id");
    UploadId parentId = new UploadId("parent-id");
    info.setId(childId);
    info.setDuplicatesUploadId(parentId);

    assertEquals("uploads/parent-id", storageService.getS3ObjectKey(info));
  }

  @Test(expected = IOException.class)
  public void testGetUploadInfoThrowsIOExceptionOnErrorResponseNon404() throws Exception {
    ErrorResponse errorResponse = mock(ErrorResponse.class);
    when(errorResponse.code()).thenReturn("AccessDenied");

    ErrorResponseException ex = new ErrorResponseException(errorResponse, null, null);
    when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(ex);

    storageService.getUploadInfo(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
  }

  @Test
  public void testCopyUploadToAndRemoveLastBytes() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(100L);
    info.setOffset(100L);

    String json = UploadInfoJsonSerializer.serialize(info);
    byte[] payload = new byte[100];

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json.getBytes());
              }
              return mockGetObjectResponse(payload);
            });

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    storageService.copyUploadTo(info, baos);
    assertEquals(100, baos.size());

    when(minioClient.statObject(any())).thenReturn(mock(StatObjectResponse.class));

    // Verify removeLastNumberOfBytes updates offset
    storageService.removeLastNumberOfBytes(info, 5);
    assertEquals(Long.valueOf(95L), info.getOffset());

    // Test removeLastNumberOfBytes with byteCount <= 0
    storageService.removeLastNumberOfBytes(info, 0);
  }

  @Test
  public void testTruncateIncompletePartPartial() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setOffset(100L);
    info.setLength(1000L);

    byte[] partBytes = new byte[100];
    StatObjectResponse mockHead = mock(StatObjectResponse.class);
    when(mockHead.size()).thenReturn(100L);

    when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(mockHead);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(partBytes));

    storageService.removeLastNumberOfBytes(info, 5);
    assertEquals(Long.valueOf(95L), info.getOffset());
  }

  @Test
  public void testCalculateAndSetOffsetWhenCompletedObjectExists() throws Exception {
    String json = "{\"id\":\"24249a5b-01a4-4bf8-b67a-364273bb5a2e\",\"length\":1000}";
    StatObjectResponse mockHead = mock(StatObjectResponse.class);
    when(mockHead.size()).thenReturn(1000L);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));
    when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(mockHead);

    UploadInfo fetched =
        storageService.getUploadInfo(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    assertNotNull(fetched);
  }

  @Test
  public void testGetUploadInfoWithNullOffsetCalculatesOffset() throws Exception {
    String json =
        "{\"id\":\"24249a5b-01a4-4bf8-b67a-364273bb5a2e\",\"length\":1000,\"offset\":null}";
    StatObjectResponse mockHead = mock(StatObjectResponse.class);
    when(mockHead.size()).thenReturn(500L);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);

              // Check if objects ends with ".part"
              if (args.object().endsWith(".part")) {
                // Simulate that the part does not exist by throwing a NoSuchKey exception
                ErrorResponse errorResponse = mock(ErrorResponse.class);
                when(errorResponse.code()).thenReturn("NoSuchKey");
                throw new ErrorResponseException(errorResponse, null, null);
              }

              return mockHead;
            });

    UploadInfo fetched =
        storageService.getUploadInfo(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    assertNotNull(fetched);
    assertEquals(Long.valueOf(500L), fetched.getOffset());
  }

  @Test
  public void testAppendCompletingUploadWithLeftoverPart() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(100L);
    info.setOffset(50L);
    info.setUploadPartKeys(
        new ArrayList<>(
            Collections.singletonList(
                "metadata/24249a5b-01a4-4bf8-b67a-364273bb5a2e.part.00001_50")));

    String jsonBefore = UploadInfoJsonSerializer.serialize(info);
    info.setOffset(100L);
    String jsonAfter = UploadInfoJsonSerializer.serialize(info);
    info.setOffset(50L);

    byte[] payload = new byte[50];
    java.util.concurrent.atomic.AtomicInteger infoCallCount =
        new java.util.concurrent.atomic.AtomicInteger();

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                if (infoCallCount.getAndIncrement() == 0) {
                  return mockGetObjectResponse(jsonBefore.getBytes());
                }
                return mockGetObjectResponse(jsonAfter.getBytes());
              }
              return mockGetObjectResponse(payload);
            });

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".part")) {
                StatObjectResponse resp = mock(StatObjectResponse.class);
                when(resp.size()).thenReturn(50L);
                return resp;
              }
              ErrorResponse errorResponse = mock(ErrorResponse.class);
              when(errorResponse.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(errorResponse, null, null);
            });

    storageService.append(info, new ByteArrayInputStream(payload));
  }

  @Test
  public void testFetchS3ByteStreamWithOffsetAndLengthRange() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    String json = UploadInfoJsonSerializer.serialize(info);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json.getBytes());
              }
              return mockGetObjectResponse("ranged-payload".getBytes());
            });

    InputStream stream = storageService.getUploadedBytes(info.getId());
    assertNotNull(stream);
  }

  @Test(expected = IOException.class)
  public void testGetUploadInfoByChecksumThrowsIOExceptionOnErrorResponseNon404() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);

    ErrorResponse errorResponse = mock(ErrorResponse.class);
    when(errorResponse.code()).thenReturn("AccessDenied");
    ErrorResponseException ex = new ErrorResponseException(errorResponse, null, null);

    when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(ex);

    storageService.getUploadInfoByChecksum("abc123hash", ChecksumAlgorithm.SHA256);
  }

  @Test(expected = IOException.class)
  public void testGetUploadInfoByChecksumThrowsIOExceptionOnGenericException() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenThrow(new RuntimeException("MinIO failure"));

    storageService.getUploadInfoByChecksum("abc123hash", ChecksumAlgorithm.SHA256);
  }

  @Test
  public void testDeduplicationChecksumLookupSelfCleaningWhenParentMissing() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenReturn(mockGetObjectResponse("stale-parent-456".getBytes()));

    ErrorResponse errorResponse = mock(ErrorResponse.class);
    when(errorResponse.code()).thenReturn("NoSuchKey");
    ErrorResponseException noSuchKey = new ErrorResponseException(errorResponse, null, null);
    when(minioClient.statObject(any(StatObjectArgs.class))).thenThrow(noSuchKey);

    UploadInfo match =
        storageService.getUploadInfoByChecksum("stalehash", ChecksumAlgorithm.SHA256);
    assertNull(match);
  }

  @Test
  public void testDeduplicationChecksumLookup() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);

    UploadInfo parentInfo = new UploadInfo();
    parentInfo.setId(new UploadId("parent-123"));
    parentInfo.setLength(5000L);

    String json = UploadInfoJsonSerializer.serialize(parentInfo);

    java.util.Map<String, byte[]> objectData = new java.util.HashMap<>();
    objectData.put("checksums/sha256/abc123hash/parent", "parent-123".getBytes());
    objectData.put("metadata/uploads/parent-123.info", json.getBytes());
    objectData.put("uploads/parent-123.info", json.getBytes());

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              byte[] data = objectData.get(args.object());
              if (data != null) {
                return mockGetObjectResponse(data);
              }
              return mockGetObjectResponse(json.getBytes());
            });

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenReturn(mock(StatObjectResponse.class));

    UploadInfo match =
        storageService.getUploadInfoByChecksum("abc123hash", ChecksumAlgorithm.SHA256);
    assertNotNull(match);
    assertEquals(new UploadId("parent-123"), match.getId());
  }

  /**
   * Verifies that when deduplication is enabled on S3StorageService: 1. A completed upload with a
   * checksum creates the S3 object 'checksums/<alg>/<hex>/parent'. 2. A deduplicated child upload
   * creates 'checksums/<alg>/<hex>/children/<childId>'. 3. Terminating the parent while the child
   * is active writes 'parent-deleted' and preserves parent data. 4. Terminating the last child
   * deletes the parent data object and all checksum index objects.
   */
  @Test
  public void testChecksumDirectoryCreationAndCleanupInS3() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);
    UploadLockingService lockingService = mock(UploadLockingService.class);
    storageService.setUploadLockingService(lockingService);

    String sha1Hex = "0123456789abcdef0123456789abcdef01234567";
    String parentKey = "checksums/sha1/" + sha1Hex + "/parent";
    String parentDeletedKey = "checksums/sha1/" + sha1Hex + "/parent-deleted";
    String childPrefix = "checksums/sha1/" + sha1Hex + "/children/";

    Set<String> s3Objects = new HashSet<>();

    when(minioClient.putObject(any(PutObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              PutObjectArgs args = invocation.getArgument(0);
              s3Objects.add(args.object());
              return null;
            });

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (s3Objects.contains(args.object())) {
                return mock(StatObjectResponse.class);
              }
              ErrorResponse errorResponse = mock(ErrorResponse.class);
              when(errorResponse.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(errorResponse, null, null);
            });

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (!s3Objects.contains(args.object())) {
                ErrorResponse errorResponse = mock(ErrorResponse.class);
                when(errorResponse.code()).thenReturn("NoSuchKey");
                throw new ErrorResponseException(errorResponse, null, null);
              }
              if (args.object().equals(parentKey)) {
                return mockGetObjectResponse("parent-123".getBytes(StandardCharsets.UTF_8));
              }
              if (args.object().endsWith(".info")) {
                UploadInfo info = new UploadInfo();
                info.setId(new UploadId("parent-123"));
                info.setLength(100L);
                info.setOffset(100L);
                info.setChecksum(sha1Hex);
                info.setChecksumAlgorithm(ChecksumAlgorithm.SHA1);
                return mockGetObjectResponse(
                    UploadInfoJsonSerializer.serialize(info).getBytes(StandardCharsets.UTF_8));
              }
              return mockGetObjectResponse(new byte[0]);
            });

    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenAnswer(
            invocation -> {
              ListObjectsArgs args = invocation.getArgument(0);
              List<Result<Item>> items = new ArrayList<>();
              for (String obj : s3Objects) {
                if (obj.startsWith(args.prefix())) {
                  Item item = mock(Item.class);
                  when(item.objectName()).thenReturn(obj);
                  items.add(new Result<>(item));
                }
              }
              return items;
            });

    doAnswer(
            invocation -> {
              RemoveObjectArgs args = invocation.getArgument(0);
              s3Objects.remove(args.object());
              return null;
            })
        .when(minioClient)
        .removeObject(any(RemoveObjectArgs.class));

    doAnswer(
            invocation -> {
              s3Objects.removeIf(key -> key.startsWith("checksums/sha1/" + sha1Hex));
              return Collections.emptyList();
            })
        .when(minioClient)
        .removeObjects(any(RemoveObjectsArgs.class));

    // 1. Parent upload completion
    UploadInfo parent = new UploadInfo();
    parent.setId(new UploadId("parent-123"));
    parent.setLength(100L);
    parent.setOffset(100L);
    parent.setChecksum(sha1Hex);
    parent.setChecksumAlgorithm(ChecksumAlgorithm.SHA1);
    s3Objects.add("uploads/parent-123");

    storageService.update(parent);

    assertTrue("Parent pointer object must exist in S3", s3Objects.contains(parentKey));
    assertFalse(
        "Parent-deleted marker must not exist initially", s3Objects.contains(parentDeletedKey));

    // 2. Child duplicate upload
    UploadId childId = new UploadId("child-456");
    UploadInfo child = new UploadInfo();
    child.setId(childId);
    child.setLength(100L);
    child.setOffset(100L);
    child.setChecksum(sha1Hex);
    child.setChecksumAlgorithm(ChecksumAlgorithm.SHA1);

    storageService.deduplicate(child, ChecksumKey.of(sha1Hex, ChecksumAlgorithm.SHA1));

    String childKey = childPrefix + childId;
    assertTrue(
        "Child marker object must exist in S3 under children/", s3Objects.contains(childKey));
    assertEquals(parent.getId(), child.getDuplicatesUploadId());

    // 3. Parent termination with active child
    storageService.terminateUpload(parent);

    assertTrue(
        "Parent-deleted tombstone marker must exist in S3", s3Objects.contains(parentDeletedKey));

    // 4. Child termination (last child out)
    storageService.terminateUpload(child);

    assertFalse("Parent pointer object must be removed from S3", s3Objects.contains(parentKey));
    assertFalse(
        "Parent-deleted marker must be removed from S3", s3Objects.contains(parentDeletedKey));
    assertFalse("Child marker must be removed from S3", s3Objects.contains(childKey));
  }

  @Test
  public void testConfigurationSettersAndGetters() {
    storageService.setMaxUploadSize(5000L);
    assertEquals(5000L, storageService.getMaxUploadSize());

    storageService.setMaxAppendSize(3000L);
    assertEquals(Long.valueOf(3000L), storageService.getMaxAppendSize());

    storageService.setMinAppendSize(100L);
    assertEquals(Long.valueOf(100L), storageService.getMinAppendSize());

    storageService.setMinSize(50L);
    assertEquals(Long.valueOf(50L), storageService.getMinSize());

    storageService.setUploadExpirationPeriod(86400000L);
    assertEquals(Long.valueOf(86400000L), storageService.getUploadExpirationPeriod());

    storageService.setUploadDeduplicationEnabled(true);
    assertTrue(storageService.isUploadDeduplicationEnabled());

    storageService.setIdFactory(new me.desair.tus.server.upload.UuidUploadIdFactory());

    S3ConcatenationService concat =
        new S3ConcatenationService(
            minioClient,
            "test-bucket",
            "uploads/",
            storageService,
            Paths.get(System.getProperty("java.io.tmpdir")),
            5242880L,
            null);
    storageService.setUploadConcatenationService(concat);
    assertEquals(concat, storageService.getUploadConcatenationService());

    assertNotNull(storageService.getUploadUri());
  }

  @Test
  public void testNullUploadOperations() throws Exception {
    assertNull(storageService.getUploadInfo((UploadId) null));
    assertNull(storageService.getUploadInfo((String) null, null));
    assertNull(storageService.getS3ObjectKey((UploadInfo) null));
    assertNull(storageService.getS3ObjectKey((String) null));

    storageService.update(null);
    storageService.removeLastNumberOfBytes(null, 100);
    storageService.terminateUpload(null);

    assertNull(storageService.getUploadInfoByChecksum(null, null));
    assertNull(storageService.getUploadInfoByChecksum("abc", ChecksumAlgorithm.SHA256));
  }

  @Test(expected = me.desair.tus.server.exception.MinAppendSizeNotMetException.class)
  public void testAppendThrowsMinAppendSizeNotMetException() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(1000L);

    String json = UploadInfoJsonSerializer.serialize(info);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    storageService.setMinAppendSize(500L);
    storageService.append(info, new ByteArrayInputStream(new byte[100]));
  }

  /**
   * §4.1.4: "This limit does not apply to upload creation requests with no content, or to requests
   * completing the upload by including the Upload-Complete: ?1 header field."
   */
  @Test
  public void testAppendCompletingUploadBypassesMinAppendSize() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(100L);

    String json = UploadInfoJsonSerializer.serialize(info);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    storageService.setMinAppendSize(500L);
    UploadInfo result = storageService.append(info, new ByteArrayInputStream(new byte[100]));
    assertEquals(Long.valueOf(100L), result.getOffset());
    assertFalse(result.isUploadInProgress());
  }

  @Test(expected = me.desair.tus.server.exception.MaxUploadLengthExceededException.class)
  public void testAppendThrowsMaxUploadLengthExceededException() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setLength(2000L);

    String json = UploadInfoJsonSerializer.serialize(info);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    storageService.setMaxUploadSize(1000L);
    storageService.append(info, new ByteArrayInputStream(new byte[100]));
  }

  @Test(expected = me.desair.tus.server.exception.UploadNotFoundException.class)
  public void testGetUploadedBytesByUriNotFoundThrowsException() throws Exception {
    ErrorResponse errorResponse = mock(ErrorResponse.class);
    when(errorResponse.code()).thenReturn("NoSuchKey");
    ErrorResponseException ex = new ErrorResponseException(errorResponse, null, null);
    when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(ex);

    storageService.getUploadedBytes("/files/upload/non-existent-id", null);
  }

  @Test(expected = me.desair.tus.server.exception.UploadNotFoundException.class)
  public void testAppendByUploadIdNotFoundThrowsException() throws Exception {
    ErrorResponse errorResponse = mock(ErrorResponse.class);
    when(errorResponse.code()).thenReturn("NoSuchKey");
    ErrorResponseException ex = new ErrorResponseException(errorResponse, null, null);
    when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(ex);

    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("non-existent-id"));

    storageService.append(info, new ByteArrayInputStream(new byte[100]));
  }

  @Test(expected = me.desair.tus.server.exception.UploadNotFoundException.class)
  public void testCopyUploadToNotFoundThrowsUploadNotFoundException() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("24249a5b-01a4-4bf8-b67a-364273bb5a2e"));
    info.setOffset(100L);

    ErrorResponse errorResponse = mock(ErrorResponse.class);
    when(errorResponse.code()).thenReturn("NoSuchKey");
    ErrorResponseException ex = new ErrorResponseException(errorResponse, null, null);
    when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(ex);

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    storageService.copyUploadTo(info, baos);
  }

  @Test
  public void testCleanupExpiredUploads() throws Exception {
    UploadInfo expiredInfo = new UploadInfo();
    UploadId expiredId = new UploadId("expired-123");
    expiredInfo.setId(expiredId);
    expiredInfo.setExpirationTimestamp(System.currentTimeMillis() - 10000L);

    String json = UploadInfoJsonSerializer.serialize(expiredInfo);

    Item item = mock(Item.class);
    when(item.objectName()).thenReturn("metadata/expired-123.info");
    Result<Item> result = new Result<>(item);
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(java.util.Collections.singletonList(result));

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    UploadLockingService mockLocking = mock(UploadLockingService.class);
    when(mockLocking.isLocked(expiredId)).thenReturn(false);

    storageService.cleanupExpiredUploads(mockLocking);
  }

  @Test
  public void testCleanupExpiredUploadsNoArg() throws Exception {
    UploadId expiredId = new UploadId("exp-s3-no-arg");
    UploadInfo expiredInfo = new UploadInfo();
    expiredInfo.setId(expiredId);
    expiredInfo.setOffset(5L);
    expiredInfo.setLength(10L);
    expiredInfo.setExpirationTimestamp(System.currentTimeMillis() - 10000L);

    Item item = mock(Item.class);
    when(item.objectName()).thenReturn("metadata/" + expiredId + ".info");
    Result<Item> resultItem = new Result<>(item);

    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(Collections.singletonList(resultItem));

    String json = UploadInfoJsonSerializer.serialize(expiredInfo);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    UploadLockingService mockLocking = mock(UploadLockingService.class);
    when(mockLocking.isLocked(expiredId)).thenReturn(false);
    storageService.setUploadLockingService(mockLocking);

    storageService.cleanupExpiredUploads();
  }

  @Test(expected = IOException.class)
  public void testCleanupExpiredUploadsThrowsIOExceptionOnMinioFailure() throws Exception {
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenThrow(new RuntimeException("MinIO failure"));

    storageService.cleanupExpiredUploads(null);
  }

  @Test
  public void testFinalizeCompletedUploadWithMultipleParts() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("multi-part-123");
    info.setId(id);
    info.setLength(100L);
    info.setOffset(0L);

    String json = UploadInfoJsonSerializer.serialize(info);

    Item item1 = mock(Item.class);
    when(item1.objectName()).thenReturn("uploads/multi-part-123.part.00001");
    Item item2 = mock(Item.class);
    when(item2.objectName()).thenReturn("uploads/multi-part-123.part.00002");

    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(Arrays.asList(new Result<>(item1), new Result<>(item2)));

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    storageService.append(info, new ByteArrayInputStream(new byte[100]));
  }

  @Test
  public void testFinalizeCompletedUploadZeroLength() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("zero-len-123");
    info.setId(id);
    info.setLength(0L);
    info.setOffset(0L);

    String json = UploadInfoJsonSerializer.serialize(info);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    storageService.append(info, new ByteArrayInputStream(new byte[0]));
  }

  @Test
  public void testTruncateFromCompletedObject() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("trunc-completed-123");
    info.setId(id);
    info.setLength(100L);
    info.setOffset(100L);

    StatObjectResponse mockHead = mock(StatObjectResponse.class);
    when(mockHead.size()).thenReturn(100L);
    when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(mockHead);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(new byte[100]));

    storageService.removeLastNumberOfBytes(info, 30L);
    assertEquals(Long.valueOf(70L), info.getOffset());
  }

  @Test
  public void testTruncateFromIncompletePartByteCountGreaterThanPartSize() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("trunc-inc-123");
    info.setId(id);
    info.setOffset(50L);

    ErrorResponse noSuchKeyErr = mock(ErrorResponse.class);
    when(noSuchKeyErr.code()).thenReturn("NoSuchKey");
    ErrorResponseException noSuchKeyEx = new ErrorResponseException(noSuchKeyErr, null, null);

    StatObjectResponse partHead = mock(StatObjectResponse.class);
    when(partHead.size()).thenReturn(50L);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".part")) {
                return partHead;
              }
              throw noSuchKeyEx;
            });

    storageService.removeLastNumberOfBytes(info, 100L);
    assertEquals(Long.valueOf(0L), info.getOffset());
  }

  @Test
  public void testTruncateFromIncompletePartPartialBytes() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("trunc-part-123");
    info.setId(id);
    info.setOffset(100L);

    ErrorResponse noSuchKeyErr = mock(ErrorResponse.class);
    when(noSuchKeyErr.code()).thenReturn("NoSuchKey");
    ErrorResponseException noSuchKeyEx = new ErrorResponseException(noSuchKeyErr, null, null);

    StatObjectResponse partHead = mock(StatObjectResponse.class);
    when(partHead.size()).thenReturn(100L);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".part")) {
                return partHead;
              }
              throw noSuchKeyEx;
            });

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(new byte[100]));

    storageService.removeLastNumberOfBytes(info, 30L);
    assertEquals(Long.valueOf(70L), info.getOffset());
  }

  @Test
  public void testTerminateUploadWithChecksumAndParts() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("term-123");
    info.setId(id);
    info.setChecksum("hash123");
    info.setChecksumAlgorithm(ChecksumAlgorithm.SHA256);

    Item item1 = mock(Item.class);
    when(item1.objectName()).thenReturn("uploads/term-123.part.00001");
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(java.util.Collections.singletonList(new Result<>(item1)));

    storageService.terminateUpload(info);
  }

  @Test
  public void testFetchS3ByteStreamIncompletePartFallback() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("fallback-123");
    info.setId(id);
    info.setOffset(50L);
    String partKey1 = "metadata/fallback-123.part.00001";
    info.setUploadPartKeys(Collections.singletonList(partKey1));

    ErrorResponse noSuchKeyErr = mock(ErrorResponse.class);
    when(noSuchKeyErr.code()).thenReturn("NoSuchKey");
    ErrorResponseException noSuchKeyEx = new ErrorResponseException(noSuchKeyErr, null, null);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              if (args.object().equals(partKey1)) {
                return mockGetObjectResponse("part-data".getBytes());
              }
              throw noSuchKeyEx;
            });

    InputStream stream = storageService.getUploadedBytes(id);
    assertNotNull(stream);
  }

  @Test
  public void testFetchS3ByteStreamZeroOffsetFallback() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("zero-offset-123");
    info.setId(id);
    info.setOffset(0L);

    ErrorResponse noSuchKeyErr = mock(ErrorResponse.class);
    when(noSuchKeyErr.code()).thenReturn("NoSuchKey");
    ErrorResponseException noSuchKeyEx = new ErrorResponseException(noSuchKeyErr, null, null);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              throw noSuchKeyEx;
            });

    InputStream stream = storageService.getUploadedBytes(id);
    assertNotNull(stream);
    assertEquals(0, stream.available());
  }

  @Test
  public void testPutChecksumIndexAndObjectExistsExceptions() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);

    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("chk-123"));
    info.setLength(100L);
    info.setOffset(100L);
    info.setChecksum("hashabc");
    info.setChecksumAlgorithm(ChecksumAlgorithm.SHA256);

    when(minioClient.putObject(any(PutObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              PutObjectArgs args = invocation.getArgument(0);
              if (args.object().contains("checksums")) {
                throw new RuntimeException("Checksum put failure");
              }
              return null;
            });

    storageService.update(info);
  }

  @Test(expected = IOException.class)
  public void testUpdateThrowsIOExceptionOnMinioFailure() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("upd-err-123"));
    when(minioClient.putObject(any(PutObjectArgs.class)))
        .thenThrow(new RuntimeException("PutObject failure"));
    storageService.update(info);
  }

  @Test
  public void testCreateWhenUpdateThrowsUploadNotFoundException() throws Exception {
    S3StorageService spyService = org.mockito.Mockito.spy(storageService);
    UploadInfo info = new UploadInfo();
    org.mockito.Mockito.doThrow(
            new me.desair.tus.server.exception.UploadNotFoundException("Not found"))
        .when(spyService)
        .update(any(UploadInfo.class));
    UploadInfo created = spyService.create(info, "owner");
    assertNotNull(created);
  }

  @Test(expected = IOException.class)
  public void testGetUploadInfoByChecksumWithNonNoSuchKeyError() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);
    ErrorResponse err = mock(ErrorResponse.class);
    when(err.code()).thenReturn("AccessDenied");
    ErrorResponseException ex = new ErrorResponseException(err, null, null);

    when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(ex);

    storageService.getUploadInfoByChecksum("hash", ChecksumAlgorithm.SHA1);
  }

  @Test(expected = IOException.class)
  public void testGetUploadInfoByChecksumWithGenericException() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenThrow(new RuntimeException("MinIO error"));

    storageService.getUploadInfoByChecksum("hash", ChecksumAlgorithm.SHA1);
  }

  @Test
  public void testPrepareStreamWithExistingIncompletePartGenericException() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("prep-err-123");
    info.setId(id);
    info.setLength(100L);
    info.setOffset(0L);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            inv -> {
              GetObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              throw new RuntimeException("GetObject error");
            });

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenThrow(new RuntimeException("Stat error"));

    ByteArrayInputStream bais = new ByteArrayInputStream(new byte[10]);
    storageService.append(info, bais);
  }

  @Test(expected = IOException.class)
  public void testUploadChunkToS3ThrowsIOException() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("chunk-err-123"));
    info.setLength(100L);
    info.setOffset(0L);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            inv -> {
              GetObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              throw new RuntimeException("GetObject error");
            });

    when(minioClient.putObject(any(PutObjectArgs.class)))
        .thenAnswer(
            inv -> {
              PutObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return null;
              }
              throw new RuntimeException("Chunk put failure");
            });

    storageService.append(info, new ByteArrayInputStream(new byte[10]));
  }

  @Test(expected = IOException.class)
  public void testFinalizeCompletedUploadSinglePartComposeException() throws Exception {
    UploadInfo info = new UploadInfo();
    long fiveMb = 5L * 1024L * 1024L;
    info.setId(new UploadId("single-compose-err"));
    info.setLength(fiveMb);
    info.setOffset(fiveMb);
    info.setUploadPartKeys(
        new ArrayList<>(
            Collections.singletonList("metadata/single-compose-err.part.00001_" + fiveMb)));

    ErrorResponse noSuchKeyErr = mock(ErrorResponse.class);
    when(noSuchKeyErr.code()).thenReturn("NoSuchKey");
    ErrorResponseException noSuchKeyEx = new ErrorResponseException(noSuchKeyErr, null, null);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            inv -> {
              GetObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              throw noSuchKeyEx;
            });

    StatObjectResponse statRes = mock(StatObjectResponse.class);
    when(statRes.size()).thenReturn(fiveMb);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            inv -> {
              StatObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".part")) {
                throw noSuchKeyEx;
              }
              return statRes;
            });

    Item item1 = mock(Item.class);
    when(item1.objectName()).thenReturn("uploads/single-compose-err.part.00001_" + fiveMb);
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(Arrays.asList(new Result<>(item1)));

    doThrow(new RuntimeException("Compose error"))
        .when(minioClient)
        .composeObject(any(io.minio.ComposeObjectArgs.class));

    storageService.append(info, new ByteArrayInputStream(new byte[0]));
  }

  @Test(expected = IOException.class)
  public void testFinalizeCompletedUploadMultipartComposeException() throws Exception {
    UploadInfo info = new UploadInfo();
    long fiveMb = 5L * 1024L * 1024L;
    long totalLength = fiveMb * 2;
    info.setId(new UploadId("multi-compose-err"));
    info.setLength(totalLength);
    info.setOffset(totalLength);
    info.setUploadPartKeys(
        new ArrayList<>(
            Arrays.asList(
                "metadata/multi-compose-err.part.00001_" + fiveMb,
                "metadata/multi-compose-err.part.00002_" + fiveMb)));

    ErrorResponse noSuchKeyErr = mock(ErrorResponse.class);
    when(noSuchKeyErr.code()).thenReturn("NoSuchKey");
    ErrorResponseException noSuchKeyEx = new ErrorResponseException(noSuchKeyErr, null, null);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            inv -> {
              GetObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              throw noSuchKeyEx;
            });

    StatObjectResponse statRes = mock(StatObjectResponse.class);
    when(statRes.size()).thenReturn(fiveMb);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            inv -> {
              StatObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".part")) {
                throw noSuchKeyEx;
              }
              return statRes;
            });

    Item item1 = mock(Item.class);
    when(item1.objectName()).thenReturn("uploads/multi-compose-err.part.00001_" + fiveMb);
    Item item2 = mock(Item.class);
    when(item2.objectName()).thenReturn("uploads/multi-compose-err.part.00002_" + fiveMb);

    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(Arrays.asList(new Result<>(item1), new Result<>(item2)));

    doThrow(new RuntimeException("Multipart compose error"))
        .when(minioClient)
        .composeObject(any(ComposeObjectArgs.class));

    storageService.append(info, new ByteArrayInputStream(new byte[0]));
  }

  @Test(expected = IOException.class)
  public void testFinalizeCompletedUploadZeroBytePutException() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("zero-byte-err"));
    info.setLength(0L);
    info.setOffset(0L);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            inv -> {
              GetObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              throw new RuntimeException("GetObject error");
            });

    when(minioClient.putObject(any(PutObjectArgs.class)))
        .thenAnswer(
            inv -> {
              PutObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return null;
              }
              throw new RuntimeException("Zero byte put error");
            });

    storageService.append(info, new ByteArrayInputStream(new byte[0]));
  }

  @Test(expected = me.desair.tus.server.exception.UploadNotFoundException.class)
  public void testFetchS3ByteStreamGenericExceptionOnObjectKey() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("fetch-err-123");
    info.setId(id);
    info.setOffset(10L);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            inv -> {
              GetObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              throw new RuntimeException("GetObject failure");
            });

    storageService.getUploadedBytes(id);
  }

  @Test(expected = IOException.class)
  public void testTruncateFromCompletedObjectThrowsIOException() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("trunc-err-123"));
    info.setLength(20L);
    info.setOffset(20L);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            inv -> {
              GetObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              throw new RuntimeException("GetObject completed object failure");
            });

    storageService.removeLastNumberOfBytes(info, 5L);
  }

  @Test
  public void testTruncateFromIncompletePartExceptionHandling() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("trunc-part-err"));
    info.setLength(20L);
    info.setOffset(10L);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenThrow(new RuntimeException("Stat object error"));

    storageService.removeLastNumberOfBytes(info, 5L);
  }

  @Test
  public void testCalculateCurrentOffsetIncompletePartHeadException() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("offset-head-err");
    info.setId(id);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            inv -> {
              GetObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              throw new RuntimeException("GetObject error");
            });

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenThrow(new RuntimeException("Head error"));

    UploadInfo fetched = storageService.getUploadInfo(id);
  }

  @Test
  public void testFetchExistingPartKeysExceptionIgnored() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("list-err-123"));
    info.setLength(10L);
    info.setOffset(0L);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            inv -> {
              GetObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
              }
              throw new RuntimeException("GetObject error");
            });

    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenThrow(new RuntimeException("List objects error"));

    storageService.append(info, new ByteArrayInputStream(new byte[10]));
  }

  @Test
  public void testCalcOptimalPartSizeForVeryLargeUpload() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("large-upload-123"));
    info.setLength(50000000000L);
    info.setOffset(0L);

    UploadInfo created = storageService.create(info, "owner");
    assertNotNull(created);
  }

  @Test
  public void testDeleteObjectQuietlyNullAndException() throws Exception {
    org.mockito.Mockito.doThrow(new RuntimeException("Remove object error"))
        .when(minioClient)
        .removeObject(any(io.minio.RemoveObjectArgs.class));

    storageService.terminateUpload(null);

    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("del-err-123"));
    storageService.terminateUpload(info);
  }

  @Test
  public void testSanitizePrefixNullOrEmptyInS3StorageService() throws Exception {
    java.nio.file.Path tmpDir = java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"));

    S3StorageService s1 = new S3StorageService(minioClient, "bucket", "", "", "", "", tmpDir, null);
    assertNotNull(s1);

    S3StorageService s2 =
        new S3StorageService(minioClient, "bucket", null, null, null, null, tmpDir, null);
    assertNotNull(s2);
  }

  @Test
  public void testFinalizeCompletedUploadStreamingReuploadWhenSub5MbIntermediatePart()
      throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("sub5mb-test-123");
    info.setId(id);
    info.setLength(2000L);
    info.setOffset(2000L);
    info.setUploadPartKeys(
        Arrays.asList("uploads/sub5mb-test-123.part.00001", "uploads/sub5mb-test-123.part.00002"));

    String json = UploadInfoJsonSerializer.serialize(info);

    StatObjectResponse stat1 = mock(StatObjectResponse.class);
    when(stat1.size()).thenReturn(1000L);
    StatObjectResponse stat2 = mock(StatObjectResponse.class);
    when(stat2.size()).thenReturn(1000L);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().contains(".part.00001")) {
                return stat1;
              } else if (args.object().contains(".part.00002")) {
                return stat2;
              }
              ErrorResponse err = mock(ErrorResponse.class);
              when(err.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(err, null, null);
            });

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json.getBytes());
              }
              return mockGetObjectResponse(new byte[1000]);
            });

    UploadInfo result = storageService.append(info, new ByteArrayInputStream(new byte[0]));
    assertNotNull(result);
    org.mockito.Mockito.verify(minioClient, org.mockito.Mockito.never())
        .composeObject(any(ComposeObjectArgs.class));
    org.mockito.Mockito.verify(minioClient, org.mockito.Mockito.atLeastOnce())
        .putObject(any(PutObjectArgs.class));
  }

  @Test
  public void testFinalizeCompletedUploadComposeObjectWhenAllIntermediatePartsAreAtLeast5Mb()
      throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("compose-test-123");
    long fiveMb = 5L * 1024L * 1024L;
    info.setId(id);
    info.setLength(fiveMb + 100L);
    info.setOffset(fiveMb + 100L);
    info.setUploadPartKeys(
        Arrays.asList(
            "uploads/compose-test-123.part.00001", "uploads/compose-test-123.part.00002"));

    String json = UploadInfoJsonSerializer.serialize(info);

    StatObjectResponse stat1 = mock(StatObjectResponse.class);
    when(stat1.size()).thenReturn(fiveMb);
    StatObjectResponse stat2 = mock(StatObjectResponse.class);
    when(stat2.size()).thenReturn(100L);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().contains(".part.00001")) {
                return stat1;
              } else if (args.object().contains(".part.00002")) {
                return stat2;
              }
              ErrorResponse err = mock(ErrorResponse.class);
              when(err.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(err, null, null);
            });

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json.getBytes());
              }
              return mockGetObjectResponse(new byte[100]);
            });

    UploadInfo result = storageService.append(info, new ByteArrayInputStream(new byte[0]));
    assertNotNull(result);
    org.mockito.Mockito.verify(minioClient, org.mockito.Mockito.times(1))
        .composeObject(any(ComposeObjectArgs.class));
  }

  @Test
  public void testFinalizeCompletedUploadComposeObjectFailsFallsBackToStreamingAndDisablesCompose()
      throws Exception {
    assertTrue(storageService.isS3ComposeObjectSupported());

    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("compose-fail-test-123");
    long fiveMb = 5L * 1024L * 1024L;
    info.setId(id);
    info.setLength(fiveMb + 100L);
    info.setOffset(fiveMb + 100L);
    info.setUploadPartKeys(
        Arrays.asList(
            "uploads/compose-fail-test-123.part.00001",
            "uploads/compose-fail-test-123.part.00002"));

    String json = UploadInfoJsonSerializer.serialize(info);

    StatObjectResponse stat1 = mock(StatObjectResponse.class);
    when(stat1.size()).thenReturn(fiveMb);
    StatObjectResponse stat2 = mock(StatObjectResponse.class);
    when(stat2.size()).thenReturn(100L);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().contains(".part.00001")) {
                return stat1;
              } else if (args.object().contains(".part.00002")) {
                return stat2;
              }
              ErrorResponse err = mock(ErrorResponse.class);
              when(err.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(err, null, null);
            });

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json.getBytes());
              }
              return mockGetObjectResponse(new byte[100]);
            });

    when(minioClient.composeObject(any(ComposeObjectArgs.class)))
        .thenThrow(new RuntimeException("The specified header is not valid in this context"));

    UploadInfo result = storageService.append(info, new ByteArrayInputStream(new byte[0]));
    assertNotNull(result);

    // Verify composeObject was attempted and failed
    org.mockito.Mockito.verify(minioClient, org.mockito.Mockito.times(1))
        .composeObject(any(ComposeObjectArgs.class));
    // Verify fallback to streaming putObject was executed
    org.mockito.Mockito.verify(minioClient, org.mockito.Mockito.atLeastOnce())
        .putObject(any(PutObjectArgs.class));
    // Verify s3ComposeObjectSupported is now disabled
    assertFalse(storageService.isS3ComposeObjectSupported());

    // Subsequent upload should directly use streaming without calling composeObject
    UploadInfo info2 = new UploadInfo();
    UploadId id2 = new UploadId("compose-skip-test-456");
    info2.setId(id2);
    info2.setLength(fiveMb + 100L);
    info2.setOffset(fiveMb + 100L);
    info2.setUploadPartKeys(
        Arrays.asList(
            "uploads/compose-skip-test-456.part.00001",
            "uploads/compose-skip-test-456.part.00002"));

    String json2 = UploadInfoJsonSerializer.serialize(info2);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json2.getBytes());
              }
              return mockGetObjectResponse(new byte[100]);
            });

    UploadInfo result2 = storageService.append(info2, new ByteArrayInputStream(new byte[0]));
    assertNotNull(result2);

    // composeObject count should still be 1 (never called for the second upload)
    org.mockito.Mockito.verify(minioClient, org.mockito.Mockito.times(1))
        .composeObject(any(ComposeObjectArgs.class));

    // Reset flag for other tests
    storageService.setS3ComposeObjectSupported(true);
  }

  @Test
  public void testPrepareStreamRollsBackSub5MbNumberedPart() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("rollback-test-123");
    info.setId(id);
    info.setLength(10000L);
    info.setOffset(500L);

    String json = UploadInfoJsonSerializer.serialize(info);

    Item item1 = mock(Item.class);
    when(item1.objectName()).thenReturn("uploads/rollback-test-123.part.00001");
    when(item1.size()).thenReturn(500L);

    java.util.Set<String> deletedObjects = new java.util.HashSet<>();
    doAnswer(
            invocation -> {
              RemoveObjectArgs args = invocation.getArgument(0);
              deletedObjects.add(args.object());
              return null;
            })
        .when(minioClient)
        .removeObject(any(RemoveObjectArgs.class));

    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenAnswer(
            invocation -> {
              if (!deletedObjects.contains("uploads/rollback-test-123.part.00001")) {
                return java.util.Collections.singletonList(new Result<>(item1));
              }
              return java.util.Collections.emptyList();
            });

    java.util.concurrent.atomic.AtomicBoolean partSaved =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    when(minioClient.putObject(any(PutObjectArgs.class)))
        .thenAnswer(
            inv -> {
              PutObjectArgs args = inv.getArgument(0);
              if (args.object().endsWith(".part")) {
                partSaved.set(true);
              }
              return null;
            });

    StatObjectResponse stat1 = mock(StatObjectResponse.class);
    when(stat1.size()).thenReturn(500L);

    StatObjectResponse statPart = mock(StatObjectResponse.class);
    when(statPart.size()).thenReturn(1000L);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().contains(".part.00001")) {
                return stat1;
              } else if (args.object().endsWith(".part") && partSaved.get()) {
                return statPart;
              }
              ErrorResponse err = mock(ErrorResponse.class);
              when(err.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(err, null, null);
            });

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json.getBytes());
              }
              return mockGetObjectResponse(new byte[500]);
            });

    UploadInfo result = storageService.append(info, new ByteArrayInputStream(new byte[500]));
    assertNotNull(result);
    assertEquals(1000L, result.getOffset().longValue());
  }

  @Test
  public void testAppendWithInterruptedStreamKeepsChunkInPartObject() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId id = new UploadId("interrupted-test-123");
    info.setId(id);
    info.setLength(10000L);
    info.setOffset(0L);

    String json = UploadInfoJsonSerializer.serialize(info);

    StatObjectResponse partStat = mock(StatObjectResponse.class);
    when(partStat.size()).thenReturn(50L);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".part")) {
                return partStat;
              }
              ErrorResponse err = mock(ErrorResponse.class);
              when(err.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(err, null, null);
            });

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json.getBytes());
              }
              return mockGetObjectResponse(new byte[0]);
            });

    InputStream faultyStream =
        new InputStream() {
          private int count = 0;

          @Override
          public int read() throws IOException {
            if (count++ < 50) {
              return 'x';
            }
            throw new IOException("Simulated network disconnection");
          }
        };

    try {
      storageService.append(info, faultyStream);
    } catch (IOException expected) {
      // Expected exception due to stream disconnection
    }

    assertEquals(50L, info.getOffset().longValue());
  }

  @Test
  public void testCleanupExpiredUploadsPreservesCompletedUpload() throws Exception {
    UploadInfo completedInfo = new UploadInfo();
    UploadId id = new UploadId("completed-123");
    completedInfo.setId(id);
    completedInfo.setLength(100L);
    completedInfo.setOffset(100L);
    completedInfo.setExpirationTimestamp(System.currentTimeMillis() - 10000L);

    String json = UploadInfoJsonSerializer.serialize(completedInfo);

    Item item = mock(Item.class);
    when(item.objectName()).thenReturn("uploads/completed-123.info");
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(java.util.Collections.singletonList(new Result<>(item)));

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    UploadLockingService mockLocking = mock(UploadLockingService.class);
    when(mockLocking.isLocked(id)).thenReturn(false);

    storageService.cleanupExpiredUploads(mockLocking);

    org.mockito.Mockito.verify(minioClient, org.mockito.Mockito.never())
        .removeObject(
            org.mockito.Mockito.argThat(
                (io.minio.RemoveObjectArgs args) -> args.object().equals("uploads/completed-123")));
  }

  @Test
  public void testCleanupExpiredUploadsWithNullInfoCleansLock() throws Exception {
    Item item = mock(Item.class);
    when(item.objectName()).thenReturn("metadata/corrupt-456.info");
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(java.util.Collections.singletonList(new Result<>(item)));

    ErrorResponse errorResponse =
        new ErrorResponse("NoSuchKey", "Not found", null, null, null, null, null);
    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenThrow(new ErrorResponseException(errorResponse, null, null));

    UploadLockingService mockLocking = mock(UploadLockingService.class);
    storageService.cleanupExpiredUploads(mockLocking);

    verify(mockLocking).cleanupLock(new UploadId("corrupt-456"));
  }

  @Test
  public void testCleanupExpiredUploadsCleansLockForExpiredInProgressUpload() throws Exception {
    UploadInfo expiredInfo = new UploadInfo();
    UploadId id = new UploadId("expired-456");
    expiredInfo.setId(id);
    expiredInfo.setLength(100L);
    expiredInfo.setOffset(50L);
    expiredInfo.setExpirationTimestamp(System.currentTimeMillis() - 10000L);

    String json = UploadInfoJsonSerializer.serialize(expiredInfo);

    Item item = mock(Item.class);
    when(item.objectName()).thenReturn("metadata/expired-456.info");
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(java.util.Collections.singletonList(new Result<>(item)));

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(invocation -> mockGetObjectResponse(json.getBytes()));

    UploadLockingService mockLocking = mock(UploadLockingService.class);
    when(mockLocking.isLocked(id)).thenReturn(false);

    storageService.cleanupExpiredUploads(mockLocking);

    verify(mockLocking).cleanupLock(id);
  }

  @Test
  public void testCleanupExpiredUploadsPrunesStaleTempFilesAndChecksumIndices() throws Exception {
    java.nio.file.Path tempDir = java.nio.file.Files.createTempDirectory("s3-cleanup-test");
    try {
      java.nio.file.Path staleChunk =
          java.nio.file.Files.createFile(tempDir.resolve("tus-s3-chunk-12345.tmp"));
      java.nio.file.Path stalePrep =
          java.nio.file.Files.createFile(tempDir.resolve("tus-s3-prep-67890.tmp"));
      long twoDaysAgo = System.currentTimeMillis() - (48L * 3600L * 1000L);
      staleChunk.toFile().setLastModified(twoDaysAgo);
      stalePrep.toFile().setLastModified(twoDaysAgo);

      S3StorageService customService =
          new S3StorageService(
              minioClient,
              "test-bucket",
              "uploads/",
              "metadata/",
              "checksums/",
              "locks/",
              tempDir,
              null);
      customService.setUploadDeduplicationEnabled(true);

      Item checksumItem = mock(Item.class);
      when(checksumItem.isDir()).thenReturn(false);
      when(checksumItem.objectName()).thenReturn("checksums/sha1/abcdef123456");

      when(minioClient.listObjects(any(ListObjectsArgs.class)))
          .thenAnswer(
              invocation -> {
                ListObjectsArgs args = invocation.getArgument(0);
                if (args.prefix().startsWith("checksums/")) {
                  return java.util.Collections.singletonList(new Result<>(checksumItem));
                }
                return java.util.Collections.emptyList();
              });

      when(minioClient.getObject(any(GetObjectArgs.class)))
          .thenAnswer(
              invocation -> {
                GetObjectArgs args = invocation.getArgument(0);
                if (args.object().equals("checksums/sha1/abcdef123456")) {
                  return mockGetObjectResponse("non-existent-parent".getBytes());
                }
                ErrorResponse err = mock(ErrorResponse.class);
                when(err.code()).thenReturn("NoSuchKey");
                throw new ErrorResponseException(err, null, null);
              });

      customService.cleanupExpiredUploads(null);

      assertFalse(java.nio.file.Files.exists(staleChunk));
      assertFalse(java.nio.file.Files.exists(stalePrep));
    } finally {
      org.apache.commons.io.FileUtils.deleteDirectory(tempDir.toFile());
    }
  }

  @Test
  public void testCloudUploadThreadPoolSizeConfiguration() {
    assertEquals(
        "Default thread pool size is 10", 10, storageService.getCloudUploadThreadPoolSize());

    storageService.setCloudUploadThreadPoolSize(25);
    assertEquals(
        "Updated thread pool size is 25", 25, storageService.getCloudUploadThreadPoolSize());

    storageService.setCloudUploadThreadPoolSize(4);
    assertEquals("Reduced thread pool size is 4", 4, storageService.getCloudUploadThreadPoolSize());

    try {
      storageService.setCloudUploadThreadPoolSize(0);
      fail("Should reject 0 pool size");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("greater than 0"));
    }

    try {
      storageService.setCloudUploadThreadPoolSize(-5);
      fail("Should reject negative pool size");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("greater than 0"));
    }
  }

  @Test
  public void testDrainTimeoutConfiguration() {
    assertEquals(
        "Default drain timeout is 55 seconds",
        Duration.ofSeconds(55),
        storageService.getDrainTimeout());

    storageService.setDrainTimeout(Duration.ofSeconds(20));
    assertEquals(
        "Updated drain timeout is 20 seconds",
        Duration.ofSeconds(20),
        storageService.getDrainTimeout());

    // Null is ignored preserving current value
    storageService.setDrainTimeout(null);
    assertEquals(
        "Null drain timeout preserves previous value",
        Duration.ofSeconds(20),
        storageService.getDrainTimeout());
  }

  @Test
  public void testCloseGracefulShutdown() throws Exception {
    // Verify closing storage service cleanly terminates background upload executor without error
    storageService.close();
    // KISS: verifying method executes cleanly without throwing an exception

    // Verify close handles thread interruption gracefully
    Thread.currentThread().interrupt();
    try {
      storageService.close();
    } finally {
      Thread.interrupted(); // Clear interrupted status
    }
  }

  @Test
  public void testCalculateCurrentOffsetDoesNotDoubleCountOrExceedLength() throws Exception {
    UploadId uploadId = new UploadId("calc-offset-test");
    String infoJson =
        "{\"id\":\"calc-offset-test\",\"length\":3425070,\"offset\":null,\"uploadPartKeys\":[\"metadata/calc-offset-test.part.00001\"]}";

    String partKey1 = "metadata/calc-offset-test.part.00001";

    StatObjectResponse part1Stat = mock(StatObjectResponse.class);
    when(part1Stat.size()).thenReturn(3425070L); // 3.42 MB numbered part

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(infoJson.getBytes());
              }
              return mockGetObjectResponse(new byte[0]);
            });

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().equals(partKey1)) {
                return part1Stat;
              } else if (args.object().equals("uploads/calc-offset-test")) {
                ErrorResponse err = mock(ErrorResponse.class);
                when(err.code()).thenReturn("NoSuchKey");
                throw new ErrorResponseException(err, null, null);
              }
              return mock(StatObjectResponse.class);
            });

    UploadInfo fetched = storageService.getUploadInfo(uploadId);
    assertNotNull(fetched);
    assertEquals(Long.valueOf(3425070L), fetched.getOffset());
  }

  @Test
  public void testCalcOptimalPartSizeCalculations() {
    assertEquals(8 * 1024 * 1024L, storageService.calcOptimalPartSize(null));
    assertEquals(8 * 1024 * 1024L, storageService.calcOptimalPartSize(0L));
    assertEquals(8 * 1024 * 1024L, storageService.calcOptimalPartSize(100L));
    assertEquals(8 * 1024 * 1024L, storageService.calcOptimalPartSize(100L * 1024 * 1024));
    assertEquals(
        8 * 1024 * 1024L, storageService.calcOptimalPartSize(10_000L * 8 * 1024 * 1024L - 1));

    long largeLength = 10_000L * 16 * 1024 * 1024L;
    assertEquals((largeLength / 10_000L) + 1, storageService.calcOptimalPartSize(largeLength));

    // For 1 TB, part size auto-scales up so upload fits within 10,000 parts
    long oneTb = 1024L * 1024 * 1024 * 1024L;
    assertEquals((oneTb / 10_000L) + 1, storageService.calcOptimalPartSize(oneTb));

    // For 5 TB (S3 max limit), part size scales up to ~524.3 MB
    long fiveTb = 5L * 1024 * 1024 * 1024 * 1024L;
    assertEquals((fiveTb / 10_000L) + 1, storageService.calcOptimalPartSize(fiveTb));
  }

  @Test
  public void testSetAndGetPreferredPartSize() {
    assertEquals(8 * 1024 * 1024L, storageService.getPreferredPartSize());

    storageService.setPreferredPartSize(16 * 1024 * 1024L);
    assertEquals(16 * 1024 * 1024L, storageService.getPreferredPartSize());

    try {
      storageService.setPreferredPartSize(4 * 1024 * 1024L); // Below 5MB limit
      fail("Should reject part size below 5MB");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("Preferred part size must be between"));
    }

    try {
      storageService.setPreferredPartSize(6L * 1024 * 1024 * 1024L); // Above 5GB limit
      fail("Should reject part size above 5GB");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("Preferred part size must be between"));
    }
  }

  @Test
  public void testValidateRemainingPartBudget() throws Exception {
    UploadInfo info = new UploadInfo();
    storageService.validateRemainingPartBudget(info, 9999);
    // KISS: 9999 parts is within budget, verifies method completes cleanly

    try {
      storageService.validateRemainingPartBudget(info, 10000);
      fail("Should throw MaxAppendSizeExceededException at 10000 parts");
    } catch (MaxAppendSizeExceededException expected) {
      assertTrue(expected.getMessage().contains("maximum allowed S3 limit of 10000 parts"));
    }

    try {
      storageService.validateRemainingPartBudget(info, 10005);
      fail("Should throw MaxAppendSizeExceededException above 10000 parts");
    } catch (MaxAppendSizeExceededException expected) {
      assertTrue(expected.getMessage().contains("maximum allowed S3 limit of 10000 parts"));
    }
  }

  @Test
  public void testRemoveLastNumberOfBytesWithManifestParts() throws Exception {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("trunc-manifest-test"));
    info.setLength(300L);
    info.setOffset(300L);
    info.setUploadPartKeys(
        new ArrayList<>(Arrays.asList("metadata/trunc.part.00001", "metadata/trunc.part.00002")));

    String json = UploadInfoJsonSerializer.serialize(info);

    StatObjectResponse stat1 = mock(StatObjectResponse.class);
    when(stat1.size()).thenReturn(150L);
    StatObjectResponse stat2 = mock(StatObjectResponse.class);
    when(stat2.size()).thenReturn(150L);

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if (args.object().equals("metadata/trunc.part.00002")) {
                return stat2;
              } else if (args.object().equals("metadata/trunc.part.00001")) {
                return stat1;
              } else if (args.object().equals("uploads/trunc-manifest-test")) {
                ErrorResponse err = mock(ErrorResponse.class);
                when(err.code()).thenReturn("NoSuchKey");
                throw new ErrorResponseException(err, null, null);
              }
              return mock(StatObjectResponse.class);
            });

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().endsWith(".info")) {
                return mockGetObjectResponse(json.getBytes());
              }
              return mockGetObjectResponse(new byte[150]);
            });

    // Remove 200 bytes: all 150 bytes of part 2, plus 50 bytes of part 1
    storageService.removeLastNumberOfBytes(info, 200L);

    assertEquals(Long.valueOf(100L), info.getOffset());
    assertEquals(1, info.getUploadPartKeys().size());
    assertEquals("metadata/trunc.part.00001", info.getUploadPartKeys().get(0));

    verify(minioClient)
        .removeObject(
            argThat((RemoveObjectArgs args) -> args.object().equals("metadata/trunc.part.00002")));
    verify(minioClient)
        .putObject(
            argThat((PutObjectArgs args) -> args.object().equals("metadata/trunc.part.00001")));
  }

  @Test
  public void testDeleteS3ObjectsBatchFailureFallback() throws Exception {
    List<String> keys = Arrays.asList("metadata/batch.part.00001", "metadata/batch.part.00002");

    DeleteResult.Error delErr = mock(DeleteResult.Error.class);
    when(delErr.objectName()).thenReturn("metadata/batch.part.00001");
    when(delErr.message()).thenReturn("AccessDenied");

    @SuppressWarnings("unchecked")
    Result<DeleteResult.Error> errResult = mock(Result.class);
    when(errResult.get()).thenReturn(delErr);

    when(minioClient.removeObjects(any(RemoveObjectsArgs.class)))
        .thenReturn(Collections.singletonList(errResult));

    storageService.deleteS3ObjectsQuietly(keys);

    verify(minioClient)
        .removeObject(
            argThat((RemoveObjectArgs args) -> args.object().equals("metadata/batch.part.00001")));
    verify(minioClient)
        .removeObject(
            argThat((RemoveObjectArgs args) -> args.object().equals("metadata/batch.part.00002")));
  }

  @Test
  public void testDeleteS3ObjectsThrowsExceptionFallsBackToIndividualDelete() throws Exception {
    List<String> keys = Collections.singletonList("metadata/batch-ex.part.00001");

    when(minioClient.removeObjects(any(RemoveObjectsArgs.class)))
        .thenThrow(new RuntimeException("MinIO network failure"));

    storageService.deleteS3ObjectsQuietly(keys);

    verify(minioClient)
        .removeObject(
            argThat(
                (RemoveObjectArgs args) -> args.object().equals("metadata/batch-ex.part.00001")));

    // Null or empty handling
    storageService.deleteS3ObjectsQuietly(null);
    storageService.deleteS3ObjectsQuietly(Collections.emptyList());
    storageService.deleteS3ObjectsQuietly(Collections.singletonList(null));
  }

  @Test
  public void testGetUploadedBytesFromManifestPartsWhenCompletedObjectMissing() throws Exception {
    UploadId uploadId = new UploadId("manifest-stream-test");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(12L);
    info.setOffset(12L);
    info.setUploadPartKeys(
        Arrays.asList(
            "metadata/manifest-stream-test.part.00001",
            "metadata/manifest-stream-test.part.00002"));

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/manifest-stream-test.info".equals(a.object()))))
        .thenReturn(
            mockGetObjectResponse(
                UploadInfoJsonSerializer.serialize(info)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)));

    ErrorResponse err = new ErrorResponse("NoSuchKey", "Not found", null, null, null, null, null);
    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "uploads/manifest-stream-test".equals(a.object()))))
        .thenThrow(new ErrorResponseException(err, null, null));

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/manifest-stream-test.part.00001".equals(a.object()))))
        .thenReturn(
            mockGetObjectResponse("Hello ".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/manifest-stream-test.part.00002".equals(a.object()))))
        .thenReturn(
            mockGetObjectResponse("World!".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

    try (InputStream stream = storageService.getUploadedBytes(uploadId)) {
      assertNotNull(stream);
      byte[] readBytes = org.apache.commons.io.IOUtils.toByteArray(stream);
      assertEquals("Hello World!", new String(readBytes, java.nio.charset.StandardCharsets.UTF_8));
    }
  }

  @Test
  public void testAppendWithInterruptibleInputStream() throws Exception {
    UploadId uploadId = new UploadId("interrupt-stream-append");
    UploadInfo initial = new UploadInfo();
    initial.setId(uploadId);
    initial.setLength(10L);
    initial.setOffset(null);

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/interrupt-stream-append.info".equals(a.object()))))
        .thenAnswer(
            inv ->
                mockGetObjectResponse(
                    UploadInfoJsonSerializer.serialize(initial)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));

    UploadInfo created = storageService.create(initial, "owner");
    assertNotNull(created.getOffset());
    assertEquals(0L, created.getOffset().longValue());

    byte[] data = "12345".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    try (me.desair.tus.server.util.InterruptibleInputStream is =
        new me.desair.tus.server.util.InterruptibleInputStream(new ByteArrayInputStream(data))) {
      UploadInfo updated = storageService.append(created, is);
      assertEquals(5L, updated.getOffset().longValue());
    }
  }

  @Test
  public void testRemoveLastNumberOfBytesManifestPartPutObjectException() throws Exception {
    UploadId uploadId = new UploadId("trunc-put-err");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(100L);
    info.setOffset(10L);
    info.setUploadPartKeys(
        new ArrayList<>(Collections.singletonList("metadata/trunc-put-err.part.00001")));

    ErrorResponse noSuchKeyErr =
        new ErrorResponse("NoSuchKey", "Not found", null, null, null, null, null);
    when(minioClient.statObject(
            argThat(
                (StatObjectArgs args) ->
                    args != null && "uploads/trunc-put-err".equals(args.object()))))
        .thenThrow(new ErrorResponseException(noSuchKeyErr, null, null));

    StatObjectResponse stat = mock(StatObjectResponse.class);
    when(stat.size()).thenReturn(10L);
    when(minioClient.statObject(
            argThat(
                (StatObjectArgs args) ->
                    args != null && "metadata/trunc-put-err.part.00001".equals(args.object()))))
        .thenReturn(stat);

    byte[] partData = new byte[10];
    when(minioClient.getObject(
            argThat(
                (GetObjectArgs args) ->
                    args != null && "metadata/trunc-put-err.part.00001".equals(args.object()))))
        .thenReturn(mockGetObjectResponse(partData));

    doThrow(new RuntimeException("Simulated PutObject failure"))
        .when(minioClient)
        .putObject(
            argThat(
                (PutObjectArgs args) ->
                    args != null && "metadata/trunc-put-err.part.00001".equals(args.object())));

    IOException thrown =
        assertThrows(IOException.class, () -> storageService.removeLastNumberOfBytes(info, 3L));
    assertTrue(thrown.getMessage().contains("metadata/trunc-put-err.part.00001"));
    assertEquals(10L, info.getOffset().longValue());
  }

  @Test
  public void testCloseInterruptedGracefully() throws Exception {
    Thread.currentThread().interrupt();
    try {
      storageService.close();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void testRemoveLastNumberOfBytesTruncatesCompletedObject() throws Exception {
    UploadId uploadId = new UploadId("trunc-completed-1");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(100L);
    info.setOffset(100L);

    String completedKey = "uploads/trunc-completed-1";
    StatObjectResponse headStat = mock(StatObjectResponse.class);
    when(headStat.size()).thenReturn(100L);

    when(minioClient.statObject(
            argThat((StatObjectArgs a) -> a != null && completedKey.equals(a.object()))))
        .thenReturn(headStat);

    byte[] fullBytes = new byte[100];
    for (int i = 0; i < 100; i++) {
      fullBytes[i] = (byte) i;
    }
    when(minioClient.getObject(
            argThat((GetObjectArgs a) -> a != null && completedKey.equals(a.object()))))
        .thenReturn(mockGetObjectResponse(fullBytes));

    storageService.removeLastNumberOfBytes(info, 20L);

    // 80 bytes should be rewritten as part 1, and completedKey should be deleted
    verify(minioClient)
        .putObject(
            argThat(
                (PutObjectArgs a) ->
                    a != null && a.object().startsWith("metadata/trunc-completed-1.part.00001-")));
    verify(minioClient)
        .removeObject(
            argThat((RemoveObjectArgs a) -> a != null && completedKey.equals(a.object())));
    assertEquals(1, info.getUploadPartKeys().size());
    assertTrue(
        info.getUploadPartKeys().get(0).startsWith("metadata/trunc-completed-1.part.00001-"));
  }

  @Test
  public void testRemoveLastNumberOfBytesTruncatesCompletedObjectToZero() throws Exception {
    UploadId uploadId = new UploadId("trunc-completed-zero");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(100L);
    info.setOffset(100L);

    String completedKey = "uploads/trunc-completed-zero";
    StatObjectResponse headStat = mock(StatObjectResponse.class);
    when(headStat.size()).thenReturn(100L);

    when(minioClient.statObject(
            argThat((StatObjectArgs a) -> a != null && completedKey.equals(a.object()))))
        .thenReturn(headStat);

    storageService.removeLastNumberOfBytes(info, 100L);

    verify(minioClient)
        .removeObject(
            argThat((RemoveObjectArgs a) -> a != null && completedKey.equals(a.object())));
    assertTrue(info.getUploadPartKeys().isEmpty());
  }

  @Test(expected = IOException.class)
  public void testRemoveLastNumberOfBytesTruncatesCompletedObjectThrowsIOExceptionOnReadFailure()
      throws Exception {
    UploadId uploadId = new UploadId("trunc-completed-err");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(100L);
    info.setOffset(100L);

    String completedKey = "uploads/trunc-completed-err";
    StatObjectResponse headStat = mock(StatObjectResponse.class);
    when(headStat.size()).thenReturn(100L);

    when(minioClient.statObject(
            argThat((StatObjectArgs a) -> a != null && completedKey.equals(a.object()))))
        .thenReturn(headStat);

    when(minioClient.getObject(
            argThat((GetObjectArgs a) -> a != null && completedKey.equals(a.object()))))
        .thenThrow(new RuntimeException("Simulated read failure"));

    storageService.removeLastNumberOfBytes(info, 20L);
  }

  @Test
  public void testRemoveLastNumberOfBytesTruncatesSinglePartRewrite() throws Exception {
    UploadId uploadId = new UploadId("trunc-single-part");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(100L);
    info.setOffset(100L);
    String part1Key = "uploads/trunc-single-part.part.00001";
    info.setUploadPartKeys(new ArrayList<>(Collections.singletonList(part1Key)));

    // completedKey does not exist
    ErrorResponse notFound =
        new ErrorResponse("NoSuchKey", "Not found", null, null, null, null, null);
    when(minioClient.statObject(
            argThat(
                (StatObjectArgs a) -> a != null && "uploads/trunc-single-part".equals(a.object()))))
        .thenThrow(new ErrorResponseException(notFound, null, null));

    StatObjectResponse partStat = mock(StatObjectResponse.class);
    when(partStat.size()).thenReturn(100L);
    when(minioClient.statObject(
            argThat((StatObjectArgs a) -> a != null && part1Key.equals(a.object()))))
        .thenReturn(partStat);

    byte[] partData = new byte[100];
    when(minioClient.getObject(
            argThat((GetObjectArgs a) -> a != null && part1Key.equals(a.object()))))
        .thenReturn(mockGetObjectResponse(partData));

    storageService.removeLastNumberOfBytes(info, 30L);

    // Part should be rewritten with 70 bytes
    verify(minioClient)
        .putObject(argThat((PutObjectArgs a) -> a != null && part1Key.equals(a.object())));
    assertEquals(1, info.getUploadPartKeys().size());
  }

  @Test
  public void testRemoveLastNumberOfBytesDeletesEntirePartWhenSubsumed() throws Exception {
    UploadId uploadId = new UploadId("trunc-subsumed");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(100L);
    info.setOffset(100L);
    String part1Key = "uploads/trunc-subsumed.part.00001";
    String part2Key = "uploads/trunc-subsumed.part.00002";
    info.setUploadPartKeys(new ArrayList<>(Arrays.asList(part1Key, part2Key)));

    ErrorResponse notFound =
        new ErrorResponse("NoSuchKey", "Not found", null, null, null, null, null);
    when(minioClient.statObject(
            argThat(
                (StatObjectArgs a) -> a != null && "uploads/trunc-subsumed".equals(a.object()))))
        .thenThrow(new ErrorResponseException(notFound, null, null));

    StatObjectResponse statPart1 = mock(StatObjectResponse.class);
    when(statPart1.size()).thenReturn(50L);
    StatObjectResponse statPart2 = mock(StatObjectResponse.class);
    when(statPart2.size()).thenReturn(50L);

    when(minioClient.statObject(
            argThat((StatObjectArgs a) -> a != null && part1Key.equals(a.object()))))
        .thenReturn(statPart1);
    when(minioClient.statObject(
            argThat((StatObjectArgs a) -> a != null && part2Key.equals(a.object()))))
        .thenReturn(statPart2);

    when(minioClient.getObject(
            argThat((GetObjectArgs a) -> a != null && part1Key.equals(a.object()))))
        .thenReturn(mockGetObjectResponse(new byte[50]));

    // Removing 70 bytes should completely remove part2 (50 bytes) and truncate part1 by 20 bytes
    storageService.removeLastNumberOfBytes(info, 70L);

    verify(minioClient)
        .removeObject(argThat((RemoveObjectArgs a) -> a != null && part2Key.equals(a.object())));
    verify(minioClient)
        .putObject(argThat((PutObjectArgs a) -> a != null && part1Key.equals(a.object())));
    assertEquals(1, info.getUploadPartKeys().size());
    assertEquals(part1Key, info.getUploadPartKeys().get(0));
  }

  @Test
  public void testFetchS3ByteStreamFallbackToManifestParts() throws Exception {
    UploadId uploadId = new UploadId("stream-fallback-id");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(100L);
    info.setOffset(50L);
    String part1Key = "uploads/stream-fallback-id.part.00001";
    info.setUploadPartKeys(new ArrayList<>(Collections.singletonList(part1Key)));

    String completedKey = "uploads/stream-fallback-id";
    ErrorResponse notFound =
        new ErrorResponse("NoSuchKey", "Not found", null, null, null, null, null);
    when(minioClient.getObject(
            argThat((GetObjectArgs a) -> a != null && completedKey.equals(a.object()))))
        .thenThrow(new ErrorResponseException(notFound, null, null));

    when(minioClient.getObject(
            argThat((GetObjectArgs a) -> a != null && part1Key.equals(a.object()))))
        .thenReturn(mockGetObjectResponse("streamed-bytes".getBytes()));

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/stream-fallback-id.info".equals(a.object()))))
        .thenReturn(mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes()));

    InputStream stream = storageService.getUploadedBytes(uploadId);
    assertNotNull(stream);
    byte[] content = stream.readAllBytes();
    assertEquals("streamed-bytes", new String(content));
  }

  @Test
  public void testPruneOrphanPartsDeletesUnmanifestedS3Part() throws Exception {
    UploadId uploadId = new UploadId("orphan-test-id");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(1000L);
    info.setOffset(0L);

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/orphan-test-id.info".equals(a.object()))))
        .thenReturn(mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes()));

    Item manifestedItem = mock(Item.class);
    when(manifestedItem.objectName()).thenReturn("metadata/orphan-test-id.part.00001");
    Item orphanItem = mock(Item.class);
    when(orphanItem.objectName()).thenReturn("metadata/orphan-test-id.part.99999");

    Result<Item> res1 = new Result<>(manifestedItem);
    Result<Item> res2 = new Result<>(orphanItem);

    when(minioClient.listObjects(
            argThat(
                (ListObjectsArgs a) ->
                    a != null && "metadata/orphan-test-id.part.".equals(a.prefix()))))
        .thenReturn(Arrays.asList(res1, res2));

    storageService.pruneOrphanParts(
        info.getId(),
        Collections.singletonList("metadata/orphan-test-id.part.00001"),
        Collections.emptyList());

    verify(minioClient)
        .removeObject(
            argThat(
                (RemoveObjectArgs a) ->
                    a != null && "metadata/orphan-test-id.part.99999".equals(a.object())));
  }

  @Test
  public void testConstructorUnableToEnsureTempDirLogsDebug() throws Exception {
    java.nio.file.Path tempFile = java.nio.file.Files.createTempFile("tus-existing-file", ".tmp");
    try {
      S3StorageService service =
          new S3StorageService(
              minioClient,
              "test-bucket",
              "uploads/",
              "metadata/",
              "checksums/",
              "locks/",
              tempFile,
              null);
      assertNotNull(service);
    } finally {
      java.nio.file.Files.deleteIfExists(tempFile);
    }
  }

  @Test
  public void testAppendSetsLengthWhenInfoLengthIsNull() throws Exception {
    UploadId uploadId = new UploadId("deferred-len-id");
    UploadInfo infoInS3 = new UploadInfo();
    infoInS3.setId(uploadId);
    infoInS3.setLength(null);
    infoInS3.setOffset(0L);

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/deferred-len-id.info".equals(a.object()))))
        .thenReturn(mockGetObjectResponse(UploadInfoJsonSerializer.serialize(infoInS3).getBytes()));

    UploadInfo appendUpload = new UploadInfo();
    appendUpload.setId(uploadId);
    appendUpload.setLength(500L);

    UploadInfo result = storageService.append(appendUpload, new ByteArrayInputStream(new byte[0]));
    assertNotNull(result);
    assertEquals(Long.valueOf(500L), result.getLength());
  }

  @Test
  public void testAppendReusesPassedUploadInfoDirectlyWithoutRemoteGet() throws Exception {
    UploadId uploadId = new UploadId("reusable-upload-id");
    UploadInfo appendUpload = new UploadInfo();
    appendUpload.setId(uploadId);
    appendUpload.setStorageUploadId("storage-upload-123");
    appendUpload.setLength(1000L);
    appendUpload.setOffset(0L);

    UploadInfo result = storageService.append(appendUpload, new ByteArrayInputStream(new byte[0]));
    assertNotNull(result);
    assertEquals(uploadId, result.getId());
    assertEquals(Long.valueOf(1000L), result.getLength());

    // Verify remote GET metadata/<id>.info was never invoked because caller provided populated
    // UploadInfo
    verify(minioClient, never())
        .getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && a.object().equals("metadata/reusable-upload-id.info")));
  }

  @Test
  public void testUploadExecutorRejectedExecutionHandler() throws Exception {
    ThreadPoolExecutor executor = storageService.getUploadExecutor();
    RejectedExecutionHandler handler = executor.getRejectedExecutionHandler();
    assertNotNull(handler);

    // 1. Rejected when executor is shut down
    ThreadPoolExecutor mockExecutor = mock(ThreadPoolExecutor.class);
    when(mockExecutor.isShutdown()).thenReturn(true);
    try {
      handler.rejectedExecution(() -> {}, mockExecutor);
      fail("Expected RejectedExecutionException when shut down");
    } catch (RejectedExecutionException e) {
      assertTrue(e.getMessage().contains("shut down"));
    }

    // 2. Enqueued when executor is active
    BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
    when(mockExecutor.isShutdown()).thenReturn(false);
    when(mockExecutor.getQueue()).thenReturn(queue);
    Runnable task = () -> {};
    handler.rejectedExecution(task, mockExecutor);
    assertEquals(1, queue.size());

    // 3. Interrupted while enqueuing
    @SuppressWarnings("unchecked")
    BlockingQueue<Runnable> fullQueue = mock(BlockingQueue.class);
    doThrow(new InterruptedException("interrupted")).when(fullQueue).put(any(Runnable.class));
    when(mockExecutor.getQueue()).thenReturn(fullQueue);
    try {
      handler.rejectedExecution(task, mockExecutor);
      fail("Expected RejectedExecutionException on interrupt");
    } catch (RejectedExecutionException e) {
      assertTrue(e.getMessage().contains("Interrupted"));
      assertTrue(Thread.interrupted()); // clears interrupted flag
    }
  }

  @Test
  public void testAppendUpdatesExpirationPeriodWhenConfigured() throws Exception {
    storageService.setUploadExpirationPeriod(7200L);
    UploadId uploadId = new UploadId("expire-test-id");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setStorageUploadId("storage-up-1");
    info.setOffset(0L);
    info.setLength(100L);

    UploadInfo result = storageService.append(info, new ByteArrayInputStream(new byte[0]));
    assertNotNull(result);
    assertNotNull(result.getExpirationTimestamp());
  }

  @Test
  public void testGetUploadInfoByChecksumNoSuchKeyReturnsNull() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);
    ErrorResponse notFound =
        new ErrorResponse("NoSuchKey", "Not found", null, null, null, null, null);
    when(minioClient.getObject(
            argThat((GetObjectArgs a) -> a != null && a.object().startsWith("checksums/"))))
        .thenThrow(new ErrorResponseException(notFound, null, null));

    UploadInfo info = storageService.getUploadInfoByChecksum("hash-123", ChecksumAlgorithm.SHA1);
    assertNull(info);
  }

  @Test
  public void testPruneOrphanedChecksumIndicesListObjectsExceptionHandled() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);
    when(minioClient.listObjects(
            argThat((ListObjectsArgs a) -> a != null && a.prefix().startsWith("checksums/"))))
        .thenThrow(new RuntimeException("Simulated S3 listing error"));

    storageService.cleanupExpiredUploads(null);
    // KISS: verifying method executes cleanly without throwing an exception
    assertTrue(true);
  }

  @Test
  public void testPruneOrphanedChecksumIndicesMissingData() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);
    String hex = "0123456789abcdef0123456789abcdef01234567";

    Item item = mock(Item.class);
    when(item.objectName()).thenReturn("checksums/sha1/" + hex + "/parent");
    Result<Item> result = new Result<>(item);

    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenAnswer(
            invocation -> {
              ListObjectsArgs args = invocation.getArgument(0);
              String prefix = args.prefix();
              if (prefix.endsWith("/children/")) {
                return Collections.emptyList();
              }
              if ("checksums/".equals(prefix) || prefix.startsWith("checksums/sha1/" + hex)) {
                return Collections.singletonList(result);
              }
              return Collections.emptyList();
            });

    when(minioClient.removeObjects(any(RemoveObjectsArgs.class)))
        .thenReturn(Collections.emptyList());

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (("checksums/sha1/" + hex + "/parent").equals(args.object())) {
                return mockGetObjectResponse("parent-123\n".getBytes(StandardCharsets.UTF_8));
              }
              ErrorResponse notFound = mock(ErrorResponse.class);
              when(notFound.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(notFound, null, null);
            });

    ErrorResponse notFound = mock(ErrorResponse.class);
    when(notFound.code()).thenReturn("NoSuchKey");
    ErrorResponseException notFoundEx = new ErrorResponseException(notFound, null, null);

    when(minioClient.statObject(any(StatObjectArgs.class))).thenThrow(notFoundEx);

    storageService.cleanupExpiredUploads(null);

    verify(minioClient, atLeastOnce()).removeObjects(any(RemoveObjectsArgs.class));
    verify(minioClient)
        .removeObject(
            argThat((RemoveObjectArgs a) -> a != null && a.object().equals("uploads/parent-123")));
  }

  @Test
  public void testPruneOrphanedChecksumIndicesAbandonedTombstone() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);
    String hex = "fedcba9876543210fedcba9876543210fedcba98";

    Item item = mock(Item.class);
    when(item.objectName()).thenReturn("checksums/sha1/" + hex + "/parent");
    Result<Item> result = new Result<>(item);

    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenAnswer(
            invocation -> {
              ListObjectsArgs args = invocation.getArgument(0);
              String prefix = args.prefix();
              if (prefix.endsWith("/children/")) {
                return Collections.emptyList();
              }
              if ("checksums/".equals(prefix) || prefix.startsWith("checksums/sha1/" + hex)) {
                return Collections.singletonList(result);
              }
              return Collections.emptyList();
            });

    when(minioClient.removeObjects(any(RemoveObjectsArgs.class)))
        .thenReturn(Collections.emptyList());

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (("checksums/sha1/" + hex + "/parent").equals(args.object())) {
                return mockGetObjectResponse("tombstone-parent\n".getBytes(StandardCharsets.UTF_8));
              }
              ErrorResponse notFound = mock(ErrorResponse.class);
              when(notFound.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(notFound, null, null);
            });

    when(minioClient.statObject(any(StatObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              StatObjectArgs args = invocation.getArgument(0);
              if ("uploads/tombstone-parent".equals(args.object())
                  || ("checksums/sha1/" + hex + "/parent-deleted").equals(args.object())) {
                return mock(StatObjectResponse.class);
              }
              ErrorResponse notFound = mock(ErrorResponse.class);
              when(notFound.code()).thenReturn("NoSuchKey");
              throw new ErrorResponseException(notFound, null, null);
            });

    storageService.cleanupExpiredUploads(null);

    verify(minioClient, atLeastOnce()).removeObjects(any(RemoveObjectsArgs.class));
    verify(minioClient)
        .removeObject(
            argThat(
                (RemoveObjectArgs a) ->
                    a != null && a.object().equals("uploads/tombstone-parent")));
  }

  @Test
  public void testPruneOrphanedChecksumIndicesMalformedPathIgnored() throws Exception {
    storageService.setUploadDeduplicationEnabled(true);

    Item item = mock(Item.class);
    when(item.objectName()).thenReturn("checksums/invalid/parent");
    Result<Item> result = new Result<>(item);

    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(Collections.singletonList(result));

    storageService.cleanupExpiredUploads(null);
    // KISS: malformed path is skipped without error
    assertTrue(true);
  }

  @Test
  public void testGetOwnS3ObjectKeyShouldReturnChildKey() {
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("child-s3-123"));
    assertEquals("uploads/child-s3-123", storageService.getOwnS3ObjectKey(info));

    // For deduplicated child uploads, getOwnS3ObjectKey MUST return the child's own object key
    // (not parent's) to protect parent data from write and truncation operations
    info.setDuplicatesUploadId(new UploadId("parent-s3-999"));
    assertEquals("uploads/child-s3-123", storageService.getOwnS3ObjectKey(info));
    assertNull(storageService.getOwnS3ObjectKey(null));
  }

  @Test
  public void testCleanupExpiredUploadsSkipsRecentlyModifiedObjects() throws Exception {
    storageService.setUploadExpirationPeriod(3600000L); // 1 hour

    Item freshItem = mock(Item.class);
    when(freshItem.objectName()).thenReturn("uploads/fresh-upload.info");
    // Modified 5 minutes ago (newer than 1 hour expiration threshold)
    when(freshItem.lastModified()).thenReturn(java.time.ZonedDateTime.now().minusMinutes(5));

    Result<Item> result = new Result<>(freshItem);
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(Collections.singletonList(result));

    storageService.cleanupExpiredUploads(null);

    // Should skip fetching the .info object because it was recently modified
    verify(minioClient, never())
        .getObject(
            argThat(
                (GetObjectArgs a) -> a != null && a.object().equals("uploads/fresh-upload.info")));
  }

  @Test
  public void testIsJsonSerializationEnabled() {
    assertTrue(storageService.isJsonSerializationEnabled());
  }

  @Test
  public void testSetAndGetS3ServerSideComposeHelper() {
    // When helper is null
    storageService.setS3ServerSideComposeHelper(null);
    assertNull(storageService.getS3ServerSideComposeHelper());
    assertFalse(storageService.isS3ComposeObjectSupported());
    storageService.setS3ComposeObjectSupported(true); // null-safe

    // When helper is present
    S3ServerSideComposeHelper mockHelper = mock(S3ServerSideComposeHelper.class);
    when(mockHelper.isComposeSupported()).thenReturn(true);
    storageService.setS3ServerSideComposeHelper(mockHelper);
    assertEquals(mockHelper, storageService.getS3ServerSideComposeHelper());
    assertTrue(storageService.isS3ComposeObjectSupported());
    storageService.setS3ComposeObjectSupported(false);
    verify(mockHelper).setComposeSupported(false);
  }

  @Test
  public void testCloseInterruptedHandledGracefully() throws Exception {
    Thread.currentThread().interrupt();
    try {
      storageService.close();
    } finally {
      Thread.interrupted(); // Clear interrupted status
    }
    // KISS: verifying method executes cleanly without throwing an exception
    assertTrue(true);
  }

  @Test
  public void testPrepareStreamWithExistingIncompletePartInspectionExceptionHandled()
      throws Exception {
    UploadId uploadId = new UploadId("part-inspect-err-id");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(1000L);
    info.setOffset(50L);
    String partKey = "metadata/part-inspect-err-id.part.00001_50";
    info.setUploadPartKeys(new ArrayList<>(Collections.singletonList(partKey)));

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/part-inspect-err-id.info".equals(a.object()))))
        .thenReturn(mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes()));

    // GetObject on sub-5MB part throws Exception to test lines 911-913 catch block
    when(minioClient.getObject(
            argThat((GetObjectArgs a) -> a != null && partKey.equals(a.object()))))
        .thenThrow(new RuntimeException("Part download failed"));

    UploadInfo result = storageService.append(info, new ByteArrayInputStream(new byte[0]));
    assertNotNull(result);
  }

  @Test
  public void testCalculateAndSetOffsetNullAndStatObjectException() throws Exception {
    // Null info / null ID does nothing
    storageService.calculateAndSetOffset(null);
    UploadInfo nullIdInfo = new UploadInfo();
    storageService.calculateAndSetOffset(nullIdInfo);

    // Object exists but statObject throws Exception
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("stat-fail-id"));
    when(minioClient.statObject(
            argThat((StatObjectArgs a) -> a != null && "uploads/stat-fail-id".equals(a.object()))))
        .thenThrow(new RuntimeException("StatObject failed"));

    storageService.calculateAndSetOffset(info);
    assertEquals(Long.valueOf(0L), info.getOffset());
  }

  @Test
  public void testDeleteObjectsBatchEmptyListAndErrorReported() throws Exception {
    // Empty list returns immediately
    storageService.deleteS3ObjectsQuietly(Collections.emptyList());

    // Batch delete reports error, falling back to individual delete
    @SuppressWarnings("unchecked")
    Result<io.minio.messages.DeleteResult.Error> mockRes = mock(Result.class);
    io.minio.messages.DeleteResult.Error mockError =
        mock(io.minio.messages.DeleteResult.Error.class);
    when(mockError.objectName()).thenReturn("key-1");
    when(mockError.message()).thenReturn("Access Denied");
    when(mockRes.get()).thenReturn(mockError);

    when(minioClient.removeObjects(any(RemoveObjectsArgs.class)))
        .thenReturn(Collections.singletonList(mockRes));

    storageService.deleteS3ObjectsQuietly(Arrays.asList("key-1", "key-2"));
    verify(minioClient)
        .removeObject(argThat((RemoveObjectArgs a) -> a != null && "key-1".equals(a.object())));
    verify(minioClient)
        .removeObject(argThat((RemoveObjectArgs a) -> a != null && "key-2".equals(a.object())));
  }

  @Test
  public void testPreparedStreamInterruptDelegation() {
    me.desair.tus.server.util.InterruptibleInputStream origStream =
        new me.desair.tus.server.util.InterruptibleInputStream(
            new ByteArrayInputStream(new byte[10]));
    S3StorageService.PreparedStream prepStream =
        new S3StorageService.PreparedStream(
            new ByteArrayInputStream(new byte[10]),
            origStream,
            0L,
            0L,
            Collections.emptyList(),
            Collections.emptyList());

    assertFalse(prepStream.isInterrupted());
    prepStream.interrupt();
    assertTrue(prepStream.isInterrupted());
    assertTrue(origStream.isInterrupted());
  }

  @Test(expected = java.util.NoSuchElementException.class)
  public void testS3PartInputStreamEnumerationThrowsNoSuchElementException() {
    S3StorageService.S3PartInputStreamEnumeration enumeration =
        new S3StorageService.S3PartInputStreamEnumeration(
            minioClient, "test-bucket", Collections.emptyList());
    assertFalse(enumeration.hasMoreElements());
    enumeration.nextElement();
  }

  @Test(expected = UploadNotFoundException.class)
  public void testGetUploadedBytesStreamFailureThrowsUploadNotFoundException() throws Exception {
    UploadId uploadId = new UploadId("err-bytes-id");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setOffset(100L);
    info.setUploadPartKeys(Collections.singletonList("metadata/err-bytes-id.part.00001"));

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) -> a != null && "metadata/err-bytes-id.info".equals(a.object()))))
        .thenReturn(mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes()));

    ErrorResponse notFound =
        new ErrorResponse("NoSuchKey", "Not found", null, null, null, null, null);
    when(minioClient.getObject(
            argThat((GetObjectArgs a) -> a != null && "uploads/err-bytes-id".equals(a.object()))))
        .thenThrow(new ErrorResponseException(notFound, null, null));

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/err-bytes-id.part.00001".equals(a.object()))))
        .thenThrow(new RuntimeException("S3 read part error"));

    InputStream is = storageService.getUploadedBytes(uploadId);
    if (is != null) {
      is.read();
    }
  }

  @Test(expected = MaxAppendSizeExceededException.class)
  public void testAppendWhenInitialPartsBudgetExceededThrows() throws Exception {
    UploadId uploadId = new UploadId("max-parts-init-id");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(1000000L);
    info.setOffset(50000L);
    List<String> tenThousandKeys = new ArrayList<>(Collections.nCopies(10000, "metadata/part.key"));
    info.setUploadPartKeys(tenThousandKeys);

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/max-parts-init-id.info".equals(a.object()))))
        .thenReturn(mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes()));

    storageService.append(info, new ByteArrayInputStream(new byte[50]));
  }

  @Test
  public void testAppendWithMaxPartsReachedFlushesChunkAndThrows() throws Exception {
    storageService.setPreferredPartSize(5 * 1024 * 1024L);
    UploadId uploadId = new UploadId("max-parts-id");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(20_000_000L);
    info.setOffset(0L);
    List<String> existingKeys =
        new ArrayList<>(Collections.nCopies(9999, "uploads/max-parts-id.part.0000001"));
    info.setUploadPartKeys(existingKeys);

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) -> a != null && "metadata/max-parts-id.info".equals(a.object()))))
        .thenReturn(mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes()));

    StatObjectResponse stat5Mb = mock(StatObjectResponse.class);
    when(stat5Mb.size()).thenReturn(5L * 1024 * 1024);
    when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(stat5Mb);

    // Provide 5MB (which fills part 10,000) followed by 100 bytes (which hits the 10,000 max parts
    // limit)
    InputStream stream =
        new InputStream() {
          private long remaining = 5L * 1024 * 1024 + 100;

          @Override
          public int read() {
            return remaining-- > 0 ? 0 : -1;
          }

          @Override
          public int read(byte[] b, int off, int len) {
            if (remaining <= 0) {
              return -1;
            }
            int toRead = (int) Math.min(len, remaining);
            Arrays.fill(b, off, off + toRead, (byte) 0);
            remaining -= toRead;
            return toRead;
          }
        };

    try {
      storageService.append(info, stream);
      fail("Expected MaxAppendSizeExceededException when exceeding 10,000 parts limit");
    } catch (MaxAppendSizeExceededException e) {
      assertTrue(e.getMessage().contains("10000 parts"));
      // Verify that the trailing chunk was flushed and the offset was updated before throwing
      assertEquals(10001, info.getUploadPartKeys().size());
      assertEquals(10000L * 5 * 1024 * 1024L + 100L, info.getOffset().longValue());
    }
  }

  @Test
  public void testAppendDrainExceptionRecordedAndThrowsIOException() throws Exception {
    UploadId uploadId = new UploadId("drain-err-id");
    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setLength(1000L);
    info.setOffset(0L);

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) -> a != null && "metadata/drain-err-id.info".equals(a.object()))))
        .thenReturn(mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes()));

    doThrow(new RuntimeException(new IOException("S3 chunk put failed")))
        .when(minioClient)
        .putObject(argThat((PutObjectArgs a) -> a != null && a.object().contains(".part.")));

    try {
      storageService.append(info, new ByteArrayInputStream(new byte[100]));
      fail("Expected IOException from drain failure");
    } catch (IOException e) {
      assertTrue(e.getMessage().contains("S3 chunk put failed") || e.getCause() != null);
    }
  }

  @Test
  public void testSetUploadLockingServiceReplacesExistingAndClosesWithException() throws Exception {
    UploadLockingService mockLock1 = mock(UploadLockingService.class);
    org.mockito.Mockito.doThrow(new IOException("close failed")).when(mockLock1).close();
    storageService.setUploadLockingService(mockLock1);

    UploadLockingService mockLock2 = mock(UploadLockingService.class);
    storageService.setUploadLockingService(mockLock2);
    verify(mockLock1).close();
  }

  @Test(expected = NullPointerException.class)
  public void testSetUploadLockingServiceNullThrowsNpe() {
    storageService.setUploadLockingService(null);
  }

  @Test
  public void testGetUploadLockingServiceReturnsConfiguredInstance() {
    assertNotNull(storageService.getUploadLockingService());
  }

  @Test
  public void testAppendMinAppendSizeNotMetDeletesNewPartsWithoutMutatingMetadataOrOffset()
      throws Exception {
    storageService.setMinAppendSize(100L);
    UploadInfo info = new UploadInfo();
    info.setId(new UploadId("s3-min-append"));
    info.setOffset(0L);
    info.setLength(1000L);

    when(minioClient.getObject(
            argThat(
                (GetObjectArgs a) ->
                    a != null && "metadata/s3-min-append.info".equals(a.object()))))
        .thenReturn(mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes()));

    assertThrows(
        MinAppendSizeNotMetException.class,
        () -> storageService.append(info, new ByteArrayInputStream(new byte[10])));

    assertEquals(0L, info.getOffset().longValue());
    assertTrue(info.getUploadPartKeys() == null || info.getUploadPartKeys().isEmpty());
    // Newly uploaded temporary part object must be cleaned up and .info metadata must stay
    // untouched
    verify(minioClient)
        .removeObject(argThat((RemoveObjectArgs a) -> a != null && a.object().contains(".part.")));
    verify(minioClient, never())
        .putObject(argThat((PutObjectArgs a) -> a != null && a.object().endsWith(".info")));
  }

  @Test
  public void testSetS3ConditionalWritesSupportedForwardsToS3LockingService() {
    S3LockingService mockS3Locking = mock(S3LockingService.class);
    storageService.setUploadLockingService(mockS3Locking);

    storageService.setS3ConditionalWritesSupported(false);
    verify(mockS3Locking).withS3ConditionalWritesSupported(false);

    storageService.withS3ConditionalWritesSupported(true);
    verify(mockS3Locking).withS3ConditionalWritesSupported(true);
  }

  @Test
  public void testCreateWithExpirationPresetPartsAndGetUploadUri() {
    TimeBasedUploadIdFactory customFactory = new TimeBasedUploadIdFactory();
    customFactory.setUploadUri("/custom/s3");
    storageService.setIdFactory(customFactory);
    storageService.setUploadExpirationPeriod(3600000L);

    assertEquals("/custom/s3", storageService.getUploadUri());

    UploadInfo info = new UploadInfo();
    info.setLength(10L);
    info.setOffset(2L);
    info.setUploadPartKeys(new ArrayList<>(Arrays.asList("part-existing")));

    UploadInfo created = null;
    try {
      created = storageService.create(info, "owner-exp");
    } catch (Exception e) {
      fail("Unexpected exception: " + e.getMessage());
    }
    assertNotNull(created);
    assertNotNull(created.getExpirationTimestamp());
    assertEquals(Long.valueOf(2L), created.getOffset());
    assertEquals(1, created.getUploadPartKeys().size());
  }

  @Test
  public void testAppendDeferredUploadExceedsMaxUploadSizeAcrossPatchesThrows() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId uploadId = new UploadId("s3-deferred-max");
    info.setId(uploadId);
    info.setOffset(60L);
    String partKey1 = "metadata/" + uploadId + ".part.00001-00000001_60";
    info.setUploadPartKeys(new ArrayList<>(Collections.singletonList(partKey1)));

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenAnswer(
            invocation -> {
              GetObjectArgs args = invocation.getArgument(0);
              if (args.object().equals(partKey1)) {
                return mockGetObjectResponse(new byte[60]);
              }
              return mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes());
            });

    storageService.setMaxUploadSize(100L);
    MaxUploadLengthExceededException ex =
        assertThrows(
            MaxUploadLengthExceededException.class,
            () -> storageService.append(info, new ByteArrayInputStream(new byte[50])));
    assertTrue(ex.getMessage().contains("100"));
  }

  @Test
  public void testAppendDeferredUploadAlreadyAtMaxUploadSizeThrows() throws Exception {
    UploadInfo info = new UploadInfo();
    UploadId uploadId = new UploadId("s3-deferred-full");
    info.setId(uploadId);
    info.setOffset(100L);

    when(minioClient.getObject(any(GetObjectArgs.class)))
        .thenReturn(mockGetObjectResponse(UploadInfoJsonSerializer.serialize(info).getBytes()));

    storageService.setMaxUploadSize(100L);
    MaxUploadLengthExceededException ex =
        assertThrows(
            MaxUploadLengthExceededException.class,
            () -> storageService.append(info, new ByteArrayInputStream(new byte[10])));
    assertTrue(ex.getMessage().contains("100"));
  }

  private GetObjectResponse mockGetObjectResponse(byte[] bytes) {
    return new GetObjectResponse(
        null, "test-bucket", "eu-central-1", "object-key", new ByteArrayInputStream(bytes));
  }
}
