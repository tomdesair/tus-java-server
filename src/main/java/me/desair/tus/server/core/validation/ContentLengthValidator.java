package me.desair.tus.server.core.validation;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import me.desair.tus.server.HttpHeader;
import me.desair.tus.server.HttpMethod;
import me.desair.tus.server.RequestValidator;
import me.desair.tus.server.exception.InvalidContentLengthException;
import me.desair.tus.server.exception.MaxUploadLengthExceededException;
import me.desair.tus.server.exception.TusException;
import me.desair.tus.server.upload.UploadInfo;
import me.desair.tus.server.upload.UploadStorageService;
import me.desair.tus.server.util.Utils;

/**
 * Validate that the given upload length in combination with the bytes we already received, does not
 * exceed the declared initial length on upload creation.
 */
public class ContentLengthValidator implements RequestValidator {

  @Override
  public void validate(
      HttpMethod method,
      HttpServletRequest request,
      UploadStorageService uploadStorageService,
      String ownerKey)
      throws TusException, IOException {

    Long contentLength = Utils.getLongHeader(request, HttpHeader.CONTENT_LENGTH);
    if (contentLength != null && contentLength < 0) {
      throw new InvalidContentLengthException(
          "The " + HttpHeader.CONTENT_LENGTH + " value " + contentLength + " must not be negative");
    }

    UploadInfo uploadInfo = uploadStorageService.getUploadInfo(request.getRequestURI(), ownerKey);
    if (contentLength == null || uploadInfo == null) {
      return;
    }

    long currentOffset = uploadInfo.getOffset();
    if (uploadInfo.hasLength()) {
      long declaredLength = uploadInfo.getLength();
      // Compare against remaining capacity (declaredLength - currentOffset) instead of computing
      // currentOffset + contentLength, preventing 64-bit signed integer overflow bypasses when
      // Content-Length is near Long.MAX_VALUE.
      if (currentOffset > declaredLength || contentLength > declaredLength - currentOffset) {

        throw new InvalidContentLengthException(
            "The "
                + HttpHeader.CONTENT_LENGTH
                + " value "
                + contentLength
                + " in combination with the current offset "
                + currentOffset
                + " exceeds the declared upload length "
                + declaredLength);
      }
      return;
    }

    long maxUploadSize = uploadStorageService.getMaxUploadSize();
    // Security (CWE-770): Enforce cumulative maxUploadSize on deferred-length PATCH requests
    // using overflow-safe subtraction so multi-PATCH uploads cannot exceed the configured cap.
    if (maxUploadSize > 0
        && (currentOffset > maxUploadSize || contentLength > maxUploadSize - currentOffset)) {
      throw new MaxUploadLengthExceededException(
          "The upload length exceeds the maximum allowed size of " + maxUploadSize);
    }
  }

  @Override
  public boolean supports(HttpMethod method) {
    return HttpMethod.PATCH.equals(method);
  }
}
