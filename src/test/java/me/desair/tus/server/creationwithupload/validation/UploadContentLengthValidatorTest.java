package me.desair.tus.server.creationwithupload.validation;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import me.desair.tus.server.HttpHeader;
import me.desair.tus.server.HttpMethod;
import me.desair.tus.server.exception.InvalidContentLengthException;
import me.desair.tus.server.exception.MaxUploadLengthExceededException;
import me.desair.tus.server.upload.UploadStorageService;
import org.junit.Before;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;

public class UploadContentLengthValidatorTest {

  private UploadContentLengthValidator validator;
  private MockHttpServletRequest servletRequest;

  @Before
  public void setUp() {
    servletRequest = new MockHttpServletRequest();
    validator = new UploadContentLengthValidator();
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
  public void validateContentLengthLessOrEqualUploadLength() throws Exception {
    servletRequest.addHeader(HttpHeader.CONTENT_LENGTH, 100L);
    servletRequest.addHeader(HttpHeader.UPLOAD_LENGTH, 150L);

    try {
      validator.validate(HttpMethod.POST, servletRequest, null, null);
    } catch (Exception ex) {
      fail();
    }
  }

  @Test
  public void validateContentLengthEqualUploadLength() throws Exception {
    servletRequest.addHeader(HttpHeader.CONTENT_LENGTH, 100L);
    servletRequest.addHeader(HttpHeader.UPLOAD_LENGTH, 100L);

    try {
      validator.validate(HttpMethod.POST, servletRequest, null, null);
    } catch (Exception ex) {
      fail();
    }
  }

  @Test(expected = InvalidContentLengthException.class)
  public void validateContentLengthExceedsUploadLength() throws Exception {
    servletRequest.addHeader(HttpHeader.CONTENT_LENGTH, 150L);
    servletRequest.addHeader(HttpHeader.UPLOAD_LENGTH, 100L);

    validator.validate(HttpMethod.POST, servletRequest, null, null);
  }

  @Test
  public void validateNoContentLength() throws Exception {
    servletRequest.addHeader(HttpHeader.UPLOAD_LENGTH, 100L);

    try {
      validator.validate(HttpMethod.POST, servletRequest, null, null);
    } catch (Exception ex) {
      fail();
    }
  }

  @Test
  public void validateNoUploadLength() throws Exception {
    servletRequest.addHeader(HttpHeader.CONTENT_LENGTH, 100L);

    try {
      validator.validate(HttpMethod.POST, servletRequest, null, null);
    } catch (Exception ex) {
      fail();
    }
  }

  @Test
  public void validateDeferredUploadExceedsMaxUploadSizeThrows() {
    UploadStorageService storageService = mock(UploadStorageService.class);
    when(storageService.getMaxUploadSize()).thenReturn(100L);
    servletRequest.addHeader(HttpHeader.CONTENT_LENGTH, 150L);

    MaxUploadLengthExceededException ex =
        assertThrows(
            MaxUploadLengthExceededException.class,
            () -> validator.validate(HttpMethod.POST, servletRequest, storageService, null));
    assertNotNull(ex.getMessage());
  }

  @Test
  public void validateDeferredUploadWithinMaxUploadSizePasses() throws Exception {
    UploadStorageService storageService = mock(UploadStorageService.class);
    when(storageService.getMaxUploadSize()).thenReturn(100L);
    servletRequest.addHeader(HttpHeader.CONTENT_LENGTH, 100L);

    // KISS: verifying deferred creation-with-upload within maxUploadSize passes cleanly
    validator.validate(HttpMethod.POST, servletRequest, storageService, null);
  }
}
