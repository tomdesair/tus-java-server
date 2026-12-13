package me.desair.tus.server.core;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;

import jakarta.servlet.http.HttpServletResponse;
import me.desair.tus.server.HttpHeader;
import me.desair.tus.server.HttpMethod;
import me.desair.tus.server.ProtocolVersion;
import me.desair.tus.server.util.TusServletRequest;
import me.desair.tus.server.util.TusServletResponse;
import org.junit.Before;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Unit tests for {@link CoreProtocol#postProcess}. */
public class CoreProtocolTest {

  private CoreProtocol coreProtocol;
  private TusServletRequest tusRequest;
  private MockHttpServletResponse servletResponse;
  private TusServletResponse tusResponse;

  @Before
  public void setUp() {
    coreProtocol = new CoreProtocol();
    tusRequest = new TusServletRequest(new MockHttpServletRequest());
    servletResponse = new MockHttpServletResponse();
    tusResponse = new TusServletResponse(servletResponse);
  }

  @Test
  public void postProcessSetsDefaultContentLengthForApplicableTusRequest() {
    coreProtocol.postProcess(
        HttpMethod.PATCH, tusRequest, tusResponse, null, null, null, ProtocolVersion.TUS_1_0_0);

    assertThat(servletResponse.getHeader(HttpHeader.CONTENT_LENGTH), is("0"));
  }

  @Test
  public void postProcessSetsDefaultContentLengthForOptionsInRufhMode() {
    coreProtocol.postProcess(
        HttpMethod.OPTIONS, tusRequest, tusResponse, null, null, null, ProtocolVersion.RUFH);

    assertThat(servletResponse.getHeader(HttpHeader.CONTENT_LENGTH), is("0"));
  }

  @Test
  public void postProcessSkipsNonApplicableRufhRequest() {
    coreProtocol.postProcess(
        HttpMethod.PATCH, tusRequest, tusResponse, null, null, null, ProtocolVersion.RUFH);

    assertThat(servletResponse.getHeader(HttpHeader.CONTENT_LENGTH), is(nullValue()));
  }

  @Test
  public void postProcessPreservesExplicitContentLength() {
    tusResponse.setHeader(HttpHeader.CONTENT_LENGTH, "42");

    coreProtocol.postProcess(
        HttpMethod.GET, tusRequest, tusResponse, null, null, null, ProtocolVersion.TUS_1_0_0);

    assertThat(servletResponse.getHeader(HttpHeader.CONTENT_LENGTH), is("42"));
  }

  @Test
  public void postProcessSkipsCommittedResponse() throws Exception {
    tusResponse.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);

    coreProtocol.postProcess(
        HttpMethod.PATCH, tusRequest, tusResponse, null, null, null, ProtocolVersion.TUS_1_0_0);

    assertThat(servletResponse.getHeader(HttpHeader.CONTENT_LENGTH), is(nullValue()));
  }
}
