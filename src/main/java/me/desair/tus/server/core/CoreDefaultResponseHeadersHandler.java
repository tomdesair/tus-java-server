package me.desair.tus.server.core;

import me.desair.tus.server.HttpHeader;
import me.desair.tus.server.HttpMethod;
import me.desair.tus.server.RequestHandler;
import me.desair.tus.server.TusFileUploadService;
import me.desair.tus.server.upload.UploadStorageService;
import me.desair.tus.server.util.TusServletRequest;
import me.desair.tus.server.util.TusServletResponse;
import org.apache.commons.lang3.Strings;

/**
 * The Tus-Resumable header MUST be included in every request and response except for OPTIONS
 * requests. The value MUST be the version of the protocol used by the Client or the Server.
 */
public class CoreDefaultResponseHeadersHandler implements RequestHandler {

  @Override
  public boolean supports(HttpMethod method) {
    return true;
  }

  @Override
  public void process(
      HttpMethod method,
      TusServletRequest servletRequest,
      TusServletResponse servletResponse,
      UploadStorageService uploadStorageService,
      String ownerKey) {

    // Always set Tus-Resumable header. Default Content-Length: 0 is intentionally deferred to
    // CoreProtocol.postProcess so error responses are never polluted with a stale Content-Length: 0
    // before sendError.
    servletResponse.setHeader(HttpHeader.TUS_RESUMABLE, TusFileUploadService.TUS_API_VERSION);

    String requestVersion = servletRequest.getHeader(HttpHeader.TUS_RESUMABLE);
    if (requestVersion != null
        && !Strings.CS.equals(requestVersion, TusFileUploadService.TUS_API_VERSION)) {
      servletResponse.setHeader(HttpHeader.TUS_VERSION, TusFileUploadService.TUS_API_VERSION);
    }
  }

  @Override
  public boolean isErrorHandler() {
    return true;
  }
}
