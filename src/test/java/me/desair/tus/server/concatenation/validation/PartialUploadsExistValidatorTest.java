package me.desair.tus.server.concatenation.validation;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;
import me.desair.tus.server.HttpHeader;
import me.desair.tus.server.HttpMethod;
import me.desair.tus.server.exception.InvalidPartialUploadIdException;
import me.desair.tus.server.exception.MaxUploadLengthExceededException;
import me.desair.tus.server.upload.UploadId;
import me.desair.tus.server.upload.UploadInfo;
import me.desair.tus.server.upload.UploadStorageService;
import me.desair.tus.server.upload.UploadType;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;
import org.springframework.mock.web.MockHttpServletRequest;

@RunWith(MockitoJUnitRunner.Silent.class)
public class PartialUploadsExistValidatorTest {

  private PartialUploadsExistValidator validator;

  private MockHttpServletRequest servletRequest;

  @Mock private UploadStorageService uploadStorageService;

  @Before
  public void setUp() {
    servletRequest = new MockHttpServletRequest();
    validator = new PartialUploadsExistValidator();
  }

  @Test
  public void supports() throws Exception {
    assertThat(validator.supports(HttpMethod.GET), is(false));
    assertThat(validator.supports(HttpMethod.POST), is(true));
    assertThat(validator.supports(HttpMethod.PUT), is(false));
    assertThat(validator.supports(HttpMethod.DELETE), is(false));
    assertThat(validator.supports(HttpMethod.HEAD), is(false));
    assertThat(validator.supports(HttpMethod.OPTIONS), is(false));
    assertThat(validator.supports(HttpMethod.PATCH), is(false));
    assertThat(validator.supports(null), is(false));
  }

  @Test
  public void testValid() throws Exception {
    UploadInfo info1 = new UploadInfo();
    info1.setId(new UploadId(UUID.randomUUID()));

    UploadInfo info2 = new UploadInfo();
    info2.setId(new UploadId(UUID.randomUUID()));

    when(uploadStorageService.getUploadInfo(info1.getId().toString(), null)).thenReturn(info1);
    when(uploadStorageService.getUploadInfo(info2.getId().toString(), null)).thenReturn(info2);

    servletRequest.addHeader(
        HttpHeader.UPLOAD_CONCAT, String.format("final; %s %s", info1.getId(), info2.getId()));

    // When we validate the request
    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);

    // No exception is thrown
  }

  @Test(expected = InvalidPartialUploadIdException.class)
  public void testInvalidUploadNotFound() throws Exception {
    UploadInfo info1 = new UploadInfo();
    info1.setId(new UploadId(UUID.randomUUID()));

    when(uploadStorageService.getUploadInfo(info1.getId())).thenReturn(info1);

    servletRequest.addHeader(
        HttpHeader.UPLOAD_CONCAT, String.format("final; %s %s", info1.getId(), UUID.randomUUID()));

    // When we validate the request
    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);
  }

  @Test(expected = InvalidPartialUploadIdException.class)
  public void testInvalidId() throws Exception {
    UploadInfo info1 = new UploadInfo();
    info1.setId(new UploadId(UUID.randomUUID()));

    when(uploadStorageService.getUploadInfo(info1.getId().toString(), null)).thenReturn(info1);

    servletRequest.addHeader(
        HttpHeader.UPLOAD_CONCAT, String.format("final; %s %s", info1.getId(), "test"));

    // When we validate the request
    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);
  }

  @Test(expected = InvalidPartialUploadIdException.class)
  public void testInvalidNoUploads1() throws Exception {
    servletRequest.addHeader(HttpHeader.UPLOAD_CONCAT, "final;   ");

    // When we validate the request
    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);

    // No Exception is thrown
  }

  @Test(expected = InvalidPartialUploadIdException.class)
  public void testInvalidNoUploads2() throws Exception {
    servletRequest.addHeader(HttpHeader.UPLOAD_CONCAT, "final;");

    // When we validate the request
    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);

    // No Exception is thrown
  }

  @Test
  public void testNonFinalConcatHeaderIgnored() throws Exception {
    servletRequest.addHeader(HttpHeader.UPLOAD_CONCAT, "partial");

    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);

    verify(uploadStorageService, never()).getUploadInfo(any(String.class), any());
  }

  @Test(expected = InvalidPartialUploadIdException.class)
  public void testNestedConcatenatedUploadRejected() throws Exception {
    UploadInfo nestedFinal = new UploadInfo();
    nestedFinal.setId(new UploadId(UUID.randomUUID()));
    nestedFinal.setUploadType(UploadType.CONCATENATED);

    when(uploadStorageService.getUploadInfo(nestedFinal.getId().toString(), null))
        .thenReturn(nestedFinal);
    servletRequest.addHeader(HttpHeader.UPLOAD_CONCAT, "final; " + nestedFinal.getId());

    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);
  }

  @Test
  public void testTotalLengthWithinMaxUploadSize() throws Exception {
    UploadInfo info1 = new UploadInfo();
    info1.setId(new UploadId(UUID.randomUUID()));
    info1.setUploadType(UploadType.PARTIAL);
    info1.setLength(60L);

    UploadInfo info2 = new UploadInfo();
    info2.setId(new UploadId(UUID.randomUUID()));
    info2.setUploadType(UploadType.PARTIAL);
    info2.setLength(40L);

    when(uploadStorageService.getMaxUploadSize()).thenReturn(100L);
    when(uploadStorageService.getUploadInfo(info1.getId().toString(), null)).thenReturn(info1);
    when(uploadStorageService.getUploadInfo(info2.getId().toString(), null)).thenReturn(info2);

    servletRequest.addHeader(
        HttpHeader.UPLOAD_CONCAT, String.format("final; %s %s", info1.getId(), info2.getId()));

    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);

    verify(uploadStorageService).getMaxUploadSize();
  }

  @Test(expected = MaxUploadLengthExceededException.class)
  public void testTotalLengthExceedsMaxUploadSize() throws Exception {
    UploadInfo info1 = new UploadInfo();
    info1.setId(new UploadId(UUID.randomUUID()));
    info1.setUploadType(UploadType.PARTIAL);
    info1.setLength(60L);

    UploadInfo info2 = new UploadInfo();
    info2.setId(new UploadId(UUID.randomUUID()));
    info2.setUploadType(UploadType.PARTIAL);
    info2.setLength(41L);

    when(uploadStorageService.getMaxUploadSize()).thenReturn(100L);
    when(uploadStorageService.getUploadInfo(info1.getId().toString(), null)).thenReturn(info1);
    when(uploadStorageService.getUploadInfo(info2.getId().toString(), null)).thenReturn(info2);

    servletRequest.addHeader(
        HttpHeader.UPLOAD_CONCAT, String.format("final; %s %s", info1.getId(), info2.getId()));

    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);
  }

  @Test(expected = MaxUploadLengthExceededException.class)
  public void testDuplicatePartialIdsExceedMaxUploadSize() throws Exception {
    UploadInfo info1 = new UploadInfo();
    info1.setId(new UploadId(UUID.randomUUID()));
    info1.setUploadType(UploadType.PARTIAL);
    info1.setLength(60L);

    when(uploadStorageService.getMaxUploadSize()).thenReturn(100L);
    when(uploadStorageService.getUploadInfo(info1.getId().toString(), null)).thenReturn(info1);

    servletRequest.addHeader(
        HttpHeader.UPLOAD_CONCAT, String.format("final; %s %s", info1.getId(), info1.getId()));

    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);
  }

  @Test(expected = MaxUploadLengthExceededException.class)
  public void testTotalLengthOverflowRejected() throws Exception {
    UploadInfo info1 = new UploadInfo();
    info1.setId(new UploadId(UUID.randomUUID()));
    info1.setUploadType(UploadType.PARTIAL);
    info1.setLength(Long.MAX_VALUE - 5L);

    UploadInfo info2 = new UploadInfo();
    info2.setId(new UploadId(UUID.randomUUID()));
    info2.setUploadType(UploadType.PARTIAL);
    info2.setLength(10L);

    when(uploadStorageService.getMaxUploadSize()).thenReturn(0L);
    when(uploadStorageService.getUploadInfo(info1.getId().toString(), null)).thenReturn(info1);
    when(uploadStorageService.getUploadInfo(info2.getId().toString(), null)).thenReturn(info2);

    servletRequest.addHeader(
        HttpHeader.UPLOAD_CONCAT, String.format("final; %s %s", info1.getId(), info2.getId()));

    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);
  }

  @Test(expected = MaxUploadLengthExceededException.class)
  public void testDeferredPartialOffsetsExceedMaxUploadSize() throws Exception {
    UploadInfo info1 = new UploadInfo();
    info1.setId(new UploadId(UUID.randomUUID()));
    info1.setUploadType(UploadType.PARTIAL);
    info1.setOffset(60L);

    UploadInfo info2 = new UploadInfo();
    info2.setId(new UploadId(UUID.randomUUID()));
    info2.setUploadType(UploadType.PARTIAL);
    info2.setOffset(50L);

    when(uploadStorageService.getMaxUploadSize()).thenReturn(100L);
    when(uploadStorageService.getUploadInfo(info1.getId().toString(), null)).thenReturn(info1);
    when(uploadStorageService.getUploadInfo(info2.getId().toString(), null)).thenReturn(info2);

    servletRequest.addHeader(
        HttpHeader.UPLOAD_CONCAT, String.format("final; %s %s", info1.getId(), info2.getId()));

    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);
  }

  @Test
  public void testDeferredPartialWithNullOffsetAllowed() throws Exception {
    UploadInfo info1 = new UploadInfo();
    info1.setId(new UploadId(UUID.randomUUID()));
    info1.setUploadType(UploadType.PARTIAL);
    info1.setOffset(null);

    when(uploadStorageService.getMaxUploadSize()).thenReturn(100L);
    when(uploadStorageService.getUploadInfo(info1.getId().toString(), null)).thenReturn(info1);

    servletRequest.addHeader(HttpHeader.UPLOAD_CONCAT, "final; " + info1.getId());

    validator.validate(HttpMethod.POST, servletRequest, uploadStorageService, null);

    verify(uploadStorageService).getUploadInfo(info1.getId().toString(), null);
  }
}
