package me.desair.tus.server;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.UUID;
import me.desair.tus.server.exception.UploadAlreadyLockedException;
import me.desair.tus.server.upload.UploadId;
import me.desair.tus.server.upload.UploadInfo;
import me.desair.tus.server.upload.UploadLock;
import me.desair.tus.server.upload.UploadLockingService;
import me.desair.tus.server.upload.UploadStorageService;
import me.desair.tus.server.upload.UploadType;
import me.desair.tus.server.upload.cache.ThreadLocalCachedStorageAndLockingService;
import me.desair.tus.server.util.TusServletRequest;
import me.desair.tus.server.util.TusServletResponse;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

public class TusFileUploadServiceTest {

  @Test
  public void testAcquireUploadLockInterrupted() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    when(mockLockingService.lockUploadByUri(anyString()))
        .thenThrow(new UploadAlreadyLockedException("Locked"));

    TusFileUploadService service =
        new TusFileUploadService().withUploadLockingService(mockLockingService);

    // Interrupt the thread to trigger InterruptedException during sleep
    Thread.currentThread().interrupt();

    try {
      service.acquireUploadLock(HttpMethod.HEAD, "/files/test");
      fail("Expected IOException due to thread interruption");
    } catch (IOException e) {
      // Clear interrupted flag so it doesn't leak to other tests
      Thread.interrupted();
      assertNotNull(e.getCause());
    }
  }

  @Test
  public void testAcquireUploadLockFallback() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);

    // Verify retry mechanism by failing 2 times before succeeding
    when(mockLockingService.lockUploadByUri(anyString()))
        .thenThrow(new UploadAlreadyLockedException("Locked"))
        .thenThrow(new UploadAlreadyLockedException("Locked"))
        .thenReturn(mockLock);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withLockWaitTimeout(Duration.ofSeconds(6));

    UploadLock lock = service.acquireUploadLock(HttpMethod.HEAD, "/files/test");
    assertNotNull(lock);
  }

  @Test
  public void testAcquireUploadLockPatchThrowsImmediately() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    when(mockLockingService.lockUploadByUri(anyString()))
        .thenThrow(new UploadAlreadyLockedException("Locked"));

    TusFileUploadService service =
        new TusFileUploadService().withUploadLockingService(mockLockingService);

    try {
      service.acquireUploadLock(HttpMethod.PATCH, "/files/test");
      fail("Expected UploadAlreadyLockedException");
    } catch (UploadAlreadyLockedException e) {
      // expected
    }
  }

  @Test
  public void testAcquireUploadLockDeleteInterrupted() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    when(mockLockingService.lockUploadByUri(anyString()))
        .thenThrow(new UploadAlreadyLockedException("Locked"));

    TusFileUploadService service =
        new TusFileUploadService().withUploadLockingService(mockLockingService);

    // Interrupt the thread to trigger InterruptedException during sleep
    Thread.currentThread().interrupt();

    try {
      service.acquireUploadLock(HttpMethod.DELETE, "/files/test");
      fail("Expected IOException due to thread interruption");
    } catch (IOException e) {
      // Clear interrupted flag so it doesn't leak to other tests
      Thread.interrupted();
      assertNotNull(e.getCause());
    }
  }

  @Test
  public void testAcquireUploadLockDeleteFallback() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);

    var stubbing = when(mockLockingService.lockUploadByUri(anyString()));
    for (int i = 0; i < 25; i++) {
      stubbing = stubbing.thenThrow(new UploadAlreadyLockedException("Locked"));
    }
    stubbing.thenReturn(mockLock);

    TusFileUploadService service =
        new TusFileUploadService().withUploadLockingService(mockLockingService);

    UploadLock lock = service.acquireUploadLock(HttpMethod.DELETE, "/files/test");
    assertNotNull(lock);
  }

  @Test
  public void testProcessSuccess() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    jakarta.servlet.http.HttpServletRequest mockReq =
        mock(jakarta.servlet.http.HttpServletRequest.class);
    jakarta.servlet.http.HttpServletResponse mockResp =
        mock(jakarta.servlet.http.HttpServletResponse.class);
    when(mockReq.getMethod()).thenReturn("PATCH");
    when(mockReq.getRequestURI()).thenReturn("/files/test");
    when(mockReq.getHeader(anyString())).thenReturn("");

    TusFileUploadService service =
        new TusFileUploadService().withUploadLockingService(mockLockingService);

    me.desair.tus.server.upload.UploadStorageService mockStorage =
        mock(me.desair.tus.server.upload.UploadStorageService.class);
    service.withUploadStorageService(mockStorage);
    when(mockStorage.getUploadInfo(anyString(), anyString())).thenReturn(null);

    service.process(mockReq, mockResp, "owner");

    verify(mockLockingService, times(1)).lockUploadByUri("/files/test");
    verify(mockLock, times(1)).close();
  }

  @Test
  public void testProcessLockFailure() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    when(mockLockingService.lockUploadByUri(anyString()))
        .thenThrow(new UploadAlreadyLockedException("Locked"));

    jakarta.servlet.http.HttpServletRequest mockReq =
        mock(jakarta.servlet.http.HttpServletRequest.class);
    jakarta.servlet.http.HttpServletResponse mockResp =
        mock(jakarta.servlet.http.HttpServletResponse.class);
    when(mockReq.getMethod()).thenReturn("PATCH");
    when(mockReq.getRequestURI()).thenReturn("/files/test");

    TusFileUploadService service =
        new TusFileUploadService().withUploadLockingService(mockLockingService);

    service.process(mockReq, mockResp, "owner");

    verify(mockResp, times(1)).setHeader(HttpHeader.CONTENT_LENGTH, null);
    verify(mockResp, times(1)).sendError(423, "Locked");
  }

  @Test
  public void testProcessTusExceptionClearsContentLengthHeader() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    UploadStorageService mockStorage = mock(UploadStorageService.class);
    when(mockStorage.getUploadInfo(anyString(), anyString())).thenReturn(null);

    org.springframework.mock.web.MockHttpServletRequest mockReq =
        new org.springframework.mock.web.MockHttpServletRequest();
    org.springframework.mock.web.MockHttpServletResponse mockResp =
        new org.springframework.mock.web.MockHttpServletResponse();

    mockReq.setMethod("PATCH");
    mockReq.setRequestURI("/files/test");
    mockReq.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
    mockReq.addHeader(HttpHeader.CONTENT_TYPE, "application/offset+octet-stream");
    mockReq.addHeader(HttpHeader.UPLOAD_OFFSET, "0");

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorage);

    service.process(mockReq, mockResp, "owner");

    // Check that Tus-Resumable is preserved while Content-Length is cleared for sendError
    assertThat(mockResp.getHeader(HttpHeader.TUS_RESUMABLE), is("1.0.0"));
    assertThat(mockResp.getHeader(HttpHeader.CONTENT_LENGTH), is(nullValue()));
    assertThat(mockResp.getStatus(), is(404));
    verify(mockLock, times(1)).close();
  }

  @Test
  public void testProtocolVersionConfiguration() {
    TusFileUploadService service = new TusFileUploadService();
    assertThat(
        service.getSupportedProtocolVersion(), org.hamcrest.CoreMatchers.is(ProtocolVersion.AUTO));

    service.withSupportedProtocolVersions(ProtocolVersion.RUFH);
    assertThat(
        service.getSupportedProtocolVersion(), org.hamcrest.CoreMatchers.is(ProtocolVersion.RUFH));

    service.withSupportedProtocolVersions(ProtocolVersion.TUS_1_0_0);
    assertThat(
        service.getSupportedProtocolVersion(),
        org.hamcrest.CoreMatchers.is(ProtocolVersion.TUS_1_0_0));

    service.withSupportedProtocolVersions(null);
    assertThat(
        service.getSupportedProtocolVersion(),
        org.hamcrest.CoreMatchers.is(ProtocolVersion.TUS_1_0_0));
  }

  @Test
  public void testDetectProtocolVersion() {
    TusFileUploadService service = new TusFileUploadService();

    // Forced TUS_1_0_0
    service.withSupportedProtocolVersions(ProtocolVersion.TUS_1_0_0);
    assertThat(
        service.detectProtocolVersion(null),
        org.hamcrest.CoreMatchers.is(ProtocolVersion.TUS_1_0_0));

    // Forced RUFH
    service.withSupportedProtocolVersions(ProtocolVersion.RUFH);
    assertThat(
        service.detectProtocolVersion(null), org.hamcrest.CoreMatchers.is(ProtocolVersion.RUFH));

    // AUTO mode
    service.withSupportedProtocolVersions(ProtocolVersion.AUTO);
    org.springframework.mock.web.MockHttpServletRequest req =
        new org.springframework.mock.web.MockHttpServletRequest();
    assertThat(
        service.detectProtocolVersion(req),
        org.hamcrest.CoreMatchers.is(ProtocolVersion.TUS_1_0_0));

    req.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
    assertThat(
        service.detectProtocolVersion(req),
        org.hamcrest.CoreMatchers.is(ProtocolVersion.TUS_1_0_0));

    req = new org.springframework.mock.web.MockHttpServletRequest();
    req.addHeader(HttpHeader.UPLOAD_COMPLETE, "?0");
    assertThat(
        service.detectProtocolVersion(req), org.hamcrest.CoreMatchers.is(ProtocolVersion.RUFH));

    req = new org.springframework.mock.web.MockHttpServletRequest();
    req.addHeader(HttpHeader.CONTENT_TYPE, HttpHeader.CONTENT_TYPE_PARTIAL_UPLOAD);
    assertThat(
        service.detectProtocolVersion(req), org.hamcrest.CoreMatchers.is(ProtocolVersion.RUFH));

    req = new org.springframework.mock.web.MockHttpServletRequest();
    req.addHeader(HttpHeader.UPLOAD_DRAFT, "4");
    assertThat(
        service.detectProtocolVersion(req), org.hamcrest.CoreMatchers.is(ProtocolVersion.RUFH));

    req = new org.springframework.mock.web.MockHttpServletRequest();
    req.addHeader("upload-draft-interop-version", "4");
    assertThat(
        service.detectProtocolVersion(req), org.hamcrest.CoreMatchers.is(ProtocolVersion.RUFH));
  }

  @Test
  public void testWithMaxAppendSize() {
    TusFileUploadService service = new TusFileUploadService();
    service.withMaxAppendSize(1024L);
    assertThat(service.getUploadStorageService().getMaxAppendSize(), is(1024L));
  }

  @Test(expected = IllegalArgumentException.class)
  public void testWithMaxAppendSizeInvalid() {
    TusFileUploadService service = new TusFileUploadService();
    service.withMaxAppendSize(0L);
  }

  @Test
  public void testWithMinAppendSize() {
    TusFileUploadService service = new TusFileUploadService();
    service.withMinAppendSize(512L);
    assertThat(service.getUploadStorageService().getMinAppendSize(), is(512L));

    service.withMinAppendSize(null);
    org.junit.Assert.assertNull(service.getUploadStorageService().getMinAppendSize());
  }

  @Test(expected = IllegalArgumentException.class)
  public void testWithMinAppendSizeInvalid() {
    TusFileUploadService service = new TusFileUploadService();
    service.withMinAppendSize(0L);
  }

  @Test
  public void testWithMinSize() {
    TusFileUploadService service = new TusFileUploadService();
    service.withMinSize(2048L);
    assertThat(service.getUploadStorageService().getMinSize(), is(2048L));

    service.withMinSize(null);
    org.junit.Assert.assertNull(service.getUploadStorageService().getMinSize());
  }

  @Test(expected = IllegalArgumentException.class)
  public void testWithMinSizeInvalid() {
    TusFileUploadService service = new TusFileUploadService();
    service.withMinSize(0L);
  }

  @Test
  public void testWithUploadStorageServicePreservesConfiguration() {
    TusFileUploadService service = new TusFileUploadService();
    service.withMaxUploadSize(10000L);
    service.withMaxAppendSize(1024L);
    service.withMinAppendSize(512L);
    service.withMinSize(2048L);
    service.withCloudUploadThreadPoolSize(18);
    service.withUploadDeduplication(true);

    UploadStorageService newStorage = mock(UploadStorageService.class);
    service.withUploadStorageService(newStorage);

    verify(newStorage).setMaxUploadSize(10000L);
    verify(newStorage).setMaxAppendSize(1024L);
    verify(newStorage).setMinAppendSize(512L);
    verify(newStorage).setMinSize(2048L);
    verify(newStorage).setCloudUploadThreadPoolSize(18);
    verify(newStorage).setUploadDeduplicationEnabled(true);
    verify(newStorage).setDrainTimeout(Duration.ofSeconds(55));
  }

  @Test
  public void testThreadLocalCacheDelegatesAppendAndMinSizes() {
    TusFileUploadService service = new TusFileUploadService();
    service.withMaxAppendSize(1024L);
    service.withMinAppendSize(512L);
    service.withMinSize(2048L);
    service.withCloudUploadThreadPoolSize(16);
    service.withThreadLocalCache(true);

    assertThat(service.getUploadStorageService().getMaxAppendSize(), is(1024L));
    assertThat(service.getUploadStorageService().getMinAppendSize(), is(512L));
    assertThat(service.getUploadStorageService().getMinSize(), is(2048L));
    assertThat(service.getUploadStorageService().getDrainTimeout(), is(Duration.ofSeconds(55)));
    assertThat(service.getUploadStorageService().getCloudUploadThreadPoolSize(), is(16));
  }

  @Test(expected = IllegalArgumentException.class)
  public void testWithCloudUploadThreadPoolSizeZeroThrowsException() {
    TusFileUploadService service = new TusFileUploadService();
    service.withCloudUploadThreadPoolSize(0);
  }

  @Test(expected = IllegalArgumentException.class)
  public void testWithCloudUploadThreadPoolSizeNegativeThrowsException() {
    TusFileUploadService service = new TusFileUploadService();
    service.withCloudUploadThreadPoolSize(-5);
  }

  @Test
  public void testProtocolVersionGetName() {
    assertThat(ProtocolVersion.TUS_1_0_0.getName(), is("TUS-1.0.0"));
    assertThat(ProtocolVersion.RUFH.getName(), is("RUFH"));
    assertThat(ProtocolVersion.AUTO.getName(), is("AUTO"));
  }

  @Test
  public void testProcessTusExceptionRufhOffsetMismatch() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    UploadStorageService mockStorage = mock(UploadStorageService.class);
    UploadInfo info = new UploadInfo();
    info.setOffset(100L);
    when(mockStorage.getUploadInfo(anyString(), any())).thenReturn(info);

    org.springframework.mock.web.MockHttpServletRequest mockReq =
        new org.springframework.mock.web.MockHttpServletRequest();
    org.springframework.mock.web.MockHttpServletResponse mockResp =
        new org.springframework.mock.web.MockHttpServletResponse();

    mockReq.setMethod("PATCH");
    mockReq.setRequestURI("/files/test");
    mockReq.addHeader(HttpHeader.CONTENT_TYPE, HttpHeader.CONTENT_TYPE_PARTIAL_UPLOAD);
    mockReq.addHeader(HttpHeader.UPLOAD_OFFSET, "200");
    mockReq.addHeader(HttpHeader.UPLOAD_COMPLETE, "?0");

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorage)
            .withSupportedProtocolVersions(ProtocolVersion.RUFH);

    service.process(mockReq, mockResp, "owner");

    assertThat(mockResp.getStatus(), is(409));
    assertThat(
        mockResp.getHeader(HttpHeader.CONTENT_TYPE), is(HttpHeader.CONTENT_TYPE_PROBLEM_JSON));
  }

  @Test
  public void testProcessTusExceptionRufhNullInfoAndHeader() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    UploadStorageService mockStorage = mock(UploadStorageService.class);
    UploadInfo info = new UploadInfo();
    // info with null offset
    when(mockStorage.getUploadInfo(anyString(), any())).thenReturn(info);

    org.springframework.mock.web.MockHttpServletRequest mockReq =
        new org.springframework.mock.web.MockHttpServletRequest();
    org.springframework.mock.web.MockHttpServletResponse mockResp =
        new org.springframework.mock.web.MockHttpServletResponse();

    mockReq.setMethod("PATCH");
    mockReq.setRequestURI("/files/test");
    mockReq.addHeader(HttpHeader.CONTENT_TYPE, HttpHeader.CONTENT_TYPE_PARTIAL_UPLOAD);
    mockReq.addHeader(HttpHeader.UPLOAD_OFFSET, "200");
    mockReq.addHeader(HttpHeader.UPLOAD_COMPLETE, "?0");

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorage)
            .withSupportedProtocolVersions(ProtocolVersion.RUFH);

    service.process(mockReq, mockResp, "owner");

    assertThat(mockResp.getStatus(), is(409));
    assertThat(
        mockResp.getHeader(HttpHeader.CONTENT_TYPE), is(HttpHeader.CONTENT_TYPE_PROBLEM_JSON));
  }

  @Test
  public void testProcessTusExceptionRufhNon409() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    UploadStorageService mockStorage = mock(UploadStorageService.class);
    UploadInfo info = new UploadInfo();
    when(mockStorage.getUploadInfo(anyString(), any())).thenReturn(info);

    org.springframework.mock.web.MockHttpServletRequest mockReq =
        new org.springframework.mock.web.MockHttpServletRequest();
    org.springframework.mock.web.MockHttpServletResponse mockResp =
        new org.springframework.mock.web.MockHttpServletResponse();

    mockReq.setMethod("PATCH");
    mockReq.setRequestURI("/files/test");
    mockReq.addHeader(HttpHeader.CONTENT_TYPE, "text/plain");
    mockReq.addHeader(HttpHeader.UPLOAD_COMPLETE, "?0");

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorage)
            .withSupportedProtocolVersions(ProtocolVersion.RUFH);

    service.process(mockReq, mockResp, "owner");

    assertThat(mockResp.getStatus(), is(415));
  }

  @Test
  public void testProcessTusExceptionResponseCommitted() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    UploadStorageService mockStorage = mock(UploadStorageService.class);
    UploadInfo info = new UploadInfo();
    when(mockStorage.getUploadInfo(anyString(), any())).thenReturn(info);

    org.springframework.mock.web.MockHttpServletRequest mockReq =
        new org.springframework.mock.web.MockHttpServletRequest();
    jakarta.servlet.http.HttpServletResponse mockResp =
        mock(jakarta.servlet.http.HttpServletResponse.class);
    when(mockResp.isCommitted()).thenReturn(true);

    mockReq.setMethod("PATCH");
    mockReq.setRequestURI("/files/test");
    // Cause a validation error (415)
    mockReq.addHeader(HttpHeader.CONTENT_TYPE, "text/plain");

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorage)
            .withSupportedProtocolVersions(ProtocolVersion.RUFH);

    service.process(mockReq, mockResp, "owner");

    // Since response is committed, sendError should not be called
    verify(mockResp, never()).sendError(anyInt(), anyString());
  }

  @Test
  public void testDisableCreationWithUploadWhenCreationDisabled() throws Exception {
    TusFileUploadService service = new TusFileUploadService();
    // Disable creation extension first so it is not present
    service.disableTusExtension("creation");

    // Disable creation-with-upload should not fail or throw ClassCastException/NullPointerException
    try {
      service.disableTusExtension("creation-with-upload");
    } catch (Exception e) {
      fail(
          "Should not throw exception when disabling creation-with-upload when creation is not"
              + " enabled");
    }
  }

  @Test
  public void testGetRawInterimResponse() throws Exception {
    TusFileUploadService service =
        new TusFileUploadService()
            .withSupportedProtocolVersions(ProtocolVersion.RUFH)
            .withUploadUri("/files");

    org.springframework.mock.web.MockHttpServletRequest request =
        new org.springframework.mock.web.MockHttpServletRequest();
    request.setMethod("POST");
    request.setRequestURI("/files");
    request.addHeader(HttpHeader.UPLOAD_COMPLETE, "?0");

    String raw = service.getRawInterimResponse(request, "owner-123");
    assertNotNull(raw);
    org.junit.Assert.assertTrue(raw.startsWith("HTTP/1.1 104 Upload Resumption Supported\r\n"));
    org.junit.Assert.assertTrue(raw.contains("Location: /files/"));
    org.junit.Assert.assertTrue(raw.contains("Upload-Offset: 0"));

    // Test non-matching request (e.g. GET) returns null
    request.setMethod("GET");
    org.junit.Assert.assertNull(service.getRawInterimResponse(request, "owner-123"));

    // Test AUTO protocol service with valid TUS 1.0.0 request returns null (no 104 interim response
    // for Tus 1.0.0)
    TusFileUploadService autoService =
        new TusFileUploadService()
            .withSupportedProtocolVersions(ProtocolVersion.AUTO)
            .withUploadUri("/files");
    org.springframework.mock.web.MockHttpServletRequest tus10Request =
        new org.springframework.mock.web.MockHttpServletRequest();
    tus10Request.setMethod("POST");
    tus10Request.setRequestURI("/files");
    tus10Request.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
    tus10Request.addHeader(HttpHeader.UPLOAD_LENGTH, "1000");
    org.junit.Assert.assertNull(autoService.getRawInterimResponse(tus10Request, "owner-123"));

    // Test null input
    org.junit.Assert.assertNull(
        service.getRawInterimResponse((jakarta.servlet.http.HttpServletRequest) null, "owner-123"));

    // Test invalid creation request where upload length exceeds maxUploadSize: validation fails
    // and returns null before any storage creation takes place (error response handled by main
    // pipeline)
    TusFileUploadService sizeLimitedService =
        new TusFileUploadService()
            .withSupportedProtocolVersions(ProtocolVersion.RUFH)
            .withUploadUri("/files")
            .withMaxUploadSize(100L);
    org.springframework.mock.web.MockHttpServletRequest oversizedRequest =
        new org.springframework.mock.web.MockHttpServletRequest();
    oversizedRequest.setMethod("POST");
    oversizedRequest.setRequestURI("/files");
    oversizedRequest.addHeader(HttpHeader.UPLOAD_LENGTH, "500");
    oversizedRequest.addHeader(HttpHeader.UPLOAD_COMPLETE, "?0");
    org.junit.Assert.assertNull(
        sizeLimitedService.getRawInterimResponse(oversizedRequest, "owner-123"));

    // Test path traversal attempt: validation fails and returns null
    org.springframework.mock.web.MockHttpServletRequest traversalRequest =
        new org.springframework.mock.web.MockHttpServletRequest();
    traversalRequest.setMethod("POST");
    traversalRequest.setRequestURI("/files/../secret");
    traversalRequest.addHeader(HttpHeader.UPLOAD_COMPLETE, "?0");
    org.junit.Assert.assertNull(service.getRawInterimResponse(traversalRequest, "owner-123"));

    // Test Tus 1.0.0 request with invalid metadata fails validation and returns null
    org.springframework.mock.web.MockHttpServletRequest invalidTus10Request =
        new org.springframework.mock.web.MockHttpServletRequest();
    invalidTus10Request.setMethod("POST");
    invalidTus10Request.setRequestURI("/files");
    invalidTus10Request.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
    invalidTus10Request.addHeader(HttpHeader.UPLOAD_METADATA, "file\tname d29ybGQ=");
    org.junit.Assert.assertNull(
        autoService.getRawInterimResponse(invalidTus10Request, "owner-123"));

    org.springframework.mock.web.MockHttpServletRequest unsupportedMethodRequest =
        new org.springframework.mock.web.MockHttpServletRequest();
    unsupportedMethodRequest.setMethod("CUSTOM");
    unsupportedMethodRequest.setRequestURI("/files");
    unsupportedMethodRequest.addHeader(HttpHeader.UPLOAD_COMPLETE, "?0");
    org.junit.Assert.assertNull(
        service.getRawInterimResponse(unsupportedMethodRequest, "owner-123"));
  }

  @Test
  public void testWithJsonSerialization() {
    TusFileUploadService service = new TusFileUploadService().withJsonSerialization();
    org.junit.Assert.assertTrue(service.getUploadStorageService().isJsonSerializationEnabled());

    service.withJsonSerialization(false);
    org.junit.Assert.assertFalse(service.getUploadStorageService().isJsonSerializationEnabled());
  }

  @Test
  public void testClose() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    TusFileUploadService service =
        new TusFileUploadService().withUploadLockingService(mockLockingService);

    service.close();

    verify(mockLockingService).close();
  }

  @Test
  public void testGetUploadInfoSingleArg() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadLock mockLock = mock(UploadLock.class);
    UploadInfo mockInfo = new UploadInfo();

    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);
    when(mockStorageService.getUploadInfo("/files/123", null)).thenReturn(mockInfo);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorageService);

    UploadInfo result = service.getUploadInfo("/files/123");
    assertNotNull(result);
    verify(mockStorageService).getUploadInfo("/files/123", null);
  }

  @Test
  public void testDeleteUploadSingleArg() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadLock mockLock = mock(UploadLock.class);
    UploadInfo mockInfo = new UploadInfo();

    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);
    when(mockStorageService.getUploadInfo("/files/123", null)).thenReturn(mockInfo);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorageService);

    service.deleteUpload("/files/123");
    verify(mockStorageService).terminateUpload(mockInfo);
  }

  @Test
  public void testWithLockWaitTimeout() {
    TusFileUploadService service = new TusFileUploadService();
    assertEquals(Duration.ofSeconds(60), service.getLockWaitTimeout());
    assertEquals(300, service.getMaxLockRetries());
    assertEquals(Duration.ofSeconds(55), service.getUploadStorageService().getDrainTimeout());

    service.withLockWaitTimeout(Duration.ofSeconds(30));
    assertEquals(Duration.ofSeconds(30), service.getLockWaitTimeout());
    assertEquals(150, service.getMaxLockRetries());
    assertEquals(Duration.ofSeconds(25), service.getUploadStorageService().getDrainTimeout());

    service.withLockWaitTimeout(Duration.ofMillis(6000));
    assertEquals(Duration.ofMillis(6000), service.getLockWaitTimeout());
    assertEquals(30, service.getMaxLockRetries());
    assertEquals(Duration.ofMillis(1000), service.getUploadStorageService().getDrainTimeout());
  }

  @Test(expected = NullPointerException.class)
  public void testWithLockWaitTimeoutNullThrows() {
    new TusFileUploadService().withLockWaitTimeout(null);
  }

  @Test(expected = IllegalArgumentException.class)
  public void testWithLockWaitTimeoutFiveSecondsOrLessThrows() {
    new TusFileUploadService().withLockWaitTimeout(Duration.ofSeconds(5));
  }

  @Test(expected = IllegalArgumentException.class)
  public void testWithLockWaitTimeoutZeroThrows() {
    new TusFileUploadService().withLockWaitTimeout(Duration.ZERO);
  }

  @Test(expected = IllegalArgumentException.class)
  public void testWithLockWaitTimeoutNegativeThrows() {
    new TusFileUploadService().withLockWaitTimeout(Duration.ofSeconds(-1));
  }

  @Test
  public void testWithUploadStorageServiceCopiesDrainTimeout() {
    TusFileUploadService service =
        new TusFileUploadService().withLockWaitTimeout(Duration.ofSeconds(20));

    UploadStorageService newStorageService = mock(UploadStorageService.class);
    when(newStorageService.isUploadDeduplicationEnabled()).thenReturn(false);

    service.withUploadStorageService(newStorageService);
    verify(newStorageService).setDrainTimeout(Duration.ofSeconds(15));
  }

  @Test
  public void testAcquireUploadLockWithConfiguredRetries() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);

    // Throw 2 times then succeed
    when(mockLockingService.lockUploadByUri(anyString()))
        .thenThrow(new UploadAlreadyLockedException("Locked"))
        .thenThrow(new UploadAlreadyLockedException("Locked"))
        .thenReturn(mockLock);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withLockWaitTimeout(Duration.ofMillis(5200));

    UploadLock lock = service.acquireUploadLock(HttpMethod.HEAD, "/files/test");
    assertNotNull(lock);
    verify(mockLockingService, times(1)).requestLockRelease("/files/test");
  }

  @Test
  public void testWithUploadUriAbsoluteUrl() {
    TusFileUploadService service =
        new TusFileUploadService().withUploadUri("https://upload.example.com/files/upload");
    assertEquals(
        "https://upload.example.com/files/upload",
        service.getUploadStorageService().getUploadUri());
  }

  @Test
  public void testGetUploadedBytesHoldsLockUntilStreamClosed() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadLock mockLock = mock(UploadLock.class);
    UploadId uploadId = new UploadId("test-id");

    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setOwnerKey("owner-1");

    when(mockLockingService.lockUploadByUri("test-id")).thenReturn(mockLock);
    when(mockStorageService.getUploadInfo(uploadId)).thenReturn(info);
    ByteArrayInputStream payloadStream = new ByteArrayInputStream("hello world".getBytes());
    when(mockStorageService.getUploadedBytes(uploadId)).thenReturn(payloadStream);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorageService);

    // 1. Retrieve the stream and verify lock was acquired but NOT yet closed
    InputStream is = service.getUploadedBytes(uploadId, "owner-1");
    assertNotNull(is);
    verify(mockLockingService, times(1)).lockUploadByUri("test-id");
    verify(mockLock, never()).close();

    // 2. Read from stream while lock is held
    byte[] buf = new byte[11];
    int read = is.read(buf);
    assertEquals(11, read);
    assertEquals("hello world", new String(buf));
    verify(mockLock, never()).close();

    // 3. Close the stream and verify lock.close() is called exactly once
    is.close();
    verify(mockLock, times(1)).close();

    // 4. Repeated close should be idempotent
    is.close();
    verify(mockLock, times(1)).close();
  }

  @Test
  public void testGetUploadedBytesByUriHoldsLockUntilStreamClosed() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadLock mockLock = mock(UploadLock.class);
    String uploadUri = "/files/test-uri";

    when(mockLockingService.lockUploadByUri(uploadUri)).thenReturn(mockLock);
    ByteArrayInputStream payloadStream = new ByteArrayInputStream("stream-by-uri".getBytes());
    when(mockStorageService.getUploadedBytes(uploadUri, "owner-2")).thenReturn(payloadStream);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorageService);

    InputStream is = service.getUploadedBytes(uploadUri, "owner-2");
    assertNotNull(is);
    verify(mockLockingService, times(1)).lockUploadByUri(uploadUri);
    verify(mockLock, never()).close();

    is.close();
    verify(mockLock, times(1)).close();
  }

  @Test
  public void testLockClosedWhenGetUploadedBytesReturnsNull() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadLock mockLock = mock(UploadLock.class);
    UploadId uploadId = new UploadId("missing-id");

    when(mockLockingService.lockUploadByUri("missing-id")).thenReturn(mockLock);
    when(mockStorageService.getUploadInfo(uploadId)).thenReturn(null);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorageService);

    InputStream is = service.getUploadedBytes(uploadId, "owner-x");
    assertThat(is, is(nullValue()));
    // Lock must be closed immediately when upload info is not found
    verify(mockLock, times(1)).close();
  }

  @Test
  public void testGetUploadedBytesNullArguments() throws Exception {
    TusFileUploadService service = new TusFileUploadService();
    assertThat(service.getUploadedBytes((UploadId) null, "owner"), is(nullValue()));
    assertThat(service.getUploadedBytes((String) null, "owner"), is(nullValue()));
  }

  @Test
  public void testGetUploadedBytesStorageReturnsNullStreamClosesLock() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadLock mockLock = mock(UploadLock.class);
    UploadId uploadId = new UploadId("null-stream-id");

    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setOwnerKey("owner-1");

    when(mockLockingService.lockUploadByUri("null-stream-id")).thenReturn(mockLock);
    when(mockStorageService.getUploadInfo(uploadId)).thenReturn(info);
    when(mockStorageService.getUploadedBytes(uploadId)).thenReturn(null);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorageService);

    InputStream is = service.getUploadedBytes(uploadId, "owner-1");
    assertThat(is, is(nullValue()));
    verify(mockLock, times(1)).close();

    // URI overload
    when(mockLockingService.lockUploadByUri("/files/null-stream-uri")).thenReturn(mockLock);
    when(mockStorageService.getUploadedBytes("/files/null-stream-uri", "owner-1")).thenReturn(null);
    InputStream uriIs = service.getUploadedBytes("/files/null-stream-uri", "owner-1");
    assertThat(uriIs, is(nullValue()));
    verify(mockLock, times(2)).close();
  }

  @Test
  public void testGetUploadedBytesWithoutLockingServiceReturnsRawStream() throws Exception {
    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadId uploadId = new UploadId("raw-id");

    UploadInfo info = new UploadInfo();
    info.setId(uploadId);
    info.setOwnerKey("owner-1");

    ByteArrayInputStream rawStream1 = new ByteArrayInputStream("data1".getBytes());
    ByteArrayInputStream rawStream2 = new ByteArrayInputStream("data2".getBytes());
    when(mockStorageService.getUploadInfo(uploadId)).thenReturn(info);
    when(mockStorageService.getUploadedBytes(uploadId)).thenReturn(rawStream1);
    when(mockStorageService.getUploadedBytes("/files/raw-uri", "owner-1")).thenReturn(rawStream2);

    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(null);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorageService);

    InputStream is1 = service.getUploadedBytes(uploadId, "owner-1");
    assertThat(is1, is(rawStream1));

    InputStream is2 = service.getUploadedBytes("/files/raw-uri", "owner-1");
    assertThat(is2, is(rawStream2));
  }

  @Test
  public void testGetUploadedBytesLockCloseExceptionHandledGracefully() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadLock mockLock = mock(UploadLock.class);
    UploadId uploadId = new UploadId("close-fail-id");

    doThrow(new RuntimeException("Lock close failed")).when(mockLock).close();
    when(mockLockingService.lockUploadByUri("close-fail-id")).thenReturn(mockLock);
    when(mockStorageService.getUploadInfo(uploadId)).thenReturn(null);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorageService);

    // Should not throw even if lock.close() throws exception
    InputStream is = service.getUploadedBytes(uploadId, "owner-1");
    assertThat(is, is(nullValue()));

    // URI overload
    when(mockLockingService.lockUploadByUri("/files/close-fail-uri")).thenReturn(mockLock);
    when(mockStorageService.getUploadedBytes("/files/close-fail-uri", "owner-1")).thenReturn(null);
    InputStream uriIs = service.getUploadedBytes("/files/close-fail-uri", "owner-1");
    assertThat(uriIs, is(nullValue()));
  }

  @Test
  public void testProcessLockedRequestCatchesUnexpectedRuntimeException() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    jakarta.servlet.http.HttpServletRequest mockReq =
        mock(jakarta.servlet.http.HttpServletRequest.class);
    jakarta.servlet.http.HttpServletResponse mockResp =
        mock(jakarta.servlet.http.HttpServletResponse.class);
    when(mockReq.getMethod()).thenReturn("POST");
    when(mockReq.getRequestURI()).thenReturn("/");
    when(mockReq.getHeader(anyString())).thenReturn(null);
    when(mockReq.getHeader(me.desair.tus.server.HttpHeader.TUS_RESUMABLE)).thenReturn("1.0.0");
    when(mockReq.getHeader(me.desair.tus.server.HttpHeader.UPLOAD_DEFER_LENGTH)).thenReturn("1");

    TusFileUploadService service =
        new TusFileUploadService().withUploadLockingService(mockLockingService);

    TusExtension crashingExtension = mock(TusExtension.class);
    when(crashingExtension.getName()).thenReturn("crashing");
    doThrow(new NullPointerException("Simulated crash"))
        .when(crashingExtension)
        .validate(any(), any(), any(), any(), any(), any());

    service.addTusExtension(crashingExtension);

    TusServletRequest tusRequest = new TusServletRequest(mockReq);
    TusServletResponse tusResponse = new TusServletResponse(mockResp);

    UploadInfo result =
        service.processLockedRequest(HttpMethod.POST, tusRequest, tusResponse, "owner");
    assertThat(result, is(nullValue()));
    verify(mockResp, atLeastOnce()).setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
  }

  @Test
  public void testProcessCleansUpLockOnUploadCompletion() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    UploadStorageService mockStorage = mock(UploadStorageService.class);
    UUID uuid = UUID.randomUUID();
    UploadId testId = new UploadId(uuid);
    String uploadUri = "/files/upload/" + uuid;

    UploadInfo inProgressInfo = new UploadInfo();
    inProgressInfo.setId(testId);
    inProgressInfo.setOffset(5L);
    inProgressInfo.setLength(10L);

    UploadInfo completedInfo = new UploadInfo();
    completedInfo.setId(testId);
    completedInfo.setOffset(10L);
    completedInfo.setLength(10L);

    when(mockStorage.getUploadInfo(uploadUri, "owner"))
        .thenReturn(inProgressInfo)
        .thenReturn(inProgressInfo)
        .thenReturn(inProgressInfo)
        .thenReturn(completedInfo);
    when(mockStorage.append(any(), any())).thenReturn(completedInfo);

    jakarta.servlet.http.HttpServletRequest mockReq =
        mock(jakarta.servlet.http.HttpServletRequest.class);
    jakarta.servlet.http.HttpServletResponse mockResp =
        mock(jakarta.servlet.http.HttpServletResponse.class);
    when(mockReq.getMethod()).thenReturn("PATCH");
    when(mockReq.getRequestURI()).thenReturn(uploadUri);
    when(mockReq.getHeader(anyString())).thenReturn(null);
    when(mockReq.getHeader(HttpHeader.TUS_RESUMABLE)).thenReturn("1.0.0");
    when(mockReq.getHeader(HttpHeader.CONTENT_TYPE)).thenReturn("application/offset+octet-stream");
    when(mockReq.getHeader(HttpHeader.UPLOAD_OFFSET)).thenReturn("5");
    when(mockReq.getInputStream())
        .thenReturn(
            new me.desair.tus.server.util.MockServletInputStream(
                new ByteArrayInputStream(new byte[5])));

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadUri("/files/upload")
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorage);

    service.process(mockReq, mockResp, "owner");

    verify(mockLock).close();
  }

  @Test
  public void testProcessTerminatesUploadOnDelete() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    UploadStorageService mockStorage = mock(UploadStorageService.class);
    UUID uuid = UUID.randomUUID();
    UploadId testId = new UploadId(uuid);
    String uploadUri = "/files/upload/" + uuid;

    UploadInfo info = new UploadInfo();
    info.setId(testId);
    info.setOffset(5L);
    info.setLength(10L);

    when(mockStorage.getUploadInfo(uploadUri, "owner")).thenReturn(info);

    jakarta.servlet.http.HttpServletRequest mockReq =
        mock(jakarta.servlet.http.HttpServletRequest.class);
    org.springframework.mock.web.MockHttpServletResponse mockResp =
        new org.springframework.mock.web.MockHttpServletResponse();
    when(mockReq.getMethod()).thenReturn("DELETE");
    when(mockReq.getRequestURI()).thenReturn(uploadUri);
    when(mockReq.getHeader(anyString())).thenReturn(null);
    when(mockReq.getHeader(HttpHeader.TUS_RESUMABLE)).thenReturn("1.0.0");

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadUri("/files/upload")
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorage);

    service.process(mockReq, mockResp, "owner");

    verify(mockStorage).terminateUpload(info);
  }

  @Test
  public void testDeleteUploadTerminatesUpload() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    UploadStorageService mockStorage = mock(UploadStorageService.class);
    UUID uuid = UUID.randomUUID();
    UploadId testId = new UploadId(uuid);
    String uploadUri = "/files/upload/" + uuid;

    UploadInfo info = new UploadInfo();
    info.setId(testId);
    when(mockStorage.getUploadInfo(uploadUri, "owner")).thenReturn(info);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadUri("/files/upload")
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorage);

    service.deleteUpload(uploadUri, "owner");

    verify(mockStorage).terminateUpload(info);
  }

  @Test
  public void testProcessTusExceptionOverloadDelegates() throws Exception {
    TusFileUploadService service = new TusFileUploadService();
    MockHttpServletRequest servletRequest = new MockHttpServletRequest();
    MockHttpServletResponse servletResponse = new MockHttpServletResponse();
    TusServletRequest request = new TusServletRequest(servletRequest);
    TusServletResponse response = new TusServletResponse(servletResponse);

    service.processTusException(
        HttpMethod.PATCH,
        request,
        response,
        "owner",
        new me.desair.tus.server.exception.TusException(HttpServletResponse.SC_BAD_REQUEST, "test"),
        ProtocolVersion.TUS_1_0_0);

    assertEquals(HttpServletResponse.SC_BAD_REQUEST, servletResponse.getStatus());
  }

  @Test
  public void testWithUploadStorageServicePreservesBackendMaxAppendSizeUnlessConfigured()
      throws Exception {
    UploadStorageService storage1 = mock(UploadStorageService.class);
    UploadStorageService storage2 = mock(UploadStorageService.class);
    UploadLockingService locking1 = mock(UploadLockingService.class);
    UploadLockingService locking2 = mock(UploadLockingService.class);

    // Without withMaxAppendSize(), replacing storage must preserve the new backend default
    TusFileUploadService service =
        new TusFileUploadService()
            .withThreadLocalCache(true)
            .withUploadStorageService(storage1)
            .withUploadLockingService(locking1);
    verify(storage1, never()).setMaxAppendSize(any());

    // Replacing wrapped services closes the old unwrapped delegates cleanly
    service.withUploadStorageService(storage2).withUploadLockingService(locking2);
    verify(storage1).close();
    verify(locking1).close();
    verify(storage2, never()).setMaxAppendSize(any());

    // Once explicitly configured, subsequent storage replacements inherit the configured value
    service.withMaxAppendSize(4096L);
    UploadStorageService storage3 = mock(UploadStorageService.class);
    service.withUploadStorageService(storage3);
    verify(storage3).setMaxAppendSize(4096L);
    verify(storage2).close();
    org.junit.Assert.assertTrue(
        service.getUploadStorageService() instanceof ThreadLocalCachedStorageAndLockingService);
  }

  @Test
  public void testPartialUploadDoesNotTriggerCompletionListeners() throws Exception {
    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(anyString())).thenReturn(mockLock);

    UploadStorageService mockStorage = mock(UploadStorageService.class);
    UUID uuid = UUID.randomUUID();
    String uploadUri = "/files/upload/" + uuid;

    UploadInfo partialInProgress = new UploadInfo();
    partialInProgress.setId(new UploadId(uuid));
    partialInProgress.setUploadType(UploadType.PARTIAL);
    partialInProgress.setOffset(0L);
    partialInProgress.setLength(5L);

    UploadInfo partialCompleted = new UploadInfo();
    partialCompleted.setId(new UploadId(uuid));
    partialCompleted.setUploadType(UploadType.PARTIAL);
    partialCompleted.setOffset(5L);
    partialCompleted.setLength(5L);

    when(mockStorage.getUploadInfo(uploadUri, "owner"))
        .thenReturn(partialInProgress)
        .thenReturn(partialInProgress)
        .thenReturn(partialInProgress)
        .thenReturn(partialInProgress)
        .thenReturn(partialCompleted);
    when(mockStorage.append(any(), any())).thenReturn(partialCompleted);

    MockHttpServletRequest mockReq = new MockHttpServletRequest();
    mockReq.setMethod("PATCH");
    mockReq.setRequestURI(uploadUri);
    mockReq.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
    mockReq.addHeader(HttpHeader.CONTENT_TYPE, "application/offset+octet-stream");
    mockReq.addHeader(HttpHeader.UPLOAD_OFFSET, "0");
    mockReq.setContent(new byte[5]);

    MockHttpServletResponse mockResp = new MockHttpServletResponse();
    UploadCompletionListener listener = mock(UploadCompletionListener.class);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadUri("/files/upload")
            .withUploadLockingService(mockLockingService)
            .withUploadStorageService(mockStorage)
            .withUploadCompletionListener(listener);

    service.process(mockReq, mockResp, "owner");

    verify(listener, never()).onUploadComplete(any(), any());
  }

  @Test
  public void testCloseStillClosesStorageWhenLockingCloseThrows() throws Exception {
    UploadLockingService mockLocking = mock(UploadLockingService.class);
    UploadStorageService mockStorage = mock(UploadStorageService.class);
    doThrow(new IOException("locking failure")).when(mockLocking).close();

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadLockingService(mockLocking)
            .withUploadStorageService(mockStorage);

    try {
      service.close();
      fail("Expected IOException from locking close");
    } catch (IOException expected) {
      assertEquals("locking failure", expected.getMessage());
    }
    verify(mockStorage).close();
  }

  @Test
  public void testCloseQuietlySwallowsReplacementCloseExceptionsAndClosesCachedService()
      throws Exception {
    UploadStorageService storage1 = mock(UploadStorageService.class);
    UploadStorageService storage2 = mock(UploadStorageService.class);
    UploadLockingService locking1 = mock(UploadLockingService.class);
    UploadLockingService locking2 = mock(UploadLockingService.class);

    doThrow(new IOException("Simulated storage close failure")).when(storage1).close();
    doThrow(new IOException("Simulated locking close failure")).when(locking1).close();

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadStorageService(storage1)
            .withUploadLockingService(locking1);

    service.withUploadStorageService(storage2);
    verify(storage1).close();

    service.withUploadLockingService(locking2);
    verify(locking1).close();

    service.withThreadLocalCache(true);
    service.close();
    verify(storage2).close();
    verify(locking2).close();
  }

  @Test
  public void testProcessHeadDoesNotInterruptAnotherOwnersActiveUpload() throws Exception {
    UUID uuid = UUID.randomUUID();
    UploadId uploadId = new UploadId(uuid);
    String uploadUri = "/files/upload/" + uuid;

    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    when(mockLockingService.lockUploadByUri(uploadUri))
        .thenThrow(new UploadAlreadyLockedException("Locked"));

    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadInfo ownerAInfo = new UploadInfo();
    ownerAInfo.setId(uploadId);
    ownerAInfo.setOwnerKey("owner-a");
    when(mockStorageService.getUploadInfo(uploadId)).thenReturn(ownerAInfo);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadUri("/files/upload")
            .withUploadStorageService(mockStorageService)
            .withUploadLockingService(mockLockingService);

    MockHttpServletRequest request = new MockHttpServletRequest("HEAD", uploadUri);
    MockHttpServletResponse response = new MockHttpServletResponse();

    service.process(request, response, "owner-b");

    assertEquals(HttpServletResponse.SC_NOT_FOUND, response.getStatus());
    verify(mockLockingService, never()).requestLockRelease(anyString());
    verify(mockLockingService, times(1)).lockUploadByUri(uploadUri);
  }

  @Test
  public void testProcessDeleteDoesNotInterruptAnotherOwnersActiveUploadWithThreadLocalCache()
      throws Exception {
    UUID uuid = UUID.randomUUID();
    UploadId uploadId = new UploadId(uuid);
    String uploadUri = "/files/upload/" + uuid;

    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    when(mockLockingService.lockUploadByUri(uploadUri))
        .thenThrow(new UploadAlreadyLockedException("Locked"));

    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadInfo ownerAInfo = new UploadInfo();
    ownerAInfo.setId(uploadId);
    ownerAInfo.setOwnerKey("owner-a");
    when(mockStorageService.getUploadInfo(uploadId)).thenReturn(ownerAInfo);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadUri("/files/upload")
            .withThreadLocalCache(true)
            .withUploadStorageService(mockStorageService)
            .withUploadLockingService(mockLockingService);

    MockHttpServletRequest request = new MockHttpServletRequest("DELETE", uploadUri);
    MockHttpServletResponse response = new MockHttpServletResponse();

    service.process(request, response, null);

    assertEquals(HttpServletResponse.SC_NOT_FOUND, response.getStatus());
    verify(mockLockingService, never()).requestLockRelease(anyString());
    verify(mockLockingService, times(1)).lockUploadByUri(uploadUri);
  }

  @Test
  public void testProcessPatchReturnsNotFoundInsteadOfLockedForAnotherOwner() throws Exception {
    UUID uuid = UUID.randomUUID();
    UploadId uploadId = new UploadId(uuid);
    String uploadUri = "/files/upload/" + uuid;

    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    when(mockLockingService.lockUploadByUri(uploadUri))
        .thenThrow(new UploadAlreadyLockedException("Locked"));

    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadInfo ownerAInfo = new UploadInfo();
    ownerAInfo.setId(uploadId);
    ownerAInfo.setOwnerKey("owner-a");
    when(mockStorageService.getUploadInfo(uploadId)).thenReturn(ownerAInfo);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadUri("/files/upload")
            .withUploadStorageService(mockStorageService)
            .withUploadLockingService(mockLockingService);

    MockHttpServletRequest request = new MockHttpServletRequest("PATCH", uploadUri);
    MockHttpServletResponse response = new MockHttpServletResponse();

    service.process(request, response, "owner-b");

    assertEquals(HttpServletResponse.SC_NOT_FOUND, response.getStatus());
    verify(mockLockingService, never()).requestLockRelease(anyString());
    verify(mockLockingService, times(1)).lockUploadByUri(uploadUri);
  }

  @Test
  public void testAcquireUploadLockAllowsSameOwnerAndMissingMetadataContention() throws Exception {
    UUID sameOwnerUuid = UUID.randomUUID();
    UploadId sameOwnerId = new UploadId(sameOwnerUuid);
    String sameOwnerUri = "/files/upload/" + sameOwnerUuid;

    UUID missingUuid = UUID.randomUUID();
    UploadId missingId = new UploadId(missingUuid);
    String missingUri = "/files/upload/" + missingUuid;

    UploadLockingService mockLockingService = mock(UploadLockingService.class);
    UploadLock mockLock = mock(UploadLock.class);
    when(mockLockingService.lockUploadByUri(sameOwnerUri))
        .thenThrow(new UploadAlreadyLockedException("Locked"))
        .thenReturn(mockLock);
    when(mockLockingService.lockUploadByUri(missingUri))
        .thenThrow(new UploadAlreadyLockedException("Locked"))
        .thenReturn(mockLock);

    UploadStorageService mockStorageService = mock(UploadStorageService.class);
    UploadInfo ownerAInfo = new UploadInfo();
    ownerAInfo.setId(sameOwnerId);
    ownerAInfo.setOwnerKey("owner-a");
    when(mockStorageService.getUploadInfo(sameOwnerId)).thenReturn(ownerAInfo);
    when(mockStorageService.getUploadInfo(missingId)).thenReturn(null);

    TusFileUploadService service =
        new TusFileUploadService()
            .withUploadUri("/files/upload")
            .withUploadStorageService(mockStorageService)
            .withUploadLockingService(mockLockingService);

    UploadLock sameOwnerLock = service.acquireUploadLock(HttpMethod.HEAD, sameOwnerUri, "owner-a");
    assertEquals(mockLock, sameOwnerLock);
    verify(mockLockingService, times(1)).requestLockRelease(sameOwnerUri);

    UploadLock missingLock = service.acquireUploadLock(HttpMethod.HEAD, missingUri, "owner-a");
    assertEquals(mockLock, missingLock);
    verify(mockLockingService, times(1)).requestLockRelease(missingUri);
  }
}
