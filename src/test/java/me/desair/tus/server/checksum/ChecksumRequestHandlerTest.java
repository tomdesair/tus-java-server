package me.desair.tus.server.checksum;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletResponse;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import me.desair.tus.server.HttpHeader;
import me.desair.tus.server.HttpMethod;
import me.desair.tus.server.TusFileUploadService;
import me.desair.tus.server.exception.ChecksumAlgorithmNotSupportedException;
import me.desair.tus.server.exception.UploadChecksumMismatchException;
import me.desair.tus.server.upload.UploadInfo;
import me.desair.tus.server.upload.UploadStorageService;
import me.desair.tus.server.util.TusServletRequest;
import org.apache.commons.codec.binary.Base64;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@RunWith(MockitoJUnitRunner.Silent.class)
public class ChecksumRequestHandlerTest {

  private ChecksumRequestHandler handler;

  @Mock private TusServletRequest servletRequest;

  @Mock private UploadStorageService uploadStorageService;

  @Before
  public void setUp() throws Exception {
    handler = new ChecksumRequestHandler();

    UploadInfo info = new UploadInfo();
    info.setOffset(2L);
    info.setLength(10L);
    when(uploadStorageService.getUploadInfo(nullable(String.class), nullable(String.class)))
        .thenReturn(info);
  }

  @Test
  public void supports() throws Exception {
    assertThat(handler.supports(HttpMethod.GET), is(false));
    assertThat(handler.supports(HttpMethod.POST), is(true));
    assertThat(handler.supports(HttpMethod.PUT), is(false));
    assertThat(handler.supports(HttpMethod.DELETE), is(false));
    assertThat(handler.supports(HttpMethod.HEAD), is(false));
    assertThat(handler.supports(HttpMethod.OPTIONS), is(false));
    assertThat(handler.supports(HttpMethod.PATCH), is(true));
    assertThat(handler.supports(null), is(false));
  }

  @Test
  public void testValidHeaderAndChecksum() throws Exception {
    when(servletRequest.getHeader(HttpHeader.UPLOAD_CHECKSUM)).thenReturn("sha1 1234567890");
    when(servletRequest.getCalculatedChecksum(ArgumentMatchers.any(ChecksumAlgorithm.class)))
        .thenReturn("1234567890");
    when(servletRequest.hasCalculatedChecksum()).thenReturn(true);

    handler.process(HttpMethod.PATCH, servletRequest, null, uploadStorageService, null);

    verify(servletRequest, times(1)).getCalculatedChecksum(any(ChecksumAlgorithm.class));
  }

  @Test(expected = UploadChecksumMismatchException.class)
  public void testValidHeaderAndInvalidChecksum() throws Exception {
    when(servletRequest.getHeader(HttpHeader.UPLOAD_CHECKSUM)).thenReturn("sha1 1234567890");
    when(servletRequest.getCalculatedChecksum(ArgumentMatchers.any(ChecksumAlgorithm.class)))
        .thenReturn("0123456789");
    when(servletRequest.hasCalculatedChecksum()).thenReturn(true);

    handler.process(HttpMethod.PATCH, servletRequest, null, uploadStorageService, null);
  }

  @Test
  public void testNoHeader() throws Exception {
    when(servletRequest.getHeader(HttpHeader.UPLOAD_CHECKSUM)).thenReturn(null);

    handler.process(HttpMethod.PATCH, servletRequest, null, uploadStorageService, null);

    verify(servletRequest, never()).getCalculatedChecksum(any(ChecksumAlgorithm.class));
  }

  @Test(expected = ChecksumAlgorithmNotSupportedException.class)
  public void testInvalidHeader() throws Exception {
    when(servletRequest.getHeader(HttpHeader.UPLOAD_CHECKSUM)).thenReturn("test 1234567890");
    when(servletRequest.hasCalculatedChecksum()).thenReturn(true);

    handler.process(HttpMethod.PATCH, servletRequest, null, uploadStorageService, null);
  }

  @Test
  public void testSkipsChecksumVerificationWhenStreamInterrupted() throws Exception {
    // Interrupted streams must not trigger trailing-checksum mismatch errors on saved partial bytes
    when(servletRequest.isStreamInterrupted()).thenReturn(true);
    when(servletRequest.getHeader(HttpHeader.UPLOAD_CHECKSUM)).thenReturn("sha1 1234567890");
    when(servletRequest.getCalculatedChecksum(ArgumentMatchers.any(ChecksumAlgorithm.class)))
        .thenReturn("0000000000");
    when(servletRequest.hasCalculatedChecksum()).thenReturn(true);

    handler.process(HttpMethod.PATCH, servletRequest, null, uploadStorageService, null);

    verify(servletRequest, times(1)).isStreamInterrupted();
    verify(servletRequest, never()).getCalculatedChecksum(any(ChecksumAlgorithm.class));
  }

  @Test
  public void testSingleChunkCompletedUploadPersistsWholeFileChecksum() throws Exception {
    UploadInfo completedInfo = new UploadInfo();
    completedInfo.setOffset(10L);
    completedInfo.setLength(10L);
    when(uploadStorageService.getUploadInfo(nullable(String.class), nullable(String.class)))
        .thenReturn(completedInfo);
    when(servletRequest.getHeader(HttpHeader.UPLOAD_CHECKSUM)).thenReturn("sha1 1234567890");
    when(servletRequest.getCalculatedChecksum(ChecksumAlgorithm.SHA1)).thenReturn("1234567890");
    when(servletRequest.hasCalculatedChecksum()).thenReturn(true);
    when(servletRequest.getBytesRead()).thenReturn(10L);

    handler.process(HttpMethod.PATCH, servletRequest, null, uploadStorageService, null);

    assertEquals("1234567890", completedInfo.getChecksum());
    assertEquals(ChecksumAlgorithm.SHA1, completedInfo.getChecksumAlgorithm());
    verify(uploadStorageService, times(1)).update(completedInfo);
  }

  @Test
  public void testMultiChunkCompletedUploadDoesNotPersistPartialChunkChecksum() throws Exception {
    UploadInfo completedInfo = new UploadInfo();
    completedInfo.setOffset(10L);
    completedInfo.setLength(10L);
    when(uploadStorageService.getUploadInfo(nullable(String.class), nullable(String.class)))
        .thenReturn(completedInfo);
    when(servletRequest.getHeader(HttpHeader.UPLOAD_CHECKSUM)).thenReturn("sha1 1234567890");
    when(servletRequest.getCalculatedChecksum(ChecksumAlgorithm.SHA1)).thenReturn("1234567890");
    when(servletRequest.hasCalculatedChecksum()).thenReturn(true);
    // Only the final 4-byte chunk was read in this request, not all 10 bytes of the upload.
    when(servletRequest.getBytesRead()).thenReturn(4L);

    handler.process(HttpMethod.PATCH, servletRequest, null, uploadStorageService, null);

    assertNull(completedInfo.getChecksum());
    assertNull(completedInfo.getChecksumAlgorithm());
    verify(uploadStorageService, never()).update(any(UploadInfo.class));
  }

  @Test
  public void testMatchingChecksumWhenUploadInfoNotFoundDoesNotUpdate() throws Exception {
    when(uploadStorageService.getUploadInfo(nullable(String.class), nullable(String.class)))
        .thenReturn(null);
    when(servletRequest.getHeader(HttpHeader.UPLOAD_CHECKSUM)).thenReturn("sha1 1234567890");
    when(servletRequest.getCalculatedChecksum(ChecksumAlgorithm.SHA1)).thenReturn("1234567890");
    when(servletRequest.hasCalculatedChecksum()).thenReturn(true);
    when(servletRequest.getBytesRead()).thenReturn(10L);

    handler.process(HttpMethod.PATCH, servletRequest, null, uploadStorageService, null);

    verify(servletRequest, times(1)).getCalculatedChecksum(ChecksumAlgorithm.SHA1);
    verify(uploadStorageService, never()).update(any(UploadInfo.class));
  }

  @Test
  public void testMultiChunkFinalChecksumDoesNotPoisonDeduplicationOrCorruptVictimUpload()
      throws Exception {
    Path tempDir = Files.createTempDirectory("tus-checksum-security-");
    try (TusFileUploadService service =
        new TusFileUploadService()
            .withStoragePath(tempDir.toAbsolutePath().toString())
            .withUploadUri("/test/upload")
            .withUploadDeduplication(true)) {

      String maliciousPrefix = "ATTACKER_PREFIX_";
      String victimContent = "Genuine Victim Payload";
      byte[] prefixBytes = maliciousPrefix.getBytes(StandardCharsets.UTF_8);
      byte[] victimBytes = victimContent.getBytes(StandardCharsets.UTF_8);
      String victimSha256Base64 = Base64.encodeBase64String(DigestUtils.sha256(victimBytes));

      // 1. Attacker creates a 2-chunk upload whose second chunk equals victimBytes and passes
      // Upload-Checksum for only that final chunk.
      MockHttpServletRequest postAttacker = new MockHttpServletRequest("POST", "/test/upload");
      postAttacker.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
      postAttacker.addHeader(
          HttpHeader.UPLOAD_LENGTH, String.valueOf(prefixBytes.length + victimBytes.length));
      MockHttpServletResponse respPostAttacker = new MockHttpServletResponse();
      service.process(postAttacker, respPostAttacker, "attacker");
      assertEquals(HttpServletResponse.SC_CREATED, respPostAttacker.getStatus());
      String attackerUri = respPostAttacker.getHeader(HttpHeader.LOCATION);

      MockHttpServletRequest patchChunk1 = new MockHttpServletRequest("PATCH", attackerUri);
      patchChunk1.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
      patchChunk1.addHeader(HttpHeader.CONTENT_TYPE, "application/offset+octet-stream");
      patchChunk1.addHeader(HttpHeader.UPLOAD_OFFSET, "0");
      patchChunk1.setContent(prefixBytes);
      MockHttpServletResponse respChunk1 = new MockHttpServletResponse();
      service.process(patchChunk1, respChunk1, "attacker");
      assertEquals(HttpServletResponse.SC_NO_CONTENT, respChunk1.getStatus());

      MockHttpServletRequest patchChunk2 = new MockHttpServletRequest("PATCH", attackerUri);
      patchChunk2.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
      patchChunk2.addHeader(HttpHeader.CONTENT_TYPE, "application/offset+octet-stream");
      patchChunk2.addHeader(HttpHeader.UPLOAD_OFFSET, String.valueOf(prefixBytes.length));
      patchChunk2.addHeader(HttpHeader.UPLOAD_CHECKSUM, "sha256 " + victimSha256Base64);
      patchChunk2.setContent(victimBytes);
      MockHttpServletResponse respChunk2 = new MockHttpServletResponse();
      UploadInfo attackerInfo = service.process(patchChunk2, respChunk2, "attacker");
      assertEquals(HttpServletResponse.SC_NO_CONTENT, respChunk2.getStatus());
      assertNotNull(attackerInfo);
      assertNull(attackerInfo.getChecksum());
      assertNull(attackerInfo.getChecksumAlgorithm());
      try (InputStream is = service.getUploadedBytes(attackerInfo)) {
        assertEquals(maliciousPrefix + victimContent, IOUtils.toString(is, StandardCharsets.UTF_8));
      }

      // 2. Victim uploads genuine single-chunk file with the same sha256 digest: must NOT link to
      // the attacker's poisoned multi-chunk upload.
      MockHttpServletRequest postVictim = new MockHttpServletRequest("POST", "/test/upload");
      postVictim.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
      postVictim.addHeader(HttpHeader.UPLOAD_LENGTH, String.valueOf(victimBytes.length));
      MockHttpServletResponse respPostVictim = new MockHttpServletResponse();
      service.process(postVictim, respPostVictim, "victim");
      assertEquals(HttpServletResponse.SC_CREATED, respPostVictim.getStatus());
      String victimUri = respPostVictim.getHeader(HttpHeader.LOCATION);

      MockHttpServletRequest patchVictim = new MockHttpServletRequest("PATCH", victimUri);
      patchVictim.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
      patchVictim.addHeader(HttpHeader.CONTENT_TYPE, "application/offset+octet-stream");
      patchVictim.addHeader(HttpHeader.UPLOAD_OFFSET, "0");
      patchVictim.addHeader(HttpHeader.UPLOAD_CHECKSUM, "sha256 " + victimSha256Base64);
      patchVictim.setContent(victimBytes);
      MockHttpServletResponse respPatchVictim = new MockHttpServletResponse();
      UploadInfo victimInfo = service.process(patchVictim, respPatchVictim, "victim");
      assertEquals(HttpServletResponse.SC_NO_CONTENT, respPatchVictim.getStatus());
      assertNotNull(victimInfo);
      assertNull(victimInfo.getDuplicatesUploadId());
      assertNotNull(victimInfo.getChecksum());

      try (InputStream is = service.getUploadedBytes(victimInfo)) {
        assertEquals(victimContent, IOUtils.toString(is, StandardCharsets.UTF_8));
      }

      // 3. Subsequent legitimate single-chunk upload deduplicates safely against the victim parent.
      MockHttpServletRequest postDup = new MockHttpServletRequest("POST", "/test/upload");
      postDup.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
      postDup.addHeader(HttpHeader.UPLOAD_LENGTH, String.valueOf(victimBytes.length));
      MockHttpServletResponse respPostDup = new MockHttpServletResponse();
      service.process(postDup, respPostDup, "other-user");
      assertEquals(HttpServletResponse.SC_CREATED, respPostDup.getStatus());
      String dupUri = respPostDup.getHeader(HttpHeader.LOCATION);

      MockHttpServletRequest patchDup = new MockHttpServletRequest("PATCH", dupUri);
      patchDup.addHeader(HttpHeader.TUS_RESUMABLE, "1.0.0");
      patchDup.addHeader(HttpHeader.CONTENT_TYPE, "application/offset+octet-stream");
      patchDup.addHeader(HttpHeader.UPLOAD_OFFSET, "0");
      patchDup.addHeader(HttpHeader.UPLOAD_CHECKSUM, "sha256 " + victimSha256Base64);
      patchDup.setContent(victimBytes);
      MockHttpServletResponse respPatchDup = new MockHttpServletResponse();
      UploadInfo dupInfo = service.process(patchDup, respPatchDup, "other-user");
      assertEquals(HttpServletResponse.SC_NO_CONTENT, respPatchDup.getStatus());
      assertEquals(victimInfo.getId(), dupInfo.getDuplicatesUploadId());
      try (InputStream is = service.getUploadedBytes(dupInfo)) {
        assertEquals(victimContent, IOUtils.toString(is, StandardCharsets.UTF_8));
      }
    } finally {
      FileUtils.deleteDirectory(tempDir.toFile());
    }
  }
}
