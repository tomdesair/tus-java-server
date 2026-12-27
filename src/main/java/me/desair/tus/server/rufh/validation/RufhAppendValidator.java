package me.desair.tus.server.rufh.validation;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import me.desair.tus.server.HttpHeader;
import me.desair.tus.server.HttpMethod;
import me.desair.tus.server.RequestValidator;
import me.desair.tus.server.exception.InconsistentUploadLengthException;
import me.desair.tus.server.exception.InvalidUploadCompleteHeaderException;
import me.desair.tus.server.exception.InvalidUploadLengthException;
import me.desair.tus.server.exception.InvalidUploadOffsetHeaderException;
import me.desair.tus.server.exception.MaxAppendSizeExceededException;
import me.desair.tus.server.exception.MaxUploadLengthExceededException;
import me.desair.tus.server.exception.MinAppendSizeNotMetException;
import me.desair.tus.server.exception.MinUploadLengthNotReachedException;
import me.desair.tus.server.exception.TusException;
import me.desair.tus.server.exception.UnsupportedMediaTypeException;
import me.desair.tus.server.exception.UploadAlreadyCompletedException;
import me.desair.tus.server.exception.UploadLengthExceededException;
import me.desair.tus.server.exception.UploadNotFoundException;
import me.desair.tus.server.exception.UploadOffsetMismatchException;
import me.desair.tus.server.upload.UploadInfo;
import me.desair.tus.server.upload.UploadStorageService;
import me.desair.tus.server.util.StructuredHeaderUtil;
import me.desair.tus.server.util.Utils;

/**
 * Request validator checking data append requests via HTTP PATCH.
 *
 * <p>Validates Content-Type headers, resource existence, completed upload status, payload limits,
 * Upload-Offset equality, and Upload-Length compliance.
 *
 * <p>Reference: Section 4.4.1 (Append Request) & Section 4.4.2 (Append Response) of
 * draft-ietf-httpbis-resumable-upload-12:
 *
 * <ul>
 *   <li>"If the Upload-Offset request header field value does not match the current offset... the
 *       upload resource MUST reject the request with a 409 (Conflict) status code."
 *   <li>"If the length is known, the server MUST prevent the offset from exceeding the upload
 *       length by rejecting the request once the offset exceeds the length..."
 * </ul>
 */
public class RufhAppendValidator implements RequestValidator {

  @Override
  public boolean supports(HttpMethod method) {
    return HttpMethod.PATCH.equals(method);
  }

  @Override
  public void validate(
      HttpMethod method,
      HttpServletRequest request,
      UploadStorageService uploadStorageService,
      String ownerKey)
      throws TusException, IOException {

    if (uploadStorageService == null) {
      return;
    }

    String requestUri = request.getRequestURI();
    boolean isCreationEndpoint = Utils.isCreationEndpoint(request, uploadStorageService);
    UploadInfo uploadInfo = uploadStorageService.getUploadInfo(requestUri, ownerKey);

    if (uploadInfo == null || uploadInfo.isExpired()) {
      if (!isCreationEndpoint) {
        throw new UploadNotFoundException("Upload resource not found");
      }
      return;
    }

    String uploadCompleteHeader = request.getHeader(HttpHeader.UPLOAD_COMPLETE);
    if (uploadCompleteHeader == null) {
      throw new InvalidUploadCompleteHeaderException(
          "PATCH append request MUST include Upload-Complete header field");
    }

    String contentType = request.getHeader(HttpHeader.CONTENT_TYPE);
    if (!Utils.isMediaType(contentType, HttpHeader.CONTENT_TYPE_PARTIAL_UPLOAD)
        && !Utils.isMediaType(contentType, HttpHeader.CONTENT_TYPE_OFFSET_OCTET_STREAM)) {
      throw new UnsupportedMediaTypeException("Unsupported Content-Type for append request");
    }

    if (!uploadInfo.isUploadInProgress()) {
      // Section 4.4.2: Reject append attempts on a completed upload; resource deactivation is
      // performed under the request lock in RufhErrorHandler so read-only pre-checks (like 104
      // interim generation) never mutate storage before process() executes.
      throw new UploadAlreadyCompletedException("Upload resource is already completed");
    }

    String offsetHeader = request.getHeader(HttpHeader.UPLOAD_OFFSET);
    Long providedOffset = StructuredHeaderUtil.parseInteger(offsetHeader);
    if (providedOffset == null) {
      throw new InvalidUploadOffsetHeaderException("Missing or invalid Upload-Offset header");
    }

    long currentOffset = uploadInfo.getOffset();
    if (providedOffset != currentOffset) {
      // Section 4.4.2: Offset Mismatch Error Response
      // "If the Upload-Offset request header field value does not match the current offset... the
      // server MUST reject
      // the request with a 409 (Conflict) status code... The response MUST include the correct
      // offset in the Upload-Offset header field."
      throw new UploadOffsetMismatchException(
          "Upload-Offset " + providedOffset + " does not match server offset " + currentOffset);
    }

    long contentLength = request.getContentLengthLong();

    // Section 4.1.4 & Section 4.7: Validate max-append-size first to reject oversized payloads with
    // 413 Payload Too Large
    Long maxAppendSize = uploadStorageService.getMaxAppendSize();
    if (maxAppendSize != null
        && maxAppendSize > 0
        && contentLength > 0
        && contentLength > maxAppendSize) {
      throw new MaxAppendSizeExceededException(
          "The request payload size ("
              + contentLength
              + ") exceeds the maximum allowed append size ("
              + maxAppendSize
              + ")");
    }

    // Section 4.4.2: Prevent offset from exceeding upload length if length is known and invalidate
    // resource
    // "the server MUST prevent the offset from exceeding the representation's length by rejecting
    // the request
    // once the offset exceeds the length, marking the upload resource invalid and rejecting any
    // further interaction with it."
    // When appended bytes cause offset to exceed declared length (or if upload is already
    // at declared length), deactivate/terminate the upload resource per §4.4.2 and reject
    // with 409 Conflict.
    if (uploadInfo.hasLength()) {
      long declaredLength = uploadInfo.getLength();
      // Compare against remaining capacity (declaredLength - currentOffset) to prevent
      // 64-bit signed integer overflow bypasses when Content-Length is near Long.MAX_VALUE.
      if (currentOffset >= declaredLength
          || (contentLength > 0 && contentLength > declaredLength - currentOffset)) {
        throw new UploadLengthExceededException(
            "Appended content length ("
                + contentLength
                + ") pushes total offset past declared upload length ("
                + declaredLength
                + ")");
      }
    }

    // Section 4.1.4: min-append-size validation with exemption for Upload-Complete: ?1
    // "This limit does not apply to upload creation requests with no content, or to requests
    // completing the upload by including the Upload-Complete: ?1 header field."
    // Only validate minAppendSize by Content-Length header when contentLength >= 0. For chunked
    // requests (Transfer-Encoding: chunked, where contentLength is -1), payload size cannot be
    // determined from headers alone and is enforced by the storage service append() method.
    Long minAppendSize = uploadStorageService.getMinAppendSize();
    Boolean uploadComplete = StructuredHeaderUtil.parseBoolean(uploadCompleteHeader);
    boolean isCompleteExempt = Boolean.TRUE.equals(uploadComplete);

    if (minAppendSize != null && minAppendSize > 0 && !isCompleteExempt && contentLength >= 0) {
      if (contentLength < minAppendSize) {
        throw new MinAppendSizeNotMetException(
            "The request payload size ("
                + contentLength
                + ") is below the minimum allowed append size ("
                + minAppendSize
                + ")");
      }
    }

    // Section 4.1.3: Validate consistency of Upload-Length if provided in append request, or
    // enforce declared/derived final length bounds when length was previously deferred
    String uploadLengthHeader = request.getHeader(HttpHeader.UPLOAD_LENGTH);
    Long providedLength = StructuredHeaderUtil.parseInteger(uploadLengthHeader);
    validateAppendUploadLength(
        uploadInfo,
        uploadStorageService,
        providedLength,
        uploadComplete,
        contentLength,
        currentOffset);
  }

  private void validateAppendUploadLength(
      UploadInfo uploadInfo,
      UploadStorageService uploadStorageService,
      Long providedLength,
      Boolean uploadComplete,
      long contentLength,
      long currentOffset)
      throws TusException {
    if (uploadInfo.hasLength()) {
      if (providedLength != null && !providedLength.equals(uploadInfo.getLength())) {
        throw new InconsistentUploadLengthException(
            "Provided Upload-Length ("
                + providedLength
                + ") does not match existing upload length ("
                + uploadInfo.getLength()
                + ")");
      }
      return;
    }

    if (providedLength != null) {
      if (providedLength < currentOffset) {
        throw new InvalidUploadLengthException(
            "Provided Upload-Length ("
                + providedLength
                + ") is smaller than current offset ("
                + currentOffset
                + ")");
      }
      // Compare against remaining capacity (providedLength - currentOffset) to prevent
      // 64-bit signed integer overflow bypasses when Content-Length is near Long.MAX_VALUE.
      long remaining = providedLength - currentOffset;
      if (Boolean.TRUE.equals(uploadComplete) && contentLength >= 0 && contentLength != remaining) {
        throw new InconsistentUploadLengthException(
            "Provided Upload-Length ("
                + providedLength
                + ") does not match final offset ("
                + currentOffset
                + " + "
                + contentLength
                + ")");
      }
      if (contentLength > 0 && contentLength > remaining) {
        throw new UploadLengthExceededException(
            "Appended content length ("
                + contentLength
                + ") pushes total offset past declared upload length ("
                + providedLength
                + ")");
      }
    }

    // Enforce global maxUploadSize across all deferred appends (including Upload-Complete: ?0)
    // to prevent multi-PATCH quota bypasses, and enforce minSize once final length is known.
    Long effectiveLength;
    if (providedLength != null) {
      effectiveLength = providedLength;
    } else if (contentLength >= 0) {
      // Guard against 64-bit signed integer overflow before computing
      // currentOffset + contentLength.
      if (contentLength > Long.MAX_VALUE - currentOffset) {
        throw new MaxUploadLengthExceededException(
            "The requested upload length exceeds the maximum allowed size");
      }
      effectiveLength = currentOffset + contentLength;
    } else {
      effectiveLength = null;
    }
    if (effectiveLength == null) {
      return;
    }

    long maxUploadSize = uploadStorageService.getMaxUploadSize();
    if (maxUploadSize > 0 && effectiveLength > maxUploadSize) {
      throw new MaxUploadLengthExceededException(
          "The requested upload length ("
              + effectiveLength
              + ") exceeds the maximum allowed size ("
              + maxUploadSize
              + ")");
    }

    boolean enforceMinSize = providedLength != null || Boolean.TRUE.equals(uploadComplete);
    Long minSize = uploadStorageService.getMinSize();
    if (enforceMinSize && minSize != null && minSize > 0 && effectiveLength < minSize) {
      throw new MinUploadLengthNotReachedException(
          "The requested upload length ("
              + effectiveLength
              + ") is smaller than the minimum allowed size ("
              + minSize
              + ")");
    }
  }
}
